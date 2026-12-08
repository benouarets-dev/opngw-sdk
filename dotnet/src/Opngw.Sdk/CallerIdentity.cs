using System.Formats.Asn1;
using System.Globalization;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;

namespace Opngw.Sdk;

/// <summary>A component that called with a verified caller token, named by its SPIFFE ID.</summary>
/// <param name="Id"><c>spiffe://opngw/component/&lt;application&gt;/&lt;environment&gt;/&lt;component&gt;</c>.</param>
/// <param name="Application">The application's id.</param>
/// <param name="Environment">The environment's name.</param>
/// <param name="Component">The component's name.</param>
/// <remarks>A gateway of the tenant that connected over mTLS (<see cref="CallerIdentity.PeerCaller"/>)
/// is a caller too: <see cref="IsGateway"/> is true, <see cref="Id"/> is
/// <c>spiffe://opngw/gateway/&lt;node&gt;</c> or <c>spiffe://opngw/edge/&lt;node&gt;</c> and the other
/// fields are empty.</remarks>
public sealed record Caller(string Id, string Application, string Environment, string Component)
{
    /// <summary>Whether the caller is one of the tenant's gateways (a certificate of the tenant
    /// mTLS CA with the URI <c>spiffe://opngw/gateway/&lt;node&gt;</c> or
    /// <c>spiffe://opngw/edge/&lt;node&gt;</c>).</summary>
    public bool IsGateway =>
        Id.StartsWith("spiffe://opngw/gateway/", StringComparison.Ordinal) || Id.StartsWith("spiffe://opngw/edge/", StringComparison.Ordinal);
}

/// <summary>Options of a <see cref="CallerIdentity"/>; every one defaults to the environment.</summary>
public sealed class CallerIdentityOptions
{
    /// <summary>Holds <c>tls.crt</c>, <c>tls.key</c> and <c>ca.pem</c>; default
    /// <c>OPNGW_IDENTITY_DIR</c>, else <c>/etc/opngw-identity</c>.</summary>
    public string? Dir { get; init; }

    /// <summary>The clock; default the system clock.</summary>
    public Func<DateTimeOffset>? Now { get; init; }

    /// <summary>The variables <c>OPNGW_CALLERS</c>, <c>OPNGW_APPLICATION</c>,
    /// <c>OPNGW_ENVIRONMENT</c> (and <c>OPNGW_IDENTITY_DIR</c>) are read from; default the
    /// process environment.</summary>
    public IReadOnlyDictionary<string, string?>? Environment { get; init; }
}

/// <summary>Caller tokens between the components of an application (opngw ADR-0162, addendum
/// 2026-12-08): a component signs a short-lived token for one target with the key of its
/// identity, and the target verifies it against the installation root and its
/// <c>OPNGW_CALLERS</c>. Re-reads the identity's files when they change and accepts a token
/// once. Thread-safe.</summary>
public sealed partial class CallerIdentity
{
    /// <summary>The Authorization scheme of a caller token on HTTP:
    /// <c>Authorization: Opngw-Identity &lt;token&gt;</c>.</summary>
    public const string AuthorizationScheme = "Opngw-Identity";

    /// <summary>The gRPC metadata key of a caller token.</summary>
    public const string MetadataKey = "opngw-identity";

    private const string CallersVariable = "OPNGW_CALLERS";
    private const string IdPrefix = "spiffe://opngw/component/";
    private const string WorkloadCaName = "opngw workload CA";
    private const long Lifetime = 300;
    private const long Skew = 60;
    private const int ReplayCapacity = 100000;
    private static readonly string[] FileNames = ["tls.crt", "tls.key", "ca.pem"];
    private static readonly Lazy<CallerIdentity> Default = new(() => new CallerIdentity());

    private readonly string _dir;
    private readonly Func<DateTimeOffset> _now;
    private readonly IReadOnlyDictionary<string, string?>? _env;
    private readonly object _lock = new();
    private readonly Dictionary<string, long> _seen = new(StringComparer.Ordinal);
    private (DateTime, long)[]? _stamp;
    private Loaded? _loaded;

    /// <summary>A caller identity with these options (all from the environment when null).</summary>
    public CallerIdentity(CallerIdentityOptions? options = null)
    {
        _now = options?.Now ?? (() => DateTimeOffset.UtcNow);
        _env = options?.Environment;
        var dir = options?.Dir;
        if (string.IsNullOrEmpty(dir))
        {
            dir = Lookup("OPNGW_IDENTITY_DIR");
        }
        _dir = string.IsNullOrEmpty(dir) ? "/etc/opngw-identity" : dir;
    }

    /// <summary>Signs a token for <paramref name="audience"/> with the identity in
    /// <c>OPNGW_IDENTITY_DIR</c> (one shared instance).</summary>
    public static string CallerToken(string audience) => Default.Value.Token(audience);

    /// <summary>Verifies a caller token for this component (one shared instance); a refused token
    /// is a <see cref="RejectedException"/> with the code <c>unauthorized</c>.</summary>
    public static Caller VerifyCaller(string token) => Default.Value.Verify(token);

    /// <summary>The Authorization header value for a caller token.</summary>
    public static string Authorization(string token) => AuthorizationScheme + " " + token;

    /// <summary>The token of an <c>Opngw-Identity &lt;token&gt;</c> Authorization header value
    /// (the scheme in any case); null for any other value.</summary>
    public static string? ParseAuthorization(string? value)
    {
        var text = (value ?? "").Trim();
        var space = text.IndexOf(' ', StringComparison.Ordinal);
        if (space < 0 || !string.Equals(text[..space], AuthorizationScheme, StringComparison.OrdinalIgnoreCase))
        {
            return null;
        }
        var token = text[(space + 1)..].TrimStart(' ', '\t');
        return token.Length == 0 || token.IndexOfAny([' ', '\t']) >= 0 ? null : token;
    }

    /// <summary>Parses <c>OPNGW_CALLERS</c>: <c>{"version": 1, "callers": [...]}</c>; a pattern
    /// ending in <c>/</c> matches every ID it prefixes, any other one ID. Empty text is null (no
    /// callers); malformed JSON and a newer version are a <see cref="ConfigurationException"/>
    /// with the code <c>invalid</c>.</summary>
    public static IReadOnlyList<string>? ParseCallers(string? text)
    {
        if (string.IsNullOrWhiteSpace(text))
        {
            return null;
        }
        JsonDocument doc;
        try
        {
            doc = JsonDocument.Parse(text);
        }
        catch (JsonException)
        {
            throw CallersError("not a valid JSON object");
        }
        using (doc)
        {
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object)
            {
                throw CallersError("not a valid JSON object");
            }
            if (root.TryGetProperty("version", out var version) && version.ValueKind != JsonValueKind.Null)
            {
                if (version.ValueKind != JsonValueKind.Number || !version.TryGetInt64(out var v))
                {
                    throw CallersError("version must be an integer");
                }
                if (v > 1)
                {
                    throw CallersError(string.Create(CultureInfo.InvariantCulture, $"version {v} is newer than this SDK understands (1)"));
                }
            }
            var list = new List<string>();
            if (!root.TryGetProperty("callers", out var callers) || callers.ValueKind == JsonValueKind.Null)
            {
                return list;
            }
            if (callers.ValueKind != JsonValueKind.Array)
            {
                throw CallersError("callers must be an array of strings");
            }
            foreach (var c in callers.EnumerateArray())
            {
                if (c.ValueKind != JsonValueKind.String)
                {
                    throw CallersError("callers must be an array of strings");
                }
                list.Add(c.GetString()!);
            }
            return list;
        }
    }

    /// <summary>This component's own SPIFFE ID, from <c>tls.crt</c>.</summary>
    public string Id
    {
        get
        {
            lock (_lock)
            {
                return Load().Caller.Id;
            }
        }
    }

    /// <summary>Signs a token for <paramref name="audience"/>, a sibling component's name (in
    /// <c>OPNGW_APPLICATION</c> and <c>OPNGW_ENVIRONMENT</c>, else this component's own) or a
    /// full SPIFFE ID; valid for 300 seconds.</summary>
    public string Token(string audience)
    {
        Loaded id;
        lock (_lock)
        {
            id = Load();
        }
        if (id.Key is null)
        {
            throw id.KeyError!;
        }
        var now = _now();
        if (now > id.Leaf.NotAfter)
        {
            throw Unavailable($"the certificate in {Path.Combine(_dir, "tls.crt")} expired at {id.Leaf.NotAfter.ToString("O", CultureInfo.InvariantCulture)}");
        }
        var target = Audience(audience, id.Caller);
        var iat = now.ToUnixTimeSeconds();
        var header = Json(w =>
        {
            w.WriteString("alg", "ES256");
            w.WriteString("typ", "JWT");
            w.WriteStartArray("x5c");
            w.WriteStringValue(Convert.ToBase64String(id.Leaf.Der));
            w.WriteStringValue(Convert.ToBase64String(id.Intermediate));
            w.WriteEndArray();
        });
        var claims = Json(w =>
        {
            w.WriteString("iss", id.Caller.Id);
            w.WriteString("sub", id.Caller.Id);
            w.WriteString("aud", target);
            w.WriteNumber("iat", iat);
            w.WriteNumber("exp", iat + Lifetime);
            w.WriteString("jti", B64Url(RandomNumberGenerator.GetBytes(16)));
        });
        var input = B64Url(header) + "." + B64Url(claims);
        var sig = id.Key.SignData(Encoding.ASCII.GetBytes(input), HashAlgorithmName.SHA256, DSASignatureFormat.IeeeP1363FixedFieldConcatenation);
        return input + "." + B64Url(sig);
    }

    /// <summary>Verifies a caller token for this component: the chain to the installation root
    /// through the workload CA, the signature, <c>sub</c> = <c>iss</c> = the certificate's
    /// SPIFFE ID, <c>aud</c> = this component's ID, the lifetime (±60 s), a <c>jti</c> not seen
    /// before and <c>OPNGW_CALLERS</c>. A refused token is a <see cref="RejectedException"/> with
    /// the code <c>unauthorized</c>.</summary>
    public Caller Verify(string token)
    {
        var parts = (token ?? "").Split('.');
        if (parts.Length != 3)
        {
            throw Refused("not a compact JWS");
        }
        using var header = Segment(parts[0]) ?? throw Refused("malformed header");
        var h = header.RootElement;
        if (h.ValueKind != JsonValueKind.Object || !h.TryGetProperty("alg", out var alg) || alg.ValueKind != JsonValueKind.String || alg.GetString() != "ES256")
        {
            throw Refused("alg must be ES256");
        }
        if (!h.TryGetProperty("x5c", out var x5c) || x5c.ValueKind != JsonValueKind.Array || x5c.GetArrayLength() != 2)
        {
            throw Refused("x5c must hold the certificate and the workload CA");
        }
        var certs = new Cert[2];
        var i = 0;
        foreach (var e in x5c.EnumerateArray())
        {
            if (e.ValueKind != JsonValueKind.String)
            {
                throw Refused("x5c must hold the certificate and the workload CA");
            }
            byte[] der;
            try
            {
                der = Convert.FromBase64String(e.GetString()!);
            }
            catch (FormatException)
            {
                throw Refused("x5c is not base64");
            }
            certs[i++] = Cert.Parse(der) ?? throw Refused("x5c holds no valid certificate");
        }
        var (leaf, inter) = (certs[0], certs[1]);

        lock (_lock)
        {
            var id = Load();
            var now = _now();
            if (inter.CommonName != WorkloadCaName || !inter.IsCa)
            {
                throw Refused("the intermediate is not the workload CA");
            }
            if (!id.Roots.Any(root => inter.Issuer.AsSpan().SequenceEqual(root.Subject) && inter.SignedBy(root)))
            {
                throw Refused("the chain does not lead to the installation root");
            }
            if (!leaf.Issuer.AsSpan().SequenceEqual(inter.Subject) || !leaf.SignedBy(inter))
            {
                throw Refused("the certificate is not signed by the workload CA");
            }
            foreach (var cert in certs)
            {
                if (now.AddSeconds(Skew) < cert.NotBefore || now.AddSeconds(-Skew) > cert.NotAfter)
                {
                    throw Refused("a certificate is not valid now");
                }
            }
            using (var key = leaf.EcKey())
            {
                if (key is null || key.KeySize != 256)
                {
                    throw Refused("the certificate's key is not P-256");
                }
                var sig = FromB64Url(parts[2]);
                if (sig is null || sig.Length != 64)
                {
                    throw Refused("malformed signature");
                }
                if (!key.VerifyData(Encoding.ASCII.GetBytes(parts[0] + "." + parts[1]), sig, HashAlgorithmName.SHA256, DSASignatureFormat.IeeeP1363FixedFieldConcatenation))
                {
                    throw Refused("invalid signature");
                }
            }
            var caller = leaf.ComponentId() ?? throw Refused("the certificate names no component");
            using var claimsDoc = Segment(parts[1]) ?? throw Refused("malformed claims");
            var claims = claimsDoc.RootElement;
            if (claims.ValueKind != JsonValueKind.Object)
            {
                throw Refused("malformed claims");
            }
            if (Text(claims, "sub") != caller.Id || Text(claims, "iss") != caller.Id)
            {
                throw Refused("sub and iss must be the certificate's SPIFFE ID");
            }
            if (Text(claims, "aud") != id.Caller.Id)
            {
                throw Refused("the token is for another component");
            }
            if (!Integer(claims, "iat", out var iat) || !Integer(claims, "exp", out var exp))
            {
                throw Refused("iat and exp must be integers");
            }
            var t = now.ToUnixTimeSeconds();
            if (exp < iat || exp - iat > Lifetime)
            {
                throw Refused("the token lives longer than 300 seconds");
            }
            if (iat > t + Skew)
            {
                throw Refused("the token is issued in the future");
            }
            if (exp < t - Skew)
            {
                throw Refused("the token expired");
            }
            var jti = Text(claims, "jti");
            if (string.IsNullOrEmpty(jti))
            {
                throw Refused("no jti");
            }
            var patterns = ParseCallers(Lookup(CallersVariable)) ?? throw Refused(CallersVariable + " is not set");
            if (!Admitted(patterns, caller.Id))
            {
                throw Refused(caller.Id + " is not among the callers");
            }
            if (_seen.TryGetValue(jti, out var forget) && forget >= t)
            {
                throw Refused("the token was used before");
            }
            if (_seen.Count >= ReplayCapacity)
            {
                foreach (var k in _seen.Where(kv => kv.Value < t).Select(kv => kv.Key).ToList())
                {
                    _seen.Remove(k);
                }
                if (_seen.Count >= ReplayCapacity)
                {
                    throw Refused("too many tokens to remember");
                }
            }
            _seen[jti] = exp + Skew;
            return caller;
        }
    }

    private static bool Admitted(IReadOnlyList<string> patterns, string id) =>
        patterns.Any(p => p == id || (p.EndsWith('/') && id.StartsWith(p, StringComparison.Ordinal)));

    private string? Lookup(string name) =>
        _env is null ? System.Environment.GetEnvironmentVariable(name) : (_env.TryGetValue(name, out var v) ? v : null);

    private string Audience(string audience, Caller own)
    {
        if (audience.StartsWith("spiffe://", StringComparison.Ordinal))
        {
            return ParseId(audience) is null
                ? throw new ConfigurationException($"caller token: audience {audience} is not a component's SPIFFE ID", "invalid")
                : audience;
        }
        if (audience.Length == 0 || audience.Contains('/', StringComparison.Ordinal))
        {
            throw new ConfigurationException("caller token: audience must be a component name or a SPIFFE ID", "invalid");
        }
        var app = Lookup("OPNGW_APPLICATION");
        var env = Lookup("OPNGW_ENVIRONMENT");
        return IdPrefix + (string.IsNullOrEmpty(app) ? own.Application : app) + "/" + (string.IsNullOrEmpty(env) ? own.Environment : env) + "/" + audience;
    }

    private static Caller? ParseId(string id)
    {
        if (!id.StartsWith(IdPrefix, StringComparison.Ordinal))
        {
            return null;
        }
        var parts = id[IdPrefix.Length..].Split('/');
        return parts.Length != 3 || parts.Any(p => p.Length == 0) ? null : new Caller(id, parts[0], parts[1], parts[2]);
    }

    private static ConfigurationException CallersError(string message) => new(CallersVariable + ": " + message, "invalid");

    private static ConfigurationException Unavailable(string message) => new("identity: " + message, "identity_unavailable");

    private static RejectedException Refused(string reason) => new("caller token: " + reason, "unauthorized");

    private static string? Text(JsonElement o, string name) =>
        o.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() : null;

    private static bool Integer(JsonElement o, string name, out long value)
    {
        value = 0;
        return o.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.Number && v.TryGetInt64(out value);
    }

    private static byte[] Json(Action<Utf8JsonWriter> write)
    {
        using var stream = new MemoryStream();
        using (var w = new Utf8JsonWriter(stream))
        {
            w.WriteStartObject();
            write(w);
            w.WriteEndObject();
        }
        return stream.ToArray();
    }

    private static JsonDocument? Segment(string part)
    {
        var raw = FromB64Url(part);
        if (raw is null)
        {
            return null;
        }
        try
        {
            return JsonDocument.Parse(raw);
        }
        catch (JsonException)
        {
            return null;
        }
    }

    private static string B64Url(byte[] data) => Convert.ToBase64String(data).TrimEnd('=').Replace('+', '-').Replace('/', '_');

    private static byte[]? FromB64Url(string text)
    {
        if (text.Contains('=', StringComparison.Ordinal) || text.Contains('+', StringComparison.Ordinal) || text.Contains('/', StringComparison.Ordinal))
        {
            return null;
        }
        var s = text.Replace('-', '+').Replace('_', '/');
        s += (s.Length % 4) switch { 2 => "==", 3 => "=", _ => "" };
        try
        {
            return Convert.FromBase64String(s);
        }
        catch (FormatException)
        {
            return null;
        }
    }

    private static (DateTime, long) StampOf(string path)
    {
        var info = new FileInfo(path);
        return info.Exists ? (info.LastWriteTimeUtc, info.Length) : (DateTime.MinValue, -1);
    }

    // Returns the identity, re-reading the files when one of them changed; _lock is held.
    private Loaded Load()
    {
        var stamp = FileNames.Select(n => StampOf(Path.Combine(_dir, n))).ToArray();
        if (_loaded is not null && _stamp is not null && stamp.SequenceEqual(_stamp))
        {
            return _loaded;
        }
        _loaded = null;
        var loaded = Read();
        (_loaded, _stamp) = (loaded, stamp);
        return loaded;
    }

    private Loaded Read()
    {
        var crtPath = Path.Combine(_dir, "tls.crt");
        string crt;
        try
        {
            crt = File.ReadAllText(crtPath);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            throw Unavailable($"cannot read {crtPath} (OPNGW_IDENTITY_DIR): {e.Message}");
        }
        var chain = PemBlocks(crt, "CERTIFICATE");
        if (chain.Count < 2)
        {
            throw Unavailable($"{crtPath} must hold the certificate and the workload CA");
        }
        var leaf = Cert.Parse(chain[0]) ?? throw Unavailable($"{crtPath} holds no valid certificate");
        var own = leaf.ComponentId() ?? throw Unavailable($"{crtPath} names no component (spiffe://opngw/component/…)");
        var caPath = Path.Combine(_dir, "ca.pem");
        string ca;
        try
        {
            ca = File.ReadAllText(caPath);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            throw Unavailable($"cannot read {caPath}: {e.Message}");
        }
        var roots = PemBlocks(ca, "CERTIFICATE").Select(Cert.Parse).OfType<Cert>().ToList();
        if (roots.Count == 0)
        {
            throw Unavailable($"{caPath} holds no certificate");
        }
        // The key is needed only to sign; a receiver may verify without it.
        var keyPath = Path.Combine(_dir, "tls.key");
        ECDsa? key = null;
        ConfigurationException? keyError = null;
        try
        {
            var blocks = PemBlocks(File.ReadAllText(keyPath), "PRIVATE KEY");
            if (blocks.Count == 0)
            {
                keyError = Unavailable($"{keyPath} holds no PKCS#8 private key");
            }
            else
            {
                key = ECDsa.Create();
                key.ImportPkcs8PrivateKey(blocks[0], out _);
                if (key.KeySize != 256)
                {
                    key.Dispose();
                    key = null;
                    keyError = Unavailable($"{keyPath} is not a P-256 key");
                }
            }
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or CryptographicException)
        {
            key?.Dispose();
            key = null;
            keyError = Unavailable($"cannot read {keyPath}: {e.Message}");
        }
        return new Loaded(leaf, chain[1], key, keyError, roots, own);
    }

    private static List<byte[]> PemBlocks(string text, string label)
    {
        var blocks = new List<byte[]>();
        var rest = text.AsSpan();
        while (PemEncoding.TryFind(rest, out var fields))
        {
            if (rest[fields.Label].SequenceEqual(label))
            {
                blocks.Add(Convert.FromBase64String(rest[fields.Base64Data].ToString()));
            }
            rest = rest[fields.Location.End..];
        }
        return blocks;
    }

    private sealed record Loaded(Cert Leaf, byte[] Intermediate, ECDsa? Key, ConfigurationException? KeyError, List<Cert> Roots, Caller Caller);

    private sealed class Cert
    {
        private const string EcdsaSha256 = "1.2.840.10045.4.3.2";
        private const string EcdsaSha384 = "1.2.840.10045.4.3.3";

        public required byte[] Der { get; init; }
        public required byte[] Tbs { get; init; }
        public required string SignatureAlgorithm { get; init; }
        public required byte[] Signature { get; init; }
        public required byte[] Subject { get; init; }
        public required byte[] Issuer { get; init; }
        public required string CommonName { get; init; }
        public required DateTimeOffset NotBefore { get; init; }
        public required DateTimeOffset NotAfter { get; init; }
        public required bool IsCa { get; init; }
        public required List<string> Uris { get; init; }
        public required List<string> DnsNames { get; init; }
        public required List<string> ExtendedKeyUsage { get; init; }
        public required byte[] PublicKeyInfo { get; init; }

        public static Cert? Parse(byte[] der)
        {
            try
            {
                var outer = new AsnReader(der, AsnEncodingRules.DER);
                var seq = outer.ReadSequence();
                outer.ThrowIfNotEmpty();
                var tbs = seq.ReadEncodedValue().ToArray();
                var alg = seq.ReadSequence();
                var oid = alg.ReadObjectIdentifier();
                var signature = seq.ReadBitString(out _);
                seq.ThrowIfNotEmpty();
                using var x = new X509Certificate2(der);
                var isCa = false;
                var uris = new List<string>();
                var dnsNames = new List<string>();
                var usages = new List<string>();
                foreach (var ext in x.Extensions)
                {
                    if (ext is X509BasicConstraintsExtension bc)
                    {
                        isCa = bc.CertificateAuthority;
                    }
                    else if (ext is X509EnhancedKeyUsageExtension eku)
                    {
                        foreach (var usage in eku.EnhancedKeyUsages)
                        {
                            if (usage.Value is not null)
                            {
                                usages.Add(usage.Value);
                            }
                        }
                    }
                    else if (ext.Oid?.Value == "2.5.29.17")
                    {
                        var names = new AsnReader(ext.RawData, AsnEncodingRules.DER).ReadSequence();
                        var uriTag = new Asn1Tag(TagClass.ContextSpecific, 6);
                        var dnsTag = new Asn1Tag(TagClass.ContextSpecific, 2);
                        while (names.HasData)
                        {
                            if (names.PeekTag() == uriTag)
                            {
                                uris.Add(names.ReadCharacterString(UniversalTagNumber.IA5String, uriTag));
                            }
                            else if (names.PeekTag() == dnsTag)
                            {
                                dnsNames.Add(names.ReadCharacterString(UniversalTagNumber.IA5String, dnsTag));
                            }
                            else
                            {
                                names.ReadEncodedValue();
                            }
                        }
                    }
                }
                return new Cert
                {
                    Der = der,
                    Tbs = tbs,
                    SignatureAlgorithm = oid,
                    Signature = signature,
                    Subject = x.SubjectName.RawData,
                    Issuer = x.IssuerName.RawData,
                    CommonName = x.GetNameInfo(X509NameType.SimpleName, false),
                    NotBefore = new DateTimeOffset(x.NotBefore.ToUniversalTime(), TimeSpan.Zero),
                    NotAfter = new DateTimeOffset(x.NotAfter.ToUniversalTime(), TimeSpan.Zero),
                    IsCa = isCa,
                    Uris = uris,
                    DnsNames = dnsNames,
                    ExtendedKeyUsage = usages,
                    PublicKeyInfo = x.PublicKey.ExportSubjectPublicKeyInfo(),
                };
            }
            catch (Exception e) when (e is AsnContentException or CryptographicException)
            {
                return null;
            }
        }

        public ECDsa? EcKey()
        {
            var key = ECDsa.Create();
            try
            {
                key.ImportSubjectPublicKeyInfo(PublicKeyInfo, out _);
                return key;
            }
            catch (CryptographicException)
            {
                key.Dispose();
                return null;
            }
        }

        public bool SignedBy(Cert parent)
        {
            var hash = SignatureAlgorithm switch
            {
                EcdsaSha256 => HashAlgorithmName.SHA256,
                EcdsaSha384 => HashAlgorithmName.SHA384,
                _ => default,
            };
            if (hash == default)
            {
                return false;
            }
            using var key = parent.EcKey();
            try
            {
                return key is not null && key.VerifyData(Tbs, Signature, hash, DSASignatureFormat.Rfc3279DerSequence);
            }
            catch (CryptographicException)
            {
                return false;
            }
        }

        public Caller? ComponentId()
        {
            Caller? found = null;
            var count = 0;
            foreach (var uri in Uris)
            {
                var c = ParseId(uri);
                if (c is not null)
                {
                    found = c;
                    count++;
                }
                else if (uri.StartsWith(IdPrefix, StringComparison.Ordinal))
                {
                    return null;
                }
            }
            return count == 1 ? found : null;
        }
    }
}

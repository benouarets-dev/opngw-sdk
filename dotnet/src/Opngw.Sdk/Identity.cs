using System.Numerics;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace Opngw.Sdk;

/// <summary>The caller as the gateway authenticated it, from the signed identity header
/// <c>X-Opngw-Identity</c> (opngw ADR-0011). On routes that are not public the gateway replaces
/// the caller's credential with a compact JWS (<c>alg: EdDSA</c>, <c>typ: opngw-identity+jwt</c>)
/// that names the caller, is meant for one target pool (<c>aud</c>) and is valid for 60 seconds.
/// Every gateway publishes its public keys at <c>/.well-known/opngw/jwks.json</c>.
/// <code>
/// var keys = new RemoteIdentityKeys("https://shop.example/.well-known/opngw/jwks.json");
/// var identity = await Identity.VerifyAsync(request.Headers[Identity.Header],
///     new VerifyIdentityOptions { Keys = keys, Audience = audience });
/// </code></summary>
public sealed record Identity
{
    /// <summary>The header's name.</summary>
    public const string Header = "X-Opngw-Identity";

    /// <summary>The default clock skew tolerated for <c>exp</c>, <c>nbf</c> and <c>iat</c>.</summary>
    public static readonly TimeSpan DefaultLeeway = TimeSpan.FromSeconds(5);

    private const string ExpectedIssuer = "opngw";
    private const string TokenType = "opngw-identity+jwt";

    /// <summary><c>key:&lt;id&gt;</c> for API keys, the subject in the directory otherwise.</summary>
    public required string Subject { get; init; }

    /// <summary><c>api_key</c>, <c>oauth</c> or <c>zero_trust</c>.</summary>
    public required string AuthMethod { get; init; }

    /// <summary>The tenant, when the route has one.</summary>
    public string? Tenant { get; init; }

    /// <summary>The identity provider (OAuth, Zero Trust).</summary>
    public string? Issuer { get; init; }

    /// <summary>The organization (Zero Trust).</summary>
    public string? Organization { get; init; }

    /// <summary>The API key's id.</summary>
    public string? KeyId { get; init; }

    /// <summary>The OAuth client.</summary>
    public string? ClientId { get; init; }

    /// <summary>Granted scopes; on Zero Trust routes the person's groups.</summary>
    public IReadOnlyList<string> Scopes { get; init; } = [];

    /// <summary>Permissions; on Zero Trust routes the person's roles.</summary>
    public IReadOnlyList<string> Permissions { get; init; } = [];

    /// <summary><c>jti</c>, for replay detection.</summary>
    public string? TokenId { get; init; }

    /// <summary>The gateway's request id.</summary>
    public string? RequestId { get; init; }

    /// <summary>Verifies an <c>X-Opngw-Identity</c> value: EdDSA and the token type, the signature
    /// with the key named by <c>kid</c> (the key source fetches its set once more for an unknown
    /// <c>kid</c>), issuer <c>opngw</c>, the audience (the target pool's id), and <c>exp</c>,
    /// <c>nbf</c> and <c>iat</c> with a small leeway. Throws <see cref="IdentityException"/>, or
    /// the key source's error when it cannot load keys.</summary>
    public static async Task<Identity> VerifyAsync(string? token, VerifyIdentityOptions options, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(options);
        token = token?.Trim();
        if (string.IsNullOrEmpty(token))
        {
            throw new IdentityException("missing");
        }
        var parts = token.Split('.');
        if (parts.Length != 3)
        {
            throw new IdentityException("malformed");
        }
        using var header = DecodeObject(parts[0]);
        var h = header.RootElement;
        var kid = Json.Text(h, "kid");
        if (Json.Text(h, "alg") != "EdDSA" || Json.Text(h, "typ") != TokenType || kid is null)
        {
            throw new IdentityException("malformed");
        }
        using var claimsDoc = DecodeObject(parts[1]);
        var claims = claimsDoc.RootElement;
        var signature = DecodeSegment(parts[2]);
        var key = Find(await options.Keys.GetKeysAsync(false, cancellationToken).ConfigureAwait(false), kid)
            ?? Find(await options.Keys.GetKeysAsync(true, cancellationToken).ConfigureAwait(false), kid)
            ?? throw new IdentityException("unknown_key");
        if (!Ed25519.Verify(key, Encoding.ASCII.GetBytes(parts[0] + "." + parts[1]), signature))
        {
            throw new IdentityException("invalid");
        }
        var audience = Json.Text(claims, "aud");
        if (Json.Text(claims, "iss") != ExpectedIssuer || audience is null || audience != options.Audience)
        {
            throw new IdentityException("invalid");
        }
        var subject = Json.Text(claims, "sub");
        var method = Json.Text(claims, "auth_method");
        if (Seconds(claims, "iat") is not { } iat || Seconds(claims, "exp") is not { } exp || subject is null || method is null)
        {
            throw new IdentityException("malformed");
        }
        var now = (options.Now ?? DateTimeOffset.UtcNow).ToUnixTimeSeconds();
        var skew = Math.Floor((options.Leeway ?? DefaultLeeway).TotalSeconds);
        if (now > exp + skew || iat > now + skew || (Seconds(claims, "nbf") is { } nbf && nbf > now + skew))
        {
            throw new IdentityException("expired");
        }
        return new Identity
        {
            Subject = subject,
            AuthMethod = method,
            Tenant = Json.Text(claims, "tenant"),
            Issuer = Json.Text(claims, "issuer"),
            Organization = Json.Text(claims, "organization"),
            KeyId = Json.Text(claims, "key_id"),
            ClientId = Json.Text(claims, "client_id"),
            Scopes = Strings(claims, "scopes"),
            Permissions = Strings(claims, "permissions"),
            TokenId = Json.Text(claims, "jti"),
            RequestId = Json.Text(claims, "request_id"),
        };
    }

    private static double? Seconds(JsonElement claims, string name) =>
        Json.TryGet(claims, name, out var value) && value.ValueKind == JsonValueKind.Number ? value.GetDouble() : null;

    private static string[] Strings(JsonElement claims, string name) =>
        Json.TryGet(claims, name, out var value) && value.ValueKind == JsonValueKind.Array
            ? value.EnumerateArray().Where(v => v.ValueKind == JsonValueKind.String).Select(v => v.GetString()!).ToArray()
            : [];

    private static byte[]? Find(IReadOnlyList<Jwk> keys, string kid)
    {
        foreach (var k in keys)
        {
            if (k.Kid != kid || k.Kty != "OKP" || k.Crv != "Ed25519" || k.X is null)
            {
                continue;
            }
            if (TryBase64Url(k.X.TrimEnd('='), out var raw) && raw.Length == 32)
            {
                return raw;
            }
        }
        return null;
    }

    private static JsonDocument DecodeObject(string part)
    {
        var data = DecodeSegment(part);
        JsonDocument doc;
        try
        {
            doc = JsonDocument.Parse(data);
        }
        catch (JsonException)
        {
            throw new IdentityException("malformed");
        }
        if (doc.RootElement.ValueKind != JsonValueKind.Object)
        {
            doc.Dispose();
            throw new IdentityException("malformed");
        }
        return doc;
    }

    private static byte[] DecodeSegment(string part) =>
        TryBase64Url(part, out var data) ? data : throw new IdentityException("malformed");

    internal static bool TryBase64Url(string part, out byte[] data)
    {
        data = [];
        if (part.Length % 4 == 1)
        {
            return false;
        }
        foreach (var c in part)
        {
            if (!(char.IsAsciiLetterOrDigit(c) || c == '-' || c == '_'))
            {
                return false;
            }
        }
        var b64 = part.Replace('-', '+').Replace('_', '/');
        b64 += new string('=', (4 - (b64.Length % 4)) % 4);
        try
        {
            data = Convert.FromBase64String(b64);
            return true;
        }
        catch (FormatException)
        {
            return false;
        }
    }
}

/// <summary>Why an identity header was rejected (every reason is a 401 for the caller):
/// <c>missing</c>, <c>malformed</c>, <c>unknown_key</c>, <c>invalid</c> or <c>expired</c>.</summary>
public sealed class IdentityException(string reason) : Exception($"identity header: {reason}")
{
    /// <summary>The reason.</summary>
    public string Reason { get; } = reason;
}

/// <summary>Settings of <see cref="Identity.VerifyAsync"/>.</summary>
public sealed record VerifyIdentityOptions
{
    /// <summary>The gateways' keys: <see cref="RemoteIdentityKeys"/> or <see cref="StaticIdentityKeys"/>.</summary>
    public required IIdentityKeys Keys { get; init; }

    /// <summary>The audience: the target pool's id.</summary>
    public required string Audience { get; init; }

    /// <summary>The time to check against; default now.</summary>
    public DateTimeOffset? Now { get; init; }

    /// <summary>The clock skew tolerated; default <see cref="Identity.DefaultLeeway"/>.</summary>
    public TimeSpan? Leeway { get; init; }
}

/// <summary>A public key of the gateways' key set (Ed25519: <c>kty</c> OKP, <c>crv</c> Ed25519).</summary>
public sealed record Jwk
{
    /// <summary>The key type (<c>OKP</c>).</summary>
    public string? Kty { get; init; }

    /// <summary>The curve (<c>Ed25519</c>).</summary>
    public string? Crv { get; init; }

    /// <summary>The public key, base64url.</summary>
    public string? X { get; init; }

    /// <summary>The key id tokens name.</summary>
    public string? Kid { get; init; }

    /// <summary>The algorithm (<c>EdDSA</c>).</summary>
    public string? Alg { get; init; }

    /// <summary>The use (<c>sig</c>).</summary>
    public string? Use { get; init; }

    /// <summary>The keys of a key set: <c>{"keys": [...]}</c> or the array alone. Throws
    /// <see cref="JsonException"/> for text that is not JSON.</summary>
    public static IReadOnlyList<Jwk> ParseSet(string json)
    {
        ArgumentNullException.ThrowIfNull(json);
        using var doc = JsonDocument.Parse(json);
        var root = doc.RootElement;
        var keys = root.ValueKind == JsonValueKind.Array ? root : Json.TryGet(root, "keys", out var k) ? k : default;
        if (keys.ValueKind != JsonValueKind.Array)
        {
            return [];
        }
        return keys.EnumerateArray()
            .Where(e => e.ValueKind == JsonValueKind.Object)
            .Select(e => new Jwk
            {
                Kty = Json.Text(e, "kty"),
                Crv = Json.Text(e, "crv"),
                X = Json.Text(e, "x"),
                Kid = Json.Text(e, "kid"),
                Alg = Json.Text(e, "alg"),
                Use = Json.Text(e, "use"),
            })
            .ToList();
    }
}

/// <summary>Hands out the gateways' keys; <c>refresh</c> asks for a fresh set (a token named an
/// unknown key).</summary>
public interface IIdentityKeys
{
    /// <summary>The keys; with <paramref name="refresh"/> a fresh set when the source can fetch one.</summary>
    ValueTask<IReadOnlyList<Jwk>> GetKeysAsync(bool refresh, CancellationToken cancellationToken = default);
}

/// <summary>A fixed key set.</summary>
public sealed class StaticIdentityKeys(IEnumerable<Jwk> keys) : IIdentityKeys
{
    private readonly IReadOnlyList<Jwk> _keys = keys.ToList();

    /// <summary>The keys of a key set's JSON (<c>{"keys": [...]}</c> or the array alone).</summary>
    public static StaticIdentityKeys FromJson(string json) => new(Jwk.ParseSet(json));

    /// <inheritdoc/>
    public ValueTask<IReadOnlyList<Jwk>> GetKeysAsync(bool refresh, CancellationToken cancellationToken = default) => new(_keys);
}

/// <summary>The key set behind a URL (any gateway's
/// <c>https://&lt;host&gt;/.well-known/opngw/jwks.json</c>), kept for <see cref="Ttl"/> and fetched
/// again for an unknown <c>kid</c> at most every <see cref="RefreshGap"/>, so made-up ids cannot
/// flood the gateway. Concurrent callers share one fetch. Safe for concurrent use; dispose it
/// when it owns its <see cref="HttpClient"/>.</summary>
public sealed class RemoteIdentityKeys : IIdentityKeys, IDisposable
{
    private readonly HttpClient _client;
    private readonly bool _ownsClient;
    private readonly SemaphoreSlim _fetch = new(1, 1);
    private IReadOnlyList<Jwk> _keys = [];
    private long _at = long.MinValue;

    /// <summary>The key set at <paramref name="url"/>, fetched with <paramref name="httpClient"/>
    /// (default a client of its own with a 10-second timeout).</summary>
    public RemoteIdentityKeys(string url, HttpClient? httpClient = null)
    {
        ArgumentNullException.ThrowIfNull(url);
        Url = url;
        _ownsClient = httpClient is null;
        _client = httpClient ?? new HttpClient { Timeout = TimeSpan.FromSeconds(10) };
    }

    /// <summary>The key set's URL.</summary>
    public string Url { get; }

    /// <summary>How long a fetched set is kept; default 5 minutes.</summary>
    public TimeSpan Ttl { get; set; } = TimeSpan.FromMinutes(5);

    /// <summary>The least time between fetches for unknown key ids; default 30 seconds.</summary>
    public TimeSpan RefreshGap { get; set; } = TimeSpan.FromSeconds(30);

    /// <inheritdoc/>
    public async ValueTask<IReadOnlyList<Jwk>> GetKeysAsync(bool refresh, CancellationToken cancellationToken = default)
    {
        var at = Interlocked.Read(ref _at);
        if (Fresh(at, refresh))
        {
            return Volatile.Read(ref _keys);
        }
        await _fetch.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            // Another caller may have fetched meanwhile.
            if (Fresh(Interlocked.Read(ref _at), refresh))
            {
                return Volatile.Read(ref _keys);
            }
            using var request = new HttpRequestMessage(HttpMethod.Get, Url);
            request.Headers.Accept.ParseAdd("application/json");
            using var response = await _client.SendAsync(request, cancellationToken).ConfigureAwait(false);
            if (!response.IsSuccessStatusCode)
            {
                throw new HttpRequestException($"JWKS {Url}: status {(int)response.StatusCode}", null, response.StatusCode);
            }
            var text = await response.Content.ReadAsStringAsync(cancellationToken).ConfigureAwait(false);
            var keys = Jwk.ParseSet(text);
            Volatile.Write(ref _keys, keys);
            Interlocked.Exchange(ref _at, Environment.TickCount64);
            return keys;
        }
        finally
        {
            _fetch.Release();
        }
    }

    private bool Fresh(long at, bool refresh)
    {
        if (at == long.MinValue)
        {
            return false;
        }
        var limit = refresh ? RefreshGap : Ttl;
        return Environment.TickCount64 - at < limit.TotalMilliseconds;
    }

    /// <inheritdoc/>
    public void Dispose()
    {
        _fetch.Dispose();
        if (_ownsClient)
        {
            _client.Dispose();
        }
    }
}

/// <summary>Ed25519 signature verification (RFC 8032 §5.1.7) in managed code: .NET has no Ed25519
/// API. Only public inputs are involved (no secret material), so it need not run in constant time.</summary>
internal static class Ed25519
{
    private static readonly BigInteger P = BigInteger.Pow(2, 255) - 19;
    private static readonly BigInteger L = BigInteger.Pow(2, 252) + BigInteger.Parse("27742317777372353535851937790883648493", System.Globalization.CultureInfo.InvariantCulture);
    private static readonly BigInteger D = Mod(-121665 * BigInteger.ModPow(121666, P - 2, P));
    private static readonly BigInteger I = BigInteger.ModPow(2, (P - 1) / 4, P);
    private static readonly Point? G = Decompress(Le(Mod(4 * BigInteger.ModPow(5, P - 2, P))));

    private readonly record struct Point(BigInteger X, BigInteger Y, BigInteger Z, BigInteger T);

    private static BigInteger Mod(BigInteger a)
    {
        var r = a % P;
        return r.Sign < 0 ? r + P : r;
    }

    private static byte[] Le(BigInteger value)
    {
        var bytes = new byte[32];
        _ = value.TryWriteBytes(bytes, out _, isUnsigned: true, isBigEndian: false);
        return bytes;
    }

    private static BigInteger FromLe(ReadOnlySpan<byte> bytes) => new(bytes, isUnsigned: true, isBigEndian: false);

    private static Point Add(Point a, Point b)
    {
        var aa = Mod((a.Y - a.X) * (b.Y - b.X));
        var bb = Mod((a.Y + a.X) * (b.Y + b.X));
        var c = Mod(2 * a.T * b.T * D);
        var d = Mod(2 * a.Z * b.Z);
        BigInteger e = bb - aa, f = d - c, g = d + c, h = bb + aa;
        return new Point(Mod(e * f), Mod(g * h), Mod(f * g), Mod(e * h));
    }

    private static Point Multiply(BigInteger s, Point p)
    {
        var q = new Point(0, 1, 1, 0);
        while (s.Sign > 0)
        {
            if (!s.IsEven)
            {
                q = Add(q, p);
            }
            p = Add(p, p);
            s >>= 1;
        }
        return q;
    }

    private static Point? Decompress(ReadOnlySpan<byte> data)
    {
        if (data.Length != 32)
        {
            return null;
        }
        var y = FromLe(data);
        var sign = (int)(y >> 255);
        y &= (BigInteger.One << 255) - 1;
        if (y >= P)
        {
            return null;
        }
        var x2 = Mod((y * y - 1) * BigInteger.ModPow(Mod(D * y * y + 1), P - 2, P));
        BigInteger x;
        if (x2.IsZero)
        {
            if (sign != 0)
            {
                return null;
            }
            x = 0;
        }
        else
        {
            x = BigInteger.ModPow(x2, (P + 3) / 8, P);
            if (!Mod(x * x - x2).IsZero)
            {
                x = Mod(x * I);
            }
            if (!Mod(x * x - x2).IsZero)
            {
                return null;
            }
            if ((int)(x & 1) != sign)
            {
                x = P - x;
            }
        }
        return new Point(x, y, 1, Mod(x * y));
    }

    private static bool Equal(Point a, Point b) =>
        Mod(a.X * b.Z - b.X * a.Z).IsZero && Mod(a.Y * b.Z - b.Y * a.Z).IsZero;

    /// <summary>Whether <paramref name="signature"/> is a valid signature of
    /// <paramref name="message"/> by the 32-byte <paramref name="publicKey"/>.</summary>
    internal static bool Verify(ReadOnlySpan<byte> publicKey, ReadOnlySpan<byte> message, ReadOnlySpan<byte> signature)
    {
        if (signature.Length != 64 || G is not { } g || Decompress(publicKey) is not { } a || Decompress(signature[..32]) is not { } r)
        {
            return false;
        }
        var s = FromLe(signature[32..]);
        if (s >= L)
        {
            return false;
        }
        var input = new byte[64 + message.Length];
        signature[..32].CopyTo(input);
        publicKey.CopyTo(input.AsSpan(32));
        message.CopyTo(input.AsSpan(64));
        var h = FromLe(SHA512.HashData(input)) % L;
        return Equal(Multiply(s, g), Add(r, Multiply(h, a)));
    }
}

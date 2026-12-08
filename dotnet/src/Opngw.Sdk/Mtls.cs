using System.Net.Security;
using System.Runtime.InteropServices;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;

namespace Opngw.Sdk;

/// <summary>The value of <c>OPNGW_MTLS</c> (opngw ADR-0162 §3).</summary>
public enum MtlsMode
{
    /// <summary>Ask for a client certificate and accept a handshake without one.</summary>
    Optional,

    /// <summary>Refuse a handshake without a client certificate.</summary>
    Required,
}

/// <summary>mTLS between the components of an application (opngw ADR-0162 §3, addendum
/// 2026-12-08): a component with <c>components.&lt;c&gt;.mtls</c> gets
/// <c>OPNGW_MTLS=optional|required</c>, its server presents the identity of
/// <c>OPNGW_IDENTITY_DIR</c> and checks client certificates against <c>ca.pem</c>; its siblings
/// see <c>"tls": true</c> in <c>OPNGW_COMPONENTS</c> and call it with their own certificate. The
/// files are read again when they changed, so a renewed certificate never drops a connection: the
/// options this class returns are kept current for new handshakes (see
/// <see cref="ServerOptions"/>). The server accepts a client certificate only with clientAuth in its
/// extended key usage, the client a server certificate only with serverAuth.</summary>
public sealed partial class CallerIdentity
{
    private const string MtlsVariable = "OPNGW_MTLS";
    private const string GatewayPrefix = "spiffe://opngw/gateway/";
    private const string EdgePrefix = "spiffe://opngw/edge/";
    private const string TenantMtlsPrefix = "opngw tenant mtls";
    private const SslProtocols Protocols = SslProtocols.Tls12 | SslProtocols.Tls13;
    private const string ServerAuthOid = "1.3.6.1.5.5.7.3.1";
    private const string ClientAuthOid = "1.3.6.1.5.5.7.3.2";

    // How often options handed out by ServerOptions and ClientOptions are brought up to date with
    // the files while any of them is alive (besides every handshake they take part in).
    private static readonly TimeSpan RefreshInterval = TimeSpan.FromSeconds(1);

    private Loaded? _contextFor;
    private SslStreamCertificateContext? _context;
    private readonly List<WeakReference<SslServerAuthenticationOptions>> _liveServerOptions = [];
    private readonly List<WeakReference<SslClientAuthenticationOptions>> _liveClientOptions = [];
    private Timer? _refreshTimer;

    /// <summary><c>OPNGW_MTLS</c> of the shared instance; see <see cref="Mtls"/>.</summary>
    public static MtlsMode? MtlsFromEnvironment() => Default.Value.Mtls();

    /// <summary><see cref="ServerOptions"/> for the identity in <c>OPNGW_IDENTITY_DIR</c> and the
    /// mode in <c>OPNGW_MTLS</c>; an unset <c>OPNGW_MTLS</c> is a
    /// <see cref="ConfigurationException"/> with the code <c>invalid</c>.</summary>
    public static SslServerAuthenticationOptions MtlsServerOptions() => Default.Value.ServerOptions(RequiredMode());

    /// <summary><see cref="ServerOptionsCallback"/> for the identity in <c>OPNGW_IDENTITY_DIR</c>
    /// and the mode in <c>OPNGW_MTLS</c> (which must be set).</summary>
    public static ServerOptionsSelectionCallback MtlsServerOptionsCallback() => Default.Value.ServerOptionsCallback(RequiredMode());

    /// <summary><see cref="ClientOptions"/> for the identity in <c>OPNGW_IDENTITY_DIR</c>.</summary>
    public static SslClientAuthenticationOptions MtlsClientOptions(string component) => Default.Value.ClientOptions(component);

    /// <summary><see cref="HttpHandler"/> for the identity in <c>OPNGW_IDENTITY_DIR</c>.</summary>
    public static HttpMessageHandler MtlsHttpHandler(string component) => Default.Value.HttpHandler(component);

    /// <summary><see cref="PeerCaller"/> for the identity in <c>OPNGW_IDENTITY_DIR</c>.</summary>
    public static Caller? Peer(X509Certificate? clientCertificate) => Default.Value.PeerCaller(clientCertificate);

    private static MtlsMode RequiredMode() =>
        Default.Value.Mtls() ?? throw new ConfigurationException(MtlsVariable + " is not set: this component serves plain HTTP", "invalid");

    /// <summary><c>OPNGW_MTLS</c> as this identity's environment has it: null when unset, else
    /// <see cref="MtlsMode.Optional"/> or <see cref="MtlsMode.Required"/>; any other value is a
    /// <see cref="ConfigurationException"/> with the code <c>invalid</c>.</summary>
    public MtlsMode? Mtls()
    {
        var v = Lookup(MtlsVariable);
        return (v ?? "").Trim() switch
        {
            "" => null,
            "optional" => MtlsMode.Optional,
            "required" => MtlsMode.Required,
            _ => throw new ConfigurationException($"{MtlsVariable}: must be optional or required, not {v}", "invalid"),
        };
    }

    /// <summary>Server options (TLS 1.2 or 1.3) for <see cref="SslStream"/>: they present
    /// <c>tls.crt</c> with the workload CA and <c>tls.key</c>, ask for a client certificate and
    /// accept a handshake without one only in <see cref="MtlsMode.Optional"/>. A client certificate
    /// is accepted only when its chain leads to <c>ca.pem</c> through the workload CA (a component
    /// with its SPIFFE ID) or through the tenant mTLS CA (a gateway, with
    /// <c>spiffe://opngw/gateway|edge/&lt;node&gt;</c>), and only with clientAuth in its extended
    /// key usage. The same options may serve every connection: while they are in use, their
    /// <see cref="SslServerAuthenticationOptions.ServerCertificateContext"/> follows the files
    /// (checked at every handshake and every second), so new handshakes present a renewed
    /// certificate and established connections stay. (A
    /// <see cref="SslServerAuthenticationOptions.ServerCertificateSelectionCallback"/> would not
    /// do: SslStream then sends the leaf without its intermediate, which every peer requires.)
    /// <see cref="ServerOptionsCallback"/> and Kestrel's <c>TlsHandshakeCallbackOptions</c> take
    /// options per handshake instead.</summary>
    public SslServerAuthenticationOptions ServerOptions(MtlsMode mode)
    {
        var options = NewServerOptions(mode);
        lock (_lock)
        {
            _liveServerOptions.Add(new WeakReference<SslServerAuthenticationOptions>(options));
            StartRefresh();
        }
        return options;
    }

    private SslServerAuthenticationOptions NewServerOptions(MtlsMode mode) => new()
    {
        ServerCertificateContext = CertificateContext(),
        ClientCertificateRequired = true,
        EnabledSslProtocols = Protocols,
        // A resumed session carries no intermediate, which the check needs.
        AllowTlsResume = false,
        CertificateRevocationCheckMode = X509RevocationMode.NoCheck,
        RemoteCertificateValidationCallback = (_, certificate, chain, _) =>
        {
            Refresh();
            return certificate is null ? mode == MtlsMode.Optional : CheckPeer(certificate, chain, true, null) is not null;
        },
    };

    /// <summary>A callback for <see cref="SslStream.AuthenticateAsServerAsync(ServerOptionsSelectionCallback, object?, CancellationToken)"/>
    /// that returns new <see cref="ServerOptions"/> with the files as they are for every handshake.</summary>
    public ServerOptionsSelectionCallback ServerOptionsCallback(MtlsMode mode)
    {
        _ = CertificateContext();
        return (_, _, _, _) => ValueTask.FromResult(NewServerOptions(mode));
    }

    /// <summary>Client options for connections to the sibling component of that name: they
    /// present <c>tls.crt</c> and <c>tls.key</c>, trust only <c>ca.pem</c> and accept the server
    /// only with a chain through the workload CA, the component's name among its DNS names and
    /// serverAuth in its extended key usage. Like <see cref="ServerOptions"/>, the same options may
    /// serve every connection: their
    /// <see cref="SslClientAuthenticationOptions.ClientCertificateContext"/> follows the files for
    /// new handshakes; <see cref="HttpHandler"/> does the same for HTTP.</summary>
    public SslClientAuthenticationOptions ClientOptions(string component)
    {
        var options = NewClientOptions(component);
        lock (_lock)
        {
            _liveClientOptions.Add(new WeakReference<SslClientAuthenticationOptions>(options));
            StartRefresh();
        }
        return options;
    }

    private SslClientAuthenticationOptions NewClientOptions(string component)
    {
        if (string.IsNullOrEmpty(component))
        {
            throw new ConfigurationException("mtls: the component name is empty", "invalid");
        }
        return new SslClientAuthenticationOptions
        {
            TargetHost = component,
            ClientCertificateContext = CertificateContext(),
            EnabledSslProtocols = Protocols,
            AllowTlsResume = false,
            CertificateRevocationCheckMode = X509RevocationMode.NoCheck,
            RemoteCertificateValidationCallback = (_, certificate, chain, _) =>
            {
                Refresh();
                return certificate is not null && CheckPeer(certificate, chain, false, component) is not null;
            },
        };
    }

    // Starts the timer that keeps the options handed out current; called under _lock.
    private void StartRefresh() =>
        _refreshTimer ??= new Timer(static state => ((CallerIdentity)state!).Refresh(), this, RefreshInterval, RefreshInterval);

    // Gives every live options object the certificate context of the files as they are now, and
    // stops the timer when none is left. Files that are not whole (a renewal being written) keep
    // the context already in use.
    private void Refresh()
    {
        SslStreamCertificateContext context;
        try
        {
            context = CertificateContext();
        }
        catch (Exception e) when (e is ConfigurationException or CryptographicException)
        {
            return;
        }
        lock (_lock)
        {
            _liveServerOptions.RemoveAll(w =>
            {
                if (!w.TryGetTarget(out var o))
                {
                    return true;
                }
                o.ServerCertificateContext = context;
                return false;
            });
            _liveClientOptions.RemoveAll(w =>
            {
                if (!w.TryGetTarget(out var o))
                {
                    return true;
                }
                o.ClientCertificateContext = context;
                return false;
            });
            if (_liveServerOptions.Count == 0 && _liveClientOptions.Count == 0)
            {
                _refreshTimer?.Dispose();
                _refreshTimer = null;
            }
        }
    }

    /// <summary>An HTTP handler that calls the sibling component of that name over mTLS (HTTP/2
    /// when the server offers it), for <c>new HttpClient(handler)</c> with the component's
    /// <see cref="ComponentInfo.Url"/> (<c>https://</c> when <see cref="ComponentInfo.Tls"/>) or a
    /// gRPC channel's <c>HttpHandler</c>. New connections present the certificate as the files are
    /// then; connections already open stay.</summary>
    public HttpMessageHandler HttpHandler(string component)
    {
        _ = NewClientOptions(component);
        return new RotatingHandler(this, component);
    }

    /// <summary>Who is on the other end of a connection <see cref="ServerOptions"/> accepted, from
    /// its client certificate (<see cref="SslStream.RemoteCertificate"/>,
    /// <c>HttpContext.Connection.ClientCertificate</c>): null without one; a gateway
    /// (<see cref="Caller.IsGateway"/>); or a component, admitted by <c>OPNGW_CALLERS</c> as in
    /// <see cref="Verify"/>. A component not among the callers, and a certificate that names
    /// neither, are a <see cref="RejectedException"/> with the code <c>unauthorized</c>.</summary>
    public Caller? PeerCaller(X509Certificate? clientCertificate)
    {
        if (clientCertificate is null)
        {
            return null;
        }
        var leaf = Cert.Parse(clientCertificate.GetRawCertData()) ?? throw MtlsRefused("the client certificate is not valid");
        if (!leaf.ExtendedKeyUsage.Contains(ClientAuthOid, StringComparer.Ordinal))
        {
            throw MtlsRefused("the client's certificate does not allow clientAuth");
        }
        var gateway = GatewayId(leaf);
        if (gateway is not null)
        {
            return new Caller(gateway, "", "", "");
        }
        var caller = leaf.ComponentId() ?? throw MtlsRefused("the certificate names no component");
        var patterns = ParseCallers(Lookup(CallersVariable)) ?? throw MtlsRefused(CallersVariable + " is not set");
        return Admitted(patterns, caller.Id) ? caller : throw MtlsRefused(caller.Id + " is not among the callers");
    }

    private static RejectedException MtlsRefused(string reason) => new("mtls: " + reason, "unauthorized");

    private static string? GatewayId(Cert leaf)
    {
        if (leaf.Uris.Count != 1)
        {
            return null;
        }
        var uri = leaf.Uris[0];
        foreach (var prefix in new[] { GatewayPrefix, EdgePrefix })
        {
            if (uri.StartsWith(prefix, StringComparison.Ordinal))
            {
                var node = uri[prefix.Length..];
                return node.Length > 0 && !node.Contains('/', StringComparison.Ordinal) ? uri : null;
            }
        }
        return null;
    }

    // The certificate context of tls.crt and tls.key as they are now; made again when they change.
    private SslStreamCertificateContext CertificateContext()
    {
        lock (_lock)
        {
            var id = Load();
            if (_context is not null && ReferenceEquals(_contextFor, id))
            {
                return _context;
            }
            if (id.Key is null)
            {
                throw id.KeyError!;
            }
            using var publicKey = id.Leaf.EcKey();
            if (publicKey is null || !publicKey.ExportSubjectPublicKeyInfo().AsSpan().SequenceEqual(id.Key.ExportSubjectPublicKeyInfo()))
            {
                throw Unavailable($"tls.key does not belong to tls.crt in {_dir}");
            }
            using var bare = new X509Certificate2(id.Leaf.Der);
            var leaf = bare.CopyWithPrivateKey(id.Key);
            if (RuntimeInformation.IsOSPlatform(OSPlatform.Windows))
            {
                // SChannel needs a persisted key; an ephemeral one only works through a PKCS#12 round trip.
                using var ephemeral = leaf;
                leaf = new X509Certificate2(ephemeral.Export(X509ContentType.Pkcs12), (string?)null, X509KeyStorageFlags.Exportable);
            }
            var intermediate = new X509Certificate2(id.Intermediate);
            _context = SslStreamCertificateContext.Create(leaf, new X509Certificate2Collection(intermediate), offline: true);
            _contextFor = id;
            return _context;
        }
    }

    // Checks a presented certificate and its intermediate (from the handshake's chain) against
    // ca.pem: a component through the workload CA; with client, also a gateway through the tenant
    // mTLS CA; with a server name, the leaf must carry it as a DNS name. The leaf's extended key
    // usage must contain clientAuth (client) or serverAuth (a server); .NET's own chain policy
    // does not hold the presented certificate to it here. Null refuses.
    private Caller? CheckPeer(X509Certificate certificate, X509Chain? chain, bool client, string? serverName)
    {
        var leaf = Cert.Parse(certificate.GetRawCertData());
        if (leaf is null || chain is null)
        {
            return null;
        }
        Loaded id;
        lock (_lock)
        {
            try
            {
                id = Load();
            }
            catch (ConfigurationException)
            {
                return null;
            }
        }
        var presented = chain.ChainElements.Select(e => e.Certificate).Concat(chain.ChainPolicy.ExtraStore);
        var inter = presented.Select(c => Cert.Parse(c.RawData)).OfType<Cert>()
            .FirstOrDefault(c => c.IsCa && leaf.Issuer.AsSpan().SequenceEqual(c.Subject) && leaf.SignedBy(c));
        if (inter is null || !id.Roots.Any(root => inter.Issuer.AsSpan().SequenceEqual(root.Subject) && inter.SignedBy(root)))
        {
            return null;
        }
        if (!leaf.ExtendedKeyUsage.Contains(client ? ClientAuthOid : ServerAuthOid, StringComparer.Ordinal))
        {
            return null;
        }
        var now = _now();
        if (now < leaf.NotBefore || now > leaf.NotAfter || now < inter.NotBefore || now > inter.NotAfter)
        {
            return null;
        }
        if (inter.CommonName == WorkloadCaName)
        {
            var caller = leaf.ComponentId();
            return caller is null || (serverName is not null && !leaf.DnsNames.Contains(serverName, StringComparer.Ordinal)) ? null : caller;
        }
        if (client && inter.CommonName.StartsWith(TenantMtlsPrefix, StringComparison.OrdinalIgnoreCase))
        {
            var gateway = GatewayId(leaf);
            return gateway is null ? null : new Caller(gateway, "", "", "");
        }
        return null;
    }

    // An HTTP handler that starts a new connection pool when the identity's files change: new
    // requests present the renewed certificate, requests on the old pool finish there.
    private sealed class RotatingHandler(CallerIdentity identity, string component) : HttpMessageHandler
    {
        private readonly object _gate = new();
        private readonly List<HttpMessageInvoker> _retired = [];
        private SslStreamCertificateContext? _for;
        private HttpMessageInvoker? _current;

        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
            Current().SendAsync(request, cancellationToken);

        private HttpMessageInvoker Current()
        {
            var options = identity.NewClientOptions(component);
            lock (_gate)
            {
                if (_current is null || !ReferenceEquals(_for, options.ClientCertificateContext))
                {
                    if (_current is not null)
                    {
                        _retired.Add(_current);
                    }
                    _current = new HttpMessageInvoker(new SocketsHttpHandler { SslOptions = options }, disposeHandler: true);
                    _for = options.ClientCertificateContext;
                }
                return _current;
            }
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing)
            {
                lock (_gate)
                {
                    _current?.Dispose();
                    _retired.ForEach(r => r.Dispose());
                    _retired.Clear();
                }
            }
            base.Dispose(disposing);
        }
    }
}

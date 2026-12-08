using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;

namespace Opngw.Sdk.Tests;

/// <summary>mTLS handshakes against the cases shared by every SDK (testdata/identity/mtls.json),
/// with real TLS over loopback.</summary>
public class MtlsTests
{
    private static readonly string Identity = Path.Combine(SdkTests.FindRepositoryRoot(), "testdata", "identity");
    private static readonly string MtlsDir = Path.Combine(Identity, "mtls");
    private static readonly JsonDocument Vectors = JsonDocument.Parse(File.ReadAllText(Path.Combine(Identity, "mtls.json")));
    private static JsonElement Root => Vectors.RootElement;
    private static readonly TimeSpan Timeout = TimeSpan.FromSeconds(10);

    public static TheoryData<string> ServerCases() => Names("server");

    public static TheoryData<string> ClientCases() => Names("client");

    private static TheoryData<string> Names(string list)
    {
        var data = new TheoryData<string>();
        foreach (var c in Root.GetProperty(list).EnumerateArray())
        {
            data.Add(c.GetProperty("name").GetString()!);
        }
        return data;
    }

    private static JsonElement Case(string list, string name) =>
        Root.GetProperty(list).EnumerateArray().First(c => c.GetProperty("name").GetString() == name);

    private static CallerIdentity Identity_(string dir, Dictionary<string, string?>? env = null) => new(new CallerIdentityOptions
    {
        Dir = dir,
        Environment = env ?? new Dictionary<string, string?>(),
    });

    private static Dictionary<string, string?> Env(string? mode = null) => new()
    {
        ["OPNGW_CALLERS"] = Root.GetProperty("callers").GetString(),
        ["OPNGW_MTLS"] = mode,
    };

    // The certificate (with its key) and intermediate of an identity directory, as a test peer presents them.
    private static SslStreamCertificateContext Context(string dir)
    {
        var leaf = X509Certificate2.CreateFromPemFile(Path.Combine(dir, "tls.crt"), Path.Combine(dir, "tls.key"));
        var chain = new X509Certificate2Collection();
        chain.ImportFromPemFile(Path.Combine(dir, "tls.crt"));
        return SslStreamCertificateContext.Create(leaf, new X509Certificate2Collection(chain[1]), offline: true);
    }

    private static byte[] LeafDer(string dir)
    {
        var chain = new X509Certificate2Collection();
        chain.ImportFromPemFile(Path.Combine(dir, "tls.crt"));
        return chain[0].RawData;
    }

    private static (TcpListener, int) Listen()
    {
        var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        return (listener, ((IPEndPoint)listener.LocalEndpoint).Port);
    }

    [Theory]
    [MemberData(nameof(ServerCases))]
    public async Task Server_handshakes(string name)
    {
        var c = Case("server", name);
        var mode = c.GetProperty("mode").GetString()!;
        var identity = Identity_(Path.Combine(MtlsDir, c.GetProperty("server").GetString()!), Env(mode));
        var parsed = identity.Mtls();
        Assert.Equal(mode == "required" ? MtlsMode.Required : MtlsMode.Optional, parsed);
        var options = identity.ServerOptions(parsed!.Value);
        var (listener, port) = Listen();
        using var cts = new CancellationTokenSource(Timeout);
        var server = Task.Run(async () =>
        {
            using var socket = await listener.AcceptTcpClientAsync(cts.Token);
            using var ssl = new SslStream(socket.GetStream());
            try
            {
                await ssl.AuthenticateAsServerAsync(options, cts.Token);
            }
            catch (Exception e) when (e is AuthenticationException or IOException)
            {
                return (ok: false, peer: (Caller?)null, error: (Exception?)null);
            }
            Caller? peer = null;
            Exception? error = null;
            try
            {
                peer = identity.PeerCaller(ssl.RemoteCertificate);
            }
            catch (RejectedException e)
            {
                error = e;
            }
            await ssl.WriteAsync(Encoding.ASCII.GetBytes("ok\n"), cts.Token);
            return (ok: true, peer, error);
        });
        try
        {
            using var client = new TcpClient();
            await client.ConnectAsync(IPAddress.Loopback, port, cts.Token);
            using var ssl = new SslStream(client.GetStream());
            var clientOptions = new SslClientAuthenticationOptions
            {
                TargetHost = "pay",
                // The test client checks nothing but that there is a certificate.
                RemoteCertificateValidationCallback = (_, certificate, _, _) => certificate is not null,
            };
            if (c.GetProperty("client").ValueKind == JsonValueKind.String)
            {
                clientOptions.ClientCertificateContext = Context(Path.Combine(MtlsDir, c.GetProperty("client").GetString()!));
            }
            await ssl.AuthenticateAsClientAsync(clientOptions, cts.Token);
            var buffer = new byte[16];
            while (await ssl.ReadAsync(buffer, cts.Token) > 0)
            {
            }
        }
        catch (Exception e) when (e is AuthenticationException or IOException)
        {
            // The server refused: its side tells.
        }
        var (ok, peer, error) = await server;
        listener.Stop();
        switch (c.GetProperty("expect").GetString())
        {
            case "refused":
                Assert.False(ok, "handshake accepted");
                break;
            case "unauthorized":
                Assert.True(ok);
                Assert.Equal("unauthorized", Assert.IsType<RejectedException>(error).Code);
                break;
            default:
                Assert.True(ok);
                Assert.Null(error);
                var want = c.GetProperty("peer");
                switch (want.GetProperty("kind").GetString())
                {
                    case "none":
                        Assert.Null(peer);
                        break;
                    case "gateway":
                        Assert.NotNull(peer);
                        Assert.True(peer.IsGateway);
                        Assert.Equal(want.GetProperty("id").GetString(), peer.Id);
                        Assert.Equal("", peer.Component);
                        break;
                    default:
                        Assert.NotNull(peer);
                        Assert.False(peer.IsGateway);
                        Assert.Equal(want.GetProperty("id").GetString(), peer.Id);
                        Assert.Equal(Root.GetProperty("application").GetString(), peer.Application);
                        Assert.Equal(Root.GetProperty("environment").GetString(), peer.Environment);
                        break;
                }
                break;
        }
    }

    [Theory]
    [MemberData(nameof(ClientCases))]
    public async Task Client_handshakes(string name)
    {
        var c = Case("client", name);
        var serverContext = Context(Path.Combine(MtlsDir, c.GetProperty("server").GetString()!));
        var (listener, port) = Listen();
        using var cts = new CancellationTokenSource(Timeout);
        var server = Task.Run(async () =>
        {
            using var socket = await listener.AcceptTcpClientAsync(cts.Token);
            using var ssl = new SslStream(socket.GetStream());
            try
            {
                await ssl.AuthenticateAsServerAsync(new SslServerAuthenticationOptions { ServerCertificateContext = serverContext }, cts.Token);
            }
            catch (Exception e) when (e is AuthenticationException or IOException)
            {
            }
        });
        var identity = Identity_(Path.Combine(MtlsDir, c.GetProperty("client").GetString()!));
        var options = identity.ClientOptions(c.GetProperty("component").GetString()!);
        bool ok;
        using (var client = new TcpClient())
        {
            await client.ConnectAsync(IPAddress.Loopback, port, cts.Token);
            using var ssl = new SslStream(client.GetStream());
            try
            {
                await ssl.AuthenticateAsClientAsync(options, cts.Token);
                ok = true;
            }
            catch (AuthenticationException)
            {
                ok = false;
            }
        }
        await server;
        listener.Stop();
        Assert.Equal(c.GetProperty("expect").GetString() == "ok", ok);
    }

    private static void CopyIdentity(string from, string to, DateTime modified)
    {
        foreach (var n in new[] { "tls.crt", "tls.key", "ca.pem" })
        {
            File.Copy(Path.Combine(from, n), Path.Combine(to, n), true);
            File.SetLastWriteTimeUtc(Path.Combine(to, n), modified);
        }
    }

    [Fact]
    public async Task A_renewed_certificate_serves_new_connections_and_keeps_the_open_ones()
    {
        var r = Root.GetProperty("rotation");
        string Dir(string key) => Path.Combine(MtlsDir, r.GetProperty(key).GetString()!);
        var dir = Directory.CreateTempSubdirectory("opngw-mtls").FullName;
        var (listener, port) = Listen();
        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(30));
        try
        {
            CopyIdentity(Dir("server"), dir, DateTime.UtcNow.AddHours(-1));
            var server = Identity_(dir, Env());
            var callback = server.ServerOptionsCallback(MtlsMode.Required);
            _ = Task.Run(async () =>
            {
                while (!cts.IsCancellationRequested)
                {
                    var socket = await listener.AcceptTcpClientAsync(cts.Token);
                    _ = Task.Run(async () =>
                    {
                        using (socket)
                        using (var ssl = new SslStream(socket.GetStream()))
                        {
                            await ssl.AuthenticateAsServerAsync(callback, null, cts.Token);
                            var buffer = new byte[256];
                            int n;
                            while ((n = await ssl.ReadAsync(buffer, cts.Token)) > 0)
                            {
                                await ssl.WriteAsync(buffer.AsMemory(0, n), cts.Token);
                            }
                        }
                    });
                }
            });
            var client = Identity_(Dir("client"));
            var component = r.GetProperty("component").GetString()!;

            async Task<(TcpClient, SslStream)> Dial(byte[] want)
            {
                var tcp = new TcpClient();
                await tcp.ConnectAsync(IPAddress.Loopback, port, cts.Token);
                var ssl = new SslStream(tcp.GetStream());
                await ssl.AuthenticateAsClientAsync(client.ClientOptions(component), cts.Token);
                Assert.Equal(want, ssl.RemoteCertificate!.GetRawCertData());
                return (tcp, ssl);
            }

            async Task Echo(SslStream ssl, string text)
            {
                var data = Encoding.ASCII.GetBytes(text);
                await ssl.WriteAsync(data, cts.Token);
                var got = new byte[data.Length];
                await ssl.ReadExactlyAsync(got, cts.Token);
                Assert.Equal(text, Encoding.ASCII.GetString(got));
            }

            var (tcp1, first) = await Dial(LeafDer(Dir("server")));
            using (tcp1)
            using (first)
            {
                await Echo(first, "before");
                CopyIdentity(Dir("renewed"), dir, DateTime.UtcNow);
                var (tcp2, second) = await Dial(LeafDer(Dir("renewed")));
                using (tcp2)
                using (second)
                {
                    await Echo(second, "renewed");
                    await Echo(first, "still open");
                }
            }
        }
        finally
        {
            await cts.CancelAsync();
            listener.Stop();
            Directory.Delete(dir, true);
        }
    }

    [Fact]
    public async Task The_same_options_follow_a_renewal_on_both_ends()
    {
        // The server (pay → pay-renewed) and the client (a copy of pay as well, calling api) each
        // take their options once, as MtlsServerOptions() and MtlsClientOptions() hand them out,
        // and use them for every connection.
        var r = Root.GetProperty("rotation");
        string Dir(string key) => Path.Combine(MtlsDir, r.GetProperty(key).GetString()!);
        var serverDir = Directory.CreateTempSubdirectory("opngw-mtls").FullName;
        var clientDir = Directory.CreateTempSubdirectory("opngw-mtls").FullName;
        var (listener, port) = Listen();
        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(30));
        try
        {
            CopyIdentity(Dir("server"), serverDir, DateTime.UtcNow.AddHours(-1));
            CopyIdentity(Dir("server"), clientDir, DateTime.UtcNow.AddHours(-1));
            var server = Identity_(serverDir, Env());
            var serverOptions = server.ServerOptions(MtlsMode.Required);
            _ = Task.Run(async () =>
            {
                while (!cts.IsCancellationRequested)
                {
                    var socket = await listener.AcceptTcpClientAsync(cts.Token);
                    _ = Task.Run(async () =>
                    {
                        using (socket)
                        using (var ssl = new SslStream(socket.GetStream()))
                        {
                            await ssl.AuthenticateAsServerAsync(serverOptions, cts.Token);
                            // Echo the client's leaf back, so the client sees what it presented.
                            _ = server.PeerCaller(ssl.RemoteCertificate);
                            var leaf = ssl.RemoteCertificate!.GetRawCertData();
                            await ssl.WriteAsync(BitConverter.GetBytes(leaf.Length), cts.Token);
                            await ssl.WriteAsync(leaf, cts.Token);
                            var buffer = new byte[256];
                            int n;
                            while ((n = await ssl.ReadAsync(buffer, cts.Token)) > 0)
                            {
                                await ssl.WriteAsync(buffer.AsMemory(0, n), cts.Token);
                            }
                        }
                    });
                }
            });
            var client = Identity_(clientDir);
            var clientOptions = client.ClientOptions(r.GetProperty("component").GetString()!);

            async Task<(TcpClient, SslStream, byte[], byte[])> Dial()
            {
                var tcp = new TcpClient();
                await tcp.ConnectAsync(IPAddress.Loopback, port, cts.Token);
                var ssl = new SslStream(tcp.GetStream());
                await ssl.AuthenticateAsClientAsync(clientOptions, cts.Token);
                var length = new byte[4];
                await ssl.ReadExactlyAsync(length, cts.Token);
                var presented = new byte[BitConverter.ToInt32(length)];
                await ssl.ReadExactlyAsync(presented, cts.Token);
                return (tcp, ssl, ssl.RemoteCertificate!.GetRawCertData(), presented);
            }

            var (tcp1, first, served1, presented1) = await Dial();
            using (tcp1)
            using (first)
            {
                Assert.Equal(LeafDer(Dir("server")), served1);
                Assert.Equal(LeafDer(Dir("server")), presented1);
                CopyIdentity(Dir("renewed"), serverDir, DateTime.UtcNow);
                CopyIdentity(Dir("renewed"), clientDir, DateTime.UtcNow);
                // The options pick the files up within a second, without a new options object.
                var deadline = DateTime.UtcNow.AddSeconds(5);
                while (true)
                {
                    var (tcp2, second, served2, presented2) = await Dial();
                    using (tcp2)
                    using (second)
                    {
                        var renewed = LeafDer(Dir("renewed"));
                        if ((served2.SequenceEqual(renewed) && presented2.SequenceEqual(renewed)) || DateTime.UtcNow > deadline)
                        {
                            Assert.Equal(renewed, served2);
                            Assert.Equal(renewed, presented2);
                            break;
                        }
                    }
                    await Task.Delay(100, cts.Token);
                }
                var data = Encoding.ASCII.GetBytes("still open");
                await first.WriteAsync(data, cts.Token);
                var got = new byte[data.Length];
                await first.ReadExactlyAsync(got, cts.Token);
                Assert.Equal("still open", Encoding.ASCII.GetString(got));
            }
        }
        finally
        {
            await cts.CancelAsync();
            listener.Stop();
            Directory.Delete(serverDir, true);
            Directory.Delete(clientDir, true);
        }
    }

    [Fact]
    public async Task An_http_client_calls_a_sibling_over_mtls()
    {
        var server = Identity_(Path.Combine(MtlsDir, "pay"), Env());
        var callback = server.ServerOptionsCallback(MtlsMode.Required);
        var (listener, port) = Listen();
        using var cts = new CancellationTokenSource(Timeout);
        var serving = Task.Run(async () =>
        {
            using var socket = await listener.AcceptTcpClientAsync(cts.Token);
            using var ssl = new SslStream(socket.GetStream());
            await ssl.AuthenticateAsServerAsync(callback, null, cts.Token);
            var request = new StringBuilder();
            var buffer = new byte[1024];
            while (!request.ToString().Contains("\r\n\r\n", StringComparison.Ordinal))
            {
                var n = await ssl.ReadAsync(buffer, cts.Token);
                if (n == 0)
                {
                    break;
                }
                request.Append(Encoding.ASCII.GetString(buffer, 0, n));
            }
            var body = server.PeerCaller(ssl.RemoteCertificate)!.Component;
            await ssl.WriteAsync(Encoding.ASCII.GetBytes($"HTTP/1.1 200 OK\r\nContent-Length: {body.Length}\r\nConnection: close\r\n\r\n{body}"), cts.Token);
        });
        using var http = new HttpClient(Identity_(Path.Combine(MtlsDir, "api")).HttpHandler("pay"));
        var text = await http.GetStringAsync(new Uri($"https://127.0.0.1:{port}/"), cts.Token);
        await serving;
        listener.Stop();
        Assert.Equal("api", text);
    }

    [Fact]
    public void Reads_the_mode_and_classifies_callers()
    {
        Assert.Null(Identity_(MtlsDir, Env()).Mtls());
        Assert.Equal(MtlsMode.Optional, Identity_(MtlsDir, Env("optional")).Mtls());
        Assert.Equal(MtlsMode.Required, Identity_(MtlsDir, Env(" required ")).Mtls());
        Assert.Equal("invalid", Assert.Throws<ConfigurationException>(() => Identity_(MtlsDir, Env("sometimes")).Mtls()).Code);
        Assert.Null(Identity_(MtlsDir, Env()).PeerCaller(null));
        Assert.True(new Caller("spiffe://opngw/edge/n", "", "", "").IsGateway);
        Assert.False(new Caller("spiffe://opngw/component/a/b/c", "a", "b", "c").IsGateway);
        var saved = Environment.GetEnvironmentVariable("OPNGW_MTLS");
        try
        {
            Environment.SetEnvironmentVariable("OPNGW_MTLS", null);
            Assert.Null(CallerIdentity.MtlsFromEnvironment());
            Assert.Throws<ConfigurationException>(CallerIdentity.MtlsServerOptions);
        }
        finally
        {
            Environment.SetEnvironmentVariable("OPNGW_MTLS", saved);
        }
    }
}

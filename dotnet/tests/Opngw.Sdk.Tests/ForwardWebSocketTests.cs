using System.Net;
using System.Net.Sockets;
using System.Net.WebSockets;
using System.Security.Cryptography;
using System.Text;

namespace Opngw.Sdk.Tests;

/// <summary>Handing a client's WebSocket to a Durable Object through the proxy (opngw ADR-0121
/// §7), as Python's test_forward_websocket.</summary>
public sealed class ForwardWebSocketTests
{
    private const string Lobby = "4dd2a4f679bb2f3737da497b001bd923f5daf66bd8e387fcb2f1fcd4344644db";

    private static Env EnvOf(int port) => Env.Create(new EnvOptions
    {
        Url = $"http://127.0.0.1:{port}",
        Bindings = new Dictionary<string, BindingConfig>
        {
            ["counters"] = new() { Kind = "durable_object", ClassName = "Counter", Runtime = "container", UniqueKey = "app1-production-C" },
        },
    });

    /// <summary>A pair of connected WebSockets: the application's side and the browser's.</summary>
    private static async Task<(WebSocket Server, WebSocket Browser, IDisposable Owner)> PairAsync()
    {
        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        var client = new TcpClient();
        await client.ConnectAsync(IPAddress.Loopback, ((IPEndPoint)listener.LocalEndpoint).Port);
        var accepted = await listener.AcceptTcpClientAsync();
        var server = WebSocket.CreateFromStream(accepted.GetStream(), isServer: true, subProtocol: null, keepAliveInterval: TimeSpan.Zero);
        var browser = WebSocket.CreateFromStream(client.GetStream(), isServer: false, subProtocol: null, keepAliveInterval: TimeSpan.Zero);
        return (server, browser, new Owners(accepted, client));
    }

    private sealed class Owners(params IDisposable[] owned) : IDisposable
    {
        public void Dispose()
        {
            foreach (var o in owned)
            {
                o.Dispose();
            }
        }
    }

    /// <summary>A fake proxy: answers the upgrade with 101 (or <paramref name="status"/>), then
    /// upper-cases one message and closes with 1000.</summary>
    private static async Task<List<string>> ServeAsync(TcpListener listener, int status)
    {
        var seen = new List<string>();
        using var connection = await listener.AcceptTcpClientAsync();
        var stream = connection.GetStream();
        var head = new StringBuilder();
        var one = new byte[1];
        while (!head.ToString().EndsWith("\r\n\r\n", StringComparison.Ordinal))
        {
            if (await stream.ReadAsync(one) == 0)
            {
                return seen;
            }
            head.Append((char)one[0]);
        }
        var lines = head.ToString().Split("\r\n");
        seen.Add(lines[0]);
        seen.AddRange(lines.Where(l => l.StartsWith("x-opngw-object-", StringComparison.OrdinalIgnoreCase)).Select(l => l.ToLowerInvariant()));
        if (status != 101)
        {
            await stream.WriteAsync(Encoding.ASCII.GetBytes($"HTTP/1.1 {status} Not Found\r\ncontent-length: 0\r\n\r\n"));
            return seen;
        }
        var key = lines.First(l => l.StartsWith("sec-websocket-key:", StringComparison.OrdinalIgnoreCase)).Split(':', 2)[1].Trim();
#pragma warning disable CA5350 // RFC 6455 fixes SHA-1 for Sec-WebSocket-Accept
        var acceptKey = Convert.ToBase64String(SHA1.HashData(Encoding.ASCII.GetBytes(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")));
#pragma warning restore CA5350
        await stream.WriteAsync(Encoding.ASCII.GetBytes($"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: {acceptKey}\r\n\r\n"));
        using var socket = WebSocket.CreateFromStream(stream, isServer: true, subProtocol: null, keepAliveInterval: TimeSpan.Zero);
        var buffer = new byte[1024];
        var received = await socket.ReceiveAsync(buffer, CancellationToken.None);
        var upper = Encoding.UTF8.GetBytes(Encoding.UTF8.GetString(buffer, 0, received.Count).ToUpperInvariant());
        await socket.SendAsync(upper, WebSocketMessageType.Text, true, CancellationToken.None);
        await socket.CloseOutputAsync(WebSocketCloseStatus.NormalClosure, "bye", CancellationToken.None);
        return seen;
    }

    [Fact]
    public async Task Forwards_messages_both_ways_until_a_side_closes()
    {
        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        var served = ServeAsync(listener, 101);
        using var env = EnvOf(((IPEndPoint)listener.LocalEndpoint).Port);
        var stub = env.DurableObject("counters").GetByName("lobby");
        var (server, browser, owner) = await PairAsync();
        using (owner)
        using (server)
        using (browser)
        {
            var forward = stub.ForwardWebSocketAsync(server, "http://rooms/ws?x=1");
            await browser.SendAsync(Encoding.UTF8.GetBytes("hello"), WebSocketMessageType.Text, true, CancellationToken.None);
            var buffer = new byte[1024];
            var answer = await browser.ReceiveAsync(buffer, CancellationToken.None);
            Assert.Equal(WebSocketMessageType.Text, answer.MessageType);
            Assert.Equal("HELLO", Encoding.UTF8.GetString(buffer, 0, answer.Count));
            var closed = await browser.ReceiveAsync(buffer, CancellationToken.None);
            Assert.Equal(WebSocketMessageType.Close, closed.MessageType);
            Assert.Equal(WebSocketCloseStatus.NormalClosure, browser.CloseStatus);
            Assert.Equal("bye", browser.CloseStatusDescription);
            await forward.WaitAsync(TimeSpan.FromSeconds(10));
        }
        var seen = await served;
        Assert.Equal($"GET /v1/objects/counters/{Lobby}/fetch/ws?x=1 HTTP/1.1", seen[0]);
        Assert.Contains("x-opngw-object-url: http://rooms/ws?x=1", seen);
        Assert.Contains("x-opngw-object-name: lobby", seen);
    }

    [Fact]
    public async Task A_refused_upgrade_closes_the_client_with_1011()
    {
        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        var served = ServeAsync(listener, 404);
        using var env = EnvOf(((IPEndPoint)listener.LocalEndpoint).Port);
        var stub = env.DurableObject("counters").GetByName("lobby");
        var (server, browser, owner) = await PairAsync();
        using (owner)
        using (server)
        using (browser)
        {
            var error = await Assert.ThrowsAsync<RejectedException>(() => stub.ForwardWebSocketAsync(server, "/ws"));
            Assert.Equal(404, error.Status);
            var closed = await browser.ReceiveAsync(new byte[16], CancellationToken.None);
            Assert.Equal(WebSocketMessageType.Close, closed.MessageType);
            Assert.Equal(WebSocketCloseStatus.InternalServerError, browser.CloseStatus);
        }
        var seen = await served;
        Assert.Contains("x-opngw-object-url: http://counters/ws", seen);
    }

    [Fact]
    public async Task A_proxy_that_is_not_there_is_unavailable()
    {
        int port;
        using (var listener = new TcpListener(IPAddress.Loopback, 0))
        {
            listener.Start();
            port = ((IPEndPoint)listener.LocalEndpoint).Port;
        }
        using var env = EnvOf(port);
        var stub = env.DurableObject("counters").GetByName("lobby");
        await Assert.ThrowsAsync<UnavailableException>(() => stub.ConnectWebSocketAsync("/ws"));
    }
}

using System.Globalization;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace Opngw.Sdk;

// Realtime database changes (opngw ADR-0170): a client of the control plane's realtime listener.
// It speaks Phoenix channels as @supabase/realtime-js does (vsn 1.0.0 JSON objects or 2.0.0 JSON
// arrays), subscribes to postgres_changes of tables, receives each change as ADR-0128's
// DatabaseChange after the server checked it against the subscriber's row-level security, and
// resumes from the last cursor after a reconnect. The shared vectors in testdata/realtime-changes
// (see its README) pin its behaviour in every SDK.

/// <summary>The WebSocket a <see cref="RealtimeClient"/> talks over;
/// <see cref="RealtimeClientOptions.SocketFactory"/> returns one once it is open. The client sends
/// one frame at a time and reads from one loop.</summary>
public interface IRealtimeSocket
{
    /// <summary>Sends a text frame.</summary>
    Task SendAsync(string text, CancellationToken cancellationToken);

    /// <summary>The next text frame; <see langword="null"/> once the socket closed, with
    /// <see cref="CloseCode"/> and <see cref="CloseReason"/> set. An exception counts as a close
    /// with 1006.</summary>
    Task<string?> ReceiveAsync(CancellationToken cancellationToken);

    /// <summary>The close code the peer sent (1006 without one), once
    /// <see cref="ReceiveAsync"/> returned <see langword="null"/>.</summary>
    int CloseCode { get; }

    /// <summary>The close reason the peer sent.</summary>
    string CloseReason { get; }

    /// <summary>Closes the socket with a code and reason; must not block for long.</summary>
    Task CloseAsync(int code, string reason, CancellationToken cancellationToken);
}

/// <summary>Options of a <see cref="RealtimeClient"/>.</summary>
public sealed class RealtimeClientOptions
{
    /// <summary>A directory access token or a changes token
    /// (<see cref="RealtimeBinding.CreateChangesTokenAsync"/>).</summary>
    public string? AccessToken { get; init; }

    /// <summary>Asked for a token before every connect, 60 s before the token's <c>exp</c> and on a
    /// <c>token_expired</c> notice; an exception keeps the current token.</summary>
    public Func<CancellationToken, Task<string?>>? GetAccessToken { get; init; }

    /// <summary>The Phoenix serializer: <c>1.0.0</c> (JSON objects) or <c>2.0.0</c> (JSON arrays,
    /// the default).</summary>
    public string Vsn { get; init; } = "2.0.0";

    /// <summary>Default 25 s.</summary>
    public TimeSpan HeartbeatInterval { get; init; } = TimeSpan.FromSeconds(25);

    /// <summary>Opens a WebSocket to the URL; the default uses
    /// <see cref="System.Net.WebSockets.ClientWebSocket"/>.</summary>
    public Func<string, CancellationToken, Task<IRealtimeSocket>>? SocketFactory { get; init; }

    /// <summary>Errors of the connection: a close of the socket, a missed heartbeat. Fatal ones
    /// (<c>kicked</c>, <c>key_rotated</c>) end every channel and nothing reconnects.</summary>
    public Action<RealtimeChangesException>? OnError { get; init; }
}

/// <summary>Options of a <see cref="RealtimeChannel"/>.</summary>
public sealed record RealtimeChannelOptions
{
    /// <summary>The database resource; needed only when the environment has more than one
    /// realtime database.</summary>
    public string? Database { get; init; }

    /// <summary>A cursor to resume after (a <see cref="DatabaseChange.Cursor"/> of an earlier
    /// session).</summary>
    public string? After { get; init; }
}

/// <summary>A <c>postgres_changes</c> binding with Supabase's names and filter grammar
/// (<c>column=op.value</c>).</summary>
public sealed record PostgresChangesFilter
{
    /// <summary><c>INSERT</c>, <c>UPDATE</c>, <c>DELETE</c> or <c>*</c> (default).</summary>
    public string Event { get; init; } = "*";

    /// <summary>Default <c>public</c> (SQLite's <c>main</c>).</summary>
    public string Schema { get; init; } = "public";

    /// <summary>Every realtime table of the database when <see langword="null"/>.</summary>
    public string? Table { get; init; }

    /// <summary><c>column=eq.value</c>, <c>neq</c>, <c>lt</c>, <c>lte</c>, <c>gt</c>, <c>gte</c>,
    /// <c>in.(a,b)</c>.</summary>
    public string? Filter { get; init; }
}

/// <summary>A <c>system</c> notice of the server: <see cref="Code"/> <c>subscribed</c>,
/// <c>refetch</c> (<see cref="Reason"/>), <c>token_expired</c>, <c>rate_limited</c>
/// (<see cref="Dropped"/>), <c>checks_behind</c>, …</summary>
/// <param name="Status"><c>ok</c> or <c>error</c>.</param>
/// <param name="Code">What happened.</param>
/// <param name="Message">A text for people.</param>
/// <param name="Reason">Why a refetch is needed, when it is one.</param>
/// <param name="Dropped">How many changes were dropped, when the server says so.</param>
/// <param name="Payload">Every field as the server sent it.</param>
public sealed record RealtimeSystemNotice(string Status, string Code, string Message, string? Reason, long? Dropped, JsonElement Payload);

/// <summary>The state of a subscription, as realtime-js names it.</summary>
public enum RealtimeChannelStatus
{
    /// <summary><c>SUBSCRIBED</c>: the join succeeded.</summary>
    Subscribed,

    /// <summary><c>CHANNEL_ERROR</c>: the server refused the join.</summary>
    ChannelError,

    /// <summary><c>CLOSED</c>: the channel ended (or waits for a rejoin).</summary>
    Closed,
}

/// <summary>An error of a realtime connection or channel. <see cref="Kind"/> is
/// <c>heartbeat_timeout</c>, <c>kicked</c>, <c>key_rotated</c>, <c>slow_consumer</c>,
/// <c>join_timeout</c>, <c>connection_lost</c> (socket closes), a join error's reason prefix
/// (<c>unknown_table</c>, <c>rate_limited</c>, …) or the code of the notice before the server
/// closed a channel.</summary>
public sealed class RealtimeChangesException(string kind, string message, bool fatal = false, int? closeCode = null)
    : OpngwException(message, kind)
{
    /// <summary>What happened; the same as <see cref="OpngwException.Code"/>.</summary>
    public string Kind => Code;

    /// <summary>The client does not reconnect (<c>kicked</c>, <c>key_rotated</c>).</summary>
    public bool Fatal { get; } = fatal;

    /// <summary>The WebSocket close code, when a close caused it.</summary>
    public int? CloseCode { get; } = closeCode;
}

/// <summary>A timer of the client's loop: a cancelled or fired one does nothing more.</summary>
internal sealed class RealtimeTimer
{
    public Action Cancel { get; set; } = () => { };

    public bool Live { get; set; } = true;
}

/// <summary>A channel <c>realtime:&lt;name&gt;</c> of a <see cref="RealtimeClient"/>: add bindings
/// with <see cref="OnPostgresChanges"/> and <see cref="OnSystem"/>, then
/// <see cref="Subscribe"/>. Safe for concurrent use; callbacks run one at a time on the client's
/// loop.</summary>
public sealed class RealtimeChannel
{
    private readonly RealtimeClient _client;
    private readonly object _lock = new();
    private readonly List<Binding> _bindings = [];
    private readonly List<Action<RealtimeSystemNotice>> _systems = [];
    private string? _cursor;

    internal RealtimeChannel(RealtimeClient client, string name, RealtimeChannelOptions options)
    {
        _client = client;
        Name = name;
        Topic = "realtime:" + name;
        Options = options;
        _cursor = options.After;
    }

    internal sealed class Binding(PostgresChangesFilter filter, Action<DatabaseChange> callback)
    {
        public PostgresChangesFilter Filter { get; } = filter;

        public Action<DatabaseChange> Callback { get; } = callback;

        public long? Id { get; set; }
    }

    internal enum ChannelState
    {
        Idle,
        Joining,
        Joined,
        Errored,
        Leaving,
        Closed,
    }

    /// <summary>The channel's name (its topic without <c>realtime:</c>).</summary>
    public string Name { get; }

    /// <summary><c>realtime:&lt;name&gt;</c>.</summary>
    public string Topic { get; }

    /// <summary>The channel's options.</summary>
    public RealtimeChannelOptions Options { get; }

    /// <summary>The last cursor received (or <see cref="RealtimeChannelOptions.After"/>); a rejoin
    /// resumes after it. <see langword="null"/>: none.</summary>
    public string? Cursor
    {
        get
        {
            lock (_lock)
            {
                return _cursor;
            }
        }
    }

    // The client's loop only.
    internal ChannelState State { get; set; } = ChannelState.Idle;

    internal string? JoinRef { get; set; }

    internal string? LeaveRef { get; set; }

    internal int Tries { get; set; }

    internal string? LastCode { get; set; }

    internal RealtimeTimer? Rejoin { get; set; }

    internal Action<RealtimeChannelStatus, RealtimeChangesException?>? StatusCallback { get; set; }

    /// <summary>Calls <paramref name="callback"/> with every change of the binding's tables the
    /// subscriber may read.</summary>
    public RealtimeChannel OnPostgresChanges(PostgresChangesFilter filter, Action<DatabaseChange> callback)
    {
        ArgumentNullException.ThrowIfNull(filter);
        ArgumentNullException.ThrowIfNull(callback);
        lock (_lock)
        {
            _bindings.Add(new Binding(filter, callback));
        }
        return this;
    }

    /// <summary>Calls <paramref name="callback"/> with every <c>system</c> notice of the channel
    /// (<c>refetch</c>: reload the data).</summary>
    public RealtimeChannel OnSystem(Action<RealtimeSystemNotice> callback)
    {
        ArgumentNullException.ThrowIfNull(callback);
        lock (_lock)
        {
            _systems.Add(callback);
        }
        return this;
    }

    /// <summary>Joins the channel, connecting the client when needed; <paramref name="callback"/>
    /// gets every status change.</summary>
    public RealtimeChannel Subscribe(Action<RealtimeChannelStatus, RealtimeChangesException?>? callback = null)
    {
        _client.Post(() =>
        {
            if (callback is not null)
            {
                StatusCallback = callback;
            }
            _client.Join(this);
        });
        return this;
    }

    /// <summary>Leaves the channel: <c>phx_leave</c>, then <see cref="RealtimeChannelStatus.Closed"/>.</summary>
    public void Unsubscribe() => _client.Post(() => _client.Leave(this));

    internal void SetCursor(string? cursor)
    {
        lock (_lock)
        {
            _cursor = cursor;
        }
    }

    internal List<Binding> Bindings()
    {
        lock (_lock)
        {
            return [.. _bindings];
        }
    }

    internal List<Action<RealtimeSystemNotice>> Systems()
    {
        lock (_lock)
        {
            return [.. _systems];
        }
    }

    internal void Emit(RealtimeChannelStatus status, RealtimeChangesException? error) => StatusCallback?.Invoke(status, error);

    internal JsonObject JoinPayload(string? token)
    {
        var bindings = new JsonArray();
        foreach (var b in Bindings())
        {
            var o = new JsonObject { ["event"] = b.Filter.Event, ["schema"] = b.Filter.Schema };
            if (b.Filter.Table is not null)
            {
                o["table"] = b.Filter.Table;
            }
            if (b.Filter.Filter is not null)
            {
                o["filter"] = b.Filter.Filter;
            }
            bindings.Add(o);
        }
        var config = new JsonObject { ["postgres_changes"] = bindings };
        var opngw = new JsonObject();
        if (Options.Database is not null)
        {
            opngw["database"] = Options.Database;
        }
        var cursor = Cursor;
        if (cursor is not null)
        {
            opngw["after"] = cursor;
        }
        if (opngw.Count > 0)
        {
            config["opngw"] = opngw;
        }
        var payload = new JsonObject { ["config"] = config };
        if (token is not null)
        {
            payload["access_token"] = token;
        }
        return payload;
    }
}

/// <summary>A connection to the realtime listener of an environment
/// (<c>wss://&lt;api host&gt;/realtime/v1</c>) with its public key (<c>rtpk_…</c>, from
/// <see cref="RealtimeBinding.CreateChangesTokenAsync"/> or the console). One socket carries every
/// channel; it reconnects with backoff (1, 2, 5, 10 s) and rejoins each channel after its last
/// cursor. Safe for concurrent use; callbacks run one at a time on the client's own loop, so they
/// may call the client's methods.
/// <code>
/// var client = new RealtimeClient("wss://api.example.com/realtime/v1", token.PublicKey,
///     new RealtimeClientOptions { AccessToken = token.Token });
/// client.Channel("todos", new RealtimeChannelOptions { Database = "app" })
///     .OnPostgresChanges(new PostgresChangesFilter { Table = "todos" }, change =&gt; Console.WriteLine(change.Type))
///     .Subscribe((status, error) =&gt; Console.WriteLine($"{status} {error?.Kind}"));
/// </code></summary>
public sealed class RealtimeClient
{
    private static readonly int[] Delays = [1000, 2000, 5000, 10000];
    private const long RefreshMarginMs = 60_000;
    private static readonly JsonElement EmptyObject = JsonDocument.Parse("{}").RootElement.Clone();

    private readonly RealtimeClientOptions _options;
    private readonly Func<string, CancellationToken, Task<IRealtimeSocket>> _socketFactory;
    private readonly object _queueLock = new();
    private readonly Queue<Action> _queue = new();
    private bool _running;

    // The client's loop only.
    private readonly List<RealtimeChannel> _channels = [];
    private string? _token;
    private IRealtimeSocket? _socket;
    private Action? _readStop;
    private Task _sending = Task.CompletedTask;
    private bool _connected;
    private bool _connecting;
    private int _generation;
    private int _ref;
    private int _tries;
    private string? _beatRef;
    private RealtimeTimer? _heartbeat;
    private RealtimeTimer? _reconnect;
    private RealtimeTimer? _refresh;
    private bool _refreshing;

    /// <summary>A client of the realtime listener at <paramref name="url"/>
    /// (<c>wss://&lt;api host&gt;/realtime/v1</c>; <c>/websocket</c> is added) for the
    /// environment's public key. It connects when the first channel subscribes.</summary>
    public RealtimeClient(string url, string apiKey, RealtimeClientOptions? options = null)
    {
        ArgumentNullException.ThrowIfNull(url);
        ArgumentNullException.ThrowIfNull(apiKey);
        _options = options ?? new RealtimeClientOptions();
        if (_options.Vsn is not ("1.0.0" or "2.0.0"))
        {
            throw new ArgumentException("vsn is 1.0.0 or 2.0.0", nameof(options));
        }
        _socketFactory = _options.SocketFactory ?? RealtimeWebSocket.ConnectAsync;
        _token = _options.AccessToken;
        var baseUrl = url.TrimEnd('/');
        if (!baseUrl.EndsWith("/websocket", StringComparison.Ordinal))
        {
            baseUrl += "/websocket";
        }
        var sep = baseUrl.Contains('?', StringComparison.Ordinal) ? "&" : "?";
        Endpoint = $"{baseUrl}{sep}apikey={Uri.EscapeDataString(apiKey)}&vsn={_options.Vsn}";
        Schedule = static (_, delayMs, fn) =>
        {
            var timer = new Timer(_ => fn(), null, delayMs, Timeout.Infinite);
            return () => timer.Dispose();
        };
        Now = static () => DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    }

    /// <summary>The socket URL with <c>apikey</c> and <c>vsn</c>.</summary>
    public string Endpoint { get; }

    /// <summary>Test hook: runs the function after the delay (ms); the kind names the timer
    /// (<c>heartbeat</c>, <c>reconnect</c>, <c>refresh</c>, <c>rejoin:&lt;channel&gt;</c>). Returns
    /// a cancel function.</summary>
    internal Func<string, long, Action, Action> Schedule { get; set; }

    /// <summary>Test hook: milliseconds since the Unix epoch.</summary>
    internal Func<long> Now { get; set; }

    /// <summary>A channel <c>realtime:&lt;name&gt;</c>; add bindings, then subscribe.</summary>
    public RealtimeChannel Channel(string name, RealtimeChannelOptions? options = null)
    {
        ArgumentNullException.ThrowIfNull(name);
        return new RealtimeChannel(this, name, options ?? new RealtimeChannelOptions());
    }

    /// <summary>Replaces the token: it goes to every joined channel (<c>access_token</c>) and to
    /// later joins.</summary>
    public void SetAuth(string? token) => Post(() => SetAuthCore(token));

    /// <summary>Closes the socket; every channel ends (<see cref="RealtimeChannelStatus.Closed"/>)
    /// and nothing reconnects.</summary>
    public void Disconnect() => Post(DisconnectCore);

    // --- the loop --------------------------------------------------------------------------------

    /// <summary>Runs the action on the client's loop, after everything posted before.</summary>
    internal void Post(Action action)
    {
        lock (_queueLock)
        {
            _queue.Enqueue(action);
            if (_running)
            {
                return;
            }
            _running = true;
        }
        ThreadPool.UnsafeQueueUserWorkItem(static c => c.Drain(), this, preferLocal: false);
    }

#pragma warning disable CA1031 // A callback that throws must not stop the loop.
    private void Drain()
    {
        while (true)
        {
            Action action;
            lock (_queueLock)
            {
                if (_queue.Count == 0)
                {
                    _running = false;
                    return;
                }
                action = _queue.Dequeue();
            }
            try
            {
                action();
            }
            catch (Exception)
            {
                // An application callback threw; the client goes on.
            }
        }
    }
#pragma warning restore CA1031

    /// <summary>Waits until everything posted so far ran (tests).</summary>
    internal void Sync()
    {
        using var done = new ManualResetEventSlim();
        Post(done.Set);
        done.Wait(TimeSpan.FromSeconds(10));
    }

    private RealtimeTimer SetTimer(string kind, long delayMs, Action fn)
    {
        var timer = new RealtimeTimer();
        timer.Cancel = Schedule(kind, delayMs, () => Post(() =>
        {
            if (timer.Live)
            {
                timer.Live = false;
                fn();
            }
        }));
        return timer;
    }

    private static void StopTimer(ref RealtimeTimer? timer)
    {
        if (timer is not null)
        {
            timer.Live = false;
            timer.Cancel();
            timer = null;
        }
    }

    private static void StopRejoin(RealtimeChannel channel)
    {
        var timer = channel.Rejoin;
        StopTimer(ref timer);
        channel.Rejoin = null;
    }

    private static int Backoff(int tries) => Delays[Math.Min(tries, Delays.Length - 1)];

    private string NextRef()
    {
        _ref++;
        return _ref.ToString(CultureInfo.InvariantCulture);
    }

    private void Push(string? joinRef, string reference, string topic, string evt, JsonNode payload)
    {
        var socket = _socket;
        if (socket is null)
        {
            return;
        }
        JsonNode frame = _options.Vsn == "1.0.0"
            ? new JsonObject { ["join_ref"] = joinRef, ["ref"] = reference, ["topic"] = topic, ["event"] = evt, ["payload"] = payload }
            : new JsonArray((JsonNode?)joinRef, reference, topic, evt, payload);
        var text = frame.ToJsonString();
        var previous = _sending;
        _sending = previous.IsCompleted
            ? SendQuietly(socket, text)
            : previous.ContinueWith(_ => SendQuietly(socket, text), CancellationToken.None, TaskContinuationOptions.None, TaskScheduler.Default).Unwrap();
    }

#pragma warning disable CA1031 // A failed send or close shows as a close of the socket.
    private static async Task SendQuietly(IRealtimeSocket socket, string text)
    {
        try
        {
            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(10));
            await socket.SendAsync(text, timeout.Token).ConfigureAwait(false);
        }
        catch (Exception)
        {
        }
    }

    private static async Task CloseQuietly(IRealtimeSocket socket, int code, string reason, Action? readStop)
    {
        try
        {
            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(5));
            await socket.CloseAsync(code, reason, timeout.Token).ConfigureAwait(false);
        }
        catch (Exception)
        {
        }
        finally
        {
            readStop?.Invoke();
        }
    }
#pragma warning restore CA1031

    /// <summary>Closes the socket after the frames sent before.</summary>
    private void CloseSocket(IRealtimeSocket? socket, Action? readStop, int code, string reason)
    {
        if (socket is null)
        {
            return;
        }
        var previous = _sending;
        _sending = previous.IsCompleted
            ? CloseQuietly(socket, code, reason, readStop)
            : previous.ContinueWith(_ => CloseQuietly(socket, code, reason, readStop), CancellationToken.None, TaskContinuationOptions.None, TaskScheduler.Default).Unwrap();
    }

    private void SendJoin(RealtimeChannel channel)
    {
        channel.State = RealtimeChannel.ChannelState.Joining;
        channel.JoinRef = NextRef();
        Push(channel.JoinRef, channel.JoinRef, channel.Topic, "phx_join", channel.JoinPayload(_token));
    }

    private void SetAuthCore(string? token)
    {
        if (token == _token)
        {
            return;
        }
        _token = token;
        if (token is null || !_connected)
        {
            return;
        }
        foreach (var c in _channels)
        {
            if (c.State == RealtimeChannel.ChannelState.Joined)
            {
                Push(c.JoinRef, NextRef(), c.Topic, "access_token", new JsonObject { ["access_token"] = token });
            }
        }
    }

    internal void Join(RealtimeChannel channel)
    {
        if (!_channels.Contains(channel))
        {
            _channels.Add(channel);
        }
        StopRejoin(channel);
        channel.State = RealtimeChannel.ChannelState.Joining;
        if (_connected)
        {
            SendJoin(channel);
        }
        else
        {
            Connect();
        }
    }

    internal void Leave(RealtimeChannel channel)
    {
        StopRejoin(channel);
        if (channel.State == RealtimeChannel.ChannelState.Joined && _connected)
        {
            channel.State = RealtimeChannel.ChannelState.Leaving;
            channel.LeaveRef = NextRef();
            Push(channel.JoinRef, channel.LeaveRef, channel.Topic, "phx_leave", new JsonObject());
            return;
        }
        End(channel, null);
    }

    private void End(RealtimeChannel channel, RealtimeChangesException? error)
    {
        _channels.Remove(channel);
        channel.State = RealtimeChannel.ChannelState.Closed;
        channel.Emit(RealtimeChannelStatus.Closed, error);
    }

    private void CancelTimers()
    {
        StopTimer(ref _heartbeat);
        StopTimer(ref _reconnect);
        StopTimer(ref _refresh);
    }

    /// <summary>Forgets the socket: whatever it still reports is ignored.</summary>
    private (IRealtimeSocket? Socket, Action? ReadStop) DropSocket()
    {
        _generation++;
        var dropped = (_socket, _readStop);
        _socket = null;
        _readStop = null;
        _connected = false;
        _connecting = false;
        _beatRef = null;
        StopTimer(ref _heartbeat);
        return dropped;
    }

    private void DisconnectCore()
    {
        CancelTimers();
        var (socket, readStop) = DropSocket();
        CloseSocket(socket, readStop, 1000, "client disconnect");
        var channels = _channels.ToList();
        _channels.Clear();
        foreach (var c in channels)
        {
            StopRejoin(c);
            c.State = RealtimeChannel.ChannelState.Closed;
            c.Emit(RealtimeChannelStatus.Closed, null);
        }
    }

#pragma warning disable CA1031 // The token callback's errors keep the current token.
    /// <summary>Asks GetAccessToken off the loop, then runs <paramref name="then"/> with the result
    /// on it (ok false: no token came).</summary>
    private void FetchToken(Action<string?, bool> then)
    {
        var get = _options.GetAccessToken!;
        _ = Task.Run(async () =>
        {
            string? token = null;
            var ok = false;
            try
            {
                using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(30));
                token = await get(timeout.Token).ConfigureAwait(false);
                ok = true;
            }
            catch (Exception)
            {
            }
            Post(() => then(token, ok));
        });
    }
#pragma warning restore CA1031

    private void ScheduleRefresh()
    {
        StopTimer(ref _refresh);
        if (_options.GetAccessToken is null || _token is null || Expiry(_token) is not { } exp)
        {
            return;
        }
        var delay = Math.Max(0, exp * 1000 - RefreshMarginMs - Now());
        _refresh = SetTimer("refresh", delay, RefreshToken);
    }

    private void RefreshToken()
    {
        if (_refreshing || _options.GetAccessToken is null)
        {
            return;
        }
        _refreshing = true;
        FetchToken((token, ok) =>
        {
            _refreshing = false;
            if (ok)
            {
                SetAuthCore(token);
            }
            ScheduleRefresh();
        });
    }

    private void Connect()
    {
        if (_connecting || _connected)
        {
            return;
        }
        _connecting = true;
        StopTimer(ref _reconnect);
        var generation = ++_generation;
        if (_options.GetAccessToken is null)
        {
            Dial(generation);
            return;
        }
        FetchToken((token, ok) =>
        {
            if (generation != _generation)
            {
                return;
            }
            if (ok)
            {
                _token = token;
            }
            ScheduleRefresh();
            Dial(generation);
        });
    }

#pragma warning disable CA1031 // Any failure to connect is a close with 1006.
    private void Dial(int generation)
    {
        var factory = _socketFactory;
        var endpoint = Endpoint;
        _ = Task.Run(async () =>
        {
            IRealtimeSocket? socket = null;
            Exception? error = null;
            try
            {
                using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(30));
                socket = await factory(endpoint, timeout.Token).ConfigureAwait(false);
            }
            catch (Exception e)
            {
                error = e;
            }
            Post(() =>
            {
                if (generation != _generation)
                {
                    CloseSocket(socket, null, 1000, "client disconnect");
                    return;
                }
                if (socket is null)
                {
                    Closed(generation, 1006, error?.Message ?? "");
                    return;
                }
                _socket = socket;
                _sending = Task.CompletedTask;
                var stop = new CancellationTokenSource();
                _readStop = () =>
                {
                    stop.Cancel();
                    stop.Dispose();
                };
                Opened();
                _ = ReadLoop(socket, generation, stop.Token);
            });
        });
    }

    private async Task ReadLoop(IRealtimeSocket socket, int generation, CancellationToken cancellationToken)
    {
        try
        {
            while (true)
            {
                var text = await socket.ReceiveAsync(cancellationToken).ConfigureAwait(false);
                if (text is null)
                {
                    var code = socket.CloseCode;
                    var reason = socket.CloseReason;
                    Post(() => Closed(generation, code, reason));
                    return;
                }
                Post(() =>
                {
                    if (generation == _generation)
                    {
                        Message(text);
                    }
                });
            }
        }
        catch (Exception e)
        {
            Post(() => Closed(generation, 1006, e.Message));
        }
    }
#pragma warning restore CA1031

    private void Opened()
    {
        _connecting = false;
        _connected = true;
        _tries = 0;
        ArmHeartbeat();
        foreach (var c in _channels.ToList())
        {
            if (c.State == RealtimeChannel.ChannelState.Joining)
            {
                SendJoin(c);
            }
        }
    }

    private void ArmHeartbeat()
    {
        StopTimer(ref _heartbeat);
        _heartbeat = SetTimer("heartbeat", (long)_options.HeartbeatInterval.TotalMilliseconds, () =>
        {
            _heartbeat = null;
            Beat();
        });
    }

    private void Beat()
    {
        if (!_connected)
        {
            return;
        }
        if (_beatRef is not null)
        {
            _options.OnError?.Invoke(new RealtimeChangesException("heartbeat_timeout", "no reply to the last heartbeat"));
            var (socket, readStop) = DropSocket();
            CloseSocket(socket, readStop, 1000, "heartbeat_timeout");
            Lost();
            return;
        }
        _beatRef = NextRef();
        Push(null, _beatRef, "phoenix", "heartbeat", new JsonObject());
        ArmHeartbeat();
    }

    private static string CloseKind(int code) => code switch
    {
        4000 => "heartbeat_timeout",
        4001 => "kicked",
        4003 => "key_rotated",
        4008 => "slow_consumer",
        4009 => "join_timeout",
        _ => "connection_lost",
    };

    private void Closed(int generation, int code, string reason)
    {
        if (generation != _generation)
        {
            return;
        }
        DropSocket();
        var kind = CloseKind(code);
        var fatal = kind is "kicked" or "key_rotated";
        var error = new RealtimeChangesException(
            kind,
            string.IsNullOrEmpty(reason) ? $"the realtime socket closed ({code})" : reason,
            fatal,
            code);
        _options.OnError?.Invoke(error);
        if (fatal)
        {
            CancelTimers();
            var channels = _channels.ToList();
            _channels.Clear();
            foreach (var c in channels)
            {
                StopRejoin(c);
                c.State = RealtimeChannel.ChannelState.Closed;
                c.Emit(RealtimeChannelStatus.Closed, error);
            }
            return;
        }
        Lost();
    }

    /// <summary>The socket is gone without a fatal reason: everything rejoins on the next one.</summary>
    private void Lost()
    {
        foreach (var c in _channels.ToList())
        {
            if (c.State == RealtimeChannel.ChannelState.Leaving)
            {
                End(c, null);
                continue;
            }
            StopRejoin(c);
            c.State = RealtimeChannel.ChannelState.Joining;
        }
        if (_channels.Count == 0)
        {
            return;
        }
        var delay = Backoff(_tries);
        _tries++;
        StopTimer(ref _reconnect);
        _reconnect = SetTimer("reconnect", delay, () =>
        {
            _reconnect = null;
            Connect();
        });
    }

    private readonly record struct Frame(string? JoinRef, string? Ref, string Topic, string Event, JsonElement Payload);

    private static string? RefOf(JsonElement value) => value.ValueKind switch
    {
        JsonValueKind.String => value.GetString(),
        JsonValueKind.Number => value.GetRawText(),
        _ => null,
    };

    private Frame? Decode(string text)
    {
        JsonElement root;
        try
        {
            using var doc = JsonDocument.Parse(text);
            root = doc.RootElement.Clone();
        }
        catch (JsonException)
        {
            return null;
        }
        JsonElement joinRef, reference, topic, evt, payload;
        if (_options.Vsn == "1.0.0")
        {
            if (root.ValueKind != JsonValueKind.Object)
            {
                return null;
            }
            JsonElement Field(string name) => root.TryGetProperty(name, out var v) ? v : default;
            (joinRef, reference, topic, evt, payload) = (Field("join_ref"), Field("ref"), Field("topic"), Field("event"), Field("payload"));
        }
        else
        {
            if (root.ValueKind != JsonValueKind.Array || root.GetArrayLength() != 5)
            {
                return null;
            }
            (joinRef, reference, topic, evt, payload) = (root[0], root[1], root[2], root[3], root[4]);
        }
        if (topic.ValueKind != JsonValueKind.String || evt.ValueKind != JsonValueKind.String)
        {
            return null;
        }
        return new Frame(
            RefOf(joinRef),
            RefOf(reference),
            topic.GetString()!,
            evt.GetString()!,
            payload.ValueKind == JsonValueKind.Object ? payload : EmptyObject);
    }

    private static JsonElement Member(JsonElement obj, string name) =>
        obj.ValueKind == JsonValueKind.Object && obj.TryGetProperty(name, out var value) ? value : default;

    private static string Str(JsonElement obj, string name) =>
        Member(obj, name) is { ValueKind: JsonValueKind.String } v ? v.GetString()! : "";

    private void Message(string text)
    {
        if (Decode(text) is not { } frame)
        {
            return;
        }
        if (frame.Topic == "phoenix")
        {
            if (frame.Event == "phx_reply" && frame.Ref is not null && frame.Ref == _beatRef)
            {
                _beatRef = null;
            }
            return;
        }
        var channel = _channels.Find(c => c.Topic == frame.Topic);
        if (channel is null || (frame.JoinRef is not null && frame.JoinRef != channel.JoinRef))
        {
            return;
        }
        switch (frame.Event)
        {
            case "phx_reply":
                Reply(channel, frame.Ref, frame.Payload);
                break;
            case "postgres_changes":
                Change(channel, frame.Payload);
                break;
            case "system":
                Notice(channel, frame.Payload);
                break;
            case "phx_close":
                ServerClose(channel);
                break;
            default:
                break;
        }
    }

    private void Reply(RealtimeChannel channel, string? reference, JsonElement payload)
    {
        if (channel.State == RealtimeChannel.ChannelState.Leaving && reference == channel.LeaveRef)
        {
            End(channel, null);
            return;
        }
        if (channel.State != RealtimeChannel.ChannelState.Joining || reference != channel.JoinRef)
        {
            return;
        }
        var response = Member(payload, "response");
        if (Str(payload, "status") == "ok")
        {
            var echoed = Member(response, "postgres_changes");
            var bindings = channel.Bindings();
            for (var i = 0; i < bindings.Count; i++)
            {
                bindings[i].Id = null;
                if (echoed.ValueKind == JsonValueKind.Array && i < echoed.GetArrayLength()
                    && Member(echoed[i], "id") is { ValueKind: JsonValueKind.Number } id && id.TryGetInt64(out var n))
                {
                    bindings[i].Id = n;
                }
            }
            channel.State = RealtimeChannel.ChannelState.Joined;
            channel.Tries = 0;
            channel.LastCode = null;
            channel.Emit(RealtimeChannelStatus.Subscribed, null);
            return;
        }
        var reason = Str(response, "reason");
        if (reason.Length == 0)
        {
            reason = "join refused";
        }
        var colon = reason.IndexOf(':', StringComparison.Ordinal);
        var kind = (colon < 0 ? reason : reason[..colon]).Trim();
        var error = new RealtimeChangesException(kind, reason);
        if (kind is "rate_limited" or "unavailable")
        {
            channel.State = RealtimeChannel.ChannelState.Errored;
            channel.Emit(RealtimeChannelStatus.ChannelError, error);
            ScheduleRejoin(channel);
            return;
        }
        _channels.Remove(channel);
        channel.State = RealtimeChannel.ChannelState.Closed;
        channel.Emit(RealtimeChannelStatus.ChannelError, error);
    }

    private void ScheduleRejoin(RealtimeChannel channel)
    {
        var delay = Backoff(channel.Tries);
        channel.Tries++;
        StopRejoin(channel);
        channel.Rejoin = SetTimer("rejoin:" + channel.Name, delay, () =>
        {
            channel.Rejoin = null;
            if (channel.State != RealtimeChannel.ChannelState.Errored)
            {
                return;
            }
            channel.State = RealtimeChannel.ChannelState.Joining;
            if (_connected)
            {
                SendJoin(channel);
            }
            else
            {
                Connect();
            }
        });
    }

    private static void Change(RealtimeChannel channel, JsonElement payload)
    {
        if (channel.State != RealtimeChannel.ChannelState.Joined)
        {
            return;
        }
        var data = Member(payload, "data");
        if (Member(data, "cursor") is { ValueKind: JsonValueKind.String } cursor)
        {
            channel.SetCursor(cursor.GetString());
        }
        var ids = new HashSet<long>();
        if (Member(payload, "ids") is { ValueKind: JsonValueKind.Array } list)
        {
            foreach (var id in list.EnumerateArray())
            {
                if (id.ValueKind == JsonValueKind.Number && id.TryGetInt64(out var n))
                {
                    ids.Add(n);
                }
            }
        }
        var matched = channel.Bindings().Where(b => b.Id is { } id && ids.Contains(id)).ToList();
        if (matched.Count == 0 || ChangeOf(data, channel.Options.Database ?? "") is not { } change)
        {
            return;
        }
        foreach (var b in matched)
        {
            b.Callback(change);
        }
    }

    /// <summary>The DatabaseChange of a <c>postgres_changes</c> frame's <c>data</c> (see
    /// testdata/realtime-changes/README.md); <see langword="null"/> for a type this SDK does not
    /// know.</summary>
    internal static DatabaseChange? ChangeOf(JsonElement data, string database)
    {
        DatabaseChangeType? type = Str(data, "type") switch
        {
            "INSERT" => DatabaseChangeType.Insert,
            "UPDATE" => DatabaseChangeType.Update,
            "DELETE" => DatabaseChangeType.Delete,
            "TRUNCATE" => DatabaseChangeType.Truncate,
            _ => null,
        };
        if (type is null)
        {
            return null;
        }
        var cursor = Str(data, "cursor");
        return new DatabaseChange
        {
            Id = database.Length > 0 ? database + ":" + cursor : cursor,
            Cursor = cursor,
            Database = database,
            Engine = cursor.Contains('-', StringComparison.Ordinal) ? DatabaseEngine.Postgres : DatabaseEngine.Sqlite,
            Type = type.Value,
            Schema = Str(data, "schema"),
            Table = Str(data, "table"),
            CommitTimestamp = Str(data, "commit_timestamp"),
            PrimaryKey = null,
            Record = Row(data, "record"),
            OldRecord = Row(data, "old_record"),
            TooLarge = Member(data, "too_large").ValueKind == JsonValueKind.True,
        };
    }

    private static Dictionary<string, JsonElement>? Row(JsonElement data, string name) =>
        Member(data, name) is { ValueKind: JsonValueKind.Object } row
            ? row.EnumerateObject().ToDictionary(p => p.Name, p => p.Value.Clone(), StringComparer.Ordinal)
            : null;

    private void Notice(RealtimeChannel channel, JsonElement payload)
    {
        long? dropped = Member(payload, "dropped") is { ValueKind: JsonValueKind.Number } d && d.TryGetInt64(out var n) ? n : null;
        var reason = Member(payload, "reason") is { ValueKind: JsonValueKind.String } r ? r.GetString() : null;
        var notice = new RealtimeSystemNotice(Str(payload, "status"), Str(payload, "code"), Str(payload, "message"), reason, dropped, payload);
        channel.LastCode = notice.Code.Length > 0 ? notice.Code : null;
        foreach (var callback in channel.Systems())
        {
            callback(notice);
        }
        if (notice.Code == "refetch" && reason != "truncate")
        {
            channel.SetCursor(null);
        }
        if (notice.Code == "token_expired")
        {
            RefreshToken();
        }
    }

    private void ServerClose(RealtimeChannel channel)
    {
        if (channel.State == RealtimeChannel.ChannelState.Leaving)
        {
            End(channel, null);
            return;
        }
        var kind = channel.LastCode ?? "closed";
        var error = new RealtimeChangesException(kind, $"the server closed {channel.Topic} ({kind})");
        var rejoin = kind is "identity_changed" or "checks_behind" or "unavailable"
            || (kind == "token_expired" && _options.GetAccessToken is not null);
        if (!rejoin)
        {
            End(channel, error);
            return;
        }
        channel.State = RealtimeChannel.ChannelState.Errored;
        channel.Emit(RealtimeChannelStatus.Closed, error);
        ScheduleRejoin(channel);
    }

    /// <summary>The <c>exp</c> (Unix seconds) of a JWT, if it has one.</summary>
    internal static long? Expiry(string token)
    {
        var parts = token.Split('.');
        if (parts.Length < 2)
        {
            return null;
        }
        var part = parts[1].Replace('-', '+').Replace('_', '/').TrimEnd('=');
        part = part.PadRight(part.Length + ((4 - (part.Length % 4)) % 4), '=');
        try
        {
            using var doc = JsonDocument.Parse(Convert.FromBase64String(part));
            return Member(doc.RootElement, "exp") is { ValueKind: JsonValueKind.Number } exp ? (long)exp.GetDouble() : null;
        }
        catch (FormatException)
        {
            return null;
        }
        catch (JsonException)
        {
            return null;
        }
    }
}

/// <summary>The default socket: <see cref="System.Net.WebSockets.ClientWebSocket"/>, text frames.</summary>
internal sealed class RealtimeWebSocket : IRealtimeSocket, IDisposable
{
    private readonly System.Net.WebSockets.ClientWebSocket _ws;

    private RealtimeWebSocket(System.Net.WebSockets.ClientWebSocket ws) => _ws = ws;

    public int CloseCode { get; private set; } = 1006;

    public string CloseReason { get; private set; } = "";

    public static async Task<IRealtimeSocket> ConnectAsync(string url, CancellationToken cancellationToken)
    {
        var ws = new System.Net.WebSockets.ClientWebSocket();
        try
        {
            await ws.ConnectAsync(new Uri(url), cancellationToken).ConfigureAwait(false);
        }
        catch
        {
            ws.Dispose();
            throw;
        }
        return new RealtimeWebSocket(ws);
    }

    public void Dispose() => _ws.Dispose();

    // The client sends one frame at a time.
    public Task SendAsync(string text, CancellationToken cancellationToken) =>
        _ws.SendAsync(Encoding.UTF8.GetBytes(text), System.Net.WebSockets.WebSocketMessageType.Text, true, cancellationToken);

    public async Task<string?> ReceiveAsync(CancellationToken cancellationToken)
    {
        var buffer = new byte[16 * 1024];
        using var message = new MemoryStream();
        while (true)
        {
            var result = await _ws.ReceiveAsync(buffer.AsMemory(), cancellationToken).ConfigureAwait(false);
            if (result.MessageType == System.Net.WebSockets.WebSocketMessageType.Close)
            {
                CloseCode = (int?)_ws.CloseStatus ?? 1005;
                CloseReason = _ws.CloseStatusDescription ?? "";
                try
                {
                    // Completes the closing handshake.
                    await _ws.CloseOutputAsync(_ws.CloseStatus ?? System.Net.WebSockets.WebSocketCloseStatus.Empty, CloseReason, cancellationToken).ConfigureAwait(false);
                }
                catch (System.Net.WebSockets.WebSocketException)
                {
                }
                finally
                {
                    _ws.Dispose();
                }
                return null;
            }
            message.Write(buffer, 0, result.Count);
            if (!result.EndOfMessage)
            {
                continue;
            }
            if (result.MessageType == System.Net.WebSockets.WebSocketMessageType.Text)
            {
                return Encoding.UTF8.GetString(message.GetBuffer(), 0, (int)message.Length);
            }
            message.SetLength(0);
        }
    }

    public async Task CloseAsync(int code, string reason, CancellationToken cancellationToken)
    {
        try
        {
            if (_ws.State is System.Net.WebSockets.WebSocketState.Open or System.Net.WebSockets.WebSocketState.CloseReceived)
            {
                await _ws.CloseOutputAsync((System.Net.WebSockets.WebSocketCloseStatus)code, reason, cancellationToken).ConfigureAwait(false);
            }
        }
        finally
        {
            // The peer's close ends the read loop; one that never comes does not keep the socket.
            _ = Task.Delay(TimeSpan.FromSeconds(5), CancellationToken.None).ContinueWith(_ => _ws.Dispose(), CancellationToken.None, TaskContinuationOptions.None, TaskScheduler.Default);
        }
    }
}

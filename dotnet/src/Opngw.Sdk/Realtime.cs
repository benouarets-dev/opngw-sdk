using System.Text.Json;
using System.Text.Json.Nodes;

namespace Opngw.Sdk;

/// <summary>A realtime binding (opngw ADR-0154–0156): TURN credentials like Cloudflare's TURN
/// service, calls of Cloudflare's Realtime SFU API and meetings like RealtimeKit, for the
/// environment's own TURN key and SFU app, which opngw creates on first use. The runner's bindings
/// proxy forwards the calls below <c>/v1/realtime/{name}/</c> with the environment's realtime
/// token. Safe for concurrent use.</summary>
public sealed class RealtimeBinding
{
    private readonly Env _env;
    private readonly BindingConfig _config;

    internal RealtimeBinding(Env env, string name, BindingConfig config)
    {
        _env = env;
        Name = name;
        _config = config;
    }

    /// <summary>The binding's name.</summary>
    public string Name { get; }

    private static string Seg(string value) => Uri.EscapeDataString(value);

    /// <summary>One call below the binding; the answer's JSON object.</summary>
    public async Task<JsonObject> CallAsync(HttpMethod method, string path, JsonObject? body = null, CancellationToken cancellationToken = default)
    {
        var url = $"{_env.BaseUrl(Name, _config.Url)}/v1/realtime/{Seg(Name)}/{path}";
        var call = body is null
            ? new RpcCall(method, url, Name)
            : new RpcCall(method, url, Name) { Content = Transport.JsonContent(JsonSerializer.SerializeToUtf8Bytes(body)) };
        using var doc = await _env.Transport.CallObjectAsync(call, cancellationToken).ConfigureAwait(false);
        return JsonNode.Parse(doc.RootElement.GetRawText()) as JsonObject ?? [];
    }

    /// <summary>Short-lived TURN credentials <c>{"iceServers": [...]}</c>; <paramref name="ttl"/>
    /// 1–172800 seconds, 0 for the default.</summary>
    public Task<JsonObject> GenerateIceServersAsync(int ttl = 0, CancellationToken cancellationToken = default) =>
        CallAsync(HttpMethod.Post, "turn/ice-servers", ttl > 0 ? new JsonObject { ["ttl"] = ttl } : [], cancellationToken);

    /// <summary>Cloudflare's <c>sessions/new</c>.</summary>
    public Task<JsonObject> NewSessionAsync(JsonObject? body = null, CancellationToken cancellationToken = default) =>
        CallAsync(HttpMethod.Post, "sfu/sessions/new", body ?? [], cancellationToken);

    /// <summary>Cloudflare's <c>tracks/new</c>.</summary>
    public Task<JsonObject> NewTracksAsync(string sessionId, JsonObject body, CancellationToken cancellationToken = default) =>
        CallAsync(HttpMethod.Post, $"sfu/sessions/{Seg(sessionId)}/tracks/new", body, cancellationToken);

    /// <summary>Cloudflare's <c>renegotiate</c> with the client's answer (or offer).</summary>
    public Task<JsonObject> RenegotiateAsync(string sessionId, string type, string sdp, CancellationToken cancellationToken = default) =>
        CallAsync(HttpMethod.Put, $"sfu/sessions/{Seg(sessionId)}/renegotiate",
            new JsonObject { ["sessionDescription"] = new JsonObject { ["type"] = type, ["sdp"] = sdp } }, cancellationToken);

    /// <summary>Cloudflare's <c>tracks/close</c>.</summary>
    public Task<JsonObject> CloseTracksAsync(string sessionId, JsonObject body, CancellationToken cancellationToken = default) =>
        CallAsync(HttpMethod.Put, $"sfu/sessions/{Seg(sessionId)}/tracks/close", body, cancellationToken);

    /// <summary>Cloudflare's <c>datachannels/new</c>: publish (<c>location: "local"</c>) or subscribe
    /// (<c>location: "remote"</c>, <c>sessionId</c>); clients open each with <c>negotiated</c> and the
    /// answer's <c>id</c>.</summary>
    public Task<JsonObject> NewDataChannelsAsync(string sessionId, JsonObject body, CancellationToken cancellationToken = default) =>
        CallAsync(HttpMethod.Post, $"sfu/sessions/{Seg(sessionId)}/datachannels/new", body, cancellationToken);

    /// <summary>The preferred simulcast layer of pulled tracks.</summary>
    public Task<JsonObject> UpdateTracksAsync(string sessionId, JsonObject body, CancellationToken cancellationToken = default) =>
        CallAsync(HttpMethod.Put, $"sfu/sessions/{Seg(sessionId)}/tracks/update", body, cancellationToken);

    /// <summary>Cloudflare's <c>GET sessions/{id}</c>.</summary>
    public Task<JsonObject> GetSessionAsync(string sessionId, CancellationToken cancellationToken = default) =>
        CallAsync(HttpMethod.Get, $"sfu/sessions/{Seg(sessionId)}", null, cancellationToken);

    /// <summary>A new meeting.</summary>
    public Task<JsonObject> CreateMeetingAsync(string title = "", CancellationToken cancellationToken = default) =>
        CallAsync(HttpMethod.Post, "meetings", new JsonObject { ["title"] = title }, cancellationToken);

    /// <summary>A meeting by id.</summary>
    public Task<JsonObject> GetMeetingAsync(string meetingId, CancellationToken cancellationToken = default) =>
        CallAsync(HttpMethod.Get, $"meetings/{Seg(meetingId)}", null, cancellationToken);

    /// <summary>Adds a participant (preset <c>group_call_participant</c> without one); the
    /// answer's <c>token</c> joins the meeting from a client kit.</summary>
    public Task<JsonObject> AddParticipantAsync(string meetingId, string name, string customParticipantId, string? presetName = null, CancellationToken cancellationToken = default) =>
        CallAsync(HttpMethod.Post, $"meetings/{Seg(meetingId)}/participants", new JsonObject
        {
            ["name"] = name,
            ["custom_participant_id"] = customParticipantId,
            ["preset_name"] = presetName ?? "group_call_participant",
        }, cancellationToken);

    /// <summary>Mints a changes token (opngw ADR-0170 §1) for <paramref name="claims"/> (what the
    /// subscriber's row-level security checks run with: <c>sub</c>, <c>role</c>, <c>scopes</c>, …),
    /// valid <paramref name="ttl"/> seconds (10–3600; <see langword="null"/> for the server's
    /// default of 600). A browser or app passes it to a <see cref="RealtimeClient"/> as its access
    /// token, with the answer's public key as the client's API key.</summary>
    public async Task<ChangesToken> CreateChangesTokenAsync(JsonObject claims, int? ttl = null, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(claims);
        var body = new JsonObject { ["claims"] = claims.DeepClone() };
        if (ttl is { } seconds)
        {
            body["ttl"] = seconds;
        }
        var answer = await CallAsync(HttpMethod.Post, "changes/tokens", body, cancellationToken).ConfigureAwait(false);
        string Text(string name) => answer[name] is JsonValue v && v.TryGetValue<string>(out var s) ? s : "";
        return new ChangesToken(Text("token"), Text("expires_at"), Text("public_key"));
    }

    /// <summary>A new token for a participant; older ones stop working.</summary>
    public Task<JsonObject> RefreshParticipantTokenAsync(string meetingId, string participantId, CancellationToken cancellationToken = default) =>
        CallAsync(HttpMethod.Post, $"meetings/{Seg(meetingId)}/participants/{Seg(participantId)}/token", null, cancellationToken);
}

/// <summary>A changes token for a subscriber of realtime database changes (opngw ADR-0170): an
/// HS256 JWT (<c>aud realtime-changes</c>) the subscriber passes as its access token.</summary>
/// <param name="Token">The token.</param>
/// <param name="ExpiresAt">The RFC 3339 time it expires (JSON <c>expires_at</c>).</param>
/// <param name="PublicKey">The environment's realtime public key (<c>rtpk_…</c>), the API key of
/// a <see cref="RealtimeClient"/> (JSON <c>public_key</c>).</param>
public sealed record ChangesToken(string Token, string ExpiresAt, string PublicKey);

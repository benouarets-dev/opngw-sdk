using System.Globalization;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Http.Features;
using Microsoft.Data.Sqlite;

namespace Opngw.Sdk.Dev;

/// <summary>An answer of the bindings RPC.</summary>
internal sealed record Reply(int Status, IReadOnlyDictionary<string, string> Headers, byte[] Body);

public sealed partial class DevRuntime
{
    private static readonly Dictionary<string, string> Areas = new(StringComparer.Ordinal)
    {
        ["sqlite"] = BindingKind.Sqlite,
        ["buckets"] = BindingKind.Bucket,
        ["postgres"] = BindingKind.Postgres,
        ["service"] = BindingKind.Service,
        ["kv"] = BindingKind.Kv,
        ["queue"] = BindingKind.Queue,
        ["workflow"] = BindingKind.Workflow,
        ["email"] = BindingKind.Email,
        ["vectorize"] = BindingKind.Vectorize,
        ["images"] = BindingKind.Images,
        ["analytics_engine"] = BindingKind.AnalyticsEngine,
    };

    private static readonly HashSet<string> HopByHop = new(StringComparer.Ordinal)
    {
        "host", "connection", "transfer-encoding", "content-length", "expect", "upgrade", "keep-alive", "te", "trailer", "proxy-connection",
    };

    private async Task ServeAsync(HttpContext context)
    {
        var request = context.Request;
        var method = request.Method.ToUpperInvariant();
        var body = new MemoryStream();
        var chunk = new byte[81920];
        int read;
        while (body.Length <= MaxObject && (read = await request.Body.ReadAsync(chunk, context.RequestAborted).ConfigureAwait(false)) > 0)
        {
            body.Write(chunk, 0, read);
        }
        var headers = new Dictionary<string, string>(StringComparer.Ordinal);
        foreach (var (name, values) in request.Headers)
        {
            headers[name.ToLowerInvariant()] = string.Join(", ", values.ToArray());
        }
        var target = context.Features.Get<IHttpRequestFeature>()?.RawTarget is { Length: > 0 } raw
            ? raw
            : request.Path.ToUriComponent() + request.QueryString.ToUriComponent();
        var reply = await AnswerAsync(method, target, headers, body.ToArray(), context.RequestAborted).ConfigureAwait(false);
        var response = context.Response;
        response.StatusCode = reply.Status;
        long? length = null;
        foreach (var (name, value) in reply.Headers)
        {
            if (name == "content-length")
            {
                length = long.Parse(value, CultureInfo.InvariantCulture);
                continue;
            }
            response.Headers[name] = value;
        }
        var noBody = method == "HEAD" || reply.Status is 204 or 304 or < 200;
        if (noBody)
        {
            if (method == "HEAD" && length is not null)
            {
                response.ContentLength = length;
            }
            return;
        }
        response.ContentLength = reply.Body.Length;
        if (reply.Body.Length > 0)
        {
            await response.Body.WriteAsync(reply.Body, context.RequestAborted).ConfigureAwait(false);
        }
    }

    private static Reply Json(int status, JsonNode value, IReadOnlyDictionary<string, string>? extra = null)
    {
        var h = new Dictionary<string, string>(StringComparer.Ordinal) { ["content-type"] = "application/json" };
        foreach (var (k, v) in extra ?? new Dictionary<string, string>())
        {
            h[k] = v;
        }
        return new Reply(status, h, DevUtil.WriteBytes(value));
    }

    private static JsonObject ErrorBody(string code, string message) => new()
    {
        ["error"] = new JsonObject { ["code"] = code, ["message"] = message },
    };

    /// <summary>Answers one call of the bindings RPC: <paramref name="target"/> is the raw path
    /// and query, <paramref name="headers"/> have lower-case names.</summary>
    internal async Task<Reply> AnswerAsync(string method, string target, IReadOnlyDictionary<string, string> headers, byte[] body, CancellationToken cancellationToken = default)
    {
        try
        {
            return await RouteAsync(method, target, headers, body, cancellationToken).ConfigureAwait(false);
        }
        catch (OpngwException error)
        {
            var status = error.Status != 0 ? error.Status : 400;
            var h = new Dictionary<string, string>(StringComparer.Ordinal) { ["x-opngw-error"] = error.Code };
            var reply = Json(status, ErrorBody(error.Code, error.Detail), h);
            return method == "HEAD" ? reply with { Body = [] } : reply;
        }
        catch (DevFailure failure)
        {
            var h = new Dictionary<string, string>(failure.Headers, StringComparer.Ordinal);
            if (failure.Status == 304)
            {
                return new Reply(304, h, []);
            }
            h["x-opngw-error"] = failure.Code;
            var error = Json(failure.Status, ErrorBody(failure.Code, failure.Message), h);
            return method == "HEAD" ? error with { Body = [] } : error;
        }
        catch (Exception error) when (error is SqliteException or InvalidOperationException or IOException or ObjectDisposedException or HttpRequestException)
        {
            return Json(502, ErrorBody("unavailable", error.Message), new Dictionary<string, string> { ["x-opngw-error"] = "unavailable" });
        }
    }

    private static JsonElement Parse(byte[] body)
    {
        if (body.Length == 0)
        {
            return JsonDocument.Parse("{}").RootElement.Clone();
        }
        try
        {
            using var doc = JsonDocument.Parse(body);
            return doc.RootElement.Clone();
        }
        catch (JsonException)
        {
            throw DevFailure.Invalid("the body is not valid JSON");
        }
    }

    internal static void Allow(string method, string allowed)
    {
        if (!allowed.Split(", ").Contains(method))
        {
            throw DevFailure.MethodNotAllowed(allowed);
        }
    }

    private static int Limit(Dictionary<string, string> query)
    {
        if (!query.TryGetValue("limit", out var text) || text.Length == 0)
        {
            return 1000;
        }
        if (!int.TryParse(text, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var n) || n < 1 || n > 1000)
        {
            throw DevFailure.Invalid("limit must be 1-1000");
        }
        return n;
    }

    private Bound Lookup(string name, string kind)
    {
        Bound? b;
        lock (_lock)
        {
            _bindings.TryGetValue(name, out b);
        }
        if (b is null)
        {
            throw new DevFailure(404, "binding_not_found", "no binding " + name);
        }
        if (b.Config.Kind != kind)
        {
            throw new DevFailure(409, "wrong_kind", $"{name} is a {b.Config.Kind} binding");
        }
        return b;
    }

    /// <summary>Routes a call of the bindings RPC to its kind; browsers (they run on opngw runners,
    /// ADR-0130), stream and media bindings (opngw's control plane, ADR-0131 §7) answer 501
    /// <c>unsupported_in_dev</c>.</summary>
    private async Task<Reply> RouteAsync(string method, string target, IReadOnlyDictionary<string, string> headers, byte[] body, CancellationToken cancellationToken)
    {
        var q = target.IndexOf('?', StringComparison.Ordinal);
        var path = q < 0 ? target : target[..q];
        var rawQuery = q < 0 ? "" : target[(q + 1)..];
        var query = DevUtil.Query(rawQuery);
        if (!path.StartsWith("/v1/", StringComparison.Ordinal))
        {
            throw DevFailure.UnknownCall();
        }
        var rest = path[4..];
        if (rest == "bindings")
        {
            Allow(method, "GET");
            return Json(200, new JsonObject { ["version"] = 1, ["bindings"] = Discovery() });
        }
        var slash = rest.IndexOf('/', StringComparison.Ordinal);
        var area = slash < 0 ? rest : rest[..slash];
        rest = slash < 0 ? "" : rest[(slash + 1)..];
        if (area == "browser")
        {
            throw new DevFailure(501, "unsupported_in_dev", "browsers run on opngw runners (ADR-0130); use a deployed environment");
        }
        if (area is "realtime")
        {
            // TURN, the SFU and meetings run on opngw (ADR-0156).
            throw new DevFailure(501, "unsupported_in_dev", "realtime bindings run on opngw (ADR-0156); use a deployed environment");
        }
        if (area is "stream" or "media")
        {
            // Videos and media jobs live on opngw's control plane (ADR-0131 §7): low fidelity.
            throw new DevFailure(501, "unsupported_in_dev", area + " bindings run on opngw's control plane (ADR-0131); use a deployed environment");
        }
        if (!Areas.TryGetValue(area, out var kind))
        {
            throw DevFailure.UnknownCall();
        }
        slash = rest.IndexOf('/', StringComparison.Ordinal);
        var rawName = slash < 0 ? rest : rest[..slash];
        var tail = slash < 0 ? null : rest[(slash + 1)..];
        var name = DevUtil.PathUnescape(rawName) ?? throw DevFailure.Invalid("the binding name is not valid");
        var b = Lookup(name, kind);
        return kind switch
        {
            BindingKind.Sqlite => Sqlite(method, b, tail, headers, body),
            BindingKind.Bucket => Bucket(method, b, tail, query, headers, body),
            BindingKind.Postgres => Postgres(method, b, tail, query),
            BindingKind.Service => await ServiceAsync(method, b, tail, rawQuery, headers, body, cancellationToken).ConfigureAwait(false),
            BindingKind.Kv => Kv(method, b, tail, query, headers, body),
            BindingKind.Queue => Queue(method, b, tail, body),
            BindingKind.Workflow => WorkflowRpc(method, b, tail, body),
            BindingKind.Email => b.Mail!.Serve(method, tail, headers, body),
            BindingKind.Vectorize => Json(200, b.Vectors!.Serve(method, tail ?? "", body)),
            BindingKind.Images => Images(method, tail, headers, body),
            BindingKind.AnalyticsEngine => AnalyticsEngineWrite(method, b, tail, body),
            _ => throw new DevFailure(501, "unsupported_in_dev", $"the .NET dev runtime does not serve {kind} bindings"),
        };
    }

    private static string WireStatus(string status) => status switch
    {
        "retrying" => "running",
        "sleeping" => "waiting",
        _ => status,
    };

    /// <summary><c>/v1/workflow/{name}/instances[/{id}[/{action}]]</c> on the binding's engine.</summary>
    private Reply WorkflowRpc(string method, Bound b, string? tail, byte[] body)
    {
        var engine = b.Engine!;
        var parts = (tail ?? "").Split('/');
        if (parts[0] != "instances")
        {
            throw DevFailure.UnknownCall();
        }
        if (parts.Length == 1)
        {
            Allow(method, "POST");
            var data = Parse(body);
            var parameters = data.ValueKind == JsonValueKind.Object && data.TryGetProperty("params", out var p) ? p : (JsonElement?)null;
            if (parameters is { } given && DevUtil.Compact(given).Length > 1 << 20)
            {
                throw new DevFailure(413, "too_large", "params have at most 1 MiB");
            }
            var id = DevUtil.Get(data, "id");
            if (id is { ValueKind: not JsonValueKind.String })
            {
                throw DevFailure.Invalid("id is a string");
            }
            var instance = engine.Create(id?.GetString(), parameters);
            Wake();
            return Json(201, new JsonObject { ["id"] = instance.Id, ["status"] = "queued" });
        }
        var instanceId = DevUtil.PathUnescape(parts[1]) ?? throw DevFailure.Invalid("the instance id is not valid");
        var found = engine.Instance(instanceId) ?? throw new DevFailure(404, "instance_not_found", "no instance " + instanceId);
        if (parts.Length == 2)
        {
            Allow(method, "GET");
            var status = found.Status;
            var output = new JsonObject { ["id"] = instanceId, ["status"] = WireStatus(status) };
            if (status == "complete")
            {
                output["output"] = found.Output is { } o ? JsonNode.Parse(o.GetRawText()) : null;
            }
            if (status == "errored")
            {
                var error = found.Error;
                output["error"] = new JsonObject { ["name"] = "Error", ["message"] = string.IsNullOrEmpty(error) ? "failed" : error };
            }
            return Json(200, output);
        }
        if (parts.Length != 3)
        {
            throw DevFailure.UnknownCall();
        }
        Allow(method, "POST");
        var action = parts[2];
        if (action == "events")
        {
            var data = Parse(body);
            if (DevUtil.Text(data, "type") is not { Length: > 0 and <= 256 } type)
            {
                throw DevFailure.Invalid("type has 1 to 256 characters");
            }
            found.SendEvent(type, data.TryGetProperty("payload", out var payload) ? payload : null);
            Wake();
            return new Reply(204, new Dictionary<string, string>(StringComparer.Ordinal), []);
        }
        switch (action)
        {
            case "pause":
                found.Pause();
                break;
            case "resume":
                found.Resume();
                break;
            case "terminate":
                found.Terminate();
                break;
            case "restart":
                found.Restart();
                break;
            default:
                throw DevFailure.UnknownCall();
        }
        Wake();
        return Json(200, new JsonObject { ["id"] = instanceId, ["status"] = WireStatus(found.Status) });
    }

    /// <summary><c>POST /v1/images/{name}/{info,transform}</c>, low fidelity (ADR-0131 §2).</summary>
    private static Reply Images(string method, string? tail, IReadOnlyDictionary<string, string> headers, byte[] body)
    {
        if (tail is not ("info" or "transform"))
        {
            throw DevFailure.UnknownCall();
        }
        Allow(method, "POST");
        return DevImages.Serve(tail, headers, body);
    }

    private static Reply Sqlite(string method, Bound b, string? tail, IReadOnlyDictionary<string, string> headers, byte[] body)
    {
        if (tail != "query")
        {
            throw DevFailure.UnknownCall();
        }
        Allow(method, "POST");
        if (headers.TryGetValue("x-opngw-session", out var session) && !SqliteDb.ValidSession(session))
        {
            throw DevFailure.Invalid("x-opngw-session is first-primary, first-unconstrained or a bookmark");
        }
        var data = Parse(body);
        IReadOnlyList<JsonElement> statements = DevUtil.Get(data, "batch") is { ValueKind: JsonValueKind.Array } batch
            ? [.. batch.EnumerateArray()]
            : [data];
        if (statements.Count is 0 or > 100)
        {
            throw DevFailure.Invalid("1 to 100 statements");
        }
        foreach (var s in statements)
        {
            if (DevUtil.Text(s, "sql") is not { } sql || string.IsNullOrWhiteSpace(sql))
            {
                throw DevFailure.Invalid("sql is missing");
            }
            if (DevUtil.Get(s, "params") is { ValueKind: not JsonValueKind.Array })
            {
                throw DevFailure.Invalid("params is an array");
            }
        }
        return Json(200, b.Sqlite!.Query(statements));
    }

    private Reply Bucket(string method, Bound b, string? tail, Dictionary<string, string> query, IReadOnlyDictionary<string, string> headers, byte[] body)
    {
        if (tail is "objects" or "versions")
        {
            Allow(method, "GET");
            var limit = Limit(query);
            var prefix = query.GetValueOrDefault("prefix", "");
            var cursor = query.GetValueOrDefault("cursor", "");
            return tail == "objects"
                ? Json(200, _state.BucketList(b.Name, prefix, query.GetValueOrDefault("delimiter", ""), cursor, limit))
                : Json(200, _state.BucketVersions(b.Name, prefix, cursor, limit));
        }
        if (tail is null || !tail.StartsWith("objects/", StringComparison.Ordinal))
        {
            throw DevFailure.UnknownCall();
        }
        var key = DevUtil.PathUnescape(tail["objects/".Length..]) ?? throw DevFailure.Invalid("the key is not valid percent-encoding");
        var size = Encoding.UTF8.GetByteCount(key);
        if (size is 0 or > 1024)
        {
            throw DevFailure.Invalid("a key has 1 to 1024 bytes");
        }
        var version = query.GetValueOrDefault("version_id");
        if (version is not null && (version.Length == 0 || version.Length > 1024))
        {
            throw DevFailure.Invalid("version_id is 1 to 1024 bytes");
        }
        var versioned = b.Config.Versioning;
        switch (method)
        {
            case "GET" or "HEAD":
                {
                    var got = _state.BucketGet(b.Name, key, version, headers.GetValueOrDefault("range"), Conditions.Of(headers), versioned);
                    var o = got.Object;
                    var h = new Dictionary<string, string>(StringComparer.Ordinal)
                    {
                        ["etag"] = "\"" + o.Etag + "\"",
                        ["last-modified"] = DevUtil.HttpDate(o.Uploaded),
                        ["content-length"] = got.Body.Length.ToString(CultureInfo.InvariantCulture),
                        ["accept-ranges"] = "bytes",
                    };
                    foreach (var name in State.HttpMetadata)
                    {
                        if (o.Http.TryGetValue(name, out var v) && v.Length > 0)
                        {
                            h[name] = v;
                        }
                    }
                    foreach (var (k, v) in o.Custom)
                    {
                        h["x-opngw-meta-" + k] = v;
                    }
                    if (got.Versioned)
                    {
                        h["x-opngw-version-id"] = o.VersionId;
                    }
                    var status = 200;
                    if (got.Ranged)
                    {
                        status = 206;
                        h["content-range"] = string.Create(CultureInfo.InvariantCulture, $"bytes {got.Start}-{got.End}/{o.Size}");
                    }
                    return new Reply(status, h, got.Body);
                }
            case "PUT":
                {
                    var http = new Dictionary<string, string>(StringComparer.Ordinal);
                    foreach (var name in State.HttpMetadata)
                    {
                        if (headers.TryGetValue(name, out var v) && v.Length > 0)
                        {
                            http[name] = v;
                        }
                    }
                    var custom = new SortedDictionary<string, string>(StringComparer.Ordinal);
                    var metaSize = 0;
                    foreach (var (name, v) in headers)
                    {
                        if (!name.StartsWith("x-opngw-meta-", StringComparison.Ordinal))
                        {
                            continue;
                        }
                        if (v.Any(c => c > 0x7e || (c < 0x20 && c != '\t')))
                        {
                            throw DevFailure.Invalid("metadata values are ASCII");
                        }
                        var meta = name["x-opngw-meta-".Length..];
                        custom[meta] = v;
                        metaSize += meta.Length + v.Length;
                    }
                    if (metaSize > 2048)
                    {
                        throw new DevFailure(413, "too_large", "custom metadata has at most 2 KiB");
                    }
                    if (body.Length > MaxObject)
                    {
                        throw new DevFailure(413, "too_large", "the dev runtime keeps objects of at most 512 MiB");
                    }
                    var stored = _state.BucketPut(b.Name, key, body, http, custom, Conditions.Of(headers), versioned);
                    var extra = new Dictionary<string, string>(StringComparer.Ordinal);
                    if (stored["version_id"]?.GetValue<string>() is { } id)
                    {
                        extra["x-opngw-version-id"] = id;
                    }
                    return Json(200, stored, extra);
                }
            case "DELETE":
                {
                    var (removed, marker) = _state.BucketDelete(b.Name, key, version, versioned);
                    var h = new Dictionary<string, string>(StringComparer.Ordinal);
                    if (removed is not null)
                    {
                        h["x-opngw-version-id"] = removed;
                    }
                    if (marker)
                    {
                        h["x-opngw-delete-marker"] = "true";
                    }
                    return new Reply(204, h, []);
                }
            default:
                throw DevFailure.MethodNotAllowed("GET, HEAD, PUT, DELETE");
        }
    }

    private static Reply Postgres(string method, Bound b, string? tail, Dictionary<string, string> query)
    {
        if (tail is not null)
        {
            throw DevFailure.UnknownCall();
        }
        Allow(method, "GET");
        var text = b.Config.ConnectionString;
        switch (query.GetValueOrDefault("role", ""))
        {
            case "" or "app":
                break;
            case "owner":
                if (!string.IsNullOrEmpty(b.Config.OwnerConnectionString))
                {
                    text = b.Config.OwnerConnectionString;
                }
                break;
            default:
                throw DevFailure.Invalid("role is app or owner");
        }
        if (string.IsNullOrEmpty(text))
        {
            throw new DevFailure(502, "unavailable", "the binding has no connection string");
        }
        if (!Uri.TryCreate(text, UriKind.Absolute, out var u))
        {
            throw new DevFailure(502, "unavailable", "the connection string is not a URL");
        }
        var user = "";
        var password = "";
        var info = u.UserInfo;
        if (info.Length > 0)
        {
            var colon = info.IndexOf(':', StringComparison.Ordinal);
            user = DevUtil.PathUnescape(colon < 0 ? info : info[..colon]) ?? "";
            password = colon < 0 ? "" : DevUtil.PathUnescape(info[(colon + 1)..]) ?? "";
        }
        return Json(200, new JsonObject
        {
            ["connection_string"] = text,
            ["host"] = u.Host,
            ["port"] = u.Port > 0 ? u.Port : 5432,
            ["database"] = u.AbsolutePath.TrimStart('/'),
            ["user"] = user,
            ["password"] = password,
        });
    }

    private async Task<Reply> ServiceAsync(string method, Bound b, string? tail, string rawQuery, IReadOnlyDictionary<string, string> headers, byte[] body, CancellationToken cancellationToken)
    {
        var target = b.Config.Target;
        if (string.IsNullOrEmpty(target))
        {
            throw new DevFailure(503, "unavailable", "the service binding has no target");
        }
        var url = target.TrimEnd('/') + "/" + tail + (rawQuery.Length == 0 ? "" : "?" + rawQuery);
        if (!Uri.TryCreate(url, new UriCreationOptions { DangerousDisablePathAndQueryCanonicalization = true }, out var uri))
        {
            throw new DevFailure(503, "unavailable", "the target is not a URL: " + url);
        }
        using var request = new HttpRequestMessage(new HttpMethod(method), uri);
        if (body.Length > 0)
        {
            request.Content = new ByteArrayContent(body);
        }
        foreach (var (name, value) in headers)
        {
            if (HopByHop.Contains(name) || name == "x-opngw-caller")
            {
                continue;
            }
            if (!request.Headers.TryAddWithoutValidation(name, value))
            {
                request.Content ??= new ByteArrayContent([]);
                request.Content.Headers.TryAddWithoutValidation(name, value);
            }
        }
        request.Headers.TryAddWithoutValidation("x-opngw-caller", "dev/local");
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken, _closing.Token);
        timeout.CancelAfter(TimeSpan.FromMinutes(5));
        HttpResponseMessage response;
        try
        {
            response = await _http.SendAsync(request, timeout.Token).ConfigureAwait(false);
        }
        catch (Exception error) when (error is HttpRequestException or OperationCanceledException or IOException)
        {
            throw new DevFailure(503, "unavailable", error.Message);
        }
        using (response)
        {
            var back = new Dictionary<string, string>(StringComparer.Ordinal);
            foreach (var (name, values) in response.Headers.NonValidated.Concat(response.Content.Headers.NonValidated))
            {
                var lower = name.ToLowerInvariant();
                if (lower is "connection" or "transfer-encoding" or "content-length" || lower.StartsWith(':'))
                {
                    continue;
                }
                back[lower] = string.Join(", ", values);
            }
            var bytes = await response.Content.ReadAsByteArrayAsync(timeout.Token).ConfigureAwait(false);
            return new Reply((int)response.StatusCode, back, bytes);
        }
    }

    private Reply Kv(string method, Bound b, string? tail, Dictionary<string, string> query, IReadOnlyDictionary<string, string> headers, byte[] body)
    {
        if (tail == "keys")
        {
            Allow(method, "GET");
            return Json(200, _state.KvList(b.Name, query.GetValueOrDefault("prefix", ""), query.GetValueOrDefault("cursor", ""), Limit(query)));
        }
        if (tail is null || !tail.StartsWith("values/", StringComparison.Ordinal))
        {
            throw DevFailure.UnknownCall();
        }
        var key = DevUtil.PathUnescape(tail["values/".Length..]);
        var size = key is null ? 0 : Encoding.UTF8.GetByteCount(key);
        if (key is null || size is 0 or > 512 || key.Contains('\0', StringComparison.Ordinal))
        {
            throw DevFailure.Invalid("a key has 1 to 512 bytes of UTF-8 and no NUL");
        }
        switch (method)
        {
            case "GET":
                {
                    var e = _state.KvGet(b.Name, key);
                    var h = new Dictionary<string, string>(StringComparer.Ordinal) { ["content-type"] = "application/octet-stream" };
                    if (e.Metadata is not null)
                    {
                        h["x-opngw-kv-metadata"] = Uri.EscapeDataString(e.Metadata);
                    }
                    if (e.Expiration is { } expiration)
                    {
                        h["x-opngw-kv-expiration"] = expiration.ToString(CultureInfo.InvariantCulture);
                    }
                    return new Reply(200, h, e.Value);
                }
            case "PUT":
                {
                    var expiration = Seconds(query, "expiration");
                    var ttl = Seconds(query, "expiration_ttl");
                    string? metadata = null;
                    if (headers.TryGetValue("x-opngw-kv-metadata", out var meta) && meta.Length > 0)
                    {
                        metadata = DevUtil.PathUnescape(meta) ?? throw DevFailure.Invalid("x-opngw-kv-metadata is percent-encoded JSON");
                    }
                    if (body.Length > State.KvMaxValue)
                    {
                        throw new DevFailure(413, "too_large", "a value has at most 2 MiB");
                    }
                    _state.KvPut(b.Name, key, body, metadata, expiration, ttl);
                    return new Reply(204, new Dictionary<string, string>(), []);
                }
            case "DELETE":
                _state.KvDelete(b.Name, key);
                return new Reply(204, new Dictionary<string, string>(), []);
            default:
                throw DevFailure.MethodNotAllowed("GET, PUT, DELETE");
        }
    }

    private static long Seconds(Dictionary<string, string> query, string name)
    {
        if (!query.TryGetValue(name, out var text) || text.Length == 0)
        {
            return 0;
        }
        return long.TryParse(text, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var n)
            ? n
            : throw DevFailure.Invalid("expiration and expiration_ttl are seconds");
    }

    private Reply Queue(string method, Bound b, string? tail, byte[] body)
    {
        Allow(method, "POST");
        var data = Parse(body);
        switch (tail ?? "")
        {
            case "messages":
                {
                    IReadOnlyList<JsonElement> messages = DevUtil.Get(data, "messages") is { ValueKind: JsonValueKind.Array } list ? [.. list.EnumerateArray()] : [];
                    var ids = _state.QueueSend(b.Name, messages, b.Queue);
                    Wake();
                    return Json(200, new JsonObject { ["ids"] = new JsonArray([.. ids.Select(id => (JsonNode)id)]) });
                }
            case "pull":
                {
                    var size = DevUtil.OptionalLong(data, "batch_size", "batch_size is 1 to 100");
                    var visibility = DevUtil.OptionalLong(data, "visibility_timeout_ms", "visibility_timeout_ms is at most 12 hours");
                    if (size is < 1 or > 100)
                    {
                        throw DevFailure.Invalid("batch_size is 1 to 100");
                    }
                    if (visibility is < 1 or > 12 * 3600 * 1000L)
                    {
                        throw DevFailure.Invalid("visibility_timeout_ms is at most 12 hours");
                    }
                    var messages = _state.QueuePull(b.Name, (int)(size ?? 10), visibility ?? 30_000, b.Queue);
                    return Json(200, new JsonObject { ["messages"] = new JsonArray([.. messages]) });
                }
            case "ack":
                {
                    var acks = new List<string>();
                    if (DevUtil.Get(data, "acks") is { ValueKind: JsonValueKind.Array } list)
                    {
                        acks.AddRange(list.EnumerateArray().Where(v => v.ValueKind == JsonValueKind.String).Select(v => v.GetString()!));
                    }
                    var retries = new List<LeaseRetry>();
                    if (DevUtil.Get(data, "retries") is { ValueKind: JsonValueKind.Array } retryList)
                    {
                        foreach (var v in retryList.EnumerateArray())
                        {
                            if (DevUtil.Text(v, "lease_id") is { } lease)
                            {
                                var delay = DevUtil.OptionalLong(v, "delay_seconds", "delay_seconds is 0 to 43200");
                                if (delay is < 0 or > State.QueueMaxDelay)
                                {
                                    throw DevFailure.Invalid("delay_seconds is 0 to 43200");
                                }
                                retries.Add(new LeaseRetry(lease, delay));
                            }
                        }
                    }
                    var (acked, retried) = _state.QueueAck(b.Name, acks, retries, b.Queue);
                    return Json(200, new JsonObject { ["acked"] = acked, ["retried"] = retried });
                }
            default:
                throw DevFailure.UnknownCall();
        }
    }
}

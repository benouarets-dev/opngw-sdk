using System.Globalization;
using System.Text.Json;

namespace Opngw.Sdk;

/// <summary>One component of the environment's private network (opngw ADR-0162 §1), as the
/// runner names it in <c>OPNGW_COMPONENTS</c>. The names resolve only inside that network, never
/// from a browser.</summary>
/// <param name="Host">Host name inside the private network, e.g. <c>api</c>.</param>
/// <param name="Port">Port the component listens on.</param>
/// <param name="Protocol"><c>http</c>, <c>http2</c>, <c>grpc</c> or <c>tcp</c>.</param>
/// <param name="Url">Base URL (<c>http://api:8080</c>, <c>https://api:8080</c> with TLS);
/// <c>null</c> for <c>tcp</c>.</param>
/// <param name="Tls">Whether the component serves mTLS (<c>components.&lt;c&gt;.mtls</c>, opngw
/// ADR-0162 §3): call it with <see cref="CallerIdentity.MtlsHttpHandler"/> or
/// <see cref="CallerIdentity.MtlsClientOptions"/>.</param>
public sealed record ComponentInfo(string Host, int Port, string Protocol, string? Url, bool Tls = false)
{
    /// <summary><c>host:port</c>, e.g. the target of a gRPC channel.</summary>
    public string Address => string.Create(CultureInfo.InvariantCulture, $"{Host}:{Port}");
}

/// <summary>Component discovery from <c>OPNGW_COMPONENTS</c> (opngw ADR-0162 §1):
/// <c>{"version": 1, "components": {"&lt;name&gt;": {"host", "port", "protocol", "url", "tls"}}}</c>.</summary>
public static class Components
{
    /// <summary>The variable the runner sets.</summary>
    private const string Variable = "OPNGW_COMPONENTS";

    /// <summary>Parses <c>OPNGW_COMPONENTS</c>. Missing or empty text means no components;
    /// unknown fields are ignored. Throws <see cref="ConfigurationException"/> on malformed JSON
    /// or a version newer than 1.</summary>
    public static IReadOnlyDictionary<string, ComponentInfo> Parse(string? text)
    {
        var parsed = new Dictionary<string, ComponentInfo>(StringComparer.Ordinal);
        if (string.IsNullOrWhiteSpace(text))
        {
            return parsed;
        }
        JsonDocument doc;
        try
        {
            doc = JsonDocument.Parse(text);
        }
        catch (JsonException)
        {
            throw Invalid("not valid JSON");
        }
        using (doc)
        {
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object)
            {
                throw Invalid("must be a JSON object");
            }
            if (root.TryGetProperty("version", out var version) && version.ValueKind != JsonValueKind.Null)
            {
                if (version.ValueKind != JsonValueKind.Number || !version.TryGetInt64(out var v))
                {
                    throw Invalid("version must be an integer");
                }
                if (v > 1)
                {
                    throw Invalid(string.Create(CultureInfo.InvariantCulture, $"version {v} is newer than this SDK understands (1)"));
                }
            }
            if (!root.TryGetProperty("components", out var entries) || entries.ValueKind == JsonValueKind.Null)
            {
                return parsed;
            }
            if (entries.ValueKind != JsonValueKind.Object)
            {
                throw Invalid("components must be a JSON object");
            }
            foreach (var entry in entries.EnumerateObject())
            {
                parsed[entry.Name] = Entry(entry.Name, entry.Value);
            }
            return parsed;
        }
    }

    /// <summary>The components the runner names in <c>OPNGW_COMPONENTS</c>; none where it is
    /// unset.</summary>
    public static IReadOnlyDictionary<string, ComponentInfo> FromEnvironment() =>
        Parse(Environment.GetEnvironmentVariable(Variable));

    /// <summary>The component of that name from <c>OPNGW_COMPONENTS</c>. Throws
    /// <see cref="ConfigurationException"/> (code <c>component_not_found</c>) if it is
    /// unknown.</summary>
    public static ComponentInfo Get(string name)
    {
        ArgumentNullException.ThrowIfNull(name);
        var all = FromEnvironment();
        if (all.TryGetValue(name, out var found))
        {
            return found;
        }
        var hint = all.Count == 0
            ? $"{Variable} is not set"
            : "components: " + string.Join(", ", all.Keys.Order(StringComparer.Ordinal));
        throw new ConfigurationException($"{Variable}: no component {name} ({hint})", "component_not_found");
    }

    private static ConfigurationException Invalid(string message) => new($"{Variable}: {message}", "invalid");

    private static ComponentInfo Entry(string name, JsonElement value)
    {
        if (value.ValueKind != JsonValueKind.Object)
        {
            throw Invalid($"component {name} is not an object");
        }
        var host = value.TryGetProperty("host", out var h) && h.ValueKind == JsonValueKind.String ? h.GetString() : null;
        if (string.IsNullOrEmpty(host))
        {
            throw Invalid($"component {name} has no host");
        }
        if (!value.TryGetProperty("port", out var p) || p.ValueKind != JsonValueKind.Number ||
            !p.TryGetInt32(out var port) || port < 1 || port > 65535)
        {
            throw Invalid($"component {name} has no valid port");
        }
        var protocol = value.TryGetProperty("protocol", out var pr) && pr.ValueKind == JsonValueKind.String ? pr.GetString() : null;
        if (string.IsNullOrEmpty(protocol))
        {
            throw Invalid($"component {name} has no protocol");
        }
        string? url = null;
        if (value.TryGetProperty("url", out var u) && u.ValueKind != JsonValueKind.Null)
        {
            if (u.ValueKind != JsonValueKind.String)
            {
                throw Invalid($"component {name} has a url that is not a string");
            }
            url = u.GetString();
        }
        var tls = false;
        if (value.TryGetProperty("tls", out var t) && t.ValueKind != JsonValueKind.Null)
        {
            if (t.ValueKind is not (JsonValueKind.True or JsonValueKind.False))
            {
                throw Invalid($"component {name} has a tls that is not a boolean");
            }
            tls = t.GetBoolean();
        }
        return new ComponentInfo(host, port, protocol, string.IsNullOrEmpty(url) ? null : url, tls);
    }
}

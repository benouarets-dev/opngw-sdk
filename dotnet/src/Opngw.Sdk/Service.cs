using System.Collections.Frozen;

namespace Opngw.Sdk;

/// <summary>A service binding (kind <c>service</c>), like a Workers service binding (opngw
/// ADR-0087): an HTTP request to another application's component of the same tenant, without a
/// public route. It goes through the bindings proxy (<c>ANY /v1/service/{name}/{path}</c>) to a
/// ready instance of the target, which sees <c>host: &lt;component&gt;</c> and
/// <c>x-opngw-caller: &lt;application id&gt;/&lt;environment&gt;</c>. Thread-safe.
/// <code>
/// var payments = env.Service("payments");
/// using var response = await payments.SendAsync(new HttpRequestMessage(HttpMethod.Post, "http://payments/charges")
/// {
///     Content = JsonContent.Create(new { amount = 7 }),
/// });
/// // or: using var client = payments.CreateClient(); await client.GetStringAsync("/status");
/// </code></summary>
public sealed class Service
{
    /// <summary>Codes only the proxy answers on a service call; every other answer is the target's.</summary>
    private static readonly FrozenSet<string> Failures = new[]
    {
        "binding_not_found", "wrong_kind", "unknown_call", "invalid", "unavailable", "timeout",
    }.ToFrozenSet(StringComparer.Ordinal);

    private readonly Env _env;
    private readonly string? _override;
    private readonly string? _target;

    internal Service(Env env, string name, BindingConfig config)
    {
        _env = env;
        Name = name;
        _override = config.Url;
        if (config.Target is { } target)
        {
            if (!Uri.TryCreate(target, UriKind.Absolute, out var uri) || (uri.Scheme != Uri.UriSchemeHttp && uri.Scheme != Uri.UriSchemeHttps) || uri.Host.Length == 0)
            {
                throw new ConfigurationException("the service binding's target is not an absolute URL", "invalid", 0, name);
            }
            _target = target.TrimEnd('/');
        }
    }

    /// <summary>The binding's name.</summary>
    public string Name { get; }

    /// <summary>Sends a request to the bound component and returns its answer with a streamed
    /// body (dispose it). Only the path and query of the request's URI count
    /// (<c>http://payments/charges</c> is the usual form; a relative <c>/charges</c> works too);
    /// method, headers and content pass on as they are, redirects are not followed. The
    /// target's answers, error statuses included, come back as they are; failures of the binding
    /// itself throw <see cref="BindingNotFoundException"/>, <see cref="WrongKindException"/>, or
    /// <see cref="UnavailableException"/> when no instance of the target became ready within 30 s
    /// or the proxy was not reached. The request is not disposed.</summary>
    public async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(request);
        var pathAndQuery = PathAndQuery(request.RequestUri);
        var url = _target is not null
            ? _target + pathAndQuery
            : $"{_env.BaseUrl(Name, _override)}/v1/service/{Uri.EscapeDataString(Name)}{pathAndQuery}";
        if (!Uri.TryCreate(url, Transport.RawPath, out var uri))
        {
            throw ErrorMap.Invalid(Name, "the request's path is not valid in a URL");
        }
        using var forward = new HttpRequestMessage(request.Method, uri)
        {
            Version = request.Version,
            VersionPolicy = request.VersionPolicy,
            Content = request.Content,
        };
        foreach (var (name, values) in request.Headers.NonValidated)
        {
            if (!name.Equals("Host", StringComparison.OrdinalIgnoreCase))
            {
                forward.Headers.TryAddWithoutValidation(name, values);
            }
        }
        HttpResponseMessage response;
        try
        {
            response = await _env.Transport.Client.SendAsync(forward, HttpCompletionOption.ResponseHeadersRead, cancellationToken).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception error) when (error is HttpRequestException or OperationCanceledException or IOException)
        {
            throw Transport.NetworkError(Name, error);
        }
        finally
        {
            // The caller's content stays the caller's.
            forward.Content = null;
        }
        if (_target is null && Transport.Header(response, Transport.ErrorHeader) is { } code && Failures.Contains(code))
        {
            throw await Transport.ErrorAsync(response, new RpcCall(request.Method, url, Name), cancellationToken).ConfigureAwait(false);
        }
        response.RequestMessage = request;
        return response;
    }

    /// <summary>A request to the bound component: <see cref="SendAsync"/> with
    /// <paramref name="method"/> (default GET) and <paramref name="content"/>.</summary>
    public async Task<HttpResponseMessage> FetchAsync(string url, HttpMethod? method = null, HttpContent? content = null, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(url);
        using var request = new HttpRequestMessage(method ?? HttpMethod.Get, new Uri(url, UriKind.RelativeOrAbsolute)) { Content = content };
        try
        {
            return await SendAsync(request, cancellationToken).ConfigureAwait(false);
        }
        finally
        {
            request.Content = null;
        }
    }

    /// <summary>An <see cref="HttpMessageHandler"/> that sends every request through this
    /// binding, for an <see cref="HttpClient"/> or a typed client of your own.</summary>
    public HttpMessageHandler CreateHandler() => new ServiceHandler(this);

    /// <summary>An <see cref="HttpClient"/> whose requests go through this binding, with the base
    /// address <c>http://&lt;name&gt;/</c> (relative URIs work). Dispose it when done; the
    /// binding's connections stay the environment's.</summary>
    public HttpClient CreateClient() => new(CreateHandler(), disposeHandler: true)
    {
        BaseAddress = new Uri("http://" + (Uri.CheckHostName(Name) == UriHostNameType.Dns ? Name : "service") + "/"),
    };

    /// <summary>The path and query of a request's URI as it goes out (<c>/</c> without one).</summary>
    internal static string PathAndQuery(Uri? uri)
    {
        if (uri is null)
        {
            return "/";
        }
        string text;
        // On Unix "/charges" parses as an absolute file URI; HttpClient treats it as relative too.
        if (uri.IsAbsoluteUri && !(uri.IsFile && uri.OriginalString.StartsWith('/')))
        {
            text = uri.GetComponents(UriComponents.PathAndQuery, UriFormat.UriEscaped);
        }
        else
        {
            text = uri.OriginalString;
            var fragment = text.IndexOf('#', StringComparison.Ordinal);
            if (fragment >= 0)
            {
                text = text[..fragment];
            }
        }
        return text.StartsWith('/') ? text : "/" + text;
    }

    /// <inheritdoc/>
    public override string ToString() => $"Service({Name})";

    private sealed class ServiceHandler(Service service) : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
            service.SendAsync(request, cancellationToken);
    }
}

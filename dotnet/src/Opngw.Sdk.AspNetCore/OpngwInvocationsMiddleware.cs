using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;

namespace Opngw.Sdk.AspNetCore;

/// <summary>Middleware that answers opngw's invocations (cron fires, queue batches, received mail,
/// workflow calls, and the object protocol when <see cref="Invocations.Objects"/> is set) and
/// passes every other request on. Add it with
/// <see cref="OpngwApplicationBuilderExtensions.UseOpngwInvocations"/>.</summary>
public sealed class OpngwInvocationsMiddleware
{
    private readonly RequestDelegate _next;
    private readonly Invocations _invocations;

    /// <summary>The middleware in front of <paramref name="next"/>.</summary>
    public OpngwInvocationsMiddleware(RequestDelegate next, Invocations invocations)
    {
        ArgumentNullException.ThrowIfNull(next);
        ArgumentNullException.ThrowIfNull(invocations);
        _next = next;
        _invocations = invocations;
    }

    /// <summary>Answers an invocation, or passes the request on.</summary>
    public async Task InvokeAsync(HttpContext context)
    {
        ArgumentNullException.ThrowIfNull(context);
        var request = context.Request;
        var path = request.Path.Value ?? "";
        var authorization = request.Headers.Authorization.ToString();
        var objectCall = _invocations.IsObjectCall(path, authorization);
        if (!objectCall && !Invocations.IsInvocation(request.Method, path))
        {
            await _next(context).ConfigureAwait(false);
            return;
        }
        var aborted = context.RequestAborted;
        // An invocation's body is read up to one byte past the limit (the answer is 413 then).
        var body = await ReadAsync(request.Body, objectCall ? long.MaxValue : Invocations.MaxInvocationBody + 1L, aborted).ConfigureAwait(false);
        var headers = new List<KeyValuePair<string, string>>(request.Headers.Count);
        foreach (var (name, values) in request.Headers)
        {
            headers.Add(new(name, values.ToString()));
        }
        var target = objectCall && request.QueryString.HasValue ? path + request.QueryString.Value : path;
        var answer = await _invocations.HandleAsync(new InvocationRequest(request.Method, target, headers, body), aborted).ConfigureAwait(false);
        if (answer is null)
        {
            await _next(context).ConfigureAwait(false);
            return;
        }
        var response = context.Response;
        response.StatusCode = answer.Status;
        foreach (var (name, value) in answer.Headers)
        {
            response.Headers.Append(name, value);
        }
        response.ContentLength = answer.Body.Length;
        await response.Body.WriteAsync(answer.Body, aborted).ConfigureAwait(false);
    }

    private static async Task<ReadOnlyMemory<byte>> ReadAsync(Stream body, long limit, CancellationToken cancellationToken)
    {
        using var buffer = new MemoryStream();
        var chunk = new byte[16 << 10];
        while (buffer.Length < limit)
        {
            var want = (int)Math.Min(chunk.Length, limit - buffer.Length);
            var n = await body.ReadAsync(chunk.AsMemory(0, want), cancellationToken).ConfigureAwait(false);
            if (n == 0)
            {
                break;
            }
            buffer.Write(chunk, 0, n);
        }
        return buffer.ToArray();
    }
}

/// <summary>Puts opngw's invocations in front of an ASP.NET Core application.</summary>
public static class OpngwApplicationBuilderExtensions
{
    /// <summary>Answers opngw's invocations with <paramref name="invocations"/> and passes every
    /// other request to the rest of the pipeline; add it early (before authentication: the
    /// invocations carry their own token).
    /// <code>
    /// var app = WebApplication.CreateBuilder(args).Build();
    /// app.UseOpngwInvocations(new Invocations
    /// {
    ///     Scheduled = (controller, ct) =&gt; CleanUpAsync(ct),
    ///     Workflow = new Checkout(env),
    /// });
    /// app.MapGet("/", () =&gt; "hello");
    /// app.Run();
    /// </code></summary>
    public static IApplicationBuilder UseOpngwInvocations(this IApplicationBuilder app, Invocations invocations)
    {
        ArgumentNullException.ThrowIfNull(app);
        ArgumentNullException.ThrowIfNull(invocations);
        return app.UseMiddleware<OpngwInvocationsMiddleware>(invocations);
    }
}

/// <summary>The identity header of a request.</summary>
public static class OpngwHttpRequestExtensions
{
    /// <summary>Verifies the request's <c>X-Opngw-Identity</c> header
    /// (<see cref="Identity.VerifyAsync"/>); throws <see cref="IdentityException"/>.
    /// <code>
    /// app.MapGet("/me", async (HttpRequest request) =&gt;
    ///     (await request.IdentityOfAsync(new VerifyIdentityOptions { Keys = keys, Audience = audience })).Subject);
    /// </code></summary>
    public static Task<Identity> IdentityOfAsync(this HttpRequest request, VerifyIdentityOptions options, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(request);
        ArgumentNullException.ThrowIfNull(options);
        return Identity.VerifyAsync(request.Headers[Identity.Header].ToString(), options, cancellationToken);
    }
}

using System.Text.RegularExpressions;

namespace Opngw.Sdk;

// Errors of every binding call (opngw ADR-0083, ADR-0090, ADR-0091; docs/contract.md "Errors").
// Every error is an OpngwException with Code, Status (0 before or without an answer) and Binding;
// its class is its category, as Python's classes and Go's errors.Is sentinels:
// `catch (ObjectNotFoundException)` matches `404 object_not_found`. Names follow Python's with the
// suffix Exception; where that name already exists in the namespaces every .NET project imports
// (System.TimeoutException, System.Collections.Generic.KeyNotFoundException) or in
// Microsoft.Data.Sqlite (SqliteException), the type carries the prefix Opngw.

/// <summary>An error of a binding call; its subclass is the category.</summary>
public class OpngwException : Exception
{
    /// <summary>An error with a code (<c>error</c> when none is known).</summary>
    public OpngwException(string message, string code = "error", int status = 0, string? binding = null, Exception? innerException = null)
        : base(Format(message, code, binding), innerException)
    {
        Code = code;
        Detail = message;
        Status = status;
        Binding = binding;
    }

    /// <summary>The RPC error code (<c>binding_not_found</c>, <c>sql</c>, …).</summary>
    public string Code { get; }

    /// <summary>The message of the answer (or of the SDK) without the binding and code.</summary>
    public string Detail { get; }

    /// <summary>The HTTP status of the answer; 0 before or without an answer.</summary>
    public int Status { get; }

    /// <summary>The binding the call was for, when it was for one.</summary>
    public string? Binding { get; }

    private static string Format(string message, string code, string? binding)
    {
        var text = string.IsNullOrEmpty(message) ? code : message;
        return string.IsNullOrEmpty(binding)
            ? $"opngw: {text} ({code})"
            : $"opngw: binding {binding}: {text} ({code})";
    }
}

/// <summary>Something the call names does not exist (the 404 codes).</summary>
public class NotFoundException(string message, string code = "not_found", int status = 0, string? binding = null)
    : OpngwException(message, code, status, binding);

/// <summary>The environment has no binding of that name (<c>404 binding_not_found</c>).</summary>
public sealed class BindingNotFoundException(string message, string code = "binding_not_found", int status = 0, string? binding = null)
    : NotFoundException(message, code, status, binding);

/// <summary>A bucket object does not exist (<c>404 object_not_found</c>).</summary>
public sealed class ObjectNotFoundException(string message, string code = "object_not_found", int status = 0, string? binding = null)
    : NotFoundException(message, code, status, binding);

/// <summary>A KV key does not exist or expired (<c>404 key_not_found</c>); Python's
/// <c>KeyNotFoundError</c>.</summary>
public sealed class OpngwKeyNotFoundException(string message, string code = "key_not_found", int status = 0, string? binding = null)
    : NotFoundException(message, code, status, binding);

/// <summary>A workflow instance does not exist (<c>404 instance_not_found</c>).</summary>
public sealed class InstanceNotFoundException(string message, string code = "instance_not_found", int status = 0, string? binding = null)
    : NotFoundException(message, code, status, binding);

/// <summary>No live deployment has the bound workflow (<c>404 workflow_not_found</c>).</summary>
public sealed class WorkflowNotFoundException(string message, string code = "workflow_not_found", int status = 0, string? binding = null)
    : NotFoundException(message, code, status, binding);

/// <summary>A message sent through an email binding does not exist (<c>404 message_not_found</c>).</summary>
public sealed class MessageNotFoundException(string message, string code = "message_not_found", int status = 0, string? binding = null)
    : NotFoundException(message, code, status, binding);

/// <summary>The email binding's policy or the sending setup refused the message: <c>403
/// from_not_allowed</c>, <c>destination_not_allowed</c>, <c>422 domain_not_verified</c>,
/// <c>recipient_suppressed</c>; <see cref="OpngwException.Code"/> says which.</summary>
public sealed class RejectedException(string message, string code = "rejected", int status = 0, string? binding = null)
    : OpngwException(message, code, status, binding);

/// <summary>Too many calls (<c>429 rate_limited</c>), a full send queue (<c>429 queue_full</c>) or
/// too many browser sessions (<c>too_many_sessions</c>).</summary>
public sealed class RateLimitedException(string message, string code = "rate_limited", int status = 0, string? binding = null)
    : OpngwException(message, code, status, binding)
{
    /// <summary>The answer's <c>Retry-After</c>, when it had one.</summary>
    public TimeSpan? RetryAfter { get; internal set; }
}

/// <summary>The email service refused a message sent through an email binding (opngw ADR-0117
/// §3), like the errors of Cloudflare's <c>send_email</c> binding: the code is one of Cloudflare's
/// <c>E_*</c> codes (<c>E_VALIDATION_ERROR</c>, <c>E_RATE_LIMIT_EXCEEDED</c>, …).</summary>
public sealed class EmailSendException(string message, string code, int status = 0, string? binding = null)
    : OpngwException(message, code, status, binding)
{
    /// <summary>The answer's <c>Retry-After</c>, when it had one.</summary>
    public TimeSpan? RetryAfter { get; internal set; }
}

/// <summary>The proxy does not know the call (<c>404 unknown_call</c>): an SDK newer than the proxy.</summary>
public sealed class UnknownCallException(string message, string code = "unknown_call", int status = 0, string? binding = null)
    : OpngwException(message, code, status, binding);

/// <summary>The path exists, the method does not (<c>405 method_not_allowed</c>).</summary>
public sealed class MethodNotAllowedException(string message, string code = "method_not_allowed", int status = 0, string? binding = null)
    : OpngwException(message, code, status, binding)
{
    /// <summary>The answer's <c>Allow</c> header, when it had one.</summary>
    public string? Allow { get; internal set; }
}

/// <summary>The binding has another kind (<c>409 wrong_kind</c>).</summary>
public sealed class WrongKindException(string message, string code = "wrong_kind", int status = 0, string? binding = null)
    : OpngwException(message, code, status, binding);

/// <summary>The request was refused (<c>400 invalid</c>), or the SDK refused it before sending.</summary>
public sealed class InvalidRequestException(string message, string code = "invalid", int status = 0, string? binding = null)
    : OpngwException(message, code, status, binding);

/// <summary>An instance with that id exists already (<c>409 instance_exists</c>).</summary>
public sealed class InstanceExistsException(string message, string code = "instance_exists", int status = 0, string? binding = null)
    : OpngwException(message, code, status, binding);

/// <summary>Pause, resume or an event after the instance ended (<c>409 instance_finished</c>).</summary>
public sealed class InstanceFinishedException(string message, string code = "instance_finished", int status = 0, string? binding = null)
    : OpngwException(message, code, status, binding);

/// <summary>A call of the workflow engine holds the instance; try again later (<c>409 busy</c>).</summary>
public sealed class BusyException(string message, string code = "busy", int status = 0, string? binding = null)
    : OpngwException(message, code, status, binding);

/// <summary>A condition (<c>if-match</c>, uploaded before) did not hold (<c>412 precondition_failed</c>).</summary>
public sealed class PreconditionFailedException(string message, string code = "precondition_failed", int status = 0, string? binding = null)
    : OpngwException(message, code, status, binding);

/// <summary>A condition (<c>if-none-match</c>, uploaded after) did not hold (<c>304</c>).</summary>
public sealed class NotModifiedException(string message, string code = "not_modified", int status = 0, string? binding = null)
    : OpngwException(message, code, status, binding);

/// <summary>The range lies outside the object (<c>416 range_not_satisfiable</c>).</summary>
public sealed class RangeNotSatisfiableException(string message, string code = "range_not_satisfiable", int status = 0, string? binding = null)
    : OpngwException(message, code, status, binding)
{
    /// <summary>The object's size from the answer's <c>Content-Range</c>, when it had one.</summary>
    public long? Size { get; internal set; }
}

/// <summary>A body, value or result over a limit (<c>413 too_large</c>).</summary>
public sealed class TooLargeException(string message, string code = "too_large", int status = 0, string? binding = null)
    : OpngwException(message, code, status, binding);

/// <summary>A KV namespace's or queue's database reached its size limit (<c>507 full</c>).</summary>
public sealed class FullException(string message, string code = "full", int status = 0, string? binding = null)
    : OpngwException(message, code, status, binding);

/// <summary>The data service or the bindings proxy was not reached (<c>502 unavailable</c>, network).</summary>
public sealed class UnavailableException(string message, string code = "unavailable", int status = 0, string? binding = null, Exception? innerException = null)
    : OpngwException(message, code, status, binding, innerException);

/// <summary>The call took too long (<c>504 timeout</c>, <c>408 timeout</c>, the client's timeout);
/// Python's <c>TimeoutError</c>. A canceled <see cref="CancellationToken"/> is not a timeout: it
/// surfaces as <see cref="OperationCanceledException"/>.</summary>
public sealed class OpngwTimeoutException(string message, string code = "timeout", int status = 0, string? binding = null, Exception? innerException = null)
    : OpngwException(message, code, status, binding, innerException);

/// <summary>An error of the SQLite query API, passed on by the proxy (<c>400 sql</c>, <c>denied</c>,
/// …); Python's <c>SQLiteError</c>.</summary>
public sealed class OpngwSqliteException(string message, string code = "sql", int status = 0, string? binding = null)
    : OpngwException(message, code, status, binding);

/// <summary>Something this environment cannot do: a value Durable Object RPC and storage cannot
/// carry (<c>unsupported_value</c>, opngw ADR-0121 §4), a Durable Object used from a container
/// (<c>unsupported_in_containers</c>), a call the dev runtime does not serve.</summary>
public sealed class UnsupportedException(string message, string code = "unsupported", int status = 0, string? binding = null)
    : OpngwException(message, code, status, binding);

/// <summary>The environment's configuration is missing or invalid (no <c>OPNGW_BINDINGS_URL</c>,
/// an <c>OPNGW_BINDINGS</c> that is not JSON, …).</summary>
public sealed class ConfigurationException(string message, string code = "not_configured", int status = 0, string? binding = null)
    : OpngwException(message, code, status, binding);

/// <summary>An exception a Durable Object's method raised (opngw ADR-0121 §6): the remote
/// <see cref="Name"/> (<c>Error</c>, <c>TypeError</c>, a class of the application, …) and its
/// message. It is also what an error value decodes to; a method that throws one sends that
/// name.</summary>
public class ObjectException(string name, string message)
    : Exception(string.IsNullOrEmpty(name) ? message : $"{name}: {message}")
{
    /// <summary>The remote error's name.</summary>
    public string Name { get; } = name;

    /// <summary>The remote error's message.</summary>
    public string Detail { get; } = message;
}

/// <summary>The error mapping of the bindings RPC (docs/contract.md "Errors").</summary>
internal static partial class ErrorMap
{
    [GeneratedRegex("^E_[A-Z0-9_]+$")]
    private static partial Regex EmailCode();

    /// <summary>Whether a code is one of the email service's codes (opngw ADR-0117 §3).</summary>
    internal static bool IsEmailCode(string code) => EmailCode().IsMatch(code);

    /// <summary>The exception of an RPC error code. On a SQLite call every code without a category
    /// of its own is a SQLite error (a SQLite "busy" or "full" stays one).</summary>
    internal static OpngwException Create(string code, string message, int status, string? binding, bool sqlite = false)
    {
        if (IsEmailCode(code))
        {
            return new EmailSendException(message, code, status, binding);
        }
        switch (code)
        {
            case "binding_not_found": return new BindingNotFoundException(message, code, status, binding);
            case "object_not_found": return new ObjectNotFoundException(message, code, status, binding);
            case "key_not_found": return new OpngwKeyNotFoundException(message, code, status, binding);
            case "wrong_kind": return new WrongKindException(message, code, status, binding);
            case "invalid": return new InvalidRequestException(message, code, status, binding);
            case "precondition_failed": return new PreconditionFailedException(message, code, status, binding);
            case "not_modified": return new NotModifiedException(message, code, status, binding);
            case "range_not_satisfiable": return new RangeNotSatisfiableException(message, code, status, binding);
            case "too_large": return new TooLargeException(message, code, status, binding);
            case "unavailable" or "overloaded": return new UnavailableException(message, code, status, binding);
            case "unsupported_value": return new UnsupportedException(message, code, status, binding);
            case "timeout": return new OpngwTimeoutException(message, code, status, binding);
            case "unknown_call": return new UnknownCallException(message, code, status, binding);
            case "method_not_allowed": return new MethodNotAllowedException(message, code, status, binding);
        }
        if (sqlite)
        {
            return new OpngwSqliteException(message, code, status, binding);
        }
        return code switch
        {
            "full" => new FullException(message, code, status, binding),
            "instance_not_found" => new InstanceNotFoundException(message, code, status, binding),
            "workflow_not_found" => new WorkflowNotFoundException(message, code, status, binding),
            "instance_exists" => new InstanceExistsException(message, code, status, binding),
            "instance_finished" => new InstanceFinishedException(message, code, status, binding),
            "busy" => new BusyException(message, code, status, binding),
            "message_not_found" => new MessageNotFoundException(message, code, status, binding),
            "from_not_allowed" or "destination_not_allowed" or "domain_not_verified" or "recipient_suppressed"
                => new RejectedException(message, code, status, binding),
            "rate_limited" or "queue_full" or "too_many_sessions" => new RateLimitedException(message, code, status, binding),
            _ => new OpngwException(message, code, status, binding),
        };
    }

    /// <summary>An <c>invalid</c> error the SDK raises before a call.</summary>
    internal static InvalidRequestException Invalid(string? binding, string message) => new(message, "invalid", 0, binding);

    /// <summary>A <c>too_large</c> error the SDK raises before a call.</summary>
    internal static TooLargeException TooLarge(string? binding, string message) => new(message, "too_large", 0, binding);
}

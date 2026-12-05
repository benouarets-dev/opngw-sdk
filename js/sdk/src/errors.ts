/** Base class of every error the SDK throws for a binding call. */
export class OpngwError extends Error {
  override readonly name: string = "OpngwError"
  /** Machine-readable code: the RPC error code (`invalid`, `not_found`, …) or one of the SDK's. */
  readonly code: string
  /** HTTP status of the RPC response, `0` for errors raised before or without a request. */
  readonly status: number

  constructor(code: string, message: string, status = 0, options?: ErrorOptions) {
    super(message, options)
    this.code = code
    this.status = status
  }
}

/** The environment has no binding of that name (raised by the SDK or answered `404` by the proxy). */
export class BindingNotFoundError extends OpngwError {
  override readonly name = "BindingNotFoundError"
}

/** The binding exists but has another kind (`409 wrong_kind`, or a kind mismatch in the SDK). */
export class WrongKindError extends OpngwError {
  override readonly name = "WrongKindError"
}

/** The request was refused as invalid (`400 invalid`). */
export class InvalidRequestError extends OpngwError {
  override readonly name = "InvalidRequestError"
}

/** An object (bucket) or resource that does not exist. */
export class NotFoundError extends OpngwError {
  override readonly name: string = "NotFoundError"
}

/**
 * A bucket object that does not exist (`404 object_not_found`). `get` and `head` answer `null`
 * instead, like R2; the class is for callers of the lower layers and for `instanceof` checks.
 */
export class ObjectNotFoundError extends NotFoundError {
  override readonly name = "ObjectNotFoundError"
}

/** A workflow instance that does not exist (`404 instance_not_found`, opngw ADR-0091). */
export class InstanceNotFoundError extends NotFoundError {
  override readonly name = "InstanceNotFoundError"
}

/**
 * No live deployment of the environment has the bound workflow (`404 workflow_not_found`,
 * opngw ADR-0091).
 */
export class WorkflowNotFoundError extends NotFoundError {
  override readonly name = "WorkflowNotFoundError"
}

/** A message of an email binding that does not exist (`404 message_not_found`, opngw ADR-0108). */
export class MessageNotFoundError extends NotFoundError {
  override readonly name = "MessageNotFoundError"
}

/**
 * The message was refused by the binding's policy or the sending setup (opngw ADR-0108):
 * `from_not_allowed`, `destination_not_allowed` (403), `domain_not_verified`,
 * `recipient_suppressed` (422); `code` says which.
 */
export class RejectedError extends OpngwError {
  override readonly name = "RejectedError"
}

/**
 * Too many messages for now (`429 rate_limited` or `queue_full`, opngw ADR-0108); `retryAfter`
 * is the answer's `Retry-After` in seconds, when it carried one.
 */
export class RateLimitedError extends OpngwError {
  override readonly name = "RateLimitedError"
  readonly retryAfter: number | undefined

  constructor(
    code: string,
    message: string,
    status = 0,
    options?: ErrorOptions & { retryAfter?: number },
  ) {
    super(code, message, status, options)
    this.retryAfter = options?.retryAfter
  }
}

/**
 * The email service refused a message sent through an email binding (opngw ADR-0117 §3), like
 * the errors of Cloudflare's `send_email` binding: `code` is one of Cloudflare's `E_*` codes
 * (`E_VALIDATION_ERROR`, `E_TOO_MANY_RECIPIENTS`, `E_SENDER_NOT_VERIFIED`,
 * `E_RATE_LIMIT_EXCEEDED`, `E_HEADER_NOT_ALLOWED`, …); `retryAfter` is the answer's
 * `Retry-After` in seconds, when it carried one.
 */
export class EmailSendError extends OpngwError {
  override readonly name = "EmailSendError"
  readonly retryAfter: number | undefined

  constructor(
    code: string,
    message: string,
    status = 0,
    options?: ErrorOptions & { retryAfter?: number },
  ) {
    super(code, message, status, options)
    this.retryAfter = options?.retryAfter
  }
}

/** An instance with that id exists already (`409 instance_exists`, opngw ADR-0091). */
export class InstanceExistsError extends OpngwError {
  override readonly name = "InstanceExistsError"
}

/**
 * The instance has ended: pause, resume or an event after the end (`409 instance_finished`,
 * opngw ADR-0091).
 */
export class InstanceFinishedError extends OpngwError {
  override readonly name = "InstanceFinishedError"
}

/** A call of the engine holds the instance; restart it later (`409 busy`, opngw ADR-0091). */
export class InstanceBusyError extends OpngwError {
  override readonly name = "InstanceBusyError"
}

/** A path the RPC does not know (`404 unknown_call`): a proxy older than this SDK. */
export class UnknownCallError extends OpngwError {
  override readonly name = "UnknownCallError"
}

/** A method the call does not take (`405 method_not_allowed`); `allow` lists the methods. */
export class MethodNotAllowedError extends OpngwError {
  override readonly name = "MethodNotAllowedError"
  /** The `allow` header of the answer, if any. */
  readonly allow: string | undefined

  constructor(
    code: string,
    message: string,
    status = 0,
    options?: ErrorOptions & { allow?: string },
  ) {
    super(code, message, status, options)
    this.allow = options?.allow
  }
}

/**
 * An `if-match` condition did not hold (`412 precondition_failed`). `get` with `onlyIf` answers
 * the object without a body instead, like R2.
 */
export class PreconditionFailedError extends OpngwError {
  override readonly name = "PreconditionFailedError"
}

/**
 * An `if-none-match` condition did not hold (`304`). `get` with `onlyIf` answers the object
 * without a body instead, like R2.
 */
export class NotModifiedError extends OpngwError {
  override readonly name = "NotModifiedError"
}

/**
 * The requested range lies outside the object (`416 range_not_satisfiable`); `size` is the
 * object's size from `content-range: bytes *\/<size>`, when the answer carried it.
 */
export class RangeNotSatisfiableError extends OpngwError {
  override readonly name = "RangeNotSatisfiableError"
  readonly size: number | undefined

  constructor(
    code: string,
    message: string,
    status = 0,
    options?: ErrorOptions & { size?: number },
  ) {
    super(code, message, status, options)
    this.size = options?.size
  }
}

/** A body, value or result over a limit (`413 too_large`). */
export class TooLargeError extends OpngwError {
  override readonly name = "TooLargeError"
}

/** `507 full`: the KV namespace's or queue's database reached its size limit (ADR-0090). */
export class FullError extends OpngwError {
  override readonly name = "FullError"
}

/** The service behind the binding was not reached (`502 unavailable`), or the network failed. */
export class UnavailableError extends OpngwError {
  override readonly name = "UnavailableError"
}

/** The call took too long (`504 timeout`, or `408 timeout` from the SQLite query API). */
export class TimeoutError extends OpngwError {
  override readonly name = "TimeoutError"
}

/**
 * An error of the SQLite query API (ADR-0064) that passed through the proxy: SQL errors, refused
 * statements (`denied`), a full database (`full`), …
 */
export class SqliteError extends OpngwError {
  override readonly name = "SqliteError"
}

/** A binding of a kind this version of the SDK cannot use, or a configuration error. */
export class ConfigurationError extends OpngwError {
  override readonly name = "ConfigurationError"
}

/**
 * A value Durable Object RPC and storage cannot carry (`unsupported_value`, opngw ADR-0121 §4):
 * functions, symbols, stubs, streams, instances of classes; refused by the SDK or the proxy.
 */
export class UnsupportedError extends OpngwError {
  override readonly name = "UnsupportedError"
}

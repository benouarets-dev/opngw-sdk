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

/** An object (bucket) or resource that does not exist (`404 not_found`). */
export class NotFoundError extends OpngwError {
  override readonly name = "NotFoundError"
}

/** A body, value or result over a limit (`413 too_large`). */
export class TooLargeError extends OpngwError {
  override readonly name = "TooLargeError"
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

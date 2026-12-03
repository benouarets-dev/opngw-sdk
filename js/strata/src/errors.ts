/** An error raised by Strata itself (not by the database). */
export class StrataError extends Error {
  override readonly name: string = "StrataError"
}

/** The driver cannot do what was asked (interactive transactions on the SQLite binding, …). */
export class UnsupportedError extends StrataError {
  override readonly name = "UnsupportedError"
}

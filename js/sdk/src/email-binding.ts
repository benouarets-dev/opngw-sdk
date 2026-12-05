/**
 * Email bindings (opngw ADR-0117 §4, ADR-0108 §8): Cloudflare's `send_email` binding. `send`
 * takes Cloudflare's message builder (`{from, to, cc, bcc, replyTo, subject, text, html, headers,
 * attachments}`) or a raw MIME message — Cloudflare's `new EmailMessage(from, to, raw)` from
 * `cloudflare:email`, or this SDK's — and answers `{messageId}`, so Workers code that sends
 * through a `send_email` binding runs unchanged. Refusals throw an {@link EmailSendError} whose
 * `code` is Cloudflare's `E_*` code; an argument that does not match the interface throws a
 * `TypeError` without a code, before any request. Receiving mail is `email()` handlers
 * (email.ts).
 */
import { encodeBase64 } from "./base64.js"
import type { EmailMessage, RawEmail } from "./email.js"
import { EmailSendError, TooLargeError } from "./errors.js"

/** Longest idempotency key. */
const MAX_IDEMPOTENCY_KEY = 255

/** An address with a display name, as Cloudflare's `EmailAddress`; both fields are required. */
export interface EmailAddress {
  email: string
  name: string
}

/** One address (`a@example.com`, `Shop <a@example.com>` or an {@link EmailAddress}). */
export type EmailRecipient = string | EmailAddress

/**
 * A file attached to an {@link EmailMessageBuilder}, as Cloudflare's: a `string` content is
 * base64 already; bytes are base64-encoded by the SDK. An `inline` part needs a `contentId` (the
 * HTML references it as `cid:`).
 */
export type EmailBuilderAttachment =
  | {
      content: string | ArrayBuffer | ArrayBufferView
      filename: string
      type: string
      disposition: "attachment"
      contentId?: undefined
    }
  | {
      content: string | ArrayBuffer | ArrayBufferView
      filename: string
      type: string
      disposition: "inline"
      contentId: string
    }

/**
 * Cloudflare's message builder: opngw builds, signs and sends the MIME message. At least one
 * recipient in `to`, `cc` or `bcc` (together at most 50), `text`, `html` or both.
 */
export interface EmailMessageBuilder {
  from: string | EmailAddress
  to?: EmailRecipient | EmailRecipient[]
  cc?: EmailRecipient | EmailRecipient[]
  bcc?: EmailRecipient | EmailRecipient[]
  replyTo?: string | EmailAddress
  subject: string
  html?: string
  text?: string
  /** Custom headers (`X-…` and Cloudflare's allowlist, opngw ADR-0117 §5). */
  headers?: Record<string, string>
  /** At most 32. */
  attachments?: EmailBuilderAttachment[]
  /** opngw: one-click unsubscribe (RFC 8058) for a message with exactly one recipient. */
  unsubscribe?: boolean
  /** opngw: sends the message at most once per key (1–255 characters), within 24 hours. */
  idempotencyKey?: string
}

/** What `send` answers, as Cloudflare's `EmailSendResult`. */
export interface EmailSendResult {
  /** The message's `Message-ID` header (`<…@domain>`); `status` takes it. */
  messageId: string
}

/**
 * @deprecated ADR-0108's attachment (removed in 0.3.0): a `string` content is sent as UTF-8.
 * Use {@link EmailBuilderAttachment} (with `type`).
 */
export interface OutgoingAttachment {
  filename: string
  content: string | Uint8Array | ArrayBuffer
  /** Default `application/octet-stream`. */
  contentType?: string
  /** Default `attachment`. */
  disposition?: "attachment" | "inline"
  contentId?: string
}

/**
 * @deprecated ADR-0108's message shape (removed in 0.3.0); use {@link EmailMessageBuilder}.
 * `send` still takes it: attachments without `type` are read as {@link OutgoingAttachment}.
 */
export interface OutgoingEmail {
  from: string
  to: string | string[]
  cc?: string[]
  bcc?: string[]
  replyTo?: string
  subject: string
  text?: string
  html?: string
  headers?: Record<string, string>
  // eslint-disable-next-line @typescript-eslint/no-deprecated
  attachments?: OutgoingAttachment[]
  unsubscribe?: boolean
  idempotencyKey?: string
}

/**
 * Anything with an envelope and a raw MIME message: this SDK's {@link EmailMessage} (shaped like
 * Cloudflare's `EmailMessage` from `cloudflare:email`, also that one itself), or a plain object
 * with several recipients and an idempotency key. `from` must be the address of the message's
 * `From` header.
 */
export interface RawEmailLike {
  readonly from: string
  readonly to: string | readonly string[]
  readonly raw: RawEmail
  readonly idempotencyKey?: string
}

/** Options of `send` (opngw's). */
export interface EmailSendOptions {
  /** Sends the message at most once per key (1–255 characters); overrides the message's. */
  idempotencyKey?: string
}

/** What the RPC's `send` and `send_raw` answer (ADR-0117 §4). */
export interface WireEmailSent {
  message_id: string
  queued?: string[]
  suppressed_recipients?: string[]
  [field: string]: unknown
}

/** A message's delivery status as the RPC answers it (opngw's message view). */
export interface WireEmailView {
  id: string
  status: string
  from?: string
  recipients?: string[]
  size?: number
  attempts?: number
  last_error?: string | null
  created_at?: string
  sent_at?: string | null
  events?: WireEmailEvent[]
  [field: string]: unknown
}

export interface WireEmailEvent {
  id: string
  type: string
  recipient?: string | null
  detail?: string | null
  created_at: string
}

/** The calls behind an email binding: the bindings RPC, or a test double. */
export interface EmailBackend {
  send(
    call: "send" | "send_raw",
    body: Record<string, unknown>,
    idempotencyKey: string | undefined,
  ): Promise<WireEmailSent>
  status(id: string): Promise<WireEmailView>
}

/** `queued`, `deferred`, `sent` or `failed`; a status this SDK does not know passes as it is. */
export type EmailStatusName = "queued" | "deferred" | "sent" | "failed" | (string & {})

/** One delivery event of a message. */
export interface EmailEvent {
  id: string
  /** `queued`, `sent`, `deferred`, `failed`, `delivered`, `bounced`, `complained`, … */
  type: string
  recipient?: string
  detail?: string
  createdAt: string
}

/** What `status` returns (opngw's): the message and its delivery events. */
export interface EmailStatus {
  id: string
  status: EmailStatusName
  /** The envelope sender. */
  from: string
  /** The envelope recipients (To, Cc and Bcc). */
  recipients: string[]
  /** Bytes of the message. */
  size: number
  attempts: number
  lastError?: string
  createdAt: string
  sentAt?: string
  events: EmailEvent[]
  /** The whole answer without `events`, with fields this SDK does not name. */
  view: Record<string, unknown>
}

const encoder = new TextEncoder()

function bytesOf(value: string | ArrayBuffer | ArrayBufferView): Uint8Array {
  if (typeof value === "string") return encoder.encode(value)
  if (value instanceof Uint8Array) return value
  if (ArrayBuffer.isView(value))
    return new Uint8Array(value.buffer, value.byteOffset, value.byteLength)
  return new Uint8Array(value)
}

function isBinary(value: unknown): value is ArrayBuffer | ArrayBufferView {
  return value instanceof ArrayBuffer || ArrayBuffer.isView(value)
}

async function readAll(raw: RawEmail): Promise<Uint8Array> {
  if (!(raw instanceof ReadableStream)) return bytesOf(raw)
  const chunks: Uint8Array[] = []
  let length = 0
  const reader = raw.getReader()
  for (;;) {
    const { done, value } = await reader.read()
    if (done) break
    const chunk = bytesOf(value)
    chunks.push(chunk)
    length += chunk.length
  }
  const out = new Uint8Array(length)
  let offset = 0
  for (const chunk of chunks) {
    out.set(chunk, offset)
    offset += chunk.length
  }
  return out
}

/** Whether `message` is a raw one: an object with a `raw` text, bytes or stream. */
function isRaw(message: object): message is RawEmailLike {
  const raw = (message as { raw?: unknown }).raw
  return typeof raw === "string" || isBinary(raw) || raw instanceof ReadableStream
}

function isObject(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value)
}

/** One address as the RPC takes it: a string, or `{address, name}`. */
function address(value: unknown, field: string): string | { address: string; name: string } {
  if (typeof value === "string") {
    if (value.trim() === "") throw new TypeError(`${field} is an empty address`)
    return value
  }
  if (isObject(value)) {
    if (typeof value.email !== "string" || value.email.trim() === "") {
      throw new TypeError(`${field}: an EmailAddress needs an email`)
    }
    if (typeof value.name !== "string") {
      throw new TypeError(`${field}: an EmailAddress needs a name`)
    }
    return { address: value.email, name: value.name }
  }
  throw new TypeError(`${field} is a string or an EmailAddress`)
}

function addresses(value: unknown, field: string): (string | { address: string; name: string })[] {
  if (value === undefined) return []
  const list: unknown[] = Array.isArray(value) ? value : [value]
  return list.map((v, i) => address(v, Array.isArray(value) ? `${field}[${i}]` : field))
}

function checkKey(key: unknown): string | undefined {
  if (key === undefined) return undefined
  if (typeof key !== "string" || key.length < 1 || key.length > MAX_IDEMPOTENCY_KEY) {
    throw new TypeError("an idempotency key has 1–255 characters")
  }
  return key
}

function optionalString(m: Record<string, unknown>, field: string): string | undefined {
  const value = m[field]
  if (value === undefined) return undefined
  if (typeof value !== "string") throw new TypeError(`${field} is a string`)
  return value
}

/** One attachment as the RPC takes it (Cloudflare's, or ADR-0108's deprecated shape). */
function attachment(value: unknown, i: number): Record<string, unknown> {
  const field = `attachments[${i}]`
  if (!isObject(value)) throw new TypeError(`${field} is an object`)
  if (typeof value.filename !== "string" || value.filename === "") {
    throw new TypeError(`${field} needs a filename`)
  }
  const content = value.content
  if (typeof content !== "string" && !isBinary(content)) {
    throw new TypeError(`${field}: content is a string, an ArrayBuffer or an ArrayBufferView`)
  }
  if (value.type === undefined) {
    // ADR-0108's OutgoingAttachment (deprecated): string content is text, sent as UTF-8.
    const type = value.contentType ?? "application/octet-stream"
    const disposition = value.disposition ?? "attachment"
    if (typeof type !== "string") throw new TypeError(`${field}: contentType is a string`)
    if (disposition !== "attachment" && disposition !== "inline") {
      throw new TypeError(`${field}: disposition is "attachment" or "inline"`)
    }
    const out: Record<string, unknown> = {
      content: encodeBase64(bytesOf(content)),
      filename: value.filename,
      type,
      disposition,
    }
    if (typeof value.contentId === "string") out.content_id = value.contentId
    return out
  }
  if (typeof value.type !== "string" || value.type === "") {
    throw new TypeError(`${field} needs a type`)
  }
  if (value.disposition !== "attachment" && value.disposition !== "inline") {
    throw new TypeError(`${field}: disposition is "attachment" or "inline"`)
  }
  const out: Record<string, unknown> = {
    // Cloudflare's: a string is base64 already.
    content: typeof content === "string" ? content : encodeBase64(bytesOf(content)),
    filename: value.filename,
    type: value.type,
    disposition: value.disposition,
  }
  if (value.disposition === "inline") {
    if (typeof value.contentId !== "string" || value.contentId === "") {
      throw new TypeError(`${field}: an inline attachment needs a contentId`)
    }
    out.content_id = value.contentId
  } else if (value.contentId !== undefined) {
    if (typeof value.contentId !== "string") throw new TypeError(`${field}: contentId is a string`)
    out.content_id = value.contentId
  }
  return out
}

/** Cloudflare's builder as the RPC takes it (ADR-0117 §1, snake case). */
function builderBody(m: Record<string, unknown>): Record<string, unknown> {
  if (m.from === undefined) throw new TypeError("a message needs a from address")
  const body: Record<string, unknown> = { from: address(m.from, "from") }
  let count = 0
  for (const field of ["to", "cc", "bcc"] as const) {
    const list = addresses(m[field], field)
    count += list.length
    if (m[field] !== undefined) body[field] = Array.isArray(m[field]) ? list : list[0]
  }
  if (count === 0) throw new TypeError("a message needs at least one recipient in to, cc or bcc")
  if (m.replyTo !== undefined) body.reply_to = address(m.replyTo, "replyTo")
  if (typeof m.subject !== "string") throw new TypeError("subject is a string")
  body.subject = m.subject
  const text = optionalString(m, "text")
  const html = optionalString(m, "html")
  if (text !== undefined) body.text = text
  if (html !== undefined) body.html = html
  if (m.headers !== undefined) {
    if (!isObject(m.headers) || Object.values(m.headers).some((v) => typeof v !== "string")) {
      throw new TypeError("headers is an object of strings")
    }
    body.headers = { ...m.headers }
  }
  if (m.attachments !== undefined) {
    if (!Array.isArray(m.attachments)) throw new TypeError("attachments is an array")
    body.attachments = m.attachments.map(attachment)
  }
  if (m.unsubscribe !== undefined) {
    if (typeof m.unsubscribe !== "boolean") throw new TypeError("unsubscribe is a boolean")
    body.unsubscribe = m.unsubscribe
  }
  return body
}

/** A `status` id: a `Message-ID` of opngw's form (`<{uuid}@domain>`) is sent as its uuid. */
function statusId(id: string): string {
  const m = /^<?([0-9a-fA-F]{32})@[^<>@\s]+>?$/.exec(id)
  return m ? m[1]!.toLowerCase() : id
}

/**
 * An email binding (`kind: email`), Cloudflare's `send_email` binding. Its policy (allowed
 * senders and recipients) is the manifest's; the binding holds no key.
 */
export class EmailBinding {
  readonly kind = "email" as const
  readonly name: string
  private readonly backend: EmailBackend

  constructor(name: string, backend: EmailBackend) {
    this.name = name
    this.backend = backend
  }

  /**
   * Sends Cloudflare's message builder or a raw message (`EmailMessage` from `cloudflare:email`,
   * this SDK's {@link EmailMessage}, or any {@link RawEmailLike}) and answers once opngw has
   * queued it. Refusals throw {@link EmailSendError} with Cloudflare's `E_*` code; an argument
   * that does not match the interface throws a `TypeError`.
   */
  async send(
    // eslint-disable-next-line @typescript-eslint/no-deprecated
    message: EmailMessageBuilder | EmailMessage | RawEmailLike | OutgoingEmail,
    options: EmailSendOptions = {},
  ): Promise<EmailSendResult> {
    if (!isObject(message)) throw new TypeError("send takes a message")
    if (isRaw(message)) {
      return this.sendRaw(message.from, message.to, message.raw, {
        idempotencyKey: options.idempotencyKey ?? message.idempotencyKey,
      })
    }
    const m = message as unknown as Record<string, unknown>
    const key = checkKey(options.idempotencyKey ?? m.idempotencyKey)
    return this.call("send", builderBody(m), key)
  }

  /**
   * Sends a raw MIME message; `from` must be the address of its `From` header.
   * Same as `send(new EmailMessage(from, to, raw))`, with several recipients.
   */
  async sendRaw(
    from: string,
    to: string | readonly string[],
    raw: RawEmail,
    options: EmailSendOptions = {},
  ): Promise<EmailSendResult> {
    if (typeof from !== "string" || from.trim() === "") {
      throw new TypeError("a message needs a from address")
    }
    const list: unknown = to
    const recipients: unknown[] = typeof list === "string" ? [list] : []
    if (Array.isArray(list)) recipients.push(...(list as unknown[]))
    const blank = (r: unknown) => typeof r !== "string" || r.trim() === ""
    if (recipients.length === 0 || recipients.some(blank)) {
      throw new TypeError("a message needs at least one recipient")
    }
    const key = checkKey(options.idempotencyKey)
    if (typeof raw !== "string" && !isBinary(raw) && !(raw instanceof ReadableStream)) {
      throw new TypeError("raw is a string, bytes or a ReadableStream")
    }
    const bytes = await readAll(raw)
    if (bytes.length === 0) throw new TypeError("a raw message is empty")
    const mime = new TextDecoder().decode(bytes)
    return this.call("send_raw", { from, recipients, mime_message: mime }, key)
  }

  /**
   * opngw's: the message (by its `messageId` or opngw's id) and its delivery events; throws
   * `MessageNotFoundError` for an unknown one.
   */
  async status(id: string): Promise<EmailStatus> {
    if (typeof id !== "string" || id === "") throw new TypeError("status needs a message id")
    const wire = await this.backend.status(statusId(id))
    const view: Record<string, unknown> = { ...wire }
    delete view.events
    return {
      id: wire.id,
      status: wire.status,
      from: wire.from ?? "",
      recipients: wire.recipients ?? [],
      size: wire.size ?? 0,
      attempts: wire.attempts ?? 0,
      ...(typeof wire.last_error === "string" ? { lastError: wire.last_error } : {}),
      createdAt: wire.created_at ?? "",
      ...(typeof wire.sent_at === "string" ? { sentAt: wire.sent_at } : {}),
      events: (wire.events ?? []).map((e) => ({
        id: e.id,
        type: e.type,
        ...(typeof e.recipient === "string" ? { recipient: e.recipient } : {}),
        ...(typeof e.detail === "string" ? { detail: e.detail } : {}),
        createdAt: e.created_at,
      })),
      view,
    }
  }

  private async call(
    call: "send" | "send_raw",
    body: Record<string, unknown>,
    key: string | undefined,
  ): Promise<EmailSendResult> {
    try {
      const sent = await this.backend.send(call, body, key)
      return { messageId: sent.message_id }
    } catch (error) {
      // The proxy's own size limit, before the email service saw the message.
      if (error instanceof TooLargeError) {
        throw new EmailSendError("E_CONTENT_TOO_LARGE", error.message, error.status, {
          cause: error,
        })
      }
      throw error
    }
  }
}

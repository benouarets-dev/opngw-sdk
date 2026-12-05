/**
 * Email bindings (opngw ADR-0108 §8, §9): send mail from code through opngw's email service and
 * read a message's delivery status. `send` takes a structured message or a raw MIME message —
 * also Cloudflare's `new EmailMessage(from, to, raw)` from `cloudflare:email`, so Workers code
 * that sends through a `send_email` binding runs unchanged. Receiving mail is `email()` handlers
 * (email.ts).
 */
import { encodeBase64 } from "./base64.js"
import type { EmailMessage, RawEmail } from "./email.js"
import { InvalidRequestError } from "./errors.js"

/** Longest idempotency key. */
const MAX_IDEMPOTENCY_KEY = 255

/** A file attached to a structured message. */
export interface OutgoingAttachment {
  filename: string
  /** The file: bytes, or a string sent as UTF-8. */
  content: string | Uint8Array | ArrayBuffer
  /** Default `application/octet-stream`. */
  contentType?: string
  /** Default `attachment`; `inline` with `contentId` for images the HTML references (`cid:`). */
  disposition?: "attachment" | "inline"
  contentId?: string
}

/** A structured message: opngw builds, signs and sends the MIME message. */
export interface OutgoingEmail {
  /** The sender, `noreply@example.com` or `Example <noreply@example.com>`. */
  from: string
  to: string | string[]
  cc?: string[]
  bcc?: string[]
  replyTo?: string
  subject: string
  /** Plain text; `text`, `html` or both. */
  text?: string
  html?: string
  /** Extra headers (`X-…`, `In-Reply-To`, `References`, …). */
  headers?: Record<string, string>
  attachments?: OutgoingAttachment[]
  /** One-click unsubscribe (RFC 8058) for a message with exactly one recipient. */
  unsubscribe?: boolean
  /** Sends the message at most once per key (1–255 characters). */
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

/** Options of `send` and `sendRaw`. */
export interface EmailSendOptions {
  /** Sends the message at most once per key (1–255 characters); overrides the message's. */
  idempotencyKey?: string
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
    body: Record<string, unknown>,
    idempotencyKey: string | undefined,
  ): Promise<{ view: WireEmailView; replayed: boolean }>
  status(id: string): Promise<WireEmailView>
}

/** `queued`, `deferred`, `sent` or `failed`; a status this SDK does not know passes as it is. */
export type EmailStatusName = "queued" | "deferred" | "sent" | "failed" | (string & {})

interface EmailView {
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
  /** The whole answer, with fields this SDK does not name. */
  view: Record<string, unknown>
}

/** What `send` returns. */
export interface EmailSendResult extends EmailView {
  /** The key was used before: this is the message sent then (`200`, `Idempotent-Replayed`). */
  replayed: boolean
}

/** One delivery event of a message. */
export interface EmailEvent {
  id: string
  /** `queued`, `sent`, `deferred`, `failed`, `delivered`, `bounced`, `complained`, … */
  type: string
  recipient?: string
  detail?: string
  createdAt: string
}

/** What `status` returns: the message and its delivery events. */
export interface EmailStatus extends EmailView {
  events: EmailEvent[]
}

const encoder = new TextEncoder()

function viewOf(wire: WireEmailView): EmailView {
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
    view,
  }
}

function recipients(to: string | readonly string[] | undefined): string[] {
  if (to === undefined) return []
  return typeof to === "string" ? [to] : [...to]
}

function bytesOf(value: string | Uint8Array | ArrayBuffer): Uint8Array {
  if (typeof value === "string") return encoder.encode(value)
  return value instanceof Uint8Array ? value : new Uint8Array(value)
}

async function readAll(raw: RawEmail): Promise<Uint8Array> {
  if (ArrayBuffer.isView(raw) && !(raw instanceof Uint8Array)) {
    return new Uint8Array(raw.buffer, raw.byteOffset, raw.byteLength)
  }
  if (!(raw instanceof ReadableStream)) return bytesOf(raw)
  const chunks: Uint8Array[] = []
  let length = 0
  const reader = raw.getReader()
  for (;;) {
    const { done, value } = await reader.read()
    if (done) break
    const chunk = typeof value === "string" ? encoder.encode(value) : bytesOf(value)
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
function isRaw(message: OutgoingEmail | RawEmailLike): message is RawEmailLike {
  const raw = (message as { raw?: unknown }).raw
  return (
    typeof raw === "string" ||
    raw instanceof ArrayBuffer ||
    ArrayBuffer.isView(raw) ||
    raw instanceof ReadableStream
  )
}

function checkEnvelope(from: unknown, to: string[]): void {
  if (typeof from !== "string" || from.trim() === "") {
    throw new InvalidRequestError("invalid", "a message needs a from address")
  }
  if (to.length === 0 || to.some((r) => typeof r !== "string" || r.trim() === "")) {
    throw new InvalidRequestError("invalid", "a message needs at least one to address")
  }
}

function checkKey(key: string | undefined): string | undefined {
  if (key === undefined) return undefined
  if (typeof key !== "string" || key.length < 1 || key.length > MAX_IDEMPOTENCY_KEY) {
    throw new InvalidRequestError("invalid", "an idempotency key has 1–255 characters")
  }
  return key
}

/** A structured message as the RPC takes it. */
function structuredBody(message: OutgoingEmail): Record<string, unknown> {
  const to = recipients(message.to)
  checkEnvelope(message.from, to)
  const body: Record<string, unknown> = { from: message.from, to, subject: message.subject }
  if (message.cc?.length) body.cc = [...message.cc]
  if (message.bcc?.length) body.bcc = [...message.bcc]
  if (message.replyTo !== undefined) body.reply_to = message.replyTo
  if (message.text !== undefined) body.text = message.text
  if (message.html !== undefined) body.html = message.html
  if (message.headers && Object.keys(message.headers).length) body.headers = { ...message.headers }
  if (message.attachments?.length) {
    body.attachments = message.attachments.map((a) => ({
      filename: a.filename,
      content: encodeBase64(bytesOf(a.content)),
      ...(a.contentType !== undefined ? { content_type: a.contentType } : {}),
      ...(a.disposition !== undefined ? { disposition: a.disposition } : {}),
      ...(a.contentId !== undefined ? { content_id: a.contentId } : {}),
    }))
  }
  if (message.unsubscribe !== undefined) body.unsubscribe = message.unsubscribe
  return body
}

/**
 * An email binding (`kind: email`). Its policy (allowed senders and recipients) is the
 * manifest's; the binding holds no key.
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
   * Sends a structured message or a raw one ({@link EmailMessage}, Cloudflare's own, or any
   * {@link RawEmailLike}).
   * Answers once opngw has queued it; `status` follows its delivery. Throws `RejectedError`
   * when the binding's policy or the domain refuses it, `RateLimitedError` when too many are
   * on their way.
   */
  async send(
    message: OutgoingEmail | EmailMessage | RawEmailLike,
    options: EmailSendOptions = {},
  ): Promise<EmailSendResult> {
    if (typeof message !== "object" || message === null) {
      throw new InvalidRequestError("invalid", "send takes a message")
    }
    // This SDK's EmailMessage and Cloudflare's are raw messages without a key of their own.
    const m: OutgoingEmail | RawEmailLike = message
    if (isRaw(m)) {
      return this.sendRaw(m.from, m.to, m.raw, {
        idempotencyKey: options.idempotencyKey ?? m.idempotencyKey,
      })
    }
    const key = checkKey(options.idempotencyKey ?? m.idempotencyKey)
    return this.result(await this.backend.send(structuredBody(m), key))
  }

  /** Sends a raw MIME message; `from` must be the address of its `From` header. */
  async sendRaw(
    from: string,
    to: string | readonly string[],
    raw: RawEmail,
    options: EmailSendOptions = {},
  ): Promise<EmailSendResult> {
    const rcpts = recipients(to)
    checkEnvelope(from, rcpts)
    const key = checkKey(options.idempotencyKey)
    const bytes = await readAll(raw)
    if (bytes.length === 0) throw new InvalidRequestError("invalid", "a raw message is empty")
    return this.result(await this.backend.send({ from, to: rcpts, raw: encodeBase64(bytes) }, key))
  }

  /** The message and its delivery events; throws `MessageNotFoundError` for an unknown id. */
  async status(id: string): Promise<EmailStatus> {
    if (typeof id !== "string" || id === "") {
      throw new InvalidRequestError("invalid", "status needs a message id")
    }
    const wire = await this.backend.status(id)
    return {
      ...viewOf(wire),
      events: (wire.events ?? []).map((e) => ({
        id: e.id,
        type: e.type,
        ...(typeof e.recipient === "string" ? { recipient: e.recipient } : {}),
        ...(typeof e.detail === "string" ? { detail: e.detail } : {}),
        createdAt: e.created_at,
      })),
    }
  }

  private result(answer: { view: WireEmailView; replayed: boolean }): EmailSendResult {
    return { ...viewOf(answer.view), replayed: answer.replayed }
  }
}

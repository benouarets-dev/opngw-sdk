/**
 * Received mail for an application's `email(message, env, ctx)` handler (opngw ADR-0111 §6), like
 * Cloudflare Email Workers: a routing rule with `action: worker` sends a message to a component
 * that declares `triggers.email: true`, and the control plane calls `POST /.opngw/v1/email` with
 * it. The handler rejects it, forwards it to verified destinations or replies to its sender; the
 * calls are collected and carried out by the control plane after the handler returns.
 *
 * In an isolate the runner's entry module builds the message and calls the main module's
 * `email` export; in a container {@link handleOpngw} (with `email`) does the same.
 */
import { decodeBase64, encodeBase64 } from "./base64.js"

/** Path of a received message (ADR-0111 §6). */
export const EMAIL_PATH = "/.opngw/v1/email"

/** SPF, DKIM and DMARC of a received message, as the edge checked them. */
export interface EmailAuth {
  /** `pass`, `fail`, `softfail`, `neutral`, `none`, `temperror` or `permerror`. */
  readonly spf: string
  /** `pass`, `fail` or `none`. */
  readonly dkim: string
  /** `pass`, `fail` or `none`. */
  readonly dmarc: string
  /** The From domain's DMARC policy (`none`, `quarantine`, `reject`), when it has one. */
  readonly dmarcPolicy?: string | undefined
}

/** An attachment of a received message (its content is in `raw`). */
export interface EmailAttachment {
  readonly filename?: string | undefined
  readonly contentType: string
  /** Its decoded size in bytes. */
  readonly size: number
}

/** opngw's parsed fields of a received message (beyond Workers' `ForwardableEmailMessage`). */
export interface ParsedEmail {
  /** The message's id in opngw's activity log. */
  readonly id: string
  /** The routing domain it came in for. */
  readonly domain: string
  readonly receivedAt?: Date | undefined
  readonly subject?: string | undefined
  /** The `Message-ID` header, with its angle brackets. */
  readonly messageId?: string | undefined
  /** The text body; missing when the message had none or was `truncated`. */
  readonly text?: string | undefined
  /** The HTML body; missing when the message had none or was `truncated`. */
  readonly html?: string | undefined
  readonly attachments: readonly EmailAttachment[]
  /** `text` and `html` were left out to keep the call within 1 MiB; `raw` is complete. */
  readonly truncated: boolean
  readonly auth: EmailAuth
}

/** A structured reply: opngw writes the MIME message (From, To, In-Reply-To, References). */
export interface EmailReply {
  subject?: string
  text?: string
  html?: string
  /** Extra headers of the reply. */
  headers?: HeadersInit
}

/** The raw content of a message: MIME text or bytes. */
export type RawEmail = string | ArrayBuffer | ArrayBufferView | ReadableStream<Uint8Array>

/**
 * A whole MIME message, like `EmailMessage` of `cloudflare:email`, for `reply()`. Its `From`
 * header must be the original recipient and it may have no other recipients than the sender.
 */
export class EmailMessage {
  constructor(
    readonly from: string,
    readonly to: string,
    readonly raw: RawEmail,
  ) {}
}

/** A received message, like `ForwardableEmailMessage` on Workers. */
export interface ForwardableEmailMessage {
  /** The envelope sender (`""` for a bounce). */
  readonly from: string
  /** The one recipient this call is for. */
  readonly to: string
  /** The message's headers. */
  readonly headers: Headers
  /** The whole message as received (the same stream on every read). */
  readonly raw: ReadableStream<Uint8Array>
  /** The size of `raw` in bytes. */
  readonly rawSize: number
  /** opngw's parsed fields. */
  readonly parsed: ParsedEmail
  /** Rejects the message: the sender gets `550 5.7.1 <reason>`; forwards and the reply are dropped. */
  setReject(reason: string): void
  /**
   * Forwards the message to `rcptTo`, which must be a verified destination of the tenant, with
   * extra `X-` headers (not `X-Opngw-`). Resolves once recorded: the forward happens after the
   * handler returns.
   */
  forward(rcptTo: string, headers?: HeadersInit): Promise<void>
  /**
   * Replies to the envelope sender, at most once: an {@link EmailMessage} or a structured
   * {@link EmailReply}. Resolves once recorded; it is sent through opngw's send queue after the
   * handler returns (never to a bounce, an automatic message or a sender that failed DMARC).
   */
  reply(message: EmailMessage | { raw: RawEmail } | EmailReply): Promise<void>
}

/** One forward of an answer. */
export interface EmailForwardCall {
  to: string
  headers: Record<string, string>
}

/** The reply of an answer: base64 MIME or the structured fields. */
export type EmailReplyCall =
  | { raw: string }
  | { subject?: string; text?: string; html?: string; headers?: Record<string, string> }

/** The answer to the control plane (ADR-0111 §6); `{}` means handled with nothing else to do. */
export interface EmailAnswer {
  reject?: string
  forward?: EmailForwardCall[]
  reply?: EmailReplyCall[]
}

const encoder = new TextEncoder()

async function rawBytes(raw: RawEmail): Promise<Uint8Array> {
  if (typeof raw === "string") return encoder.encode(raw)
  if (raw instanceof ArrayBuffer) return new Uint8Array(raw)
  if (ArrayBuffer.isView(raw)) return new Uint8Array(raw.buffer, raw.byteOffset, raw.byteLength)
  if (raw instanceof ReadableStream) return new Uint8Array(await new Response(raw).arrayBuffer())
  throw new TypeError(
    "a raw message is a string, an ArrayBuffer, a typed array or a ReadableStream",
  )
}

/** Headers as a plain object; the names of an object or of pairs keep their case. */
function plainHeaders(headers: HeadersInit | undefined): Record<string, string> {
  const out: Record<string, string> = {}
  if (headers === undefined || headers === null) return out
  const pairs: Iterable<[string, string]> =
    headers instanceof Headers
      ? headers.entries()
      : Array.isArray(headers)
        ? headers
        : Object.entries(headers)
  for (const [name, value] of pairs) {
    new Headers([[name, value]]) // throws for an invalid name or value
    out[name] = value
  }
  return out
}

function text(value: unknown): string | undefined {
  return typeof value === "string" ? value : undefined
}

/**
 * The message of a call's JSON body and the answer its handler's calls make. `answer()` waits
 * for replies still being recorded; a reject wins over everything else.
 */
export function emailMessage(body: Record<string, unknown>): {
  message: ForwardableEmailMessage
  answer: () => Promise<EmailAnswer>
} {
  const raw = decodeBase64(typeof body.raw === "string" ? body.raw : "")
  const headers = new Headers()
  for (const pair of Array.isArray(body.headers) ? (body.headers as unknown[]) : []) {
    if (!Array.isArray(pair)) continue
    try {
      headers.append(String(pair[0]), String(pair[1]))
    } catch {
      // A header Headers does not take (an invalid name or value) stays in `raw` only.
    }
  }
  const auth = (body.auth ?? {}) as Record<string, unknown>
  const attachments = Array.isArray(body.attachments)
    ? (body.attachments as Record<string, unknown>[]).map((a) => ({
        filename: text(a.filename),
        contentType: text(a.content_type) ?? "application/octet-stream",
        size: Number(a.size ?? 0),
      }))
    : []
  let reject: string | undefined
  const forwards: EmailForwardCall[] = []
  const replies: EmailReplyCall[] = []
  const pending: Promise<void>[] = []
  let stream: ReadableStream<Uint8Array> | undefined
  const message: ForwardableEmailMessage = {
    from: text(body.from) ?? "",
    to: text(body.to) ?? "",
    headers,
    get raw() {
      stream ??= new Response(raw.slice()).body!
      return stream
    },
    rawSize: typeof body.raw_size === "number" ? body.raw_size : raw.length,
    parsed: {
      id: text(body.id) ?? "",
      domain: text(body.domain) ?? "",
      receivedAt: typeof body.received_at === "string" ? new Date(body.received_at) : undefined,
      subject: text(body.subject),
      messageId: text(body.message_id),
      text: text(body.text),
      html: text(body.html),
      attachments,
      truncated: body.truncated === true,
      auth: {
        spf: text(auth.spf) ?? "none",
        dkim: text(auth.dkim) ?? "none",
        dmarc: text(auth.dmarc) ?? "none",
        dmarcPolicy: text(auth.dmarc_policy),
      },
    },
    setReject(reason) {
      reject = reason
    },
    forward(rcptTo, extra) {
      let fields: Record<string, string>
      try {
        fields = plainHeaders(extra)
      } catch (error) {
        return Promise.reject(error instanceof Error ? error : new TypeError(String(error)))
      }
      for (const name of Object.keys(fields)) {
        const lower = name.toLowerCase()
        if (!lower.startsWith("x-") || lower.startsWith("x-opngw-")) {
          return Promise.reject(new TypeError(`forward() takes only X- headers, not ${name}`))
        }
      }
      forwards.push({ to: rcptTo, headers: fields })
      return Promise.resolve()
    },
    reply(outgoing) {
      if (pending.length > 0) return Promise.reject(new Error("reply() can be called once"))
      const recorded = (async () => {
        if (outgoing === null || typeof outgoing !== "object") {
          throw new TypeError("reply() takes an EmailMessage or { subject, text, html, headers }")
        }
        if ("raw" in outgoing && outgoing.raw !== undefined) {
          replies.push({ raw: encodeBase64(await rawBytes(outgoing.raw)) })
          return
        }
        const structured = outgoing as EmailReply
        const out: Exclude<EmailReplyCall, { raw: string }> = {}
        if (structured.subject !== undefined) out.subject = structured.subject
        if (structured.text !== undefined) out.text = structured.text
        if (structured.html !== undefined) out.html = structured.html
        const fields = plainHeaders(structured.headers)
        if (Object.keys(fields).length > 0) out.headers = fields
        replies.push(out)
      })()
      pending.push(recorded)
      return recorded
    },
  }
  const answer = async (): Promise<EmailAnswer> => {
    // A reply that failed to be recorded is left out; its promise rejected for the handler.
    await Promise.allSettled(pending)
    if (reject !== undefined) return { reject }
    const out: EmailAnswer = {}
    if (forwards.length > 0) out.forward = forwards
    if (replies.length > 0) out.reply = replies
    return out
  }
  return { message, answer }
}

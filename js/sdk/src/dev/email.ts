/**
 * The dev runtime's email binding (opngw ADR-0117 §4, §5; ADR-0108 §8): the calls `send` and
 * `send_raw` with the email service's checks and `E_*` codes (50 recipients, 32 attachments,
 * 25 MiB, Cloudflare's header rules), the binding's policy as opngw applies it
 * (`allowed_sender_addresses`, `destination_address`, `allowed_destination_addresses`), and every
 * message kept instead of sent: an `.eml` file under the state directory and one log line. The
 * deprecated call `messages` (ADR-0108, removed in 0.3.0) keeps its shapes and codes.
 */
import { randomUUID } from "node:crypto"
import { mkdirSync, writeFileSync } from "node:fs"
import { join } from "node:path"

import { decodeBase64, encodeBase64 } from "../base64.js"
import { invalid, RpcFailure } from "./state.js"

/** The largest request body the dev runtime takes for a message. */
export const MAX_EMAIL_BODY = 52 << 20
/** The largest message after encoding (ADR-0117 §5). */
export const MAX_MESSAGE_BYTES = 25 << 20
/** The most recipients (To, Cc and Bcc together) of one message. */
export const MAX_RECIPIENTS = 50
/** The most attachments of one message. */
export const MAX_ATTACHMENTS = 32

/** The policy of one email binding, as the manifest has it. */
export interface EmailPolicy {
  allowedSenderAddresses?: string[]
  destinationAddress?: string
  allowedDestinationAddresses?: string[]
}

interface Stored {
  view: Record<string, unknown>
  events: Record<string, unknown>[]
}

/** What `send` and `send_raw` answer. */
export interface DevSent {
  status: number
  headers: Record<string, string>
  answer: Record<string, unknown>
}

/** A refusal with the email service's code (ADR-0117 §3). */
const refuse = (code: string, message: string, status = 400) =>
  new RpcFailure(status, code, message)

/** Headers a message may carry besides `X-…` ones (Cloudflare's allowlist), lower case. */
const ALLOWED_HEADERS = new Set([
  "in-reply-to",
  "references",
  "thread-index",
  "thread-topic",
  "list-unsubscribe",
  "list-unsubscribe-post",
  "list-id",
  "list-archive",
  "list-help",
  "list-owner",
  "list-post",
  "list-subscribe",
  "precedence",
  "auto-submitted",
  "content-language",
  "keywords",
  "comments",
  "importance",
  "priority",
  "sensitivity",
  "organization",
  "require-recipient-valid-since",
  "expires",
  "reply-by",
  "archived-at",
  "otp-token",
])
/** Headers the builder's own fields set. */
const API_FIELD_HEADERS = new Set(["from", "to", "cc", "bcc", "subject", "reply-to"])
/** Headers whose values are one of a few words (compared without case). */
const HEADER_VALUES: Record<string, string[]> = {
  precedence: ["bulk", "list", "junk"],
  importance: ["high", "normal", "low"],
  priority: ["normal", "non-urgent", "urgent"],
  sensitivity: ["personal", "private", "company-confidential"],
}
const MAX_HEADER_VALUE = 2048
const MAX_HEADERS_BYTES = 16 * 1024
const MAX_LISTED_HEADERS = 20
const MAX_X_HEADER_NAME = 100

/** Checks custom headers by Cloudflare's rules (ADR-0117 §5). */
export function checkHeaders(headers: Record<string, unknown>): void {
  let total = 0
  let listed = 0
  let otp = 0
  let unsubscribe: string | undefined
  let unsubscribePost = false
  for (const [name, value] of Object.entries(headers)) {
    if (!/^[\x21-\x39\x3b-\x7e]+$/.test(name)) {
      throw refuse("E_HEADER_NAME_INVALID", `invalid header name ${JSON.stringify(name)}`)
    }
    const lower = name.toLowerCase()
    if (API_FIELD_HEADERS.has(lower)) {
      throw refuse("E_HEADER_USE_API_FIELD", `set ${name} with the message's own field`)
    }
    if (lower.startsWith("x-")) {
      if (lower.startsWith("x-opngw-")) {
        throw refuse("E_HEADER_NOT_ALLOWED", `${name}: X-Opngw-* headers are reserved`)
      }
      if (!/^x-[a-z0-9_-]+$/.test(lower) || encoder.encode(name).length > MAX_X_HEADER_NAME) {
        throw refuse("E_HEADER_NAME_INVALID", `invalid header name ${name}`)
      }
    } else if (ALLOWED_HEADERS.has(lower)) {
      listed++
      if (lower === "otp-token" && ++otp > 1) {
        throw refuse("E_HEADER_NOT_ALLOWED", "at most one OTP-Token header")
      }
    } else {
      throw refuse("E_HEADER_NOT_ALLOWED", `header ${name} is not allowed`)
    }
    if (typeof value !== "string" || value.trim() === "" || /[\r\n]/.test(value)) {
      throw refuse("E_HEADER_VALUE_INVALID", `${name}: a value is one non-empty line`)
    }
    const size = encoder.encode(value).length
    if (size > MAX_HEADER_VALUE) {
      throw refuse("E_HEADER_VALUE_TOO_LONG", `${name}: a value has at most 2048 bytes`)
    }
    const words = HEADER_VALUES[lower]
    if (words && !words.includes(value.trim().toLowerCase())) {
      throw refuse("E_HEADER_VALUE_INVALID", `${name} is one of ${words.join(", ")}`)
    }
    if (lower === "list-unsubscribe") {
      const uris = value.split(",").map((u) => u.trim())
      if (!uris.every((u) => /^<(https:\/\/|mailto:)[^<>\s]+>$/i.test(u))) {
        throw refuse("E_HEADER_VALUE_INVALID", `${name} lists <https://…> or <mailto:…> URIs`)
      }
      unsubscribe = value
    }
    if (lower === "list-unsubscribe-post") {
      if (value.trim() !== "List-Unsubscribe=One-Click") {
        throw refuse("E_HEADER_VALUE_INVALID", `${name} is List-Unsubscribe=One-Click`)
      }
      unsubscribePost = true
    }
    total += encoder.encode(name).length + size
  }
  if (unsubscribePost && !/<https:\/\//i.test(unsubscribe ?? "")) {
    throw refuse("E_HEADER_VALUE_INVALID", "List-Unsubscribe-Post needs an https List-Unsubscribe")
  }
  if (total > MAX_HEADERS_BYTES) {
    throw refuse("E_HEADERS_TOO_LARGE", "custom headers have at most 16 KB together")
  }
  if (listed > MAX_LISTED_HEADERS) {
    throw refuse("E_HEADERS_TOO_MANY", "at most 20 headers besides X-… ones")
  }
}

interface Address {
  address: string
  /** As a header shows it. */
  display: string
}

const ADDRESS = /^[^\s@<>(),;:"]+@[^\s@<>(),;:"]+$/

/** One address of the builder: a string (`a@x`, `Name <a@x>`) or `{address|email, name?}`. */
function parseAddress(value: unknown, field: string): Address {
  let address: string
  let name: string | undefined
  if (typeof value === "string") {
    const m = /^\s*(.*?)\s*<([^<>]+)>\s*$/.exec(value)
    address = (m ? m[2]! : value).trim()
    name = m && m[1] ? m[1].replace(/^"(.*)"$/, "$1") : undefined
  } else if (typeof value === "object" && value !== null && !Array.isArray(value)) {
    const o = value as Record<string, unknown>
    const a = o.address ?? o.email
    if (typeof a !== "string") throw refuse("E_VALIDATION_ERROR", `${field} needs an address`)
    if (o.name !== undefined && o.name !== null && typeof o.name !== "string") {
      throw refuse("E_VALIDATION_ERROR", `${field}: name is a string`)
    }
    address = a.trim()
    name = typeof o.name === "string" && o.name !== "" ? o.name : undefined
  } else {
    throw refuse("E_VALIDATION_ERROR", `${field} is an address`)
  }
  if (!ADDRESS.test(address)) {
    throw refuse("E_VALIDATION_ERROR", `${field}: ${JSON.stringify(address)} is not an address`)
  }
  const display = name ? `"${name.replace(/(["\\])/g, "\\$1")}" <${address}>` : address
  return { address, display }
}

function parseAddresses(value: unknown, field: string): Address[] {
  if (value === undefined || value === null) return []
  const items: unknown[] = Array.isArray(value) ? value : [value]
  return items.map((v) => parseAddress(v, field))
}

/** Distinct recipients (by address, without case); too many is E_TOO_MANY_RECIPIENTS. */
function distinct(addresses: string[]): string[] {
  const seen = new Set<string>()
  const out: string[] = []
  for (const a of addresses) {
    const key = a.toLowerCase()
    if (!seen.has(key)) {
      seen.add(key)
      out.push(a)
    }
  }
  if (out.length === 0) {
    throw refuse("E_VALIDATION_ERROR", "a message needs at least one recipient")
  }
  if (out.length > MAX_RECIPIENTS) {
    throw refuse("E_TOO_MANY_RECIPIENTS", `at most ${MAX_RECIPIENTS} recipients`)
  }
  return out
}

const BASE64 = /^[A-Za-z0-9+/\s]*={0,2}\s*$/

/** The header block of a MIME message, or undefined when it has none. */
function headerBlock(mime: string): string[] | undefined {
  const end = /\r?\n\r?\n/.exec(mime)
  const head = end ? mime.slice(0, end.index) : mime
  const lines = head.split(/\r?\n/)
  if (!/^[\x21-\x39\x3b-\x7e]+:/.test(lines[0] ?? "")) return undefined
  for (const line of lines) {
    if (!/^[\x21-\x39\x3b-\x7e]+:/.test(line) && !/^[ \t]/.test(line)) return undefined
  }
  return lines
}

const encoder = new TextEncoder()

function addressOf(text: string): string {
  const m = /<([^<>]+)>\s*$/.exec(text)
  return (m ? m[1]! : text).trim().toLowerCase()
}

function list(value: unknown, what: string): string[] {
  if (value === undefined || value === null) return []
  const items = typeof value === "string" ? [value] : value
  if (!Array.isArray(items) || items.some((v) => typeof v !== "string" || !v.trim())) {
    throw invalid(`${what} is an address or a list of addresses`)
  }
  return items as string[]
}

function base64(value: unknown, what: string): Uint8Array {
  if (typeof value !== "string" || !/^[A-Za-z0-9+/\s]*={0,2}\s*$/.test(value)) {
    throw invalid(`${what} is not base64`)
  }
  return decodeBase64(value)
}

function wrap(text: string): string {
  return text.replace(/.{1,76}/g, "$&\r\n")
}

/** Checks a policy's fields when the runtime starts. */
export function checkEmailPolicy(name: string, policy: EmailPolicy): void {
  if (policy.destinationAddress !== undefined && policy.allowedDestinationAddresses !== undefined) {
    throw new Error(
      `binding ${name}: destination_address and allowed_destination_addresses exclude each other`,
    )
  }
}

/** One email binding's messages. */
export class DevMailbox {
  private readonly messages = new Map<string, Stored>()
  private readonly keys = new Map<string, { body: string; id: string }>()
  private readonly sentKeys = new Map<string, { body: string; answer: Record<string, unknown> }>()
  /** Other names of a message: its id without dashes and its `Message-ID`, lower case. */
  private readonly aliases = new Map<string, string>()

  constructor(
    private readonly name: string,
    private readonly policy: EmailPolicy,
    private readonly dir: string | undefined,
    private readonly now: () => number,
  ) {}

  /** `POST …/messages` (deprecated, ADR-0108): the answer's status, headers and view. */
  send(
    bytes: Uint8Array,
    key: string | undefined,
  ): { status: number; headers: Record<string, string>; view: Record<string, unknown> } {
    if (bytes.length > MAX_EMAIL_BODY)
      throw new RpcFailure(413, "too_large", "the message is too large")
    if (key !== undefined && (key.length < 1 || key.length > 255)) {
      throw invalid("Idempotency-Key has 1 to 255 characters")
    }
    const text = new TextDecoder().decode(bytes)
    if (key !== undefined) {
      const seen = this.keys.get(key)
      if (seen) {
        if (seen.body !== text) {
          throw new RpcFailure(409, "idempotency_conflict", "the key was used for another message")
        }
        return {
          status: 200,
          headers: { "idempotent-replayed": "true" },
          view: this.messages.get(seen.id)!.view,
        }
      }
    }
    let data: unknown
    try {
      data = JSON.parse(text)
    } catch {
      throw invalid("the body is not valid JSON")
    }
    if (typeof data !== "object" || data === null || Array.isArray(data)) {
      throw invalid("the body is a JSON object")
    }
    const m = data as Record<string, unknown>
    if (typeof m.from !== "string" || !m.from.trim()) throw invalid("from is missing")
    const to = list(m.to, "to")
    if (to.length === 0) throw invalid("to is missing")
    const id = randomUUID()
    let message: Uint8Array
    let recipients: string[]
    if (m.raw !== undefined) {
      message = base64(m.raw, "raw")
      if (message.length === 0) throw invalid("raw is empty")
      recipients = to
    } else {
      const cc = list(m.cc, "cc")
      const bcc = list(m.bcc, "bcc")
      recipients = [...to, ...cc, ...bcc]
      message = this.build(id, m, to, cc)
    }
    this.checkPolicy(m.from, recipients, false)
    const view = this.keep(id, m.from, recipients, message, key ?? null)
    if (key !== undefined) this.keys.set(key, { body: text, id })
    return { status: 202, headers: {}, view }
  }

  /** `GET …/messages/{id}`: by opngw's id, the id without dashes, or the `Message-ID`. */
  status(id: string): Record<string, unknown> {
    const stored = this.messages.get(this.aliases.get(id.toLowerCase()) ?? id)
    if (!stored) throw new RpcFailure(404, "message_not_found", `no message ${id}`)
    return { ...stored.view, events: stored.events }
  }

  /** `POST …/send`: Cloudflare's builder (ADR-0117 §1), answered `{message_id, …}`. */
  sendBuilder(bytes: Uint8Array, key: string | undefined): DevSent {
    return this.accept(bytes, key, (m) => {
      const from = parseAddress(m.from, "from")
      const to = parseAddresses(m.to, "to")
      const cc = parseAddresses(m.cc, "cc")
      const bcc = parseAddresses(m.bcc, "bcc")
      const recipients = distinct([...to, ...cc, ...bcc].map((a) => a.address))
      const replyTo = m.reply_to === undefined ? undefined : parseAddress(m.reply_to, "reply_to")
      const subject = m.subject
      if (typeof subject !== "string" || subject.trim() === "" || codePoints(subject) > 998) {
        throw refuse("E_VALIDATION_ERROR", "subject has 1–998 characters")
      }
      if (/[\r\n]/.test(subject)) throw refuse("E_VALIDATION_ERROR", "subject is one line")
      for (const field of ["text", "html"] as const) {
        if (m[field] !== undefined && typeof m[field] !== "string") {
          throw refuse("E_VALIDATION_ERROR", `${field} is a string`)
        }
      }
      const text = (m.text as string | undefined) || undefined
      const html = (m.html as string | undefined) || undefined
      if (text === undefined && html === undefined) {
        throw refuse("E_VALIDATION_ERROR", "a message needs text or html")
      }
      let headers: Record<string, string> = {}
      if (m.headers !== undefined) {
        if (typeof m.headers !== "object" || m.headers === null || Array.isArray(m.headers)) {
          throw refuse("E_VALIDATION_ERROR", "headers is an object")
        }
        checkHeaders(m.headers as Record<string, unknown>)
        headers = m.headers as Record<string, string>
      }
      const attachments = m.attachments ?? []
      if (!Array.isArray(attachments)) throw refuse("E_VALIDATION_ERROR", "attachments is a list")
      if (attachments.length > MAX_ATTACHMENTS) {
        throw refuse("E_TOO_MANY_ATTACHMENTS", `at most ${MAX_ATTACHMENTS} attachments`)
      }
      const parts: { headers: string[]; body: string }[] = []
      if (text !== undefined) parts.push(textPart("plain", text))
      if (html !== undefined) parts.push(textPart("html", html))
      for (const [i, a] of (attachments as unknown[]).entries()) {
        parts.push(attachmentPart(a, i))
      }
      if (m.unsubscribe !== undefined && typeof m.unsubscribe !== "boolean") {
        throw refuse("E_VALIDATION_ERROR", "unsubscribe is a boolean")
      }
      if (m.unsubscribe === true && recipients.length !== 1) {
        throw refuse("E_VALIDATION_ERROR", "unsubscribe needs exactly one recipient")
      }
      return {
        from: from.address,
        recipients,
        mime: (messageId: string) => {
          const head = [
            `From: ${from.display}`,
            ...(to.length ? [`To: ${to.map((a) => a.display).join(", ")}`] : []),
            ...(cc.length ? [`Cc: ${cc.map((a) => a.display).join(", ")}`] : []),
            ...(replyTo ? [`Reply-To: ${replyTo.display}`] : []),
            `Subject: ${subject}`,
            `Date: ${new Date(this.now()).toUTCString()}`,
            `Message-ID: ${messageId}`,
            "MIME-Version: 1.0",
            ...Object.entries(headers).map(([k, v]) => `${k}: ${v}`),
          ]
          return mimeOf(head, parts, messageId)
        },
      }
    })
  }

  /** `POST …/send_raw`: `{from, recipients, mime_message}` (ADR-0117 §2). */
  sendMime(bytes: Uint8Array, key: string | undefined): DevSent {
    return this.accept(bytes, key, (m) => {
      if (typeof m.from !== "string") throw refuse("E_VALIDATION_ERROR", "from is an address")
      const from = parseAddress(m.from, "from")
      if (!Array.isArray(m.recipients) || m.recipients.some((r) => typeof r !== "string")) {
        throw refuse("E_VALIDATION_ERROR", "recipients is a list of addresses")
      }
      const recipients = distinct(
        (m.recipients as string[]).map((r) => parseAddress(r, "recipients").address),
      )
      const mime = m.mime_message
      if (typeof mime !== "string" || mime === "") {
        throw refuse("E_VALIDATION_ERROR", "mime_message is the MIME message")
      }
      if (encoder.encode(mime).length > MAX_MESSAGE_BYTES) {
        throw refuse("E_CONTENT_TOO_LARGE", "the message is larger than 25 MiB")
      }
      const lines = headerBlock(mime)
      if (!lines) throw refuse("E_VALIDATION_ERROR", "mime_message is not a MIME message")
      if (!lines.some((l) => /^from:/i.test(l))) {
        throw refuse("E_FIELD_MISSING", "the message has no From header")
      }
      const existing = lines.find((l) => /^message-id:/i.test(l))
      return {
        from: from.address,
        recipients,
        messageId: existing?.slice(existing.indexOf(":") + 1).trim(),
        mime: (messageId: string) =>
          encoder.encode(existing ? mime : `Message-ID: ${messageId}\r\n${mime}`),
      }
    })
  }

  /** The steps `send` and `send_raw` share: key, JSON, size, policy, keeping and the answer. */
  private accept(
    bytes: Uint8Array,
    key: string | undefined,
    parse: (m: Record<string, unknown>) => {
      from: string
      recipients: string[]
      messageId?: string | undefined
      mime: (messageId: string) => Uint8Array
    },
  ): DevSent {
    if (bytes.length > MAX_EMAIL_BODY) {
      throw refuse("E_CONTENT_TOO_LARGE", "the request is too large", 413)
    }
    if (key !== undefined && (key.length < 1 || key.length > 255)) {
      throw refuse("E_VALIDATION_ERROR", "Idempotency-Key has 1 to 255 characters")
    }
    const body = new TextDecoder().decode(bytes)
    if (key !== undefined) {
      const seen = this.sentKeys.get(key)
      if (seen) {
        if (seen.body !== body) {
          throw refuse("E_VALIDATION_ERROR", "the key was used for another message", 409)
        }
        return { status: 200, headers: { "idempotent-replayed": "true" }, answer: seen.answer }
      }
    }
    let data: unknown
    try {
      data = JSON.parse(body)
    } catch {
      throw refuse("E_VALIDATION_ERROR", "the body is not valid JSON")
    }
    if (typeof data !== "object" || data === null || Array.isArray(data)) {
      throw refuse("E_VALIDATION_ERROR", "the body is a JSON object")
    }
    const parsed = parse(data as Record<string, unknown>)
    const id = randomUUID()
    const simple = id.replace(/-/g, "")
    const messageId =
      parsed.messageId ?? `<${simple}@${parsed.from.slice(parsed.from.lastIndexOf("@") + 1)}>`
    const message = parsed.mime(messageId)
    if (message.length > MAX_MESSAGE_BYTES) {
      throw refuse("E_CONTENT_TOO_LARGE", "the message is larger than 25 MiB")
    }
    this.checkPolicy(parsed.from, parsed.recipients, true)
    this.keep(id, parsed.from, parsed.recipients, message, key ?? null, { message_id: messageId })
    this.aliases.set(simple, id)
    this.aliases.set(messageId.toLowerCase(), id)
    const answer = { message_id: messageId, queued: parsed.recipients, suppressed_recipients: [] }
    if (key !== undefined) this.sentKeys.set(key, { body, answer })
    return { status: 200, headers: {}, answer }
  }

  /** Records a message: its view and events, the `.eml` file and the log line. */
  private keep(
    id: string,
    from: string,
    recipients: string[],
    message: Uint8Array,
    key: string | null,
    extra: Record<string, unknown> = {},
  ): Record<string, unknown> {
    const at = new Date(this.now()).toISOString()
    const view: Record<string, unknown> = {
      id,
      status: "sent",
      from,
      recipients,
      size: message.length,
      attempts: 1,
      last_error: null,
      idempotency_key: key,
      created_at: at,
      updated_at: at,
      next_attempt_at: null,
      sent_at: at,
      ...extra,
    }
    const events = [
      { id: `${id}-1`, type: "queued", recipient: null, detail: null, created_at: at },
      { id: `${id}-2`, type: "sent", recipient: null, detail: null, created_at: at },
    ]
    this.messages.set(id, { view, events })
    let where = ""
    if (this.dir) {
      const folder = join(this.dir, "email", this.name)
      mkdirSync(folder, { recursive: true })
      const path = join(folder, `${id}.eml`)
      writeFileSync(path, message)
      where = ` -> ${path}`
    }
    console.error(
      `opngw dev: email ${this.name}: ${id} from ${from} to ${recipients.join(", ")} (${message.length} bytes)${where}`,
    )
    return view
  }

  /** The binding's policy; `cloudflare` picks ADR-0117's codes over ADR-0108's. */
  private checkPolicy(from: string, recipients: string[], cloudflare: boolean): void {
    const p = this.policy
    if (p.allowedSenderAddresses) {
      const sender = addressOf(from)
      const domain = sender.slice(sender.lastIndexOf("@") + 1)
      const ok = p.allowedSenderAddresses.some((entry) => {
        const e = entry.trim().toLowerCase()
        return e.includes("@") ? e === sender : e === domain
      })
      if (!ok) {
        throw new RpcFailure(
          403,
          cloudflare ? "E_SENDER_NOT_VERIFIED" : "from_not_allowed",
          `${from} is not an allowed sender of ${this.name}`,
        )
      }
    }
    const allowed =
      p.destinationAddress !== undefined ? [p.destinationAddress] : p.allowedDestinationAddresses
    if (allowed) {
      const set = new Set(allowed.map((a) => a.trim().toLowerCase()))
      const refused = recipients.filter((r) => !set.has(addressOf(r)))
      if (refused.length) {
        throw new RpcFailure(
          403,
          cloudflare ? "E_RECIPIENT_NOT_ALLOWED" : "destination_not_allowed",
          `${refused.join(", ")} not allowed by ${this.name}`,
        )
      }
    }
  }

  /** A structured message as MIME (no Bcc header). */
  private build(id: string, m: Record<string, unknown>, to: string[], cc: string[]): Uint8Array {
    if (typeof m.subject !== "string" || !m.subject.trim()) throw invalid("subject is missing")
    const text = typeof m.text === "string" ? m.text : undefined
    const html = typeof m.html === "string" ? m.html : undefined
    if (text === undefined && html === undefined) throw invalid("text or html is missing")
    const attachments = m.attachments === undefined ? [] : m.attachments
    if (!Array.isArray(attachments)) throw invalid("attachments is a list")
    const head: string[] = [
      `From: ${m.from as string}`,
      `To: ${to.join(", ")}`,
      ...(cc.length ? [`Cc: ${cc.join(", ")}`] : []),
      ...(typeof m.reply_to === "string" ? [`Reply-To: ${m.reply_to}`] : []),
      `Subject: ${m.subject}`,
      `Date: ${new Date(this.now()).toUTCString()}`,
      `Message-ID: <${id}@opngw.dev>`,
      "MIME-Version: 1.0",
    ]
    if (m.headers !== undefined) {
      if (typeof m.headers !== "object" || m.headers === null || Array.isArray(m.headers)) {
        throw invalid("headers is an object")
      }
      for (const [k, v] of Object.entries(m.headers)) head.push(`${k}: ${String(v)}`)
    }
    const parts: { headers: string[]; body: string }[] = []
    if (text !== undefined)
      parts.push({
        headers: ["Content-Type: text/plain; charset=utf-8", "Content-Transfer-Encoding: 8bit"],
        body: text,
      })
    if (html !== undefined)
      parts.push({
        headers: ["Content-Type: text/html; charset=utf-8", "Content-Transfer-Encoding: 8bit"],
        body: html,
      })
    for (const a of attachments as Record<string, unknown>[]) {
      if (typeof a !== "object" || a === null || typeof a.filename !== "string") {
        throw invalid("an attachment needs a filename")
      }
      const content = base64(a.content, "an attachment's content")
      const disposition = a.disposition === "inline" ? "inline" : "attachment"
      parts.push({
        headers: [
          `Content-Type: ${typeof a.content_type === "string" ? a.content_type : "application/octet-stream"}`,
          `Content-Disposition: ${disposition}; filename="${a.filename}"`,
          ...(typeof a.content_id === "string" ? [`Content-ID: <${a.content_id}>`] : []),
          "Content-Transfer-Encoding: base64",
        ],
        body: wrap(encodeBase64(content)),
      })
    }
    const crlf = (s: string) => s.replace(/\r?\n/g, "\r\n")
    let out: string
    if (parts.length === 1) {
      out = [...head, ...parts[0]!.headers].join("\r\n") + "\r\n\r\n" + crlf(parts[0]!.body)
    } else {
      const boundary = `opngw-${id}`
      out =
        [...head, `Content-Type: multipart/mixed; boundary="${boundary}"`].join("\r\n") + "\r\n\r\n"
      for (const part of parts) {
        out += `--${boundary}\r\n${part.headers.join("\r\n")}\r\n\r\n${crlf(part.body)}\r\n`
      }
      out += `--${boundary}--\r\n`
    }
    return encoder.encode(out)
  }
}

function textPart(kind: "plain" | "html", body: string): { headers: string[]; body: string } {
  return {
    headers: [`Content-Type: text/${kind}; charset=utf-8`, "Content-Transfer-Encoding: 8bit"],
    body,
  }
}

/** One attachment of the builder (ADR-0117 §1) as a MIME part. */
function attachmentPart(value: unknown, i: number): { headers: string[]; body: string } {
  const field = `attachments[${i}]`
  if (typeof value !== "object" || value === null || Array.isArray(value)) {
    throw refuse("E_VALIDATION_ERROR", `${field} is an object`)
  }
  const a = value as Record<string, unknown>
  if (typeof a.filename !== "string" || a.filename.trim() === "") {
    throw refuse("E_VALIDATION_ERROR", `${field} needs a filename`)
  }
  if (typeof a.type !== "string" || a.type.trim() === "") {
    throw refuse("E_VALIDATION_ERROR", `${field} needs a type`)
  }
  if (a.disposition !== "attachment" && a.disposition !== "inline") {
    throw refuse("E_VALIDATION_ERROR", `${field}: disposition is attachment or inline`)
  }
  if (a.disposition === "inline" && (typeof a.content_id !== "string" || a.content_id === "")) {
    throw refuse("E_VALIDATION_ERROR", `${field}: an inline attachment needs a content_id`)
  }
  if (typeof a.content !== "string" || !BASE64.test(a.content)) {
    throw refuse("E_VALIDATION_ERROR", `${field}: content is base64`)
  }
  const content = decodeBase64(a.content)
  return {
    headers: [
      `Content-Type: ${a.type}`,
      `Content-Disposition: ${a.disposition}; filename="${a.filename.replace(/"/g, "")}"`,
      ...(typeof a.content_id === "string" ? [`Content-ID: <${a.content_id}>`] : []),
      "Content-Transfer-Encoding: base64",
    ],
    body: wrap(encodeBase64(content)),
  }
}

/** A message from its header lines and parts: one part as it is, several as multipart/mixed. */
function mimeOf(
  head: string[],
  parts: { headers: string[]; body: string }[],
  messageId: string,
): Uint8Array {
  const crlf = (s: string) => s.replace(/\r?\n/g, "\r\n")
  let out: string
  if (parts.length === 1) {
    out = [...head, ...parts[0]!.headers].join("\r\n") + "\r\n\r\n" + crlf(parts[0]!.body)
  } else {
    const boundary = `opngw-${messageId.replace(/[^A-Za-z0-9]/g, "")}`
    out =
      [...head, `Content-Type: multipart/mixed; boundary="${boundary}"`].join("\r\n") + "\r\n\r\n"
    for (const part of parts) {
      out += `--${boundary}\r\n${part.headers.join("\r\n")}\r\n\r\n${crlf(part.body)}\r\n`
    }
    out += `--${boundary}--\r\n`
  }
  return encoder.encode(out)
}

/** The number of Unicode code points of a text. */
function codePoints(text: string): number {
  return Array.from(text).length
}

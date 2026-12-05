/**
 * The dev runtime's email binding (opngw ADR-0108 §8): the binding's policy as opngw applies it
 * (`allowed_sender_addresses`, `destination_address`, `allowed_destination_addresses`), and every
 * message kept instead of sent: an `.eml` file under the state directory and one log line.
 */
import { randomUUID } from "node:crypto"
import { mkdirSync, writeFileSync } from "node:fs"
import { join } from "node:path"

import { decodeBase64, encodeBase64 } from "../base64.js"
import { invalid, RpcFailure } from "./state.js"

/** The largest request body the dev runtime takes for a message. */
export const MAX_EMAIL_BODY = 40 << 20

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

  constructor(
    private readonly name: string,
    private readonly policy: EmailPolicy,
    private readonly dir: string | undefined,
    private readonly now: () => number,
  ) {}

  /** `POST …/messages`: the answer's status, headers and view. */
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
    this.check(m.from, recipients)
    const at = new Date(this.now()).toISOString()
    const view: Record<string, unknown> = {
      id,
      status: "sent",
      from: m.from,
      recipients,
      size: message.length,
      attempts: 1,
      last_error: null,
      idempotency_key: key ?? null,
      created_at: at,
      updated_at: at,
      next_attempt_at: null,
      sent_at: at,
    }
    const events = [
      { id: `${id}-1`, type: "queued", recipient: null, detail: null, created_at: at },
      { id: `${id}-2`, type: "sent", recipient: null, detail: null, created_at: at },
    ]
    this.messages.set(id, { view, events })
    if (key !== undefined) this.keys.set(key, { body: text, id })
    let where = ""
    if (this.dir) {
      const folder = join(this.dir, "email", this.name)
      mkdirSync(folder, { recursive: true })
      const path = join(folder, `${id}.eml`)
      writeFileSync(path, message)
      where = ` -> ${path}`
    }
    console.error(
      `opngw dev: email ${this.name}: ${id} from ${m.from} to ${recipients.join(", ")} (${message.length} bytes)${where}`,
    )
    return { status: 202, headers: {}, view }
  }

  /** `GET …/messages/{id}`. */
  status(id: string): Record<string, unknown> {
    const stored = this.messages.get(id)
    if (!stored) throw new RpcFailure(404, "message_not_found", `no message ${id}`)
    return { ...stored.view, events: stored.events }
  }

  private check(from: string, recipients: string[]): void {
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
          "from_not_allowed",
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
          "destination_not_allowed",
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

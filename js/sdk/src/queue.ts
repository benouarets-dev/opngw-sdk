/**
 * Queues (opngw ADR-0090), shaped like Cloudflare Queues: a producer binding with `send` and
 * `sendBatch`, pull consumers with `pull` and `ack`, and the `MessageBatch` a push consumer's
 * `queue(batch, env, ctx)` handler gets.
 */
import { decodeBase64, encodeBase64 } from "./base64.js"
import { InvalidRequestError, TooLargeError } from "./errors.js"

/** How a message's body travels: JSON, text or bytes. Workers' `v8` is taken as JSON or bytes. */
export type QueueContentType = "json" | "text" | "bytes" | "v8"

/** Largest message, most messages and bytes of a batch, longest delay (Cloudflare's limits). */
export const QUEUE_MAX_MESSAGE = 128 << 10
export const QUEUE_MAX_BATCH = 100
export const QUEUE_MAX_BATCH_BYTES = 256 << 10
export const QUEUE_MAX_DELAY = 12 * 3600

export interface QueueSendOptions {
  contentType?: QueueContentType
  /** Seconds before the message can be delivered (0–43200). */
  delaySeconds?: number
}

export interface MessageSendRequest<B = unknown> {
  body: B
  contentType?: QueueContentType
  delaySeconds?: number
}

export interface QueueSendBatchOptions {
  /** Delay of messages without their own. */
  delaySeconds?: number
}

/** A message on the wire: `body` is the JSON value, the text, or base64 for bytes. */
export interface WireMessage {
  body: unknown
  content_type: "json" | "text" | "bytes"
  delay_seconds?: number
}

/** A message a pull leased. */
export interface PulledMessage<B = unknown> {
  id: string
  /** Pass it to `ack`/`retry`. */
  leaseId: string
  timestamp: Date
  attempts: number
  body: B
}

export interface QueuePullOptions {
  /** 1–100, default 10. */
  batchSize?: number
  /** Milliseconds before an unacknowledged message is delivered again; default 30 s. */
  visibilityTimeoutMs?: number
}

export interface QueueAckRequest {
  acks?: string[]
  retries?: { leaseId: string; delaySeconds?: number }[]
}

/** The calls behind a queue binding. */
export interface QueueBackend {
  send(messages: WireMessage[]): Promise<string[]>
  pull(options: QueuePullOptions): Promise<WirePulled[]>
  ack(request: QueueAckRequest): Promise<{ acked: number; retried: number }>
}

/** A pulled message on the wire. */
export interface WirePulled {
  id: string
  lease_id: string
  timestamp: number
  attempts: number
  content_type: string
  body: unknown
}

const encoder = new TextEncoder()

/** A message body in its wire form, with its size in bytes. */
export function wireMessage(
  body: unknown,
  contentType: QueueContentType | undefined,
  delaySeconds: number | undefined,
): { message: WireMessage; size: number } {
  let type: WireMessage["content_type"]
  if (contentType === undefined || contentType === "v8") {
    type = body instanceof ArrayBuffer || ArrayBuffer.isView(body) ? "bytes" : "json"
  } else if (contentType === "json" || contentType === "text" || contentType === "bytes") {
    type = contentType
  } else {
    throw new InvalidRequestError("invalid", `unknown content type ${String(contentType)}`)
  }
  let wire: unknown
  let size: number
  if (type === "bytes") {
    if (!(body instanceof ArrayBuffer || ArrayBuffer.isView(body))) {
      throw new InvalidRequestError("invalid", "a bytes message's body is an ArrayBuffer or view")
    }
    const bytes =
      body instanceof ArrayBuffer
        ? new Uint8Array(body)
        : new Uint8Array(body.buffer, body.byteOffset, body.byteLength)
    wire = encodeBase64(bytes)
    size = bytes.length
  } else if (type === "text") {
    if (typeof body !== "string") {
      throw new InvalidRequestError("invalid", "a text message's body is a string")
    }
    wire = body
    size = encoder.encode(body).length
  } else {
    const text = JSON.stringify(body)
    if (text === undefined) {
      throw new InvalidRequestError("invalid", "a json message's body must be JSON-serializable")
    }
    wire = body
    size = encoder.encode(text).length
  }
  if (size > QUEUE_MAX_MESSAGE) {
    throw new TooLargeError("too_large", "a message has at most 128 KiB")
  }
  if (
    delaySeconds !== undefined &&
    !(Number.isInteger(delaySeconds) && delaySeconds >= 0 && delaySeconds <= QUEUE_MAX_DELAY)
  ) {
    throw new InvalidRequestError("invalid", "delaySeconds is a whole number from 0 to 43200")
  }
  return {
    message: {
      body: wire,
      content_type: type,
      ...(delaySeconds !== undefined ? { delay_seconds: delaySeconds } : {}),
    },
    size,
  }
}

/** A message body from its wire form. */
export function messageBody(body: unknown, contentType: string): unknown {
  if (contentType !== "bytes") return body
  return decodeBase64(typeof body === "string" ? body : "").slice().buffer
}

/** A queue binding (`kind: queue`), like Cloudflare's `Queue` producer. */
export class QueueBinding<B = unknown> {
  readonly kind = "queue" as const
  readonly name: string
  private readonly backend: QueueBackend

  constructor(name: string, backend: QueueBackend) {
    this.name = name
    this.backend = backend
  }

  /** Sends one message; it is stored durably when the promise resolves. */
  async send(body: B, options: QueueSendOptions = {}): Promise<void> {
    const { message } = wireMessage(body, options.contentType, options.delaySeconds)
    await this.backend.send([message])
  }

  /** Sends up to 100 messages (256 KiB together) in one call, all or none. */
  async sendBatch(
    messages: Iterable<MessageSendRequest<B>>,
    options: QueueSendBatchOptions = {},
  ): Promise<void> {
    const wire: WireMessage[] = []
    let total = 0
    for (const m of messages) {
      const { message, size } = wireMessage(
        m.body,
        m.contentType,
        m.delaySeconds ?? options.delaySeconds,
      )
      wire.push(message)
      total += size
    }
    if (wire.length === 0) return
    if (wire.length > QUEUE_MAX_BATCH) {
      throw new TooLargeError("too_large", "a batch has at most 100 messages")
    }
    if (total > QUEUE_MAX_BATCH_BYTES) {
      throw new TooLargeError("too_large", "a batch has at most 256 KiB")
    }
    await this.backend.send(wire)
  }

  /** Leases up to `batchSize` messages (a pull consumer); acknowledge them with `ack`. */
  async pull(options: QueuePullOptions = {}): Promise<PulledMessage<B>[]> {
    const pulled = await this.backend.pull(options)
    return pulled.map((m) => ({
      id: m.id,
      leaseId: m.lease_id,
      timestamp: new Date(m.timestamp),
      attempts: m.attempts,
      body: messageBody(m.body, m.content_type) as B,
    }))
  }

  /** Deletes acknowledged messages and returns retried ones to the queue (after a delay). */
  async ack(request: QueueAckRequest | string[]): Promise<{ acked: number; retried: number }> {
    return this.backend.ack(Array.isArray(request) ? { acks: request } : request)
  }
}

/** A message of a pushed batch, like Cloudflare's `Message`. */
export interface Message<B = unknown> {
  readonly id: string
  readonly timestamp: Date
  readonly body: B
  readonly attempts: number
  readonly ack: () => void
  readonly retry: (options?: { delaySeconds?: number }) => void
}

/** A pushed batch, like Cloudflare's `MessageBatch`. */
export interface MessageBatch<B = unknown> {
  readonly queue: string
  readonly messages: readonly Message<B>[]
  readonly ackAll: () => void
  readonly retryAll: (options?: { delaySeconds?: number }) => void
}

/** What a consumer answers (ADR-0090): acknowledged ids and retried ones with their delay. */
export interface QueueAnswer {
  ack: string[]
  retry: { id: string; delay_seconds?: number }[]
  error?: string
}

/**
 * The batch of a `POST /.opngw/v1/queue` body and how to answer it: the first decision per
 * message wins, `ackAll`/`retryAll` decide the rest; undecided messages are acknowledged after
 * the handler returns and retried after it throws.
 */
export function messageBatch<B = unknown>(
  body: Record<string, unknown>,
): { batch: MessageBatch<B>; answer: (failed: boolean) => QueueAnswer } {
  const decided = new Map<string, { ack: true } | { delay: number | undefined }>()
  const decide = (id: string, decision: { ack: true } | { delay: number | undefined }) => {
    if (!decided.has(id)) decided.set(id, decision)
  }
  const raw = Array.isArray(body.messages) ? (body.messages as Record<string, unknown>[]) : []
  const messages: Message<B>[] = raw.map((m) => {
    const id = String(m.id)
    return {
      id,
      timestamp: new Date(Number(m.timestamp ?? Date.now())),
      attempts: Number(m.attempts ?? 1),
      body: messageBody(m.body, typeof m.content_type === "string" ? m.content_type : "json") as B,
      ack: () => decide(id, { ack: true }),
      retry: (options) => decide(id, { delay: options?.delaySeconds }),
    }
  })
  return {
    batch: {
      queue: typeof body.queue === "string" ? body.queue : "",
      messages,
      ackAll: () => messages.forEach((m) => m.ack()),
      retryAll: (options) => messages.forEach((m) => m.retry(options)),
    },
    answer: (failed) => {
      const out: QueueAnswer = { ack: [], retry: [] }
      for (const m of messages) {
        const d = decided.get(m.id) ?? (failed ? { delay: undefined } : { ack: true as const })
        if ("ack" in d) out.ack.push(m.id)
        else
          out.retry.push(
            d.delay === undefined ? { id: m.id } : { id: m.id, delay_seconds: d.delay },
          )
      }
      return out
    },
  }
}

/** A queue in memory, for tests and local development (pull only; nothing pushes). */
export function memoryQueueBackend(now: () => number = Date.now): QueueBackend {
  interface Stored {
    id: string
    seq: number
    message: WireMessage
    enqueued: number
    visible: number
    attempts: number
    lease?: string
    leaseUntil?: number
  }
  const stored: Stored[] = []
  let seq = 0
  const random = () => Math.random().toString(36).slice(2) + Math.random().toString(36).slice(2)
  return {
    send(messages) {
      const ids = messages.map((message) => {
        const id = random()
        stored.push({
          id,
          seq: seq++,
          message,
          enqueued: now(),
          visible: now() + (message.delay_seconds ?? 0) * 1000,
          attempts: 0,
        })
        return id
      })
      return Promise.resolve(ids)
    },
    pull({ batchSize = 10, visibilityTimeoutMs = 30_000 }) {
      const lease = random()
      const t = now()
      const ready = stored
        .filter((s) => s.visible <= t && (s.leaseUntil === undefined || s.leaseUntil <= t))
        .sort((a, b) => a.seq - b.seq)
        .slice(0, batchSize)
      return Promise.resolve(
        ready.map((s) => {
          s.lease = lease
          s.leaseUntil = t + visibilityTimeoutMs
          s.attempts += 1
          return {
            id: s.id,
            lease_id: `${lease}.${s.id}`,
            timestamp: s.enqueued,
            attempts: s.attempts,
            content_type: s.message.content_type,
            body: s.message.body,
          }
        }),
      )
    },
    ack({ acks = [], retries = [] }) {
      const find = (leaseId: string) => {
        const [lease, id] = leaseId.split(".")
        return stored.findIndex((s) => s.id === id && s.lease === lease)
      }
      let acked = 0
      let retried = 0
      for (const a of acks) {
        const i = find(a)
        if (i >= 0) {
          stored.splice(i, 1)
          acked++
        }
      }
      for (const r of retries) {
        const i = find(r.leaseId)
        const s = stored[i]
        if (s) {
          delete s.lease
          delete s.leaseUntil
          s.visible = now() + (r.delaySeconds ?? 0) * 1000
          retried++
        }
      }
      return Promise.resolve({ acked, retried })
    },
  }
}

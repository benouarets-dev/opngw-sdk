import { mkdtempSync, readdirSync, readFileSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import { afterEach, describe, expect, it, vi } from "vitest"

import { decodeBase64 } from "../src/base64.js"
import { DevClock, startDevRuntime, type DevRuntime } from "../src/dev/index.js"
import type { EmailBinding } from "../src/email-binding.js"
import { EmailMessage } from "../src/email.js"
import { createEnv, email } from "../src/env.js"
import {
  InvalidRequestError,
  MessageNotFoundError,
  NotFoundError,
  OpngwError,
  RateLimitedError,
  RejectedError,
  TooLargeError,
  UnavailableError,
  WrongKindError,
} from "../src/errors.js"

interface Seen {
  url: string
  method: string
  headers: Headers
  body: Record<string, unknown> | undefined
}

function problem(status: number, code: string, headers: Record<string, string> = {}): Response {
  return Response.json(
    { error: { code, message: code } },
    { status, headers: { "x-opngw-error": code, ...headers } },
  )
}

const VIEW = {
  id: "m-1",
  status: "queued",
  from: "noreply@example.com",
  recipients: ["a@example.org"],
  size: 321,
  attempts: 0,
  last_error: null,
  idempotency_key: null,
  created_at: "2026-12-05T10:00:00Z",
  sent_at: null,
}

/** A stand-in for the proxy's email calls. */
function fakeEmail(answer?: (seen: Seen) => Response | undefined) {
  const seen: Seen[] = []
  const fetch = async (input: string, init?: RequestInit) => {
    const text = init?.body ? await new Response(init.body).text() : ""
    const call: Seen = {
      url: input,
      method: init?.method ?? "GET",
      headers: new Headers(init?.headers),
      body: text ? (JSON.parse(text) as Record<string, unknown>) : undefined,
    }
    seen.push(call)
    const special = answer?.(call)
    if (special) return special
    const path = new URL(input).pathname
    if (path === "/v1/email/mail/messages") return Response.json(VIEW, { status: 202 })
    if (path === "/v1/email/mail/messages/m-1") {
      return Response.json({
        ...VIEW,
        status: "sent",
        sent_at: "2026-12-05T10:00:01Z",
        next_attempt_at: null,
        events: [
          { id: "e1", type: "queued", recipient: null, detail: null, created_at: "t1" },
          {
            id: "e2",
            type: "sent",
            recipient: "a@example.org",
            detail: "250 ok",
            created_at: "t2",
          },
        ],
      })
    }
    if (path.startsWith("/v1/email/mail/messages/")) return problem(404, "message_not_found")
    return problem(404, "unknown_call")
  }
  const env = createEnv({
    url: "http://proxy",
    vars: { OPNGW_BINDINGS: JSON.stringify({ mail: { kind: "email" }, db: { kind: "sqlite" } }) },
    fetch,
  })
  return { seen, env, mail: email("mail", env) }
}

describe("email binding", () => {
  it("sends a structured message with attachments as the RPC takes it", async () => {
    const { seen, mail } = fakeEmail()
    const result = await mail.send({
      from: "Example <noreply@example.com>",
      to: "a@example.org",
      cc: ["c@example.org"],
      replyTo: "help@example.com",
      subject: "Hi",
      text: "Hello",
      html: "<p>Hello</p>",
      headers: { "X-Campaign": "7" },
      attachments: [
        { filename: "a.txt", content: "hällo" },
        {
          filename: "logo.png",
          content: new Uint8Array([1, 2, 3]),
          contentType: "image/png",
          disposition: "inline",
          contentId: "logo",
        },
      ],
      unsubscribe: false,
      idempotencyKey: "order-7",
    })
    expect(result).toMatchObject({
      id: "m-1",
      status: "queued",
      from: "noreply@example.com",
      recipients: ["a@example.org"],
      size: 321,
      attempts: 0,
      createdAt: "2026-12-05T10:00:00Z",
      replayed: false,
    })
    expect(result.lastError).toBeUndefined()
    expect(result.view.idempotency_key).toBeNull()
    const call = seen[0]!
    expect(call.method).toBe("POST")
    expect(call.url).toBe("http://proxy/v1/email/mail/messages")
    expect(call.headers.get("idempotency-key")).toBe("order-7")
    expect(call.headers.get("content-type")).toBe("application/json")
    expect(call.body).toEqual({
      from: "Example <noreply@example.com>",
      to: ["a@example.org"],
      cc: ["c@example.org"],
      reply_to: "help@example.com",
      subject: "Hi",
      text: "Hello",
      html: "<p>Hello</p>",
      headers: { "X-Campaign": "7" },
      attachments: [
        { filename: "a.txt", content: "aMOkbGxv" },
        {
          filename: "logo.png",
          content: "AQID",
          content_type: "image/png",
          disposition: "inline",
          content_id: "logo",
        },
      ],
      unsubscribe: false,
    })
  })

  it("sends raw messages: EmailMessage, sendRaw and Cloudflare's EmailMessage with a stream", async () => {
    const { seen, mail } = fakeEmail()
    const mime = "From: a@example.com\r\nTo: b@example.org\r\nSubject: x\r\n\r\nhi\r\n"
    await mail.send(new EmailMessage("a@example.com", "b@example.org", mime))
    await mail.sendRaw(
      "a@example.com",
      ["b@example.org", "c@example.org"],
      new TextEncoder().encode(mime),
      {
        idempotencyKey: "k",
      },
    )
    // Cloudflare's `new EmailMessage(from, to, raw)` from `cloudflare:email`: readable fields,
    // raw a ReadableStream.
    class CloudflareEmailMessage {
      constructor(
        readonly from: string,
        readonly to: string,
        readonly raw: ReadableStream<Uint8Array>,
      ) {}
    }
    await mail.send(
      new CloudflareEmailMessage("a@example.com", "b@example.org", new Response(mime).body!),
    )
    for (const call of seen) {
      expect(Object.keys(call.body!).sort()).toEqual(["from", "raw", "to"])
      expect(new TextDecoder().decode(decodeBase64(call.body!.raw as string))).toBe(mime)
    }
    expect(seen[0]!.body!.to).toEqual(["b@example.org"])
    expect(seen[1]!.body!.to).toEqual(["b@example.org", "c@example.org"])
    expect(seen[1]!.headers.get("idempotency-key")).toBe("k")
    expect(seen[2]!.headers.get("idempotency-key")).toBeNull()
  })

  it("reports an idempotent replay", async () => {
    const { mail } = fakeEmail(() =>
      Response.json(VIEW, { status: 200, headers: { "idempotent-replayed": "true" } }),
    )
    const result = await mail.send({
      from: "a@example.com",
      to: "b@example.org",
      subject: "s",
      text: "t",
    })
    expect(result.replayed).toBe(true)
  })

  it("reads a message's status with its events", async () => {
    const { seen, mail } = fakeEmail()
    const status = await mail.status("m-1")
    expect(seen[0]!.method).toBe("GET")
    expect(status.status).toBe("sent")
    expect(status.sentAt).toBe("2026-12-05T10:00:01Z")
    expect(status.events).toEqual([
      { id: "e1", type: "queued", createdAt: "t1" },
      { id: "e2", type: "sent", recipient: "a@example.org", detail: "250 ok", createdAt: "t2" },
    ])
    expect("events" in status.view).toBe(false)
    const missing = mail.status("nope")
    await expect(missing).rejects.toBeInstanceOf(MessageNotFoundError)
    await expect(mail.status("nope")).rejects.toBeInstanceOf(NotFoundError)
  })

  it("maps the email service's errors", async () => {
    const cases: [Response, unknown, string][] = [
      [problem(403, "from_not_allowed"), RejectedError, "from_not_allowed"],
      [problem(403, "destination_not_allowed"), RejectedError, "destination_not_allowed"],
      [problem(422, "domain_not_verified"), RejectedError, "domain_not_verified"],
      [problem(422, "recipient_suppressed"), RejectedError, "recipient_suppressed"],
      [problem(429, "rate_limited", { "retry-after": "30" }), RateLimitedError, "rate_limited"],
      [problem(429, "queue_full"), RateLimitedError, "queue_full"],
      [
        new Response(null, { status: 429, headers: { "retry-after": "5" } }),
        RateLimitedError,
        "rate_limited",
      ],
      [problem(409, "idempotency_conflict"), OpngwError, "idempotency_conflict"],
      [problem(413, "too_large"), TooLargeError, "too_large"],
      [problem(400, "invalid"), InvalidRequestError, "invalid"],
      [problem(503, "unavailable"), UnavailableError, "unavailable"],
    ]
    for (const [response, type, code] of cases) {
      const { mail } = fakeEmail(() => response.clone())
      const error = await mail
        .send({ from: "a@example.com", to: "b@example.org", subject: "s", text: "t" })
        .catch((e: unknown) => e)
      expect(error).toBeInstanceOf(type)
      expect((error as OpngwError).code).toBe(code)
      expect((error as OpngwError).status).toBe(response.status)
    }
    const { mail } = fakeEmail(() => problem(429, "rate_limited", { "retry-after": "30" }))
    const limited = (await mail
      .sendRaw("a@example.com", "b@example.org", "x")
      .catch((e: unknown) => e)) as RateLimitedError
    expect(limited.retryAfter).toBe(30)
    const { mail: other } = fakeEmail(() => problem(429, "queue_full"))
    const full = (await other
      .sendRaw("a@example.com", "b@example.org", "x")
      .catch((e: unknown) => e)) as RateLimitedError
    expect(full.retryAfter).toBeUndefined()
  })

  it("refuses incomplete messages before sending", async () => {
    const { seen, mail, env } = fakeEmail()
    const bad: Promise<unknown>[] = [
      mail.send({ from: "", to: "b@example.org", subject: "s", text: "t" }),
      mail.send({ from: "a@example.com", to: [], subject: "s", text: "t" }),
      mail.send({
        from: "a@example.com",
        to: "b@example.org",
        subject: "s",
        text: "t",
        idempotencyKey: "",
      }),
      mail.sendRaw("a@example.com", "b@example.org", "x", { idempotencyKey: "k".repeat(256) }),
      mail.sendRaw("a@example.com", "b@example.org", new Uint8Array()),
      mail.status(""),
    ]
    for (const p of bad) await expect(p).rejects.toBeInstanceOf(InvalidRequestError)
    expect(seen).toHaveLength(0)
    expect(() => email("db", env)).toThrow(WrongKindError)
  })
})

describe("dev runtime email", () => {
  const open: DevRuntime<never>[] = []
  afterEach(async () => {
    await Promise.all(open.splice(0).map((r) => r.close()))
    vi.restoreAllMocks()
  })

  it("keeps each message as an .eml file and applies the binding's policy", async () => {
    const log = vi.spyOn(console, "error").mockImplementation(() => undefined)
    const dir = mkdtempSync(join(tmpdir(), "opngw-dev-email-"))
    const runtime = await startDevRuntime<never>({
      dir,
      clock: new DevClock(new Date("2026-12-05T10:00:00Z")),
      bindings: {
        mail: {
          kind: "email",
          allowedSenderAddresses: ["noreply@example.com", "example.net"],
          allowedDestinationAddresses: ["ops@example.org", "dev@example.org"],
        },
        fixed: { kind: "email", destinationAddress: "ops@example.org" },
      },
    })
    open.push(runtime)
    const mail = runtime.env<{ mail: EmailBinding }>().mail
    const sent = await mail.send({
      from: "Example <NoReply@example.com>",
      to: "ops@example.org",
      bcc: ["dev@example.org"],
      subject: "Report",
      text: "All good",
      html: "<p>All good</p>",
      attachments: [{ filename: "r.csv", content: "a,b\n1,2\n", contentType: "text/csv" }],
      idempotencyKey: "report-1",
    })
    expect(sent).toMatchObject({
      status: "sent",
      recipients: ["ops@example.org", "dev@example.org"],
      attempts: 1,
      replayed: false,
    })
    const file = join(dir, "email", "mail", `${sent.id}.eml`)
    const eml = readFileSync(file, "utf8")
    expect(eml).toContain("Subject: Report\r\n")
    expect(eml).toContain("To: ops@example.org\r\n")
    expect(eml).not.toContain("dev@example.org")
    expect(eml).toContain('Content-Disposition: attachment; filename="r.csv"')
    expect(eml).toContain(Buffer.from("a,b\n1,2\n").toString("base64"))
    expect(sent.size).toBe(Buffer.byteLength(eml))
    expect(log).toHaveBeenCalledWith(
      expect.stringContaining(`opngw dev: email mail: ${sent.id} from`),
    )

    const again = await mail.send({
      from: "Example <NoReply@example.com>",
      to: "ops@example.org",
      bcc: ["dev@example.org"],
      subject: "Report",
      text: "All good",
      html: "<p>All good</p>",
      attachments: [{ filename: "r.csv", content: "a,b\n1,2\n", contentType: "text/csv" }],
      idempotencyKey: "report-1",
    })
    expect(again).toMatchObject({ id: sent.id, replayed: true })
    await expect(
      mail.send({
        from: "noreply@example.com",
        to: "ops@example.org",
        subject: "x",
        text: "y",
        idempotencyKey: "report-1",
      }),
    ).rejects.toMatchObject({ code: "idempotency_conflict", status: 409 })

    const raw = await mail.sendRaw(
      "x@example.net",
      "dev@example.org",
      "Subject: raw\r\n\r\nbody\r\n",
    )
    expect(readFileSync(join(dir, "email", "mail", `${raw.id}.eml`), "utf8")).toBe(
      "Subject: raw\r\n\r\nbody\r\n",
    )
    expect(readdirSync(join(dir, "email", "mail"))).toHaveLength(2)

    await expect(
      mail.send({ from: "other@example.com", to: "ops@example.org", subject: "x", text: "y" }),
    ).rejects.toBeInstanceOf(RejectedError)
    await expect(
      mail.send({
        from: "noreply@example.com",
        to: "stranger@example.org",
        subject: "x",
        text: "y",
      }),
    ).rejects.toMatchObject({ code: "destination_not_allowed", status: 403 })
    const fixed = runtime.env<{ fixed: EmailBinding }>().fixed
    await expect(
      fixed.sendRaw("a@example.com", ["ops@example.org", "dev@example.org"], "x"),
    ).rejects.toMatchObject({ code: "destination_not_allowed" })
    await expect(fixed.sendRaw("a@example.com", "OPS@example.org", "x")).resolves.toMatchObject({
      status: "sent",
    })
    await expect(
      mail.send({ from: "noreply@example.com", to: "ops@example.org", subject: "", text: "y" }),
    ).rejects.toBeInstanceOf(InvalidRequestError)

    const status = await mail.status(sent.id)
    expect(status.events.map((e) => e.type)).toEqual(["queued", "sent"])
    await expect(mail.status("missing")).rejects.toBeInstanceOf(MessageNotFoundError)
    expect(JSON.parse(runtime.bindingsJson())).toMatchObject({ mail: { kind: "email" } })
  })

  it("refuses both destination fields", async () => {
    await expect(
      startDevRuntime<never>({
        bindings: {
          mail: {
            kind: "email",
            destinationAddress: "a@example.org",
            allowedDestinationAddresses: ["a@example.org"],
          },
        },
      }),
    ).rejects.toThrow(/exclude each other/)
  })
})

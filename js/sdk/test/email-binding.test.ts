import { mkdtempSync, readdirSync, readFileSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import { afterEach, describe, expect, it, vi } from "vitest"

import { DevClock, startDevRuntime, type DevRuntime } from "../src/dev/index.js"
import type { EmailBinding, EmailMessageBuilder } from "../src/email-binding.js"
import { EmailMessage } from "../src/email.js"
import { createEnv, email } from "../src/env.js"
import {
  BindingNotFoundError,
  EmailSendError,
  MessageNotFoundError,
  NotFoundError,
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
    { error: { code, message: `${code} happened` } },
    { status, headers: { "x-opngw-error": code, ...headers } },
  )
}

const SENT = {
  message_id: "<0193aa00bb11cc22dd33ee44ff550066@example.com>",
  queued: ["a@example.org"],
  suppressed_recipients: [],
}

const VIEW = {
  id: "0193aa00-bb11-cc22-dd33-ee44ff550066",
  status: "sent",
  from: "noreply@example.com",
  recipients: ["a@example.org"],
  size: 321,
  attempts: 1,
  last_error: null,
  created_at: "2026-12-05T10:00:00Z",
  sent_at: "2026-12-05T10:00:01Z",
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
    if (path === "/v1/email/mail/send" || path === "/v1/email/mail/send_raw") {
      return Response.json(SENT)
    }
    if (path === "/v1/email/mail/messages/0193aa00bb11cc22dd33ee44ff550066") {
      return Response.json({
        ...VIEW,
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
  it("sends Cloudflare's builder as the RPC's snake case body and answers {messageId}", async () => {
    const { seen, mail } = fakeEmail()
    const result = await mail.send({
      from: { email: "noreply@example.com", name: "Example" },
      to: ["a@example.org", { email: "b@example.org", name: "B" }],
      cc: "c@example.org",
      bcc: { email: "d@example.org", name: "" },
      replyTo: { email: "help@example.com", name: "Help" },
      subject: "Hi",
      text: "Hello",
      html: "<p>Hello</p>",
      headers: { "X-Campaign": "7" },
      attachments: [
        { content: "aGk=", filename: "a.txt", type: "text/plain", disposition: "attachment" },
        {
          content: new Uint8Array([1, 2, 3]),
          filename: "logo.png",
          type: "image/png",
          disposition: "inline",
          contentId: "logo",
        },
        {
          content: new Uint8Array([0, 255, 1, 2]).buffer,
          filename: "b.bin",
          type: "application/octet-stream",
          disposition: "attachment",
        },
        {
          content: new DataView(new Uint8Array([9, 8, 7, 6]).buffer, 1, 2),
          filename: "c.bin",
          type: "application/octet-stream",
          disposition: "attachment",
        },
      ],
    })
    expect(result).toEqual({ messageId: SENT.message_id })
    const call = seen[0]!
    expect(call.method).toBe("POST")
    expect(call.url).toBe("http://proxy/v1/email/mail/send")
    expect(call.headers.get("idempotency-key")).toBeNull()
    expect(call.headers.get("content-type")).toBe("application/json")
    expect(call.body).toEqual({
      from: { address: "noreply@example.com", name: "Example" },
      to: ["a@example.org", { address: "b@example.org", name: "B" }],
      cc: "c@example.org",
      bcc: { address: "d@example.org", name: "" },
      reply_to: { address: "help@example.com", name: "Help" },
      subject: "Hi",
      text: "Hello",
      html: "<p>Hello</p>",
      headers: { "X-Campaign": "7" },
      attachments: [
        { content: "aGk=", filename: "a.txt", type: "text/plain", disposition: "attachment" },
        {
          content: "AQID",
          filename: "logo.png",
          type: "image/png",
          disposition: "inline",
          content_id: "logo",
        },
        {
          content: "AP8BAg==",
          filename: "b.bin",
          type: "application/octet-stream",
          disposition: "attachment",
        },
        {
          content: "CAc=",
          filename: "c.bin",
          type: "application/octet-stream",
          disposition: "attachment",
        },
      ],
    })
  })

  it("sends the idempotency key and unsubscribe (opngw's)", async () => {
    const { seen, mail } = fakeEmail()
    const message: EmailMessageBuilder = {
      from: "a@example.com",
      to: "b@example.org",
      subject: "s",
      text: "t",
      unsubscribe: true,
      idempotencyKey: "order-7",
    }
    await mail.send(message)
    await mail.send(message, { idempotencyKey: "other" })
    expect(seen[0]!.headers.get("idempotency-key")).toBe("order-7")
    expect(seen[1]!.headers.get("idempotency-key")).toBe("other")
    expect(seen[0]!.body).toEqual({
      from: "a@example.com",
      to: "b@example.org",
      subject: "s",
      text: "t",
      unsubscribe: true,
    })
  })

  it("still takes ADR-0108's deprecated shape", async () => {
    const { seen, mail } = fakeEmail()
    await mail.send({
      from: "a@example.com",
      to: ["b@example.org"],
      subject: "s",
      text: "t",
      attachments: [{ filename: "a.txt", content: "hällo" }],
    })
    expect(seen[0]!.body!.attachments).toEqual([
      {
        content: "aMOkbGxv",
        filename: "a.txt",
        type: "application/octet-stream",
        disposition: "attachment",
      },
    ])
  })

  it("sends raw messages to send_raw: EmailMessage, sendRaw and Cloudflare's EmailMessage with a stream", async () => {
    const { seen, mail } = fakeEmail()
    const mime = "From: a@example.com\r\nTo: b@example.org\r\nSubject: x\r\n\r\nhi\r\n"
    expect(await mail.send(new EmailMessage("a@example.com", "b@example.org", mime))).toEqual({
      messageId: SENT.message_id,
    })
    await mail.sendRaw(
      "a@example.com",
      ["b@example.org", "c@example.org"],
      new TextEncoder().encode(mime),
      { idempotencyKey: "k" },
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
      expect(call.url).toBe("http://proxy/v1/email/mail/send_raw")
      expect(Object.keys(call.body!).sort()).toEqual(["from", "mime_message", "recipients"])
      expect(call.body!.mime_message).toBe(mime)
    }
    expect(seen[0]!.body!.recipients).toEqual(["b@example.org"])
    expect(seen[1]!.body!.recipients).toEqual(["b@example.org", "c@example.org"])
    expect(seen[1]!.headers.get("idempotency-key")).toBe("k")
    expect(seen[2]!.headers.get("idempotency-key")).toBeNull()
  })

  it("reads a message's status by its messageId", async () => {
    const { seen, mail } = fakeEmail()
    const status = await mail.status(SENT.message_id)
    expect(seen[0]!.method).toBe("GET")
    expect(seen[0]!.url).toBe(
      "http://proxy/v1/email/mail/messages/0193aa00bb11cc22dd33ee44ff550066",
    )
    expect(status.status).toBe("sent")
    expect(status.sentAt).toBe("2026-12-05T10:00:01Z")
    expect(status.events).toEqual([
      { id: "e1", type: "queued", createdAt: "t1" },
      { id: "e2", type: "sent", recipient: "a@example.org", detail: "250 ok", createdAt: "t2" },
    ])
    expect("events" in status.view).toBe(false)
    await expect(mail.status("nope")).rejects.toBeInstanceOf(MessageNotFoundError)
    await expect(mail.status("nope")).rejects.toBeInstanceOf(NotFoundError)
  })

  it("throws the email service's E_* codes as an Error with code", async () => {
    const cases: [number, string][] = [
      [400, "E_VALIDATION_ERROR"],
      [400, "E_TOO_MANY_RECIPIENTS"],
      [400, "E_TOO_MANY_ATTACHMENTS"],
      [400, "E_HEADER_NOT_ALLOWED"],
      [400, "E_CONTENT_TOO_LARGE"],
      [400, "E_RECIPIENT_SUPPRESSED"],
      [403, "E_SENDER_NOT_VERIFIED"],
      [403, "E_RECIPIENT_NOT_ALLOWED"],
      [403, "E_SENDER_DOMAIN_NOT_AVAILABLE"],
      [409, "E_EMAIL_SENDING_NOT_READY"],
      [500, "E_INTERNAL_SERVER_ERROR"],
    ]
    for (const [status, code] of cases) {
      const { mail } = fakeEmail(() => problem(status, code))
      const error = await mail
        .send({ from: "a@example.com", to: "b@example.org", subject: "s", text: "t" })
        .catch((e: unknown) => e)
      expect(error).toBeInstanceOf(Error)
      expect(error).toBeInstanceOf(EmailSendError)
      expect((error as EmailSendError).code).toBe(code)
      expect((error as EmailSendError).message).toBe(`${code} happened`)
      expect((error as EmailSendError).status).toBe(status)
    }
    const { mail } = fakeEmail(() => problem(429, "E_RATE_LIMIT_EXCEEDED", { "retry-after": "30" }))
    const limited = (await mail
      .send(new EmailMessage("a@example.com", "b@example.org", "x"))
      .catch((e: unknown) => e)) as EmailSendError
    expect(limited.code).toBe("E_RATE_LIMIT_EXCEEDED")
    expect(limited.retryAfter).toBe(30)
    // The code from the header alone.
    const { mail: bare } = fakeEmail(
      () =>
        new Response("", { status: 403, headers: { "x-opngw-error": "E_SENDER_NOT_VERIFIED" } }),
    )
    await expect(
      bare.send({ from: "a@example.com", to: "b@example.org", subject: "s", text: "t" }),
    ).rejects.toMatchObject({ code: "E_SENDER_NOT_VERIFIED" })
    // The proxy's own size limit is E_CONTENT_TOO_LARGE too.
    const { mail: big } = fakeEmail(() => problem(413, "too_large"))
    await expect(
      big.send({ from: "a@example.com", to: "b@example.org", subject: "s", text: "t" }),
    ).rejects.toMatchObject({ code: "E_CONTENT_TOO_LARGE", status: 413 })
    // Installation faults stay the SDK's errors.
    const { mail: missing } = fakeEmail(() => problem(404, "binding_not_found"))
    await expect(
      missing.send({ from: "a@example.com", to: "b@example.org", subject: "s", text: "t" }),
    ).rejects.toBeInstanceOf(BindingNotFoundError)
    const { mail: down } = fakeEmail(() => problem(503, "unavailable"))
    await expect(
      down.send({ from: "a@example.com", to: "b@example.org", subject: "s", text: "t" }),
    ).rejects.toBeInstanceOf(UnavailableError)
  })

  it("throws a TypeError without code for arguments that do not match the interface", async () => {
    const { seen, mail, env } = fakeEmail()
    const base = { from: "a@example.com", to: "b@example.org", subject: "s", text: "t" }
    const bad: unknown[] = [
      null,
      "text",
      { ...base, to: undefined },
      { ...base, to: [] },
      { ...base, from: undefined },
      { ...base, from: "" },
      { ...base, from: { email: "a@example.com" } },
      { ...base, to: [{ email: "b@example.org" }] },
      { ...base, replyTo: { name: "x" } },
      { ...base, subject: 7 },
      { ...base, headers: { "X-A": 1 } },
      { ...base, attachments: {} },
      {
        ...base,
        attachments: [{ content: "aGk=", filename: "a", type: "text/plain", disposition: "x" }],
      },
      {
        ...base,
        attachments: [
          { content: "aGk=", filename: "a", type: "text/plain", disposition: "inline" },
        ],
      },
      {
        ...base,
        attachments: [{ content: 5, filename: "a", type: "text/plain", disposition: "attachment" }],
      },
      { ...base, idempotencyKey: "" },
    ]
    for (const message of bad) {
      const error = await mail.send(message as EmailMessageBuilder).catch((e: unknown) => e)
      expect(error, JSON.stringify(message)).toBeInstanceOf(TypeError)
      expect((error as { code?: unknown }).code).toBeUndefined()
    }
    await expect(mail.sendRaw("a@example.com", [], "x")).rejects.toBeInstanceOf(TypeError)
    await expect(mail.sendRaw("a@example.com", "b@example.org", "")).rejects.toBeInstanceOf(
      TypeError,
    )
    await expect(
      mail.sendRaw("a@example.com", "b@example.org", "x", { idempotencyKey: "k".repeat(256) }),
    ).rejects.toBeInstanceOf(TypeError)
    await expect(mail.status("")).rejects.toBeInstanceOf(TypeError)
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

  async function start(dir?: string) {
    vi.spyOn(console, "error").mockImplementation(() => undefined)
    const runtime = await startDevRuntime<never>({
      ...(dir ? { dir } : {}),
      clock: new DevClock(new Date("2026-12-05T10:00:00Z")),
      bindings: {
        mail: {
          kind: "email",
          allowedSenderAddresses: ["noreply@example.com", "example.net"],
          allowedDestinationAddresses: ["ops@example.org", "dev@example.org"],
        },
        open: { kind: "email" },
        fixed: { kind: "email", destinationAddress: "ops@example.org" },
      },
    })
    open.push(runtime)
    return runtime
  }

  it("keeps each message as an .eml file, answers {messageId} and applies the policy", async () => {
    const dir = mkdtempSync(join(tmpdir(), "opngw-dev-email-"))
    const runtime = await start(dir)
    const mail = runtime.env<{ mail: EmailBinding }>().mail
    const message: EmailMessageBuilder = {
      from: { email: "NoReply@example.com", name: "Example" },
      to: "ops@example.org",
      bcc: ["dev@example.org"],
      subject: "Report",
      text: "All good",
      html: "<p>All good</p>",
      headers: { "X-Report": "1", "List-Unsubscribe": "<https://example.com/u>" },
      attachments: [
        {
          content: new TextEncoder().encode("a,b\n1,2\n"),
          filename: "r.csv",
          type: "text/csv",
          disposition: "attachment",
        },
      ],
      idempotencyKey: "report-1",
    }
    const sent = await mail.send(message)
    expect(Object.keys(sent)).toEqual(["messageId"])
    expect(sent.messageId).toMatch(/^<[0-9a-f]{32}@example\.com>$/)
    const status = await mail.status(sent.messageId)
    expect(status.recipients).toEqual(["ops@example.org", "dev@example.org"])
    expect(status.events.map((e) => e.type)).toEqual(["queued", "sent"])
    const eml = readFileSync(join(dir, "email", "mail", `${status.id}.eml`), "utf8")
    expect(eml).toContain('From: "Example" <NoReply@example.com>\r\n')
    expect(eml).toContain("Subject: Report\r\n")
    expect(eml).toContain("To: ops@example.org\r\n")
    expect(eml).toContain(`Message-ID: ${sent.messageId}\r\n`)
    expect(eml).toContain("X-Report: 1\r\n")
    expect(eml).not.toContain("dev@example.org")
    expect(eml).toContain('Content-Disposition: attachment; filename="r.csv"')
    expect(eml).toContain(Buffer.from("a,b\n1,2\n").toString("base64"))
    expect(status.size).toBe(Buffer.byteLength(eml))

    expect(await mail.send(message)).toEqual(sent)
    await expect(mail.send({ ...message, subject: "Other" })).rejects.toMatchObject({
      code: "E_VALIDATION_ERROR",
      status: 409,
    })

    const raw = await mail.sendRaw(
      "x@example.net",
      "dev@example.org",
      "From: x@example.net\r\nSubject: raw\r\n\r\nbody\r\n",
    )
    const rawStatus = await mail.status(raw.messageId)
    expect(readFileSync(join(dir, "email", "mail", `${rawStatus.id}.eml`), "utf8")).toBe(
      `Message-ID: ${raw.messageId}\r\nFrom: x@example.net\r\nSubject: raw\r\n\r\nbody\r\n`,
    )
    const kept = await mail.send(
      new EmailMessage(
        "x@example.net",
        "dev@example.org",
        "Message-ID: <own@example.net>\r\nFrom: x@example.net\r\n\r\nbody\r\n",
      ),
    )
    expect(kept.messageId).toBe("<own@example.net>")
    expect(readdirSync(join(dir, "email", "mail"))).toHaveLength(3)

    await expect(
      mail.send({ from: "other@example.com", to: "ops@example.org", subject: "x", text: "y" }),
    ).rejects.toMatchObject({ code: "E_SENDER_NOT_VERIFIED", status: 403 })
    await expect(
      mail.send({
        from: "noreply@example.com",
        to: "stranger@example.org",
        subject: "x",
        text: "y",
      }),
    ).rejects.toMatchObject({ code: "E_RECIPIENT_NOT_ALLOWED", status: 403 })
    const fixed = runtime.env<{ fixed: EmailBinding }>().fixed
    await expect(
      fixed.sendRaw(
        "a@example.com",
        ["ops@example.org", "dev@example.org"],
        "From: a@example.com\r\n\r\nx",
      ),
    ).rejects.toMatchObject({ code: "E_RECIPIENT_NOT_ALLOWED" })
    await expect(
      fixed.sendRaw("a@example.com", "OPS@example.org", "From: a@example.com\r\n\r\nx"),
    ).resolves.toHaveProperty("messageId")
    await expect(mail.status("missing")).rejects.toBeInstanceOf(MessageNotFoundError)
  })

  it("applies the email service's limits and header rules with their codes", async () => {
    const runtime = await start()
    const mail = runtime.env<{ open: EmailBinding }>().open
    const base: EmailMessageBuilder = {
      from: "a@example.com",
      to: "b@example.org",
      subject: "s",
      text: "t",
    }
    const many = Array.from({ length: 51 }, (_, i) => `r${i}@example.org`)
    const attachment = {
      content: "aGk=",
      filename: "a.txt",
      type: "text/plain",
      disposition: "attachment" as const,
    }
    const cases: [EmailMessageBuilder, string][] = [
      [{ ...base, to: many }, "E_TOO_MANY_RECIPIENTS"],
      [
        { ...base, to: many.slice(0, 20), cc: many.slice(20, 40), bcc: many.slice(40) },
        "E_TOO_MANY_RECIPIENTS",
      ],
      [
        { ...base, attachments: Array.from({ length: 33 }, () => attachment) },
        "E_TOO_MANY_ATTACHMENTS",
      ],
      [{ ...base, subject: "" }, "E_VALIDATION_ERROR"],
      [{ ...base, subject: "x".repeat(999) }, "E_VALIDATION_ERROR"],
      [{ ...base, text: "", html: "" }, "E_VALIDATION_ERROR"],
      [{ ...base, to: "not an address" }, "E_VALIDATION_ERROR"],
      [
        { ...base, attachments: [{ ...attachment, content: "*not base64*" }] },
        "E_VALIDATION_ERROR",
      ],
      [{ ...base, headers: { Received: "x" } }, "E_HEADER_NOT_ALLOWED"],
      [{ ...base, headers: { "Message-ID": "<x@y>" } }, "E_HEADER_NOT_ALLOWED"],
      [{ ...base, headers: { "X-Opngw-Tenant": "x" } }, "E_HEADER_NOT_ALLOWED"],
      [{ ...base, headers: { "OTP-Token": "1", "otp-token": "2" } }, "E_HEADER_NOT_ALLOWED"],
      [{ ...base, headers: { Subject: "x" } }, "E_HEADER_USE_API_FIELD"],
      [{ ...base, headers: { "reply-to": "x@y.z" } }, "E_HEADER_USE_API_FIELD"],
      [{ ...base, headers: { "X-A": "a\r\nBcc: x@y.z" } }, "E_HEADER_VALUE_INVALID"],
      [{ ...base, headers: { "X-A": " " } }, "E_HEADER_VALUE_INVALID"],
      [{ ...base, headers: { Importance: "extreme" } }, "E_HEADER_VALUE_INVALID"],
      [{ ...base, headers: { "List-Unsubscribe": "<http://x.test/u>" } }, "E_HEADER_VALUE_INVALID"],
      [
        { ...base, headers: { "List-Unsubscribe-Post": "List-Unsubscribe=One-Click" } },
        "E_HEADER_VALUE_INVALID",
      ],
      [{ ...base, headers: { "X-A": "v".repeat(2049) } }, "E_HEADER_VALUE_TOO_LONG"],
      [{ ...base, headers: { "X-Ä": "v" } }, "E_HEADER_NAME_INVALID"],
      [{ ...base, headers: { "X-a.b": "v" } }, "E_HEADER_NAME_INVALID"],
      [{ ...base, headers: { [`X-${"n".repeat(99)}`]: "v" } }, "E_HEADER_NAME_INVALID"],
      [
        {
          ...base,
          headers: Object.fromEntries(
            Array.from({ length: 9 }, (_, i) => [`X-H${i}`, "v".repeat(2000)]),
          ),
        },
        "E_HEADERS_TOO_LARGE",
      ],
      [
        {
          ...base,
          headers: Object.fromEntries(
            [
              "List-Id",
              "List-Archive",
              "List-Help",
              "List-Owner",
              "List-Post",
              "List-Subscribe",
              "Keywords",
              "Comments",
              "Organization",
              "Expires",
              "Reply-By",
              "Archived-At",
              "In-Reply-To",
              "References",
              "Thread-Index",
              "Thread-Topic",
              "Auto-Submitted",
              "Content-Language",
              "Require-Recipient-Valid-Since",
              "OTP-Token",
              "Precedence",
            ].map((h) => [h, h === "Precedence" ? "bulk" : "v"]),
          ),
        },
        "E_HEADERS_TOO_MANY",
      ],
      [
        {
          ...base,
          attachments: [{ ...attachment, content: Buffer.alloc(26 << 20).toString("base64") }],
        },
        "E_CONTENT_TOO_LARGE",
      ],
    ]
    for (const [message, code] of cases) {
      const error = await mail.send(message).catch((e: unknown) => e)
      expect(error, `${code} ${JSON.stringify(message).slice(0, 200)}`).toBeInstanceOf(
        EmailSendError,
      )
      expect((error as EmailSendError).code, JSON.stringify(message).slice(0, 200)).toBe(code)
    }
    await expect(
      mail.send({
        ...base,
        to: many.slice(0, 50),
        headers: {
          "List-Unsubscribe": "<https://example.com/u>, <mailto:u@example.com>",
          "List-Unsubscribe-Post": "List-Unsubscribe=One-Click",
          Precedence: "Bulk",
          "X-Ok_1": "v",
        },
        attachments: Array.from({ length: 32 }, () => attachment),
      }),
    ).resolves.toHaveProperty("messageId")
    await expect(
      mail.sendRaw("a@example.com", "b@example.org", "no headers here"),
    ).rejects.toMatchObject({
      code: "E_VALIDATION_ERROR",
    })
    await expect(
      mail.sendRaw("a@example.com", "b@example.org", "Subject: x\r\n\r\nbody"),
    ).rejects.toMatchObject({ code: "E_FIELD_MISSING" })
    await expect(
      mail.sendRaw("a@example.com", many, "From: a@example.com\r\n\r\nx"),
    ).rejects.toMatchObject({
      code: "E_TOO_MANY_RECIPIENTS",
    })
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

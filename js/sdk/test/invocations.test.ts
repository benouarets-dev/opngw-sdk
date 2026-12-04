import { createServer, type Server } from "node:http"
import type { AddressInfo } from "node:net"
import { afterEach, describe, expect, it } from "vitest"
import { EmailMessage } from "../src/email.js"
import {
  EMAIL_PATH,
  handleOpngw,
  opngwMiddleware,
  sameToken,
  withOpngw,
  type EmailHandler,
  type ScheduledController,
} from "../src/invocations.js"

const TOKEN = "s3cret-token"

function fire(body: unknown, token: string | null = TOKEN, path = "/.opngw/v1/scheduled") {
  const headers: Record<string, string> = { "content-type": "application/json" }
  if (token !== null) headers.authorization = `Bearer ${token}`
  return new Request(`http://api:8080${path}`, {
    method: "POST",
    headers,
    body: typeof body === "string" ? body : JSON.stringify(body),
  })
}

describe("handleOpngw", () => {
  it("passes other requests on", async () => {
    expect(await handleOpngw(new Request("http://api/"), { token: TOKEN })).toBeNull()
    expect(
      await handleOpngw(new Request("http://api/.opngw/v1/scheduled"), { token: TOKEN }),
    ).toBeNull()
    expect(await handleOpngw(fire({}, TOKEN, "/.opngw/v1/other"), { token: TOKEN })).toBeNull()
  })

  it("calls scheduled with a Workers-like controller, env and ctx", async () => {
    const seen: { controller?: ScheduledController; env?: unknown; waited: boolean } = {
      waited: false,
    }
    const env = { name: "env" }
    const answer = await handleOpngw(fire({ cron: "*/5 * * * *", scheduled_time: 1796356800000 }), {
      token: TOKEN,
      env,
      scheduled(controller, e, ctx) {
        seen.controller = controller
        seen.env = e
        ctx.waitUntil(
          new Promise<void>((resolve) =>
            setTimeout(() => {
              seen.waited = true
              resolve()
            }, 10),
          ),
        )
      },
    })
    expect(answer?.status).toBe(200)
    expect(await answer?.json()).toEqual({ ok: true })
    expect(seen.controller?.cron).toBe("*/5 * * * *")
    expect(seen.controller?.scheduledTime).toBe(1796356800000)
    expect(seen.env).toBe(env)
    // The answer comes after what was passed to waitUntil.
    expect(seen.waited).toBe(true)
  })

  it("refuses a missing or wrong token in constant time, and any call without a token set", async () => {
    let calls = 0
    const scheduled = () => {
      calls++
    }
    for (const token of [null, "wrong", `${TOKEN}x`, ""]) {
      const answer = await handleOpngw(fire({ cron: "* * * * *" }, token), {
        token: TOKEN,
        scheduled,
      })
      expect(answer?.status).toBe(401)
      expect(answer?.headers.get("content-type")).toContain("application/json")
      expect(await answer?.json()).toMatchObject({ error: { code: "unauthorized" } })
    }
    const saved = process.env.OPNGW_INVOCATION_TOKEN
    delete process.env.OPNGW_INVOCATION_TOKEN
    try {
      const answer = await handleOpngw(fire({ cron: "* * * * *" }, ""), { scheduled })
      expect(answer?.status).toBe(401)
    } finally {
      if (saved !== undefined) process.env.OPNGW_INVOCATION_TOKEN = saved
    }
    expect(calls).toBe(0)
    expect(sameToken("abc", "abc")).toBe(true)
    expect(sameToken("abc", "abd")).toBe(false)
    expect(sameToken("abc", "abcd")).toBe(false)
  })

  it("reads the token from OPNGW_INVOCATION_TOKEN at call time", async () => {
    const saved = process.env.OPNGW_INVOCATION_TOKEN
    process.env.OPNGW_INVOCATION_TOKEN = "from-env"
    try {
      const answer = await handleOpngw(fire({ cron: "0 3 * * *" }, "from-env"), {
        scheduled() {},
      })
      expect(answer?.status).toBe(200)
    } finally {
      if (saved === undefined) delete process.env.OPNGW_INVOCATION_TOKEN
      else process.env.OPNGW_INVOCATION_TOKEN = saved
    }
  })

  it("answers bad bodies, missing handlers and failures like the isolate entry module", async () => {
    const bad = await handleOpngw(fire("not json"), { token: TOKEN, scheduled() {} })
    expect(bad?.status).toBe(400)
    const array = await handleOpngw(fire([1]), { token: TOKEN, scheduled() {} })
    expect(array?.status).toBe(400)
    const none = await handleOpngw(fire({ cron: "* * * * *" }), { token: TOKEN })
    expect(none?.status).toBe(501)
    expect(await none?.json()).toMatchObject({ error: { code: "no_handler" } })
    const failed = await handleOpngw(fire({ cron: "* * * * *" }), {
      token: TOKEN,
      scheduled() {
        throw new Error("x".repeat(5000))
      },
    })
    expect(failed?.status).toBe(500)
    const problem = (await failed?.json()) as { error: { code: string; message: string } }
    expect(problem.error.code).toBe("failed")
    expect(problem.error.message).toHaveLength(4096)
    const large = await handleOpngw(fire({ pad: "x".repeat(1 << 20) }), {
      token: TOKEN,
      scheduled() {},
    })
    expect(large?.status).toBe(413)
  })

  it("passes workflow calls to the workflow handler and answers its result", async () => {
    const answer = await handleOpngw(fire({ version: 1 }, TOKEN, "/.opngw/v1/workflow"), {
      token: TOKEN,
      workflow: (body) => ({ steps: [], next: { kind: "complete", output: body.version } }),
    })
    expect(answer?.status).toBe(200)
    expect(await answer?.json()).toEqual({ steps: [], next: { kind: "complete", output: 1 } })
  })
})

describe("withOpngw", () => {
  it("serves a Workers-style module: invocations to scheduled, the rest to fetch", async () => {
    const env = { greeting: "hi" }
    const fired: string[] = []
    const worker = {
      prefix: "fired:",
      fetch(_request: Request, e: typeof env) {
        return new Response(e.greeting)
      },
      scheduled(this: { prefix: string }, controller: ScheduledController) {
        fired.push(this.prefix + controller.cron)
      },
    }
    const serve = withOpngw(worker, { env, token: TOKEN })
    expect(await (await serve(new Request("http://api/hello"))).text()).toBe("hi")
    const answer = await serve(fire({ cron: "0 * * * *" }))
    expect(answer.status).toBe(200)
    expect(fired).toEqual(["fired:0 * * * *"])
    // A public request with the invocation path but without the token never reaches scheduled.
    expect((await serve(fire({ cron: "x" }, null))).status).toBe(401)
  })
})

describe("opngwMiddleware", () => {
  let server: Server | undefined
  afterEach(() => {
    server?.close()
    server = undefined
  })

  async function listen(handler: Parameters<typeof createServer>[1]): Promise<string> {
    server = createServer(handler)
    await new Promise<void>((resolve) => server!.listen(0, "127.0.0.1", resolve))
    return `http://127.0.0.1:${(server.address() as AddressInfo).port}`
  }

  it("answers invocations on node:http and calls next for the rest", async () => {
    const crons: string[] = []
    const opngw = opngwMiddleware({
      token: TOKEN,
      scheduled: (controller) => {
        crons.push(controller.cron)
      },
    })
    const base = await listen((req, res) =>
      opngw(req, res, () => {
        res.end("app")
      }),
    )
    const answer = await fetch(`${base}/.opngw/v1/scheduled`, {
      method: "POST",
      headers: { authorization: `Bearer ${TOKEN}` },
      body: JSON.stringify({ cron: "*/15 * * * *", scheduled_time: 1 }),
    })
    expect(answer.status).toBe(200)
    expect(await answer.json()).toEqual({ ok: true })
    expect(crons).toEqual(["*/15 * * * *"])
    expect(await (await fetch(`${base}/anything`)).text()).toBe("app")
    const refused = await fetch(`${base}/.opngw/v1/scheduled`, {
      method: "POST",
      body: "{}",
    })
    expect(refused.status).toBe(401)
  })
})

describe("email", () => {
  const mail = (subject: string) => ({
    version: 1,
    id: "m1",
    from: "alice@example.org",
    to: "orders+42@example.com",
    domain: "example.com",
    received_at: "2026-12-04T10:00:00Z",
    headers: [
      ["Subject", subject],
      ["Bad Name", "x"],
    ],
    subject,
    message_id: "<abc@example.org>",
    text: "hello",
    attachments: [{ filename: "a.pdf", content_type: "application/pdf", size: 3 }],
    raw: "U3ViamVjdDogT3JkZXIgNDINCg0KaGVsbG8=",
    raw_size: 26,
    truncated: false,
    auth: { spf: "pass", dkim: "pass", dmarc: "pass", dmarc_policy: "none" },
  })
  const handler: EmailHandler<{ name: string }> = async (message, env) => {
    const subject = message.headers.get("subject")
    if (subject === "spam") return message.setReject("no spam")
    if (subject === "boom") throw new Error("mail boom")
    if (subject === "raw") {
      return message.reply(
        new EmailMessage(message.to, message.from, new Response("Subject: x\r\n\r\nhi").body!),
      )
    }
    const raw = await new Response(message.raw).text()
    await message.forward("me@example.net", { "X-Ticket": `${raw.length}` })
    await expect(message.forward("x@example.net", { Subject: "no" })).rejects.toThrow(/X- headers/)
    await message.reply({
      subject: `Re: ${message.parsed.subject}`,
      text: `${message.from}>${message.to}:${message.rawSize}:${message.parsed.auth.dmarc}:${env.name}`,
      headers: { "X-Ref": message.parsed.messageId ?? "" },
    })
    await expect(message.reply({ text: "twice" })).rejects.toThrow(/once/)
    expect(message.parsed.attachments).toEqual([
      { filename: "a.pdf", contentType: "application/pdf", size: 3 },
    ])
    expect(message.parsed.receivedAt?.toISOString()).toBe("2026-12-04T10:00:00.000Z")
  }
  const call = (subject: string, token: string | null = TOKEN) =>
    handleOpngw(fire(mail(subject), token, EMAIL_PATH), {
      token: TOKEN,
      env: { name: "jobs" },
      email: handler,
    })

  it("answers with the handler's forwards and reply", async () => {
    const answer = await call("Order 42")
    expect(answer?.status).toBe(200)
    expect(await answer?.json()).toEqual({
      forward: [{ to: "me@example.net", headers: { "X-Ticket": "26" } }],
      reply: [
        {
          subject: "Re: Order 42",
          text: "alice@example.org>orders+42@example.com:26:pass:jobs",
          headers: { "X-Ref": "<abc@example.org>" },
        },
      ],
    })
  })

  it("answers a raw reply as base64, a reject alone and a throw as 500", async () => {
    expect(await (await call("raw"))?.json()).toEqual({
      reply: [{ raw: "U3ViamVjdDogeA0KDQpoaQ==" }],
    })
    expect(await (await call("spam"))?.json()).toEqual({ reject: "no spam" })
    const failed = await call("boom")
    expect(failed?.status).toBe(500)
    expect(await failed?.text()).toContain("mail boom")
    expect((await call("x", "nope"))?.status).toBe(401)
  })

  it("answers {} when the handler does nothing, 501 without one", async () => {
    const quiet = await handleOpngw(fire(mail("x"), TOKEN, EMAIL_PATH), {
      token: TOKEN,
      email() {},
    })
    expect(await quiet?.json()).toEqual({})
    const none = await handleOpngw(fire(mail("x"), TOKEN, EMAIL_PATH), { token: TOKEN })
    expect(none?.status).toBe(501)
  })

  it("is served by withOpngw from the module's email export", async () => {
    const worker = withOpngw<{ name: string }>(
      { email: handler },
      { token: TOKEN, env: { name: "w" } },
    )
    const answer = await worker(fire(mail("spam"), TOKEN, EMAIL_PATH))
    expect(await answer.json()).toEqual({ reject: "no spam" })
  })
})

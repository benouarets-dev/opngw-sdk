import { afterEach, describe, expect, it } from "vitest"

import { startDevRuntime, type DevRuntime } from "../src/dev/index.js"
import { createEnv, media, stream } from "../src/env.js"
import { BindingNotFoundError, WrongKindError } from "../src/errors.js"
import { MediaBinding, MediaError, type WireMediaOptions } from "../src/media.js"
import {
  StreamBadRequestError,
  StreamBinding,
  StreamError,
  StreamForbiddenError,
  StreamInternalError,
  StreamMaxFileSizeError,
  StreamNotFoundError,
  StreamRateLimitedError,
} from "../src/stream.js"
import { media as workerdMedia, stream as workerdStream } from "../src/workerd.js"

const open: DevRuntime<never>[] = []
afterEach(async () => {
  await Promise.all(open.splice(0).map((r) => r.close()))
})

interface Seen {
  url: string
  method: string
  body: BodyInit | null | undefined
  contentType: string | null
}

function rpc(answer: (url: string, method: string) => Response) {
  const seen: Seen[] = []
  const fetch = (url: string, init?: RequestInit): Promise<Response> => {
    const method = init?.method ?? "GET"
    seen.push({
      url,
      method,
      body: init?.body,
      contentType: new Headers(init?.headers).get("content-type"),
    })
    return Promise.resolve(answer(url, method))
  }
  return { seen, fetch }
}

const video = { id: "v1", status: { state: "ready" }, watermark: null }
const enc = (s: string) => new TextEncoder().encode(s)
const readable = (b: Uint8Array) => new Blob([b as Uint8Array<ArrayBuffer>]).stream()
const text = async (s: ReadableStream<Uint8Array>) => new Response(s).text()
const failure = (status: number, code: string, number?: number) =>
  Response.json(
    { error: { code, message: `${code} happened`, status: number } },
    { status, headers: { "x-opngw-error": code } },
  )

describe("stream binding", () => {
  it("sends every call below /v1/stream/{name}/ in ADR-0131's wire form", async () => {
    const { seen, fetch } = rpc((url, method) => {
      if (url.endsWith("/token")) return Response.json({ token: "tok" })
      if (url.endsWith("/downloads"))
        return Response.json(
          method === "DELETE"
            ? {}
            : { default: { status: "ready", url: "u", percentComplete: 100 } },
        )
      if (url.endsWith("/vtt"))
        return new Response("WEBVTT\n", { headers: { "content-type": "text/vtt" } })
      if (url.includes("/captions"))
        return Response.json(
          url.endsWith("/captions") || url.includes("?")
            ? [{ language: "de", label: "de", generated: false, status: "ready" }]
            : { language: "de", label: "de", generated: false, status: "ready" },
        )
      if (url.includes("/watermarks"))
        return Response.json(url.endsWith("/watermarks") && method === "GET" ? [] : { id: "w1" })
      if (url.endsWith("/direct_upload"))
        return Response.json({
          uploadURL: "https://up",
          id: "v2",
          watermark: null,
          scheduledDeletion: null,
        })
      if (url.includes("/videos?") || url.endsWith("/videos")) return Response.json([video])
      if (method === "DELETE") return Response.json({})
      return Response.json(video)
    })
    const env = createEnv({
      url: "http://opngw-bindings",
      bindings: { STREAM: { kind: "stream" }, cache: { kind: "kv" } },
      fetch,
    })
    const s = stream("STREAM", env)
    expect(s).toBeInstanceOf(StreamBinding)
    expect(() => stream("missing", env)).toThrow(BindingNotFoundError)
    expect(() => stream("cache", env)).toThrow(WrongKindError)

    const base = "http://opngw-bindings/v1/stream/STREAM/"
    expect(
      await s.upload("https://example.com/a.mp4", { creator: "me", watermarkId: "w1" }),
    ).toEqual(video)
    expect(seen.at(-1)).toMatchObject({
      url: `${base}upload`,
      method: "POST",
      contentType: "application/json",
    })
    expect(JSON.parse(seen.at(-1)!.body as string)).toEqual({
      creator: "me",
      watermarkId: "w1",
      url: "https://example.com/a.mp4",
    })

    const direct = await s.createDirectUpload({ maxDurationSeconds: 60, meta: { a: "b" } })
    expect(direct.uploadURL).toBe("https://up")
    expect(seen.at(-1)!.url).toBe(`${base}direct_upload`)
    await expect(
      s.createDirectUpload({} as unknown as { maxDurationSeconds: number }),
    ).rejects.toBeInstanceOf(StreamBadRequestError)

    await s.clip("v1", { startTimeSeconds: 1, endTimeSeconds: 5 })
    expect(JSON.parse(seen.at(-1)!.body as string)).toEqual({
      startTimeSeconds: 1,
      endTimeSeconds: 5,
      id: "v1",
    })

    expect(
      await s.videos.list({ limit: 2, after: "2026-01-01T00:00:00Z", afterComp: "gt" }),
    ).toEqual([video])
    expect(seen.at(-1)!.url).toBe(
      `${base}videos?limit=2&after=2026-01-01T00%3A00%3A00Z&afterComp=gt`,
    )
    await s.videos.list()
    expect(seen.at(-1)!.url).toBe(`${base}videos`)

    const v = s.video("v 1")
    expect(v.id).toBe("v 1")
    await v.details()
    expect(seen.at(-1)).toMatchObject({ url: `${base}videos/v%201`, method: "GET" })
    await v.update({ requireSignedURLs: true })
    expect(seen.at(-1)).toMatchObject({ url: `${base}videos/v%201`, method: "POST" })
    expect(await v.delete()).toBeUndefined()
    expect(seen.at(-1)!.method).toBe("DELETE")

    const at = new Date("2026-12-05T10:00:00Z")
    expect(await v.generateToken({ expiresAt: at, downloadable: true })).toBe("tok")
    expect(JSON.parse(seen.at(-1)!.body as string)).toEqual({
      expiresAt: at.getTime(),
      downloadable: true,
    })

    expect((await v.downloads.generate()).default?.status).toBe("ready")
    expect(JSON.parse(seen.at(-1)!.body as string)).toEqual({ type: "default" })
    await v.downloads.get()
    expect(seen.at(-1)!.method).toBe("GET")
    await v.downloads.delete()
    expect(seen.at(-1)!.method).toBe("DELETE")
    await expect(v.downloads.delete("audio")).rejects.toBeInstanceOf(StreamBadRequestError)

    expect((await v.captions.upload("de", "WEBVTT\n")).language).toBe("de")
    expect(seen.at(-1)).toMatchObject({
      url: `${base}videos/v%201/captions/de`,
      method: "PUT",
      contentType: "text/vtt",
    })
    await v.captions.upload("de", readable(enc("WEBVTT\n")))
    expect(seen.at(-1)!.body).toEqual(enc("WEBVTT\n"))
    expect(await v.captions.list("de")).toHaveLength(1)
    expect(seen.at(-1)!.url).toBe(`${base}videos/v%201/captions?language=de`)
    expect(await text(await v.captions.get("de"))).toBe("WEBVTT\n")
    expect(seen.at(-1)!.url).toBe(`${base}videos/v%201/captions/de/vtt`)
    await v.captions.delete("de")
    expect(seen.at(-1)!.method).toBe("DELETE")
    await v.captions.generate("de")
    expect(seen.at(-1)!.url).toBe(`${base}videos/v%201/captions/de/generate`)

    const w = await s.watermarks.generate(readable(enc("PNG")), { name: "logo", opacity: 0.5 })
    expect(w.id).toBe("w1")
    const form = seen.at(-1)!.body as FormData
    expect(await (form.get("file") as Blob).text()).toBe("PNG")
    expect(form.get("name")).toBe("logo")
    expect(form.get("opacity")).toBe("0.5")
    const count = seen.length
    await expect(s.watermarks.generate("https://example.com/logo.png", {})).rejects.toBeInstanceOf(
      StreamBadRequestError,
    )
    expect(seen.length).toBe(count)
    expect(await s.watermarks.list()).toEqual([])
    await s.watermarks.get("w1")
    expect(seen.at(-1)!.url).toBe(`${base}watermarks/w1`)
    await s.watermarks.delete("w1")
    expect(seen.at(-1)!.method).toBe("DELETE")
  })

  it("maps the RPC's codes to Cloudflare's stream errors", async () => {
    const cases: [Response, new (...a: never[]) => StreamError, number][] = [
      [failure(400, "stream_bad_request", 10006), StreamBadRequestError, 10006],
      [failure(404, "stream_not_found", 10005), StreamNotFoundError, 10005],
      [failure(404, "binding_not_found", 10005), StreamNotFoundError, 10005],
      [failure(404, "unknown_call"), StreamNotFoundError, 404],
      [failure(403, "stream_forbidden", 10000), StreamForbiddenError, 10000],
      [failure(403, "denied"), StreamForbiddenError, 403],
      [failure(429, "stream_rate_limited", 10011), StreamRateLimitedError, 10011],
      [failure(413, "stream_max_file_size", 10004), StreamMaxFileSizeError, 10004],
      [failure(500, "stream_internal", 10002), StreamInternalError, 10002],
      [new Response("bad gateway", { status: 502 }), StreamInternalError, 502],
    ]
    for (const [res, type, code] of cases) {
      const env = createEnv({
        url: "http://opngw-bindings",
        bindings: { s: { kind: "stream" } },
        fetch: () => Promise.resolve(res),
      })
      const err = await stream("s", env)
        .video("v")
        .details()
        .catch((e: unknown) => e)
      expect(err).toBeInstanceOf(type)
      expect(err).toBeInstanceOf(StreamError)
      expect((err as StreamError).code).toBe(code)
      expect((err as StreamError).statusCode).toBe(res.status)
    }
    const err = new StreamNotFoundError(10005, 404, "gone")
    expect(err.name).toBe("NotFoundError")
  })
})

describe("media binding", () => {
  it("sends the input and options as multipart and answers the output", async () => {
    const out = enc("JPEG")
    const { seen, fetch } = rpc(
      () => new Response(out, { headers: { "content-type": "image/jpeg" } }),
    )
    const env = createEnv({
      url: "http://opngw-bindings",
      bindings: { MEDIA: { kind: "media" } },
      fetch,
    })
    const m = media("MEDIA", env)
    expect(m).toBeInstanceOf(MediaBinding)
    const result = m
      .input(readable(enc("MP4")))
      .transform({ width: 320, height: 240, fit: "cover" })
      .output({ mode: "frame", time: "2s", format: "jpg" })
    expect(await result.contentType()).toBe("image/jpeg")
    expect(new Uint8Array(await new Response(await result.media()).arrayBuffer())).toEqual(out)
    const response = await result.response()
    expect(response.headers.get("content-type")).toBe("image/jpeg")
    expect(seen).toHaveLength(1)
    expect(seen[0]!.url).toBe("http://opngw-bindings/v1/media/MEDIA/transform")
    const form = seen[0]!.body as FormData
    const options = JSON.parse(await (form.get("options") as Blob).text()) as WireMediaOptions
    expect(options).toEqual({
      transform: { width: 320, height: 240, fit: "cover" },
      output: { mode: "frame", time: "2s", format: "jpg" },
    })
    expect(await (form.get("input") as Blob).text()).toBe("MP4")

    // Without transform(), and the default mode.
    await m
      .input(readable(enc("MP4")))
      .output()
      .contentType()
    const second = JSON.parse(
      await ((seen[1]!.body as FormData).get("options") as Blob).text(),
    ) as WireMediaOptions
    expect(second).toEqual({ transform: {}, output: {} })
  })

  it("checks Cloudflare's options before a call and maps media_ codes", async () => {
    const { seen, fetch } = rpc(() => failure(422, "media_9523", 9523))
    const env = createEnv({ url: "http://x", bindings: { m: { kind: "media" } }, fetch })
    const m = media("m", env)
    const bad = [
      () =>
        m
          .input(readable(enc("x")))
          .transform({ width: 5 })
          .output(),
      () =>
        m
          .input(readable(enc("x")))
          .transform({ height: 2001 })
          .output(),
      () =>
        m
          .input(readable(enc("x")))
          .transform({ fit: "pad" as "cover" })
          .output(),
      () => m.input(readable(enc("x"))).output({ mode: "gif" as "video" }),
      () => m.input(readable(enc("x"))).output({ mode: "video", format: "png" }),
      () => m.input(readable(enc("x"))).output({ mode: "frame", format: "m4a" }),
      () => m.input(readable(enc("x"))).output({ mode: "audio", audio: false }),
      () => m.input(readable(enc("x"))).output({ mode: "spritesheet", imageCount: 0 }),
    ]
    for (const call of bad) {
      expect(call).toThrow(MediaError)
      try {
        call()
      } catch (e) {
        expect((e as MediaError).code).toBe(9401)
      }
    }
    expect(seen).toHaveLength(0)

    const t = m.input(readable(enc("x")))
    const r = t.output({ mode: "audio", format: "m4a" })
    expect(() => t.output()).toThrow(MediaError)
    const err = await r.contentType().catch((e: unknown) => e)
    expect(err).toBeInstanceOf(MediaError)
    expect((err as MediaError).code).toBe(9523)
    expect((err as MediaError).message).toBe("media_9523 happened")

    const other = createEnv({
      url: "http://x",
      bindings: { m: { kind: "media" } },
      fetch: () => Promise.resolve(failure(404, "binding_not_found")),
    })
    await expect(
      media("m", other)
        .input(readable(enc("x")))
        .output()
        .response(),
    ).rejects.toBeInstanceOf(BindingNotFoundError)
  })

  it("refuses inputs larger than 100 MB with 9402", async () => {
    const { seen, fetch } = rpc(() => new Response("x"))
    const env = createEnv({ url: "http://x", bindings: { m: { kind: "media" } }, fetch })
    const chunk = new Uint8Array(10_000_000)
    let sent = 0
    const big = new ReadableStream<Uint8Array>({
      pull(controller) {
        if (sent++ > 10) controller.close()
        else controller.enqueue(chunk)
      },
    })
    const err = await media("m", env)
      .input(big)
      .output()
      .media()
      .catch((e: unknown) => e)
    expect((err as MediaError).code).toBe(9402)
    expect(seen).toHaveLength(0)
  })
})

describe("workerd entries", () => {
  it("make env.<NAME> Cloudflare's stream and media bindings", async () => {
    const { seen, fetch } = rpc((url) =>
      url.includes("/media/")
        ? new Response("out", { headers: { "content-type": "audio/mp4" } })
        : Response.json(video),
    )
    const wrapped = (name: string) => ({ rpc: { fetch }, name })
    const s = workerdStream(wrapped("STREAM"))
    expect(s.kind).toBe("stream")
    expect((await s.video("v1").details()).id).toBe("v1")
    expect(seen[0]!.url).toBe("http://opngw-bindings/v1/stream/STREAM/videos/v1")
    const m = workerdMedia(wrapped("MEDIA"))
    expect(
      await m
        .input(readable(enc("x")))
        .output({ mode: "audio" })
        .contentType(),
    ).toBe("audio/mp4")
    expect(seen[1]!.url).toBe("http://opngw-bindings/v1/media/MEDIA/transform")
  })
})

describe("dev runtime", () => {
  it("lists stream and media bindings and answers 501 unsupported_in_dev", async () => {
    const runtime = await startDevRuntime<never>({
      bindings: { STREAM: { kind: "stream" }, MEDIA: { kind: "media" } },
    })
    open.push(runtime)
    expect(JSON.parse(runtime.bindingsJson())).toEqual({
      STREAM: { kind: "stream" },
      MEDIA: { kind: "media" },
    })
    const err = await stream("STREAM", runtime.env())
      .videos.list()
      .catch((e: unknown) => e)
    expect(err).toBeInstanceOf(StreamInternalError)
    expect((err as StreamError).statusCode).toBe(501)
    expect((err as StreamError).message).toMatch(/control plane/)
    const merr = await media("MEDIA", runtime.env())
      .input(readable(enc("x")))
      .output()
      .media()
      .catch((e: unknown) => e)
    expect(merr).toMatchObject({ code: "unsupported_in_dev", status: 501 })
  })
})

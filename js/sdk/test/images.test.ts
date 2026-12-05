import { afterEach, describe, expect, it } from "vitest"

import { DevClock, startDevRuntime, type DevRuntime } from "../src/dev/index.js"
import { sniffImage } from "../src/dev/images.js"
import { createEnv, images } from "../src/env.js"
import { WrongKindError } from "../src/errors.js"
import { ImagesBinding, ImagesError, type WireImagesOptions } from "../src/images.js"
import { images as workerdImages } from "../src/workerd.js"

const open: DevRuntime<never>[] = []
afterEach(async () => {
  await Promise.all(open.splice(0).map((r) => r.close()))
})

/** A PNG's signature and IHDR (enough for the header readers). */
function png(width: number, height: number): Uint8Array {
  const b = new Uint8Array(33)
  b.set([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 13, 0x49, 0x48, 0x44, 0x52])
  new DataView(b.buffer).setUint32(16, width)
  new DataView(b.buffer).setUint32(20, height)
  return b
}

function jpeg(width: number, height: number): Uint8Array {
  return new Uint8Array([
    0xff,
    0xd8,
    0xff,
    0xe0,
    0,
    16,
    0x4a,
    0x46,
    0x49,
    0x46,
    0,
    1,
    1,
    0,
    0,
    1,
    0,
    1,
    0,
    0,
    0xff,
    0xc0,
    0,
    17,
    8,
    height >> 8,
    height & 0xff,
    width >> 8,
    width & 0xff,
    3,
    0,
    0,
    0,
  ])
}

const stream = (b: Uint8Array) => new Blob([b as Uint8Array<ArrayBuffer>]).stream()
const bytes = async (s: ReadableStream<Uint8Array>) =>
  new Uint8Array(await new Response(s).arrayBuffer())

interface Seen {
  url: string
  body: BodyInit | null | undefined
}

function rpc(answer: (url: string) => Response) {
  const seen: Seen[] = []
  const fetch = (url: string, init?: RequestInit): Promise<Response> => {
    seen.push({ url, body: init?.body })
    return Promise.resolve(answer(url))
  }
  return { seen, fetch }
}

describe("images binding", () => {
  it("sends info and transform to the bindings RPC in ADR-0131's wire form", async () => {
    const out = png(2, 1)
    const { seen, fetch } = rpc((url) =>
      url.endsWith("/info")
        ? Response.json({ format: "image/png", fileSize: 33, width: 4, height: 2 })
        : new Response(out as Uint8Array<ArrayBuffer>, {
            headers: { "content-type": "image/webp", "x-opngw-images-width": "2" },
          }),
    )
    const env = createEnv({
      url: "http://opngw-bindings",
      bindings: { IMAGES: { kind: "images" } },
      fetch,
    })
    const binding = images("IMAGES", env)
    expect(binding).toBeInstanceOf(ImagesBinding)
    expect(() => images("missing", env)).toThrow()

    expect(await binding.info(stream(png(4, 2)))).toEqual({
      format: "image/png",
      fileSize: 33,
      width: 4,
      height: 2,
    })
    expect(seen[0]!.url).toBe("http://opngw-bindings/v1/images/IMAGES/info")
    expect(seen[0]!.body).toEqual(png(4, 2))

    const overlay = binding.input(stream(png(1, 1))).transform({ width: 1, rotate: 90 })
    const result = await binding
      .input(stream(png(4, 2)))
      .transform({ width: 2, fit: "cover" })
      .draw(overlay, { opacity: 0.5, bottom: 1 })
      .draw(stream(jpeg(1, 1)))
      .output({ format: "webp", quality: 80 })
    expect(result.contentType()).toBe("image/webp")
    expect(await bytes(result.image())).toEqual(out)
    expect(
      result.response({ headers: { "cache-control": "no-store" } }).headers.get("cache-control"),
    ).toBe("no-store")
    expect(await bytes(result.image({ encoding: "base64" }))).toEqual(
      new TextEncoder().encode(btoa(String.fromCharCode(...out))),
    )

    expect(seen[1]!.url).toBe("http://opngw-bindings/v1/images/IMAGES/transform")
    const form = seen[1]!.body as FormData
    const options = JSON.parse(await (form.get("options") as Blob).text()) as WireImagesOptions
    expect(options).toEqual({
      transforms: [{ width: 2, fit: "cover" }],
      draws: [
        { image: "draw-0", transforms: [{ width: 1, rotate: 90 }], opacity: 0.5, bottom: 1 },
        { image: "draw-1", transforms: [] },
      ],
      output: { format: "image/webp", quality: 80 },
    })
    expect(new Uint8Array(await (form.get("image") as Blob).arrayBuffer())).toEqual(png(4, 2))
    expect(new Uint8Array(await (form.get("draw-0") as Blob).arrayBuffer())).toEqual(png(1, 1))
    expect(new Uint8Array(await (form.get("draw-1") as Blob).arrayBuffer())).toEqual(jpeg(1, 1))
  })

  it("throws Cloudflare's ImagesError for images_ codes and the RPC's errors otherwise", async () => {
    const { fetch } = rpc((url) =>
      url.includes("/v1/images/IMAGES/")
        ? Response.json(
            { error: { code: "images_9413", message: "the image is too large" } },
            { status: 413, headers: { "x-opngw-error": "images_9413" } },
          )
        : Response.json(
            { error: { code: "wrong_kind", message: "not images" } },
            { status: 409, headers: { "x-opngw-error": "wrong_kind" } },
          ),
    )
    const binding = workerdImages({ name: "IMAGES", rpc: { fetch } })
    const err = await binding.info(stream(png(1, 1))).catch((e: unknown) => e)
    expect(err).toBeInstanceOf(ImagesError)
    expect((err as ImagesError).code).toBe(9413)
    expect((err as ImagesError).message).toBe("IMAGES_TRANSFORM_ERROR 9413: the image is too large")

    const other = workerdImages({ name: "OTHER", rpc: { fetch } })
    await expect(other.info(stream(png(1, 1)))).rejects.toBeInstanceOf(WrongKindError)
  })

  it("refuses text, unsupported formats, composites and nested draws before a call", async () => {
    const { seen, fetch } = rpc(() => new Response(null, { status: 500 }))
    const binding = workerdImages({ name: "IMAGES", rpc: { fetch } })
    expect(() => binding.text("hi", {})).toThrow(ImagesError)
    try {
      binding.text("hi", {})
    } catch (e) {
      expect((e as ImagesError).code).toBe(9432)
      expect((e as ImagesError).message).toBe(
        "IMAGES_TRANSFORM_ERROR 9432: text overlays are not supported",
      )
    }
    const code = (p: Promise<unknown>) =>
      p.then(
        () => 0,
        (e: unknown) => (e as ImagesError).code,
      )
    expect(await code(binding.input(stream(png(1, 1))).output({ format: "rgba" }))).toBe(9432)
    expect(await code(binding.input(stream(png(1, 1))).output({ format: "tiff" }))).toBe(9401)
    expect(
      await code(
        binding
          .input(stream(png(1, 1)))
          .draw(stream(png(1, 1)), { composite: "xor" })
          .output({ format: "png" }),
      ),
    ).toBe(9432)
    const nested = binding.input(stream(png(1, 1))).draw(stream(png(1, 1)))
    expect(
      await code(
        binding
          .input(stream(png(1, 1)))
          .draw(nested)
          .output({ format: "png" }),
      ),
    ).toBe(9432)
    expect(seen).toEqual([])
  })

  it("reads base64 input", async () => {
    const { seen, fetch } = rpc(() => Response.json({ format: "image/png" }))
    const binding = workerdImages({ name: "IMAGES", rpc: { fetch } })
    const text = new TextEncoder().encode(btoa(String.fromCharCode(...png(3, 3))))
    await binding.info(stream(text), { encoding: "base64" })
    expect(seen[0]!.body).toEqual(png(3, 3))
  })
})

describe("dev runtime images", () => {
  it("reads PNG, JPEG, GIF, WebP and SVG headers", () => {
    expect(sniffImage(png(640, 480))).toEqual({ format: "image/png", width: 640, height: 480 })
    expect(sniffImage(jpeg(300, 200))).toEqual({ format: "image/jpeg", width: 300, height: 200 })
    const gif = new Uint8Array([0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 10, 0, 5, 0, 0, 0, 0])
    expect(sniffImage(gif)).toEqual({ format: "image/gif", width: 10, height: 5 })
    const webp = new Uint8Array(30)
    webp.set(new TextEncoder().encode("RIFF\0\0\0\0WEBPVP8X"))
    webp.set([99, 0, 0, 49, 0, 0], 24)
    expect(sniffImage(webp)).toEqual({ format: "image/webp", width: 100, height: 50 })
    const svg = new TextEncoder().encode(
      '<?xml version="1.0"?><svg xmlns="http://www.w3.org/2000/svg"/>',
    )
    expect(sniffImage(svg)).toEqual({ format: "image/svg+xml" })
    expect(sniffImage(new TextEncoder().encode("hello"))).toBeUndefined()
  })

  it("answers info and passes images through in their own format", async () => {
    const runtime = await startDevRuntime<never>({
      clock: new DevClock(new Date("2026-12-05T10:00:00.000Z")),
      bindings: { IMAGES: { kind: "images" } },
    })
    open.push(runtime)
    const binding = runtime.env<Record<string, unknown>>().IMAGES as ImagesBinding
    expect(binding).toBeInstanceOf(ImagesBinding)
    expect(await binding.info(stream(png(8, 4)))).toEqual({
      format: "image/png",
      fileSize: 33,
      width: 8,
      height: 4,
    })
    const result = await binding
      .input(stream(png(8, 4)))
      .transform({ width: 2 })
      .output({ format: "image/png" })
    expect(result.contentType()).toBe("image/png")
    expect(await bytes(result.image())).toEqual(png(8, 4))

    const err = await binding
      .input(stream(png(8, 4)))
      .output({ format: "avif" })
      .catch((e: unknown) => e)
    expect((err as ImagesError).code).toBe(9432)
    expect((err as ImagesError).message).toMatch(/needs opngw/)
    const bad = await binding
      .info(stream(new TextEncoder().encode("nope")))
      .catch((e: unknown) => e)
    expect((bad as ImagesError).code).toBe(9412)
  })
})

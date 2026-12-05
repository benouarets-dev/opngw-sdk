/**
 * The dev runtime's images binding (opngw ADR-0131 §2), low fidelity like `wrangler dev`: `info`
 * reads format and dimensions from the PNG, JPEG, GIF and WebP headers (SVG: the format only),
 * and `transform` returns the input unchanged when the output format is the input's (SVG always
 * passes through); transformations and draws are not applied, and a format conversion is refused
 * with 9432, as it needs opngw's image engine.
 */
import { RpcFailure } from "./state.js"

export interface SniffedImage {
  format: string
  width?: number
  height?: number
}

const failure = (status: number, code: number, message: string) =>
  new RpcFailure(status, `images_${code}`, message)

/** Format and dimensions from an image's header; undefined when it is no known image. */
export function sniffImage(b: Uint8Array): SniffedImage | undefined {
  const be16 = (i: number) => (b[i]! << 8) | b[i + 1]!
  const le16 = (i: number) => b[i]! | (b[i + 1]! << 8)
  const le24 = (i: number) => b[i]! | (b[i + 1]! << 8) | (b[i + 2]! << 16)
  const ascii = (i: number, n: number) => String.fromCharCode(...b.subarray(i, i + n))
  if (b.length >= 24 && ascii(1, 3) === "PNG" && b[0] === 0x89) {
    const width = ((b[16]! << 24) | (b[17]! << 16) | be16(18)) >>> 0
    const height = ((b[20]! << 24) | (b[21]! << 16) | be16(22)) >>> 0
    return { format: "image/png", width, height }
  }
  if (b.length >= 10 && (ascii(0, 6) === "GIF87a" || ascii(0, 6) === "GIF89a"))
    return { format: "image/gif", width: le16(6), height: le16(8) }
  if (b.length >= 30 && ascii(0, 4) === "RIFF" && ascii(8, 4) === "WEBP") {
    const chunk = ascii(12, 4)
    if (chunk === "VP8 ")
      return { format: "image/webp", width: le16(26) & 0x3fff, height: le16(28) & 0x3fff }
    if (chunk === "VP8L") {
      const width = 1 + (((b[22]! & 0x3f) << 8) | b[21]!)
      const height = 1 + (((b[24]! & 0x0f) << 10) | (b[23]! << 2) | ((b[22]! & 0xc0) >> 6))
      return { format: "image/webp", width, height }
    }
    if (chunk === "VP8X") return { format: "image/webp", width: 1 + le24(24), height: 1 + le24(27) }
    return undefined
  }
  if (b.length >= 4 && b[0] === 0xff && b[1] === 0xd8) {
    let i = 2
    while (i + 9 <= b.length) {
      if (b[i] !== 0xff) return undefined
      const marker = b[i + 1]!
      if (marker === 0xff) {
        i++
        continue
      }
      if (marker === 0x01 || (marker >= 0xd0 && marker <= 0xd9)) {
        i += 2
        continue
      }
      if (marker >= 0xc0 && marker <= 0xcf && ![0xc4, 0xc8, 0xcc].includes(marker))
        return { format: "image/jpeg", width: be16(i + 7), height: be16(i + 5) }
      i += 2 + be16(i + 2)
    }
    return undefined
  }
  const head = new TextDecoder()
    .decode(b.subarray(0, 1024))
    .replace(/^\uFEFF/, "")
    .trimStart()
  if (
    (head.startsWith("<?xml") || head.startsWith("<svg") || head.startsWith("<!--")) &&
    head.includes("<svg")
  )
    return { format: "image/svg+xml" }
  return undefined
}

function sniff(bytes: Uint8Array): SniffedImage {
  const image = sniffImage(bytes)
  if (!image) throw failure(415, 9412, "the input is not a supported image")
  return image
}

/** `POST /v1/images/{name}/info`. */
export function devImagesInfo(bytes: Uint8Array): Record<string, unknown> {
  const image = sniff(bytes)
  if (image.format === "image/svg+xml") return { format: image.format }
  return { format: image.format, fileSize: bytes.length, width: image.width, height: image.height }
}

const MIME: Record<string, string> = {
  avif: "image/avif",
  webp: "image/webp",
  jpeg: "image/jpeg",
  jpg: "image/jpeg",
  png: "image/png",
  gif: "image/gif",
}

/** `POST /v1/images/{name}/transform`: the multipart request as a web Request body. */
export async function devImagesTransform(
  body: Uint8Array,
  contentType: string | undefined,
): Promise<{ body: Uint8Array; headers: Record<string, string> }> {
  let form: FormData
  try {
    form = await new Response(body as Uint8Array<ArrayBuffer>, {
      headers: { "content-type": contentType ?? "" },
    }).formData()
  } catch {
    throw failure(400, 9401, "the request is not multipart/form-data")
  }
  const part = async (name: string) => {
    const v = form.get(name)
    if (v === null) return undefined
    return typeof v === "string"
      ? new TextEncoder().encode(v)
      : new Uint8Array(await v.arrayBuffer())
  }
  let options: { output?: { format?: unknown } }
  try {
    options = JSON.parse(
      new TextDecoder().decode((await part("options")) ?? new Uint8Array()),
    ) as typeof options
  } catch {
    throw failure(400, 9401, "the options part is not valid JSON")
  }
  const image = await part("image")
  if (!image) throw failure(400, 9401, "the image part is missing")
  const input = sniff(image)
  const raw = options.output?.format
  const format = typeof raw === "string" ? raw.toLowerCase() : ""
  const wanted = MIME[format] ?? format
  if (input.format !== "image/svg+xml" && wanted !== input.format)
    throw failure(
      415,
      9432,
      `format conversion (${input.format} to ${wanted || "none"}) needs opngw (the dev runtime is low fidelity)`,
    )
  const headers: Record<string, string> = { "content-type": input.format }
  if (input.width !== undefined) headers["x-opngw-images-width"] = String(input.width)
  if (input.height !== undefined) headers["x-opngw-images-height"] = String(input.height)
  return { body: image, headers }
}

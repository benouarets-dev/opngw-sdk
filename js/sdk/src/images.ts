/**
 * Image transformations (opngw ADR-0131 §2), shaped exactly like Cloudflare's `images` binding:
 * `info(stream)` and the chain `input(stream).transform(…).draw(…).output({ format })`. opngw's
 * control plane runs the image engine (opngw-images); the runner's bindings proxy forwards the
 * calls. Text overlays (`text()`) and hosted images (`hosted`) are not supported.
 */

/** `info`'s answer: SVG has its format only. */
export type ImageInfoResponse =
  { format: "image/svg+xml" } | { format: string; fileSize: number; width: number; height: number }

/** One transformation, Cloudflare's options (opngw ADR-0131 §1); sent as given. */
export interface ImageTransform {
  width?: number
  height?: number
  background?: string
  blur?: number
  border?:
    | { color?: string; width?: number }
    | { top?: number; bottom?: number; left?: number; right?: number }
  brightness?: number
  contrast?: number
  fit?: "scale-down" | "contain" | "pad" | "squeeze" | "cover" | "crop"
  flip?: "h" | "v" | "hv"
  gamma?: number
  segment?: "foreground"
  gravity?:
    | "face"
    | "left"
    | "right"
    | "top"
    | "bottom"
    | "center"
    | "auto"
    | "entropy"
    | { x?: number; y?: number; mode: "remainder" | "box-center" }
  rotate?: 0 | 90 | 180 | 270
  saturation?: number
  sharpen?: number
  trim?:
    | "border"
    | {
        top?: number
        bottom?: number
        left?: number
        right?: number
        width?: number
        height?: number
      }
  [option: string]: unknown
}

/** How an overlay is drawn; opngw draws `over` only. */
export interface ImageDrawOptions {
  opacity?: number
  repeat?: boolean | string
  composite?: "over" | "in" | "atop" | "out" | "xor" | "lighter"
  top?: number
  left?: number
  bottom?: number
  right?: number
}

export interface ImageInputOptions {
  /** The stream carries the image in base64. */
  encoding?: "base64"
}

/** The output: a MIME type (`image/avif`, …) or its short name (`avif`, `webp`, `jpeg`, …). */
export interface ImageOutputOptions {
  format: string
  /** 1–100. */
  quality?: number
  background?: string
  anim?: boolean
}

export interface ImageTransformationOutputOptions {
  encoding?: "base64"
}

export interface ImageTransformationResponseOptions {
  headers?: HeadersInit
}

/**
 * An error of the image engine, like Cloudflare's `ImagesError`: `code` is Cloudflare's number
 * (9401 bad options, 9412 not an image, 9413 too large, 9432 not supported, 9520 input format,
 * …) and the message reads `IMAGES_TRANSFORM_ERROR <code>: <message>`.
 */
export class ImagesError extends Error {
  override readonly name = "ImagesError"
  readonly code: number

  constructor(code: number, message: string, options?: ErrorOptions) {
    super(`IMAGES_TRANSFORM_ERROR ${code}: ${message}`, options)
    this.code = code
  }
}

/** The wire form of a transformation request (`options` part, opngw ADR-0131 §2). */
export interface WireImagesOptions {
  transforms: ImageTransform[]
  draws: ({ image: string; transforms: ImageTransform[] } & Omit<ImageDrawOptions, "composite">)[]
  output: ImageOutputOptions
}

export interface ImagesTransformed {
  body: Uint8Array
  contentType: string
}

/** How the binding reaches the engine: the bindings RPC, or a test double. */
export interface ImagesBackend {
  info(image: Uint8Array): Promise<unknown>
  transform(
    options: WireImagesOptions,
    image: Uint8Array,
    draws: Uint8Array[],
  ): Promise<ImagesTransformed>
}

/** Output formats by name and MIME type. */
const FORMATS: Record<string, string> = {
  avif: "image/avif",
  webp: "image/webp",
  jpeg: "image/jpeg",
  jpg: "image/jpeg",
  png: "image/png",
  gif: "image/gif",
}

/** The MIME type of an output format; `rgb`/`rgba` and unknown formats are refused. */
export function outputMimeType(format: unknown): string {
  if (typeof format !== "string" || !format) throw new ImagesError(9401, "output format is missing")
  const f = format.toLowerCase()
  const mime = FORMATS[f] ?? (Object.values(FORMATS).includes(f) ? f : undefined)
  if (mime) return mime
  if (f === "rgb" || f === "rgba")
    throw new ImagesError(9432, `output format ${format} is not supported`)
  throw new ImagesError(9401, `unknown output format ${format}`)
}

async function readAll(stream: ReadableStream<Uint8Array>, options?: ImageInputOptions) {
  const chunks: Uint8Array[] = []
  let size = 0
  const reader = stream.getReader()
  for (;;) {
    const { done, value } = await reader.read()
    if (done) break
    chunks.push(value)
    size += value.length
  }
  const out = new Uint8Array(size)
  let at = 0
  for (const c of chunks) {
    out.set(c, at)
    at += c.length
  }
  if (options?.encoding !== "base64") return out
  const binary = atob(new TextDecoder().decode(out).replace(/\s+/g, ""))
  return Uint8Array.from(binary, (c) => c.charCodeAt(0))
}

function streamOf(bytes: Uint8Array): ReadableStream<Uint8Array> {
  return new ReadableStream({
    start(controller) {
      controller.enqueue(bytes)
      controller.close()
    },
  })
}

/** The answer of `output()`. */
export class ImageTransformationResult {
  constructor(
    private readonly bytes: Uint8Array,
    private readonly type: string,
  ) {}

  /** The image as a response with its `content-type` (and the headers given). */
  response(options?: ImageTransformationResponseOptions): Response {
    const headers = new Headers(options?.headers)
    headers.set("content-type", this.type)
    return new Response(this.bytes as Uint8Array<ArrayBuffer>, { headers })
  }

  contentType(): string {
    return this.type
  }

  /** The image's bytes; base64 text with `encoding: "base64"`. */
  image(options?: ImageTransformationOutputOptions): ReadableStream<Uint8Array> {
    if (options?.encoding !== "base64") return streamOf(this.bytes)
    let binary = ""
    for (const b of this.bytes) binary += String.fromCharCode(b)
    return streamOf(new TextEncoder().encode(btoa(binary)))
  }
}

interface Draw {
  source: ReadableStream<Uint8Array> | ImageTransformer
  options: ImageDrawOptions
}

/** A chain of transformations on one input (Cloudflare's `ImageTransformer`). */
export class ImageTransformer {
  private readonly transforms: ImageTransform[] = []
  private readonly draws: Draw[] = []
  private bytes: Promise<Uint8Array> | undefined

  constructor(
    private readonly backend: ImagesBackend,
    private readonly input: ReadableStream<Uint8Array>,
    private readonly inputOptions?: ImageInputOptions,
  ) {}

  transform(transform: ImageTransform): this {
    this.transforms.push({ ...transform })
    return this
  }

  /** Draws an image (or another chain's result, its transformations applied) over this one. */
  draw(image: ReadableStream<Uint8Array> | ImageTransformer, options: ImageDrawOptions = {}): this {
    this.draws.push({ source: image, options: { ...options } })
    return this
  }

  /** Runs the chain and returns the image in `options.format`. */
  async output(options: ImageOutputOptions): Promise<ImageTransformationResult> {
    const output: ImageOutputOptions = { ...options, format: outputMimeType(options?.format) }
    const wire: WireImagesOptions = { transforms: this.transforms, draws: [], output }
    const parts: Uint8Array[] = []
    for (const [i, d] of this.draws.entries()) {
      const { composite, ...rest } = d.options
      if (composite !== undefined && composite !== "over")
        throw new ImagesError(9432, `composite ${composite} is not supported`)
      let transforms: ImageTransform[] = []
      if (d.source instanceof ImageTransformer) {
        if (d.source.draws.length) throw new ImagesError(9432, "nested draws are not supported")
        transforms = d.source.transforms
        parts.push(await d.source.read())
      } else parts.push(await readAll(d.source))
      wire.draws.push({ image: `draw-${i}`, transforms, ...rest })
    }
    const answer = await this.backend.transform(wire, await this.read(), parts)
    return new ImageTransformationResult(answer.body, answer.contentType)
  }

  private read(): Promise<Uint8Array> {
    this.bytes ??= readAll(this.input, this.inputOptions)
    return this.bytes
  }
}

/** An images binding, `env.IMAGES` in Cloudflare's words. */
export class ImagesBinding {
  readonly kind = "images" as const

  constructor(
    readonly name: string,
    private readonly backend: ImagesBackend,
  ) {}

  /** Format, size and dimensions of an image (SVG: the format only). */
  async info(
    stream: ReadableStream<Uint8Array>,
    options?: ImageInputOptions,
  ): Promise<ImageInfoResponse> {
    return (await this.backend.info(await readAll(stream, options))) as ImageInfoResponse
  }

  /** Starts a chain of transformations on an image. */
  input(stream: ReadableStream<Uint8Array>, options?: ImageInputOptions): ImageTransformer {
    return new ImageTransformer(this.backend, stream, options)
  }

  /** Text overlays are not supported on opngw: throws ImagesError 9432. */
  // eslint-disable-next-line @typescript-eslint/no-unused-vars
  text(content: string, options?: unknown): ImageTransformer {
    throw new ImagesError(9432, "text overlays are not supported")
  }
}

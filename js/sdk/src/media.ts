/**
 * Media transformations (opngw ADR-0131 §7), shaped exactly like Cloudflare's Workers `media`
 * binding: `input(stream).transform({ width, height, fit }).output({ mode, … })` and the result's
 * `response()`, `media()` and `contentType()`. opngw's control plane runs the job in the
 * transcoder container; the runner's bindings proxy forwards `POST /v1/media/{name}/transform`.
 */

/** Cloudflare's `MediaError`: `code` is Cloudflare's number (9401 options, 9402 too large, …). */
export class MediaError extends Error {
  override readonly name = "MediaError"
  readonly code: number

  constructor(code: number, message: string, options?: ErrorOptions) {
    super(message, options)
    this.code = code
  }
}

/** `transform(options)`: the output's size. */
export interface MediaTransformationInputOptions {
  fit?: "contain" | "cover" | "scale-down"
  /** 10–2000. */
  width?: number
  /** 10–2000. */
  height?: number
}

/** `output(options)`: what to make (`video` by default). */
export interface MediaTransformationOutputOptions {
  mode?: "video" | "spritesheet" | "frame" | "audio"
  audio?: boolean
  /** Like `5s` or `2m`. */
  time?: string
  /** Like `5s` or `2m`. */
  duration?: string
  imageCount?: number
  format?: "jpg" | "png" | "m4a"
}

/** The wire form of a transformation (`options` part). */
export interface WireMediaOptions {
  transform: MediaTransformationInputOptions
  output: MediaTransformationOutputOptions
}

export interface MediaTransformed {
  body: Uint8Array
  contentType: string
}

/** How the binding reaches the control plane: the bindings RPC, or a test double. */
export interface MediaBackend {
  transform(options: WireMediaOptions, input: Uint8Array): Promise<MediaTransformed>
}

/** The largest input, 100 MB (Cloudflare's limit). */
export const MEDIA_MAX_INPUT = 100_000_000

const MODES = ["video", "spritesheet", "frame", "audio"]
const FITS = ["contain", "cover", "scale-down"]

/** Cloudflare's checks of the options (9401), made before any call. */
export function checkMediaOptions(options: WireMediaOptions): void {
  const bad = (m: string) => new MediaError(9401, m)
  for (const side of ["width", "height"] as const) {
    const v = options.transform[side]
    if (v === undefined) continue
    if (!Number.isInteger(v) || v < 10 || v > 2000) throw bad(`${side} must be 10–2000`)
  }
  const fit = options.transform.fit
  if (fit !== undefined && !FITS.includes(fit))
    throw bad("fit must be contain, cover or scale-down")
  const mode = options.output.mode ?? "video"
  if (!MODES.includes(mode)) throw bad("mode must be video, frame, spritesheet or audio")
  const format = options.output.format
  if (format !== undefined) {
    const ok =
      mode === "frame" ? format === "jpg" || format === "png" : mode === "audio" && format === "m4a"
    if (!ok) throw bad("format is jpg or png for frames and m4a for audio")
  }
  if (options.output.audio === false && mode === "audio")
    throw bad("audio cannot be false in audio mode")
  const count = options.output.imageCount
  if (count !== undefined && (!Number.isInteger(count) || count < 1 || count > 100))
    throw bad("imageCount must be 1–100")
}

async function readAll(stream: ReadableStream<Uint8Array>): Promise<Uint8Array> {
  const chunks: Uint8Array[] = []
  let size = 0
  const reader = stream.getReader()
  for (;;) {
    const { done, value } = await reader.read()
    if (done) break
    size += value.length
    if (size > MEDIA_MAX_INPUT) {
      await reader.cancel()
      throw new MediaError(9402, "the input is larger than 100 MB")
    }
    chunks.push(value)
  }
  const out = new Uint8Array(size)
  let at = 0
  for (const c of chunks) {
    out.set(c, at)
    at += c.length
  }
  return out
}

/** The answer of `output()`: the transformation runs once, on the first read. */
export class MediaTransformationResult {
  private answer: Promise<MediaTransformed> | undefined

  constructor(private readonly run: () => Promise<MediaTransformed>) {}

  private result(): Promise<MediaTransformed> {
    this.answer ??= this.run()
    return this.answer
  }

  /** The output's bytes. */
  async media(): Promise<ReadableStream<Uint8Array>> {
    const { body } = await this.result()
    return new ReadableStream({
      start(controller) {
        controller.enqueue(body)
        controller.close()
      },
    })
  }

  /** The output as a response with its `content-type`. */
  async response(): Promise<Response> {
    const { body, contentType } = await this.result()
    return new Response(body as Uint8Array<ArrayBuffer>, {
      headers: { "content-type": contentType },
    })
  }

  async contentType(): Promise<string> {
    return (await this.result()).contentType
  }
}

/** `transform(…)`'s answer: only `output()` follows. */
export class MediaTransformationGenerator {
  constructor(private readonly transformer: MediaTransformer) {}

  output(output: MediaTransformationOutputOptions = {}): MediaTransformationResult {
    return this.transformer.output(output)
  }
}

/** One input (Cloudflare's `MediaTransformer`); single use, like Cloudflare's. */
export class MediaTransformer {
  private options: MediaTransformationInputOptions = {}
  private used = false

  constructor(
    private readonly backend: MediaBackend,
    private readonly input: ReadableStream<Uint8Array>,
  ) {}

  transform(transform: MediaTransformationInputOptions = {}): MediaTransformationGenerator {
    this.options = { ...transform }
    return new MediaTransformationGenerator(this)
  }

  /** The output; the options are checked here, the input is read and sent on the first read. */
  output(output: MediaTransformationOutputOptions = {}): MediaTransformationResult {
    if (this.used) throw new MediaError(9401, "the input was already used; call input() again")
    this.used = true
    const wire: WireMediaOptions = { transform: this.options, output: { ...output } }
    checkMediaOptions(wire)
    return new MediaTransformationResult(async () =>
      this.backend.transform(wire, await readAll(this.input)),
    )
  }
}

/** A media binding, `env.MEDIA` in Cloudflare's words. */
export class MediaBinding {
  readonly kind = "media" as const

  constructor(
    readonly name: string,
    private readonly backend: MediaBackend,
  ) {}

  /** Starts a transformation of a video (or audio) input. */
  input(media: ReadableStream<Uint8Array>): MediaTransformer {
    return new MediaTransformer(this.backend, media)
  }
}

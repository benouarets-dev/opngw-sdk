/**
 * Video streaming (opngw ADR-0131 §7), shaped exactly like Cloudflare's Workers `stream` binding:
 * `upload(url)`, `createDirectUpload(params)`, `clip(id, …)`, `videos.list()`, `video(id)` with
 * details, update, delete, generateToken, downloads and captions, and `watermarks`. opngw's
 * control plane hosts the videos; the runner's bindings proxy forwards the calls below
 * `/v1/stream/{name}/` with the environment's stream token.
 */

/** Cloudflare's `StreamError`: `code` is Cloudflare's number, `statusCode` the HTTP status. */
export class StreamError extends Error {
  override name: string = "StreamError"
  readonly code: number
  readonly statusCode: number

  constructor(code: number, statusCode: number, message: string, options?: ErrorOptions) {
    super(message, options)
    this.code = code
    this.statusCode = statusCode
  }
}

/** Cloudflare's `InternalError` (any failure without a class of its own). */
export class StreamInternalError extends StreamError {
  override name = "InternalError"
}
/** Cloudflare's `BadRequestError` (`stream_bad_request`, or refused before a call). */
export class StreamBadRequestError extends StreamError {
  override name = "BadRequestError"
}
/** Cloudflare's `NotFoundError` (a missing video, watermark, caption or binding). */
export class StreamNotFoundError extends StreamError {
  override name = "NotFoundError"
}
/** Cloudflare's `ForbiddenError`. */
export class StreamForbiddenError extends StreamError {
  override name = "ForbiddenError"
}
/** Cloudflare's `RateLimitedError`. */
export class StreamRateLimitedError extends StreamError {
  override name = "RateLimitedError"
}
/** Cloudflare's `QuotaReachedError`. */
export class StreamQuotaReachedError extends StreamError {
  override name = "QuotaReachedError"
}
/** Cloudflare's `MaxFileSizeError`. */
export class StreamMaxFileSizeError extends StreamError {
  override name = "MaxFileSizeError"
}
/** Cloudflare's `InvalidURLError`. */
export class StreamInvalidURLError extends StreamError {
  override name = "InvalidURLError"
}
/** Cloudflare's `AlreadyUploadedError`. */
export class StreamAlreadyUploadedError extends StreamError {
  override name = "AlreadyUploadedError"
}
/** Cloudflare's `TooManyWatermarksError`. */
export class StreamTooManyWatermarksError extends StreamError {
  override name = "TooManyWatermarksError"
}

/** Cloudflare's number of a request opngw refuses before calling (`stream_bad_request`). */
const BAD_REQUEST = 10006

/**
 * The error of a failed stream call: the RPC's `code` picks Cloudflare's class, `number` is the
 * envelope's `status` (Cloudflare's number), `statusCode` the HTTP status.
 */
export function streamError(
  statusCode: number,
  code: string,
  message: string,
  number?: number,
): StreamError {
  const n = number ?? statusCode
  switch (code) {
    case "stream_bad_request":
      return new StreamBadRequestError(n, statusCode, message)
    case "stream_not_found":
    case "binding_not_found":
    case "unknown_call":
      return new StreamNotFoundError(n, statusCode, message)
    case "stream_forbidden":
    case "denied":
      return new StreamForbiddenError(n, statusCode, message)
    case "stream_rate_limited":
      return new StreamRateLimitedError(n, statusCode, message)
    case "stream_max_file_size":
      return new StreamMaxFileSizeError(n, statusCode, message)
    default:
      return new StreamInternalError(n, statusCode, message)
  }
}

export interface StreamVideoStatus {
  state: string
  step?: string
  pctComplete?: string
  errorReasonCode: string
  errorReasonText: string
}

export interface StreamVideoInput {
  width: number
  height: number
}

/** A watermark profile (`watermarks.*`). */
export interface StreamWatermark {
  id: string
  size: number
  height: number
  width: number
  created: string
  downloadedFrom: string | null
  name: string
  opacity: number
  padding: number
  scale: number
  position: StreamWatermarkPosition
}

/** A video as the binding returns it. */
export interface StreamVideo {
  id: string
  creator: string | null
  thumbnail: string
  thumbnailTimestampPct: number
  readyToStream: boolean
  readyToStreamAt: string | null
  status: StreamVideoStatus
  meta: Record<string, string>
  created: string
  modified: string
  scheduledDeletion: string | null
  size: number
  preview?: string
  allowedOrigins: string[]
  requireSignedURLs: boolean | null
  uploaded: string | null
  uploadExpiry: string | null
  maxSizeBytes: number | null
  maxDurationSeconds: number | null
  duration: number
  input: StreamVideoInput
  hlsPlaybackUrl: string
  dashPlaybackUrl: string
  /** `{ id }` of the video's watermark, or null. */
  watermark: Pick<StreamWatermark, "id"> | StreamWatermark | null
  clippedFromId: string | null
}

/** `upload(url, params)`. */
export interface StreamUrlUploadParams {
  allowedOrigins?: string[]
  creator?: string
  meta?: Record<string, string>
  requireSignedURLs?: boolean
  scheduledDeletion?: string | null
  thumbnailTimestampPct?: number
  maxDurationSeconds?: number
  watermarkId?: string
}

/** `createDirectUpload(params)`: `maxDurationSeconds` is required. */
export interface StreamDirectUploadCreateParams {
  maxDurationSeconds: number
  expiry?: string
  creator?: string
  meta?: Record<string, string>
  allowedOrigins?: string[]
  requireSignedURLs?: boolean
  thumbnailTimestampPct?: number
  scheduledDeletion?: string | null
  watermark?: { id: string }
}

export interface StreamDirectUpload {
  uploadURL: string
  id: string
  watermark: StreamWatermark | null
  scheduledDeletion: string | null
}

/** `video(id).update(params)`. */
export interface StreamUpdateVideoParams {
  allowedOrigins?: string[]
  creator?: string
  maxDurationSeconds?: number
  meta?: Record<string, string>
  requireSignedURLs?: boolean
  scheduledDeletion?: string | null
  thumbnailTimestampPct?: number
}

/** `clip(id, params)`: the part of the video to keep, plus a new video's settings. */
export interface StreamClipParams extends StreamUrlUploadParams {
  startTimeSeconds: number
  endTimeSeconds: number
}

export type StreamPaginationComparison = "eq" | "gt" | "gte" | "lt" | "lte"

/** `videos.list(params)`: times are RFC 3339. */
export interface StreamVideosListParams {
  limit?: number
  before?: string
  beforeComp?: StreamPaginationComparison
  after?: string
  afterComp?: StreamPaginationComparison
}

/** `video(id).generateToken(options)`: times as a Date, epoch seconds or RFC 3339. */
export interface StreamTokenOptions {
  signingKey?: { id: string; pem: string }
  expiresAt?: Date | number | string
  notBefore?: Date | number | string
  downloadable?: boolean
  accessRules?: unknown[]
  flags?: unknown
}

export type StreamDownloadStatus = "ready" | "inprogress" | "error"
export type StreamDownloadType = "default" | "audio"

export interface StreamDownload {
  percentComplete: number
  status: StreamDownloadStatus
  url?: string
}

export interface StreamDownloadGetResponse {
  audio?: StreamDownload
  default?: StreamDownload
}

export interface StreamCaption {
  generated?: boolean
  label: string
  language: string
  status?: "ready" | "inprogress" | "error"
}

export type StreamWatermarkPosition =
  "upperRight" | "upperLeft" | "lowerLeft" | "lowerRight" | "center"

export interface StreamWatermarkCreateParams {
  name?: string
  opacity?: number
  padding?: number
  scale?: number
  position?: StreamWatermarkPosition
}

/** How the binding reaches the control plane: the bindings RPC, or a test double. */
export interface StreamBackend {
  /**
   * `method` on `/v1/stream/{name}/{path}` (path with its query); answers the successful
   * response, a failure throws a {@link StreamError}.
   */
  call(method: string, path: string, body?: BodyInit, contentType?: string): Promise<Response>
}

const enc = encodeURIComponent

async function json<T>(
  backend: StreamBackend,
  method: string,
  path: string,
  body?: unknown,
): Promise<T> {
  const res = await backend.call(
    method,
    path,
    body === undefined ? undefined : JSON.stringify(body),
    body === undefined ? undefined : "application/json",
  )
  return (await res.json()) as T
}

/** Epoch milliseconds of a Date; numbers and strings are sent as given. */
function time(value: Date | number | string | undefined): number | string | undefined {
  return value instanceof Date ? value.getTime() : value
}

async function readAll(stream: ReadableStream<Uint8Array> | Uint8Array): Promise<Uint8Array> {
  if (stream instanceof Uint8Array) return stream
  return new Uint8Array(await new Response(stream).arrayBuffer())
}

/** `video(id).downloads`. */
export class StreamScopedDownloads {
  constructor(
    private readonly backend: StreamBackend,
    private readonly id: string,
  ) {}

  /** Starts the download (only `default`, the MP4, exists on opngw). */
  generate(downloadType: StreamDownloadType = "default"): Promise<StreamDownloadGetResponse> {
    return json(this.backend, "POST", `videos/${enc(this.id)}/downloads`, { type: downloadType })
  }

  get(): Promise<StreamDownloadGetResponse> {
    return json(this.backend, "GET", `videos/${enc(this.id)}/downloads`)
  }

  /** Removes the download; only `default` (the MP4) exists on opngw. */
  async delete(downloadType: StreamDownloadType = "default"): Promise<void> {
    if (downloadType !== "default")
      throw new StreamBadRequestError(BAD_REQUEST, 400, "only the default (MP4) download exists")
    await this.backend.call("DELETE", `videos/${enc(this.id)}/downloads`)
  }
}

/** `video(id).captions`. */
export class StreamScopedCaptions {
  constructor(
    private readonly backend: StreamBackend,
    private readonly id: string,
  ) {}

  /** Uploads a WebVTT caption for a language. */
  async upload(
    language: string,
    input: ReadableStream<Uint8Array> | Uint8Array | string,
  ): Promise<StreamCaption> {
    const body = typeof input === "string" ? input : await readAll(input)
    const res = await this.backend.call(
      "PUT",
      `videos/${enc(this.id)}/captions/${enc(language)}`,
      body as BodyInit,
      "text/vtt",
    )
    return (await res.json()) as StreamCaption
  }

  /** Generated captions need AI models opngw does not run: the call answers BadRequestError. */
  generate(language: string): Promise<StreamCaption> {
    return json(
      this.backend,
      "POST",
      `videos/${enc(this.id)}/captions/${enc(language)}/generate`,
      {},
    )
  }

  list(language?: string): Promise<StreamCaption[]> {
    const q = language === undefined ? "" : `?language=${enc(language)}`
    return json(this.backend, "GET", `videos/${enc(this.id)}/captions${q}`)
  }

  /** The caption's WebVTT text. */
  async get(language: string): Promise<ReadableStream<Uint8Array>> {
    const res = await this.backend.call(
      "GET",
      `videos/${enc(this.id)}/captions/${enc(language)}/vtt`,
    )
    return res.body ?? new Response("").body!
  }

  async delete(language: string): Promise<void> {
    await this.backend.call("DELETE", `videos/${enc(this.id)}/captions/${enc(language)}`)
  }
}

/** `video(id)`: one video. */
export class StreamVideoHandle {
  readonly downloads: StreamScopedDownloads
  readonly captions: StreamScopedCaptions

  constructor(
    private readonly backend: StreamBackend,
    readonly id: string,
  ) {
    this.downloads = new StreamScopedDownloads(backend, id)
    this.captions = new StreamScopedCaptions(backend, id)
  }

  details(): Promise<StreamVideo> {
    return json(this.backend, "GET", `videos/${enc(this.id)}`)
  }

  update(params: StreamUpdateVideoParams): Promise<StreamVideo> {
    return json(this.backend, "POST", `videos/${enc(this.id)}`, params)
  }

  async delete(): Promise<void> {
    await this.backend.call("DELETE", `videos/${enc(this.id)}`)
  }

  /** A signed playback token for the video. */
  async generateToken(options: StreamTokenOptions = {}): Promise<string> {
    const body = {
      ...options,
      expiresAt: time(options.expiresAt),
      notBefore: time(options.notBefore),
    }
    return (
      await json<{ token: string }>(this.backend, "POST", `videos/${enc(this.id)}/token`, body)
    ).token
  }
}

/** `videos`. */
export class StreamVideos {
  constructor(private readonly backend: StreamBackend) {}

  list(params: StreamVideosListParams = {}): Promise<StreamVideo[]> {
    const q = new URLSearchParams()
    for (const [k, v] of Object.entries(params)) if (v !== undefined) q.set(k, String(v))
    const s = q.toString()
    return json(this.backend, "GET", s ? `videos?${s}` : "videos")
  }
}

/** `watermarks`. */
export class StreamWatermarks {
  constructor(private readonly backend: StreamBackend) {}

  /** A watermark profile from an image; a URL is refused (upload the image). */
  async generate(
    input: ReadableStream<Uint8Array> | Uint8Array | string,
    params: StreamWatermarkCreateParams = {},
  ): Promise<StreamWatermark> {
    if (typeof input === "string")
      throw new StreamBadRequestError(
        BAD_REQUEST,
        400,
        "watermarks from a URL are not supported on opngw; upload the image",
      )
    const form = new FormData()
    form.append("file", new Blob([(await readAll(input)) as Uint8Array<ArrayBuffer>]), "watermark")
    for (const [k, v] of Object.entries(params)) if (v !== undefined) form.append(k, String(v))
    const res = await this.backend.call("POST", "watermarks", form)
    return (await res.json()) as StreamWatermark
  }

  list(): Promise<StreamWatermark[]> {
    return json(this.backend, "GET", "watermarks")
  }

  get(watermarkId: string): Promise<StreamWatermark> {
    return json(this.backend, "GET", `watermarks/${enc(watermarkId)}`)
  }

  async delete(watermarkId: string): Promise<void> {
    await this.backend.call("DELETE", `watermarks/${enc(watermarkId)}`)
  }
}

/** A stream binding, `env.STREAM` in Cloudflare's words. */
export class StreamBinding {
  readonly kind = "stream" as const
  readonly videos: StreamVideos
  readonly watermarks: StreamWatermarks

  constructor(
    readonly name: string,
    private readonly backend: StreamBackend,
  ) {
    this.videos = new StreamVideos(backend)
    this.watermarks = new StreamWatermarks(backend)
  }

  video(id: string): StreamVideoHandle {
    return new StreamVideoHandle(this.backend, id)
  }

  /** Copies a video from a URL. */
  upload(url: string, params: StreamUrlUploadParams = {}): Promise<StreamVideo> {
    return json(this.backend, "POST", "upload", { ...params, url })
  }

  /** A one-time upload URL for a client; `maxDurationSeconds` is required. */
  createDirectUpload(params: StreamDirectUploadCreateParams): Promise<StreamDirectUpload> {
    if (typeof params?.maxDurationSeconds !== "number")
      return Promise.reject(
        new StreamBadRequestError(BAD_REQUEST, 400, "maxDurationSeconds is required"),
      )
    return json(this.backend, "POST", "direct_upload", params)
  }

  /** A new video from part of another (opngw's addition; Cloudflare's REST API has it). */
  clip(id: string, params: StreamClipParams): Promise<StreamVideo> {
    return json(this.backend, "POST", "clip", { ...params, id })
  }
}

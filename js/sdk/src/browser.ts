/**
 * Headless browsers like Cloudflare Browser Rendering (opngw ADR-0130 "Browser Run"): sessions of
 * a Chromium on the environment's runners, reached over the Chrome DevTools Protocol
 * (`puppeteer.connect({ browserWSEndpoint })`, Playwright's `connectOverCDP`), and the quick
 * actions (content, screenshot, pdf, markdown, snapshot, scrape, json, links, accessibilityTree)
 * with Cloudflare's bodies and answers.
 */
import {
  InvalidRequestError,
  OpngwError,
  RateLimitedError,
  TimeoutError,
  TooLargeError,
  UnavailableError,
} from "./errors.js"
import { errorFromResponse } from "./transport.js"

/** The shortest and longest keep-alive of {@link Browser.acquire}, in milliseconds. */
export const BROWSER_MIN_KEEP_ALIVE = 10_000
export const BROWSER_MAX_KEEP_ALIVE = 1_200_000

/** An open session (Cloudflare's `ActiveSession`); times in milliseconds since the epoch. */
/** A signed Live View URL of a session (opngw ADR-0130 L2, Cloudflare's `getLiveView` shape). */
export interface LiveView {
  /** The console's Live View page; treat it as a credential. */
  liveViewUrl: string
  /** The same URL (Cloudflare's name). */
  devtoolsFrontendUrl: string
  /** Unix milliseconds until which it may be used to connect. */
  expiresAt: number
}

/** Which target and how a Live View URL lets its holder watch. */
export interface LiveViewOptions {
  /** The page to show first; default the session's first page. */
  targetId?: string
  /** `view` (default) or `interactive` (input, audited). */
  mode?: "view" | "interactive"
  /** How long the URL may be used to connect, ms (default 300 000, at most 3 600 000). */
  expiresInMs?: number
}

/** The query of `…/live_view` for {@link LiveViewOptions}. */
export function liveViewQuery(options: LiveViewOptions = {}): string {
  const query = new URLSearchParams()
  query.set("mode", options.mode ?? "view")
  if (options.targetId) query.set("target_id", options.targetId)
  if (options.expiresInMs !== undefined) query.set("expires_in_ms", String(options.expiresInMs))
  return query.toString()
}

export interface BrowserSession {
  sessionId: string
  startTime: number
  /** Set while a client is connected. */
  connectionId?: string
  connectionStartTime?: number
}

/** A recent session that has ended (Cloudflare's `HistoryEntry`). */
export interface BrowserHistoryEntry {
  sessionId: string
  startTime: number
  endTime: number
  closeReason: number
  closeReasonText: string
}

/** The binding's limits now (Cloudflare's `LimitsResponse`). */
export interface BrowserLimits {
  activeSessions: { id: string }[]
  maxConcurrentSessions: number
  allowedBrowserAcquisitions: number
  /** Milliseconds until a session can be acquired; 0 when one can now. */
  timeUntilNextAllowedBrowserAcquisition: number
}

/** A quick action's raw answer: Cloudflare's JSON envelope, or a screenshot's or PDF's bytes. */
export interface QuickActionResponse {
  status: number
  headers: Headers
  body: Uint8Array
}

/** One element a selector of {@link Browser.scrape} matched. */
export interface ScrapedElement {
  text: string
  html: string
  attributes: { name: string; value: string }[]
  height: number
  width: number
  top: number
  left: number
}

/** What one of {@link Browser.scrape}'s selectors matched. */
export interface ScrapeResult {
  selector: string
  results: ScrapedElement[]
}

/** A quick action's body: Cloudflare's fields (`url` or `html`, `gotoOptions`, …). */
export type QuickActionBody = Record<string, unknown>

/** How a {@link Browser} reaches the bindings RPC (paths below `/v1/browser/{name}`). */
export interface BrowserBackend {
  /** The raw answer, whatever its status. */
  fetch(path: string, init?: RequestInit): Promise<Response>
  /** A JSON answer; a failed call throws its error. */
  call(path: string, init?: RequestInit): Promise<unknown>
  /** The absolute URL of a path. */
  url(path: string): string
}

const sessionPath = (id: string) => `/v1/devtools/browser/${encodeURIComponent(id)}`

/**
 * The error of a quick action's failure envelope (`{"success": false, "errors": [{code,
 * message}]}`): the first error's code as a string and the HTTP status; `undefined` when the
 * answer is no such envelope.
 */
export function quickActionError(
  name: string,
  status: number,
  headers: Headers,
  body: Uint8Array,
): OpngwError | undefined {
  let envelope: { success?: unknown; errors?: { code?: unknown; message?: unknown }[] }
  try {
    envelope = JSON.parse(new TextDecoder().decode(body)) as typeof envelope
  } catch {
    return undefined
  }
  if (typeof envelope !== "object" || envelope === null || envelope.success !== false) {
    return undefined
  }
  const first = Array.isArray(envelope.errors) ? envelope.errors[0] : undefined
  const raw = first?.code
  const code = typeof raw === "number" || typeof raw === "string" ? String(raw) : `http_${status}`
  const message = `browser ${name}: ${typeof first?.message === "string" ? first.message : `HTTP ${status}`}`
  switch (status) {
    case 400:
      return new InvalidRequestError(code, message, status)
    case 413:
      return new TooLargeError(code, message, status)
    case 429: {
      const seconds = Number(headers.get("retry-after") ?? "")
      return new RateLimitedError(
        code,
        message,
        status,
        headers.has("retry-after") && Number.isFinite(seconds) && seconds >= 0
          ? { retryAfter: seconds }
          : {},
      )
    }
    case 502:
    case 503:
      return new UnavailableError(code, message, status)
    case 408:
    case 504:
      return new TimeoutError(code, message, status)
  }
  return new OpngwError(code, message, status)
}

/**
 * A browser binding (kind `browser`, opngw ADR-0130), like Cloudflare's browser binding.
 *
 * ```ts
 * const b = browser("BROWSER")
 * const id = await b.acquire()
 * const page = await puppeteer.connect({ browserWSEndpoint: b.webSocketUrl(id) })
 * const html = await b.content({ url: "https://example.com" })
 * ```
 */
export class Browser {
  readonly kind = "browser" as const

  constructor(
    readonly name: string,
    private readonly backend: BrowserBackend,
  ) {}

  /** Opens a session and returns its id; `keepAliveMs` (10 000–1 200 000) without a client. */
  async acquire(keepAliveMs?: number): Promise<string> {
    let path = "/v1/devtools/browser"
    if (keepAliveMs !== undefined) {
      if (
        !Number.isInteger(keepAliveMs) ||
        keepAliveMs < BROWSER_MIN_KEEP_ALIVE ||
        keepAliveMs > BROWSER_MAX_KEEP_ALIVE
      ) {
        throw new InvalidRequestError(
          "invalid",
          `browser ${this.name}: keep_alive must be 10000-1200000 ms`,
        )
      }
      path += `?keep_alive=${keepAliveMs}`
    }
    const out = (await this.backend.call(path, { method: "POST" })) as { sessionId: string }
    return out.sessionId
  }

  /** The open sessions. */
  async sessions(): Promise<BrowserSession[]> {
    const out = (await this.backend.call("/v1/sessions")) as { sessions?: BrowserSession[] }
    return out.sessions ?? []
  }

  /** The recent sessions that have ended. */
  async history(): Promise<BrowserHistoryEntry[]> {
    const out = (await this.backend.call("/v1/history")) as { history?: BrowserHistoryEntry[] }
    return out.history ?? []
  }

  /** The binding's limits now. */
  async limits(): Promise<BrowserLimits> {
    return (await this.backend.call("/v1/limits")) as BrowserLimits
  }

  /** The session of that id, or `null` when there is none. */
  async getSession(id: string): Promise<BrowserSession | null> {
    const res = await this.backend.fetch(sessionPath(id))
    if (res.status === 404) {
      const error = await errorFromResponse(res.clone(), `browser ${this.name}`)
      if (error.code !== "binding_not_found") return null
      throw error
    }
    if (!res.ok) throw await errorFromResponse(res, `browser ${this.name}`)
    return (await res.json()) as BrowserSession
  }

  /** Closes the session of that id: `"closing"` or `"closed"`. */
  async closeSession(id: string): Promise<string> {
    const out = (await this.backend.call(sessionPath(id), { method: "DELETE" })) as {
      status: string
    }
    return out.status
  }

  /**
   * The session's Chrome DevTools Protocol WebSocket (`ws://`, or `wss://` for an https bindings
   * URL), for `puppeteer.connect({ browserWSEndpoint })` and Playwright's `connectOverCDP`.
   */
  webSocketUrl(id: string): string {
    return this.backend.url(sessionPath(id)).replace(/^http(s?):\/\//, "ws$1://")
  }

  /**
   * A signed Live View URL of the session (opngw ADR-0130 L2): the console's page that shows it,
   * valid to connect for 5 minutes by default; `interactive` lets its holder drive the page.
   */
  async liveViewUrl(id: string, options: LiveViewOptions = {}): Promise<LiveView> {
    if (options.mode !== undefined && options.mode !== "view" && options.mode !== "interactive") {
      throw new InvalidRequestError("invalid", `browser ${this.name}: mode is view or interactive`)
    }
    const ms = options.expiresInMs
    if (ms !== undefined && (!Number.isInteger(ms) || ms < 1 || ms > 3_600_000)) {
      throw new InvalidRequestError(
        "invalid",
        `browser ${this.name}: expiresInMs must be 1-3600000`,
      )
    }
    return (await this.backend.call(
      `${sessionPath(id)}/live_view?${liveViewQuery(options)}`,
    )) as LiveView
  }

  /**
   * Runs a quick action with Cloudflare's body and returns the raw answer; a failure envelope
   * throws with the first error's code (`"2001"`, …) and the HTTP status.
   */
  async quickAction(action: string, body: QuickActionBody): Promise<QuickActionResponse> {
    const res = await this.backend.fetch(`/quick/${encodeURIComponent(action)}`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify(body),
    })
    const bytes = new Uint8Array(await res.arrayBuffer())
    if (!res.ok) {
      throw (
        quickActionError(this.name, res.status, res.headers, bytes) ??
        (await errorFromResponse(
          new Response(bytes, { status: res.status, headers: res.headers }),
          `browser ${this.name}`,
        ))
      )
    }
    return { status: res.status, headers: res.headers, body: bytes }
  }

  private async result<T>(action: string, body: QuickActionBody): Promise<T> {
    const res = await this.quickAction(action, body)
    const failed = quickActionError(this.name, res.status, res.headers, res.body)
    if (failed) throw failed
    try {
      return (JSON.parse(new TextDecoder().decode(res.body)) as { result: T }).result
    } catch (cause) {
      throw new UnavailableError(
        "unavailable",
        `browser ${this.name}: the answer is not the expected JSON`,
        res.status,
        { cause },
      )
    }
  }

  /** The page's HTML after it loaded. */
  content(body: QuickActionBody): Promise<string> {
    return this.result("content", body)
  }

  /** The page as Markdown. */
  markdown(body: QuickActionBody): Promise<string> {
    return this.result("markdown", body)
  }

  /** The page's links. */
  links(body: QuickActionBody): Promise<string[]> {
    return this.result("links", body)
  }

  /** The elements each of the body's `elements[].selector` matched. */
  scrape(body: QuickActionBody): Promise<ScrapeResult[]> {
    return this.result("scrape", body)
  }

  /** The page's snapshot (its content and a base64 screenshot, or the body's formats). */
  snapshot(body: QuickActionBody): Promise<Record<string, unknown>> {
    return this.result("snapshot", body)
  }

  /** The structured data a model extracted from the page. */
  json(body: QuickActionBody): Promise<Record<string, unknown>> {
    return this.result("json", body)
  }

  /** The page's accessibility tree. */
  accessibilityTree(body: QuickActionBody): Promise<Record<string, unknown>> {
    return this.result("accessibilityTree", body)
  }

  /** The screenshot's bytes (`image/png` or `image/jpeg`). */
  async screenshot(body: QuickActionBody): Promise<Uint8Array> {
    return (await this.quickAction("screenshot", body)).body
  }

  /** The page as a PDF. */
  async pdf(body: QuickActionBody): Promise<Uint8Array> {
    return (await this.quickAction("pdf", body)).body
  }
}

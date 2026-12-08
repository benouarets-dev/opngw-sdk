/**
 * Realtime database changes (opngw ADR-0170): a browser, React Native or Node client of the
 * control plane's realtime listener. It speaks Phoenix channels as `@supabase/realtime-js` does
 * (`vsn` 1.0.0 JSON objects or 2.0.0 JSON arrays), subscribes to `postgres_changes` of tables,
 * receives each change as ADR-0128's {@link DatabaseChange} after the server checked it against
 * the subscriber's row-level security, and resumes from the last cursor after a reconnect.
 *
 * ```ts
 * // The backend mints a changes token for its user (or the browser uses a directory access token).
 * const { token, public_key } = await env.REALTIME.createChangesToken({ claims: { sub: user.id } })
 *
 * // The browser:
 * const client = new RealtimeClient("wss://api.example.com/realtime/v1", public_key, {
 *   getAccessToken: () => fetch("/realtime-token").then((r) => r.text()),
 * })
 * client
 *   .channel("todos", { database: "app" })
 *   .on("postgres_changes", { event: "*", schema: "public", table: "todos" }, (change) => {
 *     console.log(change.type, change.record)
 *   })
 *   .on("system", (notice) => {
 *     if (notice.code === "refetch") reload()
 *   })
 *   .subscribe((status, error) => console.log(status, error?.kind))
 * ```
 *
 * The server's frames and this client's behaviour are pinned by the shared vectors in
 * `testdata/realtime-changes/` (see its README), which every SDK runs.
 */
import { decodeBase64 } from "./base64.js"
import type { DatabaseChange, DatabaseChangeType, DatabaseRow } from "./database-changes.js"
import { OpngwError } from "./errors.js"

/** The Phoenix serializer: 1.0.0 sends JSON objects, 2.0.0 (the default) JSON arrays. */
export type RealtimeVsn = "1.0.0" | "2.0.0"

/** What the client needs of a WebSocket; the global `WebSocket` of browsers, React Native and Node ≥ 22 fits. */
export interface RealtimeSocket {
  send(data: string): void
  close(code?: number, reason?: string): void
  onopen: ((event: unknown) => void) | null
  onmessage: ((event: { data: unknown }) => void) | null
  onclose: ((event: { code: number; reason: string }) => void) | null
  onerror: ((event: unknown) => void) | null
}

/** Timers and clock of the client; tests replace them. */
export interface RealtimeTimers {
  /** Runs `fn` after `delayMs`; `kind` names the timer (`heartbeat`, `reconnect`, `refresh`, `rejoin:<channel>`). Returns a cancel function. */
  set(kind: string, delayMs: number, fn: () => void): () => void
  /** Milliseconds since the Unix epoch. */
  now(): number
}

/** Where a token comes from: a fixed one, or a callback asked before every connect, before `exp` and on `token_expired`. */
export type AccessTokenSource = () => string | null | undefined | Promise<string | null | undefined>

/** Options of a {@link RealtimeClient}. */
export interface RealtimeClientOptions {
  /** A directory access token or a changes token (`RealtimeBinding.createChangesToken`). */
  accessToken?: string
  /** Asked for a token before every connect, 60 s before the token's `exp` and on `token_expired`. */
  getAccessToken?: AccessTokenSource
  /** Default 2.0.0. */
  vsn?: RealtimeVsn
  /** Default 25000. */
  heartbeatIntervalMs?: number
  /** Opens a WebSocket; default `new WebSocket(url)`. */
  webSocket?: (url: string) => RealtimeSocket
  /** Errors of the connection: a close of the socket, a missed heartbeat. Fatal ones (`kicked`, `key_rotated`) end every channel. */
  onError?: (error: RealtimeChangesError) => void
  /** Tests only. */
  timers?: RealtimeTimers
}

/** Options of a {@link RealtimeChannel}. */
export interface RealtimeChannelOptions {
  /** The database resource; needed only when the environment has more than one realtime database. */
  database?: string
  /** A cursor to resume after (a {@link DatabaseChange.cursor} of an earlier session). */
  after?: string
}

/** A `postgres_changes` binding: Supabase's names and filter grammar (`column=op.value`). */
export interface PostgresChangesFilter {
  /** `INSERT`, `UPDATE`, `DELETE` or `*` (default). */
  event?: "INSERT" | "UPDATE" | "DELETE" | "*"
  /** Default `public` (SQLite's `main`). */
  schema?: string
  /** Every realtime table of the database when left out. */
  table?: string
  /** `column=eq.value`, `neq`, `lt`, `lte`, `gt`, `gte`, `in.(a,b)`. */
  filter?: string
}

/** A `system` notice of the server: `subscribed`, `refetch` (`reason`), `token_expired`, `rate_limited` (`dropped`), `checks_behind`, … */
export interface RealtimeSystemNotice {
  status: "ok" | "error"
  extension?: string
  channel?: string
  code: string
  message: string
  reason?: string
  dropped?: number
  [key: string]: unknown
}

/** The state of a subscription, as realtime-js names it. */
export type RealtimeChannelStatus = "SUBSCRIBED" | "CHANNEL_ERROR" | "CLOSED"

/** An error of a realtime connection or channel; `code` is its kind (`kicked`, `unknown_table`, `connection_lost`, …). */
export class RealtimeChangesError extends OpngwError {
  override readonly name = "RealtimeChangesError"
  /** Same as `code`. */
  readonly kind: string
  /** The client will not reconnect (`kicked`, `key_rotated`). */
  readonly fatal: boolean
  /** The WebSocket close code, if a close caused it. */
  readonly closeCode: number | null

  constructor(kind: string, message: string, fatal = false, closeCode: number | null = null) {
    super(kind, message)
    this.kind = kind
    this.fatal = fatal
    this.closeCode = closeCode
  }
}

interface Frame {
  join_ref: string | null
  ref: string | null
  topic: string
  event: string
  payload: unknown
}

const DELAYS = [1000, 2000, 5000, 10000]
const backoff = (tries: number) => DELAYS[Math.min(tries, DELAYS.length - 1)]!
const REFRESH_MARGIN_MS = 60_000
const CLOSE_KINDS: Record<number, string> = {
  4000: "heartbeat_timeout",
  4001: "kicked",
  4003: "key_rotated",
  4008: "slow_consumer",
  4009: "join_timeout",
}
const FATAL = new Set(["kicked", "key_rotated"])
const TRANSIENT_JOIN = new Set(["rate_limited", "unavailable"])
const REJOIN_AFTER_CLOSE = new Set(["identity_changed", "checks_behind", "unavailable"])

const isObject = (value: unknown): value is Record<string, unknown> =>
  typeof value === "object" && value !== null && !Array.isArray(value)

const text = (value: unknown): string => (typeof value === "string" ? value : "")
const ref = (value: unknown): string | null =>
  typeof value === "string" ? value : typeof value === "number" ? String(value) : null
const row = (value: unknown): DatabaseRow | null => (isObject(value) ? value : null)

/** The `exp` (Unix seconds) of a JWT, if it has one. */
function expiry(token: string): number | null {
  const part = token.split(".")[1]
  if (!part) return null
  try {
    const bytes = decodeBase64(part.replace(/-/g, "+").replace(/_/g, "/"))
    const body: unknown = JSON.parse(String.fromCharCode(...bytes))
    return isObject(body) && typeof body.exp === "number" ? body.exp : null
  } catch {
    return null
  }
}

/** The DatabaseChange of a `postgres_changes` frame's `data` (see testdata/realtime-changes/README.md). */
function changeOf(data: Record<string, unknown>, database: string): DatabaseChange {
  const cursor = text(data.cursor)
  const change: DatabaseChange = {
    id: database ? `${database}:${cursor}` : cursor,
    cursor,
    database,
    engine: cursor.includes("-") ? "postgres" : "sqlite",
    type: text(data.type) as DatabaseChangeType,
    schema: text(data.schema),
    table: text(data.table),
    commit_timestamp: text(data.commit_timestamp),
    primary_key: null,
    record: row(data.record),
    old_record: row(data.old_record),
  }
  if (data.too_large === true) change.too_large = true
  return change
}

const defaultTimers: RealtimeTimers = {
  set(_kind, delayMs, fn) {
    const id = setTimeout(fn, delayMs)
    return () => clearTimeout(id)
  },
  now: () => Date.now(),
}

function defaultSocket(url: string): RealtimeSocket {
  const WebSocketClass = (globalThis as { WebSocket?: new (url: string) => unknown }).WebSocket
  if (!WebSocketClass) {
    throw new RealtimeChangesError(
      "unsupported",
      "no global WebSocket: pass options.webSocket (Node < 22: the ws package)",
      true,
    )
  }
  return new WebSocketClass(url) as RealtimeSocket
}

type ChannelState = "idle" | "joining" | "joined" | "errored" | "leaving" | "closed"

interface Binding {
  filter: PostgresChangesFilter
  callback: (change: DatabaseChange) => void
  id: number | null
}

/**
 * A channel: `postgres_changes` bindings on one topic (`realtime:<name>`). Add bindings with
 * {@link on}, then {@link subscribe}.
 */
export class RealtimeChannel {
  readonly topic: string
  /** The last cursor received (or the `after` option); a rejoin resumes after it. */
  cursor: string | null
  /** @internal */ state: ChannelState = "idle"
  /** @internal */ joinRef: string | null = null
  /** @internal */ leaveRef: string | null = null
  /** @internal */ tries = 0
  /** @internal */ lastCode: string | null = null
  /** @internal */ cancelRejoin: (() => void) | null = null
  /** @internal */ readonly bindings: Binding[] = []
  private readonly systemCallbacks: ((notice: RealtimeSystemNotice) => void)[] = []
  private statusCallback:
    ((status: RealtimeChannelStatus, error?: RealtimeChangesError) => void) | null = null

  /** @internal */
  constructor(
    private readonly client: RealtimeClient,
    readonly name: string,
    readonly options: RealtimeChannelOptions,
  ) {
    this.topic = `realtime:${name}`
    this.cursor = options.after ?? null
  }

  /** Calls `callback` with every change of the binding's tables the subscriber may read. */
  on(
    type: "postgres_changes",
    filter: PostgresChangesFilter,
    callback: (change: DatabaseChange) => void,
  ): this
  /** Calls `callback` with every `system` notice of the channel. */
  on(type: "system", callback: (notice: RealtimeSystemNotice) => void): this
  on(
    type: "postgres_changes" | "system",
    filterOrCallback: PostgresChangesFilter | ((notice: RealtimeSystemNotice) => void),
    callback?: (change: DatabaseChange) => void,
  ): this {
    if (type === "system") {
      this.systemCallbacks.push(filterOrCallback as (notice: RealtimeSystemNotice) => void)
    } else {
      if (typeof filterOrCallback === "function" || !callback) {
        throw new TypeError('on("postgres_changes", filter, callback)')
      }
      this.bindings.push({ filter: filterOrCallback, callback, id: null })
    }
    return this
  }

  /** Joins the channel (connecting the client when needed); `callback` gets every status change. */
  subscribe(
    callback?: (status: RealtimeChannelStatus, error?: RealtimeChangesError) => void,
  ): this {
    if (callback) this.statusCallback = callback
    this.client.join(this)
    return this
  }

  /** Leaves the channel: `phx_leave`, then `CLOSED`. */
  unsubscribe(): Promise<void> {
    this.client.leave(this)
    return Promise.resolve()
  }

  /** @internal */
  status(status: RealtimeChannelStatus, error?: RealtimeChangesError): void {
    this.statusCallback?.(status, error)
  }

  /** @internal */
  system(notice: RealtimeSystemNotice): void {
    for (const cb of this.systemCallbacks) cb(notice)
  }

  /** @internal The `phx_join` payload. */
  joinPayload(token: string | null): Record<string, unknown> {
    const config: Record<string, unknown> = {
      postgres_changes: this.bindings.map(({ filter }) => {
        const b: Record<string, string> = {
          event: filter.event ?? "*",
          schema: filter.schema ?? "public",
        }
        if (filter.table !== undefined) b.table = filter.table
        if (filter.filter !== undefined) b.filter = filter.filter
        return b
      }),
    }
    const opngw: Record<string, string> = {}
    if (this.options.database !== undefined) opngw.database = this.options.database
    if (this.cursor !== null) opngw.after = this.cursor
    if (Object.keys(opngw).length > 0) config.opngw = opngw
    const payload: Record<string, unknown> = { config }
    if (token !== null) payload.access_token = token
    return payload
  }
}

/**
 * A connection to the realtime listener of an environment (`wss://<api host>/realtime/v1`) with
 * its public key (`rtpk_…`, from `createChangesToken` or the console). One socket carries every
 * channel; it reconnects with backoff (1, 2, 5, 10 s) and rejoins each channel after its last
 * cursor.
 */
export class RealtimeClient {
  /** The socket URL with `apikey` and `vsn`. */
  readonly endpoint: string
  private readonly vsn: RealtimeVsn
  private readonly heartbeatMs: number
  private readonly timers: RealtimeTimers
  private readonly open: (url: string) => RealtimeSocket
  private token: string | null
  private readonly channels: RealtimeChannel[] = []
  private socket: RealtimeSocket | null = null
  private connected = false
  private connecting = false
  private generation = 0
  private ref = 0
  private tries = 0
  private heartbeatRef: string | null = null
  private cancelHeartbeat: (() => void) | null = null
  private cancelReconnect: (() => void) | null = null
  private cancelRefresh: (() => void) | null = null
  private refreshing = false

  constructor(
    url: string,
    readonly apiKey: string,
    private readonly options: RealtimeClientOptions = {},
  ) {
    this.vsn = options.vsn ?? "2.0.0"
    this.heartbeatMs = options.heartbeatIntervalMs ?? 25_000
    this.timers = options.timers ?? defaultTimers
    this.open = options.webSocket ?? defaultSocket
    this.token = options.accessToken ?? null
    let base = url.replace(/\/+$/, "")
    if (!base.endsWith("/websocket")) base += "/websocket"
    const query = `apikey=${encodeURIComponent(apiKey)}&vsn=${this.vsn}`
    this.endpoint = base + (base.includes("?") ? "&" : "?") + query
  }

  /** A channel `realtime:<name>`; add bindings, then subscribe. */
  channel(name: string, options: RealtimeChannelOptions = {}): RealtimeChannel {
    return new RealtimeChannel(this, name, options)
  }

  /** Replaces the token: sent to every joined channel (`access_token`), used by later joins. */
  setAuth(token: string | null): void {
    if (token === this.token) return
    this.token = token
    if (token === null || !this.connected) return
    for (const c of this.channels) {
      if (c.state === "joined") {
        this.push({
          join_ref: c.joinRef,
          ref: this.nextRef(),
          topic: c.topic,
          event: "access_token",
          payload: { access_token: token },
        })
      }
    }
  }

  /** Closes the socket; every channel ends (`CLOSED`) and nothing reconnects. */
  disconnect(): void {
    this.cancelTimers()
    const socket = this.socket
    this.dropSocket()
    socket?.close(1000, "client disconnect")
    const channels = this.channels.splice(0)
    for (const c of channels) {
      c.cancelRejoin?.()
      c.cancelRejoin = null
      c.state = "closed"
      c.status("CLOSED")
    }
  }

  /** @internal */
  join(channel: RealtimeChannel): void {
    if (!this.channels.includes(channel)) this.channels.push(channel)
    channel.cancelRejoin?.()
    channel.cancelRejoin = null
    channel.state = "joining"
    if (this.connected) this.sendJoin(channel)
    else this.connect()
  }

  /** @internal */
  leave(channel: RealtimeChannel): void {
    channel.cancelRejoin?.()
    channel.cancelRejoin = null
    if (channel.state === "joined" && this.connected) {
      channel.state = "leaving"
      channel.leaveRef = this.nextRef()
      this.push({
        join_ref: channel.joinRef,
        ref: channel.leaveRef,
        topic: channel.topic,
        event: "phx_leave",
        payload: {},
      })
      return
    }
    this.end(channel)
  }

  private end(channel: RealtimeChannel, error?: RealtimeChangesError): void {
    const i = this.channels.indexOf(channel)
    if (i >= 0) this.channels.splice(i, 1)
    channel.state = "closed"
    channel.status("CLOSED", error)
  }

  private nextRef(): string {
    this.ref += 1
    return String(this.ref)
  }

  private push(frame: Frame): void {
    const text =
      this.vsn === "1.0.0"
        ? JSON.stringify(frame)
        : JSON.stringify([frame.join_ref, frame.ref, frame.topic, frame.event, frame.payload])
    this.socket?.send(text)
  }

  private sendJoin(channel: RealtimeChannel): void {
    channel.state = "joining"
    channel.joinRef = this.nextRef()
    this.push({
      join_ref: channel.joinRef,
      ref: channel.joinRef,
      topic: channel.topic,
      event: "phx_join",
      payload: channel.joinPayload(this.token),
    })
  }

  private cancelTimers(): void {
    this.cancelHeartbeat?.()
    this.cancelHeartbeat = null
    this.cancelReconnect?.()
    this.cancelReconnect = null
    this.cancelRefresh?.()
    this.cancelRefresh = null
  }

  private dropSocket(): void {
    this.generation += 1
    const socket = this.socket
    if (socket) {
      socket.onopen = null
      socket.onmessage = null
      socket.onclose = null
      socket.onerror = null
    }
    this.socket = null
    this.connected = false
    this.connecting = false
    this.heartbeatRef = null
    this.cancelHeartbeat?.()
    this.cancelHeartbeat = null
  }

  private live(): boolean {
    return this.channels.some((c) => c.state !== "closed")
  }

  /** Asks getAccessToken; a new token goes to the joined channels when `announce`. */
  private async fetchToken(announce: boolean): Promise<void> {
    const source = this.options.getAccessToken
    if (!source) return
    const token = (await source()) ?? null
    if (announce) this.setAuth(token)
    else this.token = token
    this.scheduleRefresh()
  }

  private scheduleRefresh(): void {
    this.cancelRefresh?.()
    this.cancelRefresh = null
    const exp = this.token === null ? null : expiry(this.token)
    if (exp === null || !this.options.getAccessToken) return
    const delay = Math.max(0, exp * 1000 - REFRESH_MARGIN_MS - this.timers.now())
    this.cancelRefresh = this.timers.set("refresh", delay, () => {
      this.cancelRefresh = null
      void this.refresh()
    })
  }

  private async refresh(): Promise<void> {
    if (this.refreshing) return
    this.refreshing = true
    try {
      await this.fetchToken(true)
    } catch {
      // The next refresh or token_expired asks again.
    } finally {
      this.refreshing = false
    }
  }

  private connect(): void {
    if (this.connecting || this.connected) return
    this.connecting = true
    this.cancelReconnect?.()
    this.cancelReconnect = null
    const generation = ++this.generation
    const start = async () => {
      try {
        await this.fetchToken(false)
      } catch {
        // Connect with what we have; the server refuses what it must.
      }
      if (generation !== this.generation) return
      let socket: RealtimeSocket
      try {
        socket = this.open(this.endpoint)
      } catch (e) {
        if (e instanceof RealtimeChangesError && e.fatal) {
          this.connecting = false
          this.options.onError?.(e)
          return
        }
        this.closed(generation, 1006, "")
        return
      }
      this.socket = socket
      socket.onopen = () => {
        if (generation === this.generation) this.opened()
      }
      socket.onmessage = (event) => {
        if (generation === this.generation && typeof event.data === "string") {
          this.message(event.data)
        }
      }
      socket.onclose = (event) => {
        this.closed(generation, event.code, event.reason)
      }
      socket.onerror = () => {
        // A close follows.
      }
    }
    void start()
  }

  private opened(): void {
    this.connecting = false
    this.connected = true
    this.tries = 0
    this.armHeartbeat()
    for (const c of this.channels) if (c.state === "joining") this.sendJoin(c)
  }

  private armHeartbeat(): void {
    this.cancelHeartbeat?.()
    this.cancelHeartbeat = this.timers.set("heartbeat", this.heartbeatMs, () => {
      this.cancelHeartbeat = null
      this.beat()
    })
  }

  private beat(): void {
    if (!this.connected) return
    if (this.heartbeatRef !== null) {
      this.options.onError?.(
        new RealtimeChangesError("heartbeat_timeout", "no reply to the last heartbeat"),
      )
      const socket = this.socket
      this.dropSocket()
      socket?.close(1000, "heartbeat_timeout")
      this.lost()
      return
    }
    this.heartbeatRef = this.nextRef()
    this.push({
      join_ref: null,
      ref: this.heartbeatRef,
      topic: "phoenix",
      event: "heartbeat",
      payload: {},
    })
    this.armHeartbeat()
  }

  private closed(generation: number, code: number, reason: string): void {
    if (generation !== this.generation) return
    this.dropSocket()
    const kind = CLOSE_KINDS[code] ?? "connection_lost"
    const fatal = FATAL.has(kind)
    const error = new RealtimeChangesError(
      kind,
      reason || `the realtime socket closed (${code})`,
      fatal,
      code,
    )
    this.options.onError?.(error)
    if (fatal) {
      this.cancelTimers()
      for (const c of this.channels.splice(0)) {
        c.cancelRejoin?.()
        c.cancelRejoin = null
        c.state = "closed"
        c.status("CLOSED", error)
      }
      return
    }
    this.lost()
  }

  /** The socket is gone without a fatal reason: rejoin everything on the next one. */
  private lost(): void {
    for (const c of [...this.channels]) {
      if (c.state === "leaving") {
        this.end(c)
        continue
      }
      c.cancelRejoin?.()
      c.cancelRejoin = null
      c.state = "joining"
    }
    if (!this.live()) return
    const delay = backoff(this.tries)
    this.tries += 1
    this.cancelReconnect?.()
    this.cancelReconnect = this.timers.set("reconnect", delay, () => {
      this.cancelReconnect = null
      this.connect()
    })
  }

  private decode(text: string): Frame | null {
    let value: unknown
    try {
      value = JSON.parse(text)
    } catch {
      return null
    }
    let parts: unknown[]
    if (this.vsn === "1.0.0") {
      if (!isObject(value)) return null
      parts = [value.join_ref, value.ref, value.topic, value.event, value.payload]
    } else {
      if (!Array.isArray(value) || value.length !== 5) return null
      parts = value
    }
    const [joinRef, reference, topic, event, payload] = parts
    if (typeof topic !== "string" || typeof event !== "string") return null
    return { join_ref: ref(joinRef), ref: ref(reference), topic, event, payload }
  }

  private message(text: string): void {
    const frame = this.decode(text)
    if (!frame) return
    if (frame.topic === "phoenix") {
      if (frame.event === "phx_reply" && frame.ref === this.heartbeatRef) this.heartbeatRef = null
      return
    }
    const channel = this.channels.find((c) => c.topic === frame.topic)
    if (!channel) return
    if (frame.join_ref !== null && frame.join_ref !== channel.joinRef) return
    const payload = isObject(frame.payload) ? frame.payload : {}
    switch (frame.event) {
      case "phx_reply":
        this.reply(channel, frame.ref, payload)
        return
      case "postgres_changes":
        this.change(channel, payload)
        return
      case "system":
        this.notice(channel, payload)
        return
      case "phx_close":
        this.serverClose(channel)
        return
      default:
        return
    }
  }

  private reply(
    channel: RealtimeChannel,
    reference: string | null,
    payload: Record<string, unknown>,
  ) {
    if (channel.state === "leaving" && reference === channel.leaveRef) {
      this.end(channel)
      return
    }
    if (channel.state !== "joining" || reference !== channel.joinRef) return
    const response = isObject(payload.response) ? payload.response : {}
    if (payload.status === "ok") {
      const echoed = Array.isArray(response.postgres_changes) ? response.postgres_changes : []
      channel.bindings.forEach((b, i) => {
        const e: unknown = echoed[i]
        b.id = isObject(e) && typeof e.id === "number" ? e.id : null
      })
      channel.state = "joined"
      channel.tries = 0
      channel.lastCode = null
      channel.status("SUBSCRIBED")
      return
    }
    const reason = text(response.reason) || "join refused"
    const kind = reason.split(":")[0]!.trim()
    const error = new RealtimeChangesError(kind, reason)
    if (TRANSIENT_JOIN.has(kind)) {
      channel.state = "errored"
      channel.status("CHANNEL_ERROR", error)
      this.scheduleRejoin(channel)
      return
    }
    const i = this.channels.indexOf(channel)
    if (i >= 0) this.channels.splice(i, 1)
    channel.state = "closed"
    channel.status("CHANNEL_ERROR", error)
  }

  private scheduleRejoin(channel: RealtimeChannel): void {
    const delay = backoff(channel.tries)
    channel.tries += 1
    channel.cancelRejoin?.()
    channel.cancelRejoin = this.timers.set(`rejoin:${channel.name}`, delay, () => {
      channel.cancelRejoin = null
      if (channel.state !== "errored") return
      channel.state = "joining"
      if (this.connected) this.sendJoin(channel)
      else this.connect()
    })
  }

  private change(channel: RealtimeChannel, payload: Record<string, unknown>): void {
    if (channel.state !== "joined") return
    const data = isObject(payload.data) ? payload.data : {}
    if (typeof data.cursor === "string") channel.cursor = data.cursor
    const ids = Array.isArray(payload.ids) ? payload.ids : []
    const matched = channel.bindings.filter((b) => b.id !== null && ids.includes(b.id))
    if (matched.length === 0) return
    const change = changeOf(data, channel.options.database ?? "")
    for (const b of matched) b.callback(change)
  }

  private notice(channel: RealtimeChannel, payload: Record<string, unknown>): void {
    const code = text(payload.code)
    channel.lastCode = code || null
    channel.system(payload as RealtimeSystemNotice)
    if (code === "refetch" && payload.reason !== "truncate") channel.cursor = null
    if (code === "token_expired" && this.options.getAccessToken) void this.refresh()
  }

  private serverClose(channel: RealtimeChannel): void {
    if (channel.state === "leaving") {
      this.end(channel)
      return
    }
    const kind = channel.lastCode ?? "closed"
    const error = new RealtimeChangesError(kind, `the server closed ${channel.topic} (${kind})`)
    const rejoin =
      REJOIN_AFTER_CLOSE.has(kind) ||
      (kind === "token_expired" && this.options.getAccessToken !== undefined)
    if (!rejoin) {
      this.end(channel, error)
      return
    }
    channel.state = "errored"
    channel.status("CLOSED", error)
    this.scheduleRejoin(channel)
  }
}

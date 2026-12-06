/**
 * Meetings on opngw like RealtimeKit (opngw ADR-0156): a participant joins with the token the
 * application's backend got from `env.REALTIME.addParticipant(…)`, publishes its microphone,
 * camera and screen through opngw's SFU, receives the other participants' tracks and chats.
 *
 * ```ts
 * import { RealtimeKit } from "@opngw/realtime-kit"
 * const meeting = await RealtimeKit.init({ authToken, baseURI: "https://api.example.com" })
 * meeting.addEventListener("trackAdded", (e) => attach(e.detail.participant, e.detail.track))
 * await meeting.join()
 * await meeting.self.enableAudio()
 * ```
 *
 * Works in browsers and, with `react-native-webrtc`'s `registerGlobals()`, in React Native.
 */

/** A track source. */
export type Source = "mic" | "camera" | "screen"

/** The preset's permissions of the joined participant. */
export interface Permissions {
  can_produce_audio: boolean
  can_produce_video: boolean
  can_produce_screenshare: boolean
  can_send_chat: boolean
  can_kick: boolean
  can_record: boolean
  can_end_meeting: boolean
  waiting_room: string
}

/** A participant of the meeting. */
export interface Participant {
  id: string
  name: string
  preset: string
  /** Received tracks by source. */
  tracks: Map<Source, MediaStreamTrack>
}

/** A chat message. */
export interface ChatMessage {
  from: string
  name: string
  text: string
  at: string
}

/** Options of {@link RealtimeKit.init}. */
export interface KitOptions {
  /** The participant's token. */
  authToken: string
  /** The opngw API's origin, e.g. `https://api.example.com`. */
  baseURI: string
  /** Implementations to use instead of the globals (tests, React Native). */
  WebSocket?: typeof WebSocket
  RTCPeerConnection?: typeof RTCPeerConnection
  /** Captures a device or the screen; default `navigator.mediaDevices`. */
  media?: {
    getUserMedia(c: MediaStreamConstraints): Promise<MediaStream>
    getDisplayMedia?(c: DisplayMediaStreamOptions): Promise<MediaStream>
  }
}

interface Published {
  trackName: string
  participant: string
  kind: string
  source: Source
}

type Message = Record<string, unknown> & { type: string }

/** The URL of the join WebSocket. */
export function joinURL(baseURI: string, token: string): string {
  const url = new URL("/realtime/v1/kit/join", baseURI)
  url.protocol = url.protocol === "http:" ? "ws:" : "wss:"
  url.searchParams.set("token", token)
  return url.toString()
}

/** The joined participant. */
export class Self {
  id = ""
  name = ""
  preset = ""
  permissions: Permissions | undefined
  /** Local tracks by source. */
  readonly tracks = new Map<Source, MediaStreamTrack>()
  private readonly mids = new Map<Source, string>()

  constructor(private readonly meeting: Meeting) {}

  /** Whether the microphone is published. */
  get audioEnabled(): boolean {
    return this.tracks.has("mic")
  }

  /** Whether the camera is published. */
  get videoEnabled(): boolean {
    return this.tracks.has("camera")
  }

  /** Publishes the microphone. */
  async enableAudio(): Promise<void> {
    const stream = await this.meeting.capture({ audio: true })
    await this.publish("mic", stream.getAudioTracks()[0])
  }

  /** Publishes the camera. */
  async enableVideo(): Promise<void> {
    const stream = await this.meeting.capture({ video: true })
    await this.publish("camera", stream.getVideoTracks()[0])
  }

  /** Publishes the screen. */
  async enableScreenShare(): Promise<void> {
    const stream = await this.meeting.captureScreen()
    await this.publish("screen", stream.getVideoTracks()[0])
  }

  /** Stops publishing the microphone. */
  disableAudio(): Promise<void> {
    return this.unpublish("mic")
  }

  /** Stops publishing the camera. */
  disableVideo(): Promise<void> {
    return this.unpublish("camera")
  }

  /** Stops sharing the screen. */
  disableScreenShare(): Promise<void> {
    return this.unpublish("screen")
  }

  /** Publishes a track (any MediaStreamTrack, e.g. from a canvas) under a source. */
  async publish(source: Source, track: MediaStreamTrack | undefined): Promise<void> {
    if (!track) throw new Error(`no ${source} track`)
    const mid = await this.meeting.publishTrack(source, track)
    this.tracks.set(source, track)
    this.mids.set(source, mid)
  }

  private async unpublish(source: Source): Promise<void> {
    const mid = this.mids.get(source)
    if (mid === undefined) return
    this.tracks.get(source)?.stop()
    this.tracks.delete(source)
    this.mids.delete(source)
    await this.meeting.unpublishMid(mid)
  }
}

/** A meeting: join, publish, receive and chat. Events: `joined`, `participantJoined`,
 * `participantLeft`, `trackAdded`, `trackRemoved`, `chat`, `kicked`, `left`, `error`. */
export class Meeting extends EventTarget {
  readonly self: Self
  readonly participants = new Map<string, Participant>()
  readonly chat = {
    messages: [] as ChatMessage[],
    sendTextMessage: (text: string) => this.send({ type: "chat", text }),
  }
  private socket: WebSocket | undefined
  private pc: RTCPeerConnection | undefined
  private queue: Promise<unknown> = Promise.resolve()
  private waiting = new Map<string, (m: Message) => void>()
  /** Received transceivers' mids → track names. */
  private readonly midNames = new Map<string, string>()
  private readonly published = new Map<string, Published>()

  constructor(private readonly options: KitOptions) {
    super()
    this.self = new Self(this)
  }

  private emit(type: string, detail: unknown): void {
    this.dispatchEvent(new CustomEvent(type, { detail }))
  }

  /** Captures a device. */
  capture(constraints: MediaStreamConstraints): Promise<MediaStream> {
    const media = this.options.media ?? globalThis.navigator?.mediaDevices
    if (!media) throw new Error("no media devices")
    return media.getUserMedia(constraints)
  }

  /** Captures the screen. */
  captureScreen(): Promise<MediaStream> {
    const media = this.options.media ?? globalThis.navigator?.mediaDevices
    if (!media?.getDisplayMedia) throw new Error("screen capture is not available")
    return media.getDisplayMedia({ video: true })
  }

  private send(message: Message): void {
    this.socket?.send(JSON.stringify(message))
  }

  /** Sends a message and waits for the answer of the given type (or an error). */
  private request(message: Message, answer: string): Promise<Message> {
    return new Promise((resolve, reject) => {
      this.waiting.set(answer, resolve)
      this.waiting.set("error", (m) => reject(new Error(String(m.message))))
      this.send(message)
    })
  }

  /** One negotiation at a time on the participant's single PeerConnection. */
  private serial<T>(f: () => Promise<T>): Promise<T> {
    const next = this.queue.then(f, f)
    this.queue = next.catch(() => undefined)
    return next
  }

  /** Connects and waits until the meeting is joined. */
  join(): Promise<void> {
    const WS = this.options.WebSocket ?? globalThis.WebSocket
    const socket = new WS(joinURL(this.options.baseURI, this.options.authToken))
    this.socket = socket
    return new Promise((resolve, reject) => {
      socket.onerror = () => reject(new Error("the join WebSocket failed"))
      socket.onclose = () => this.emit("left", undefined)
      socket.onmessage = (e: MessageEvent) => {
        const message = JSON.parse(String(e.data)) as Message
        if (message.type === "joined") {
          this.onJoined(message)
          resolve()
          return
        }
        this.onMessage(message)
      }
    })
  }

  private onJoined(m: Message): void {
    const self = m.self as { id: string; name: string; preset: string; permissions: Permissions }
    Object.assign(this.self, {
      id: self.id,
      name: self.name,
      preset: self.preset,
      permissions: self.permissions,
    })
    const PC = this.options.RTCPeerConnection ?? globalThis.RTCPeerConnection
    this.pc = new PC({
      iceServers: (m.iceServers as RTCIceServer[]) ?? [],
      bundlePolicy: "max-bundle",
    })
    this.pc.ontrack = (e) => this.onTrack(e)
    for (const p of (m.participants as { id: string; name: string; preset: string }[]) ?? []) {
      if (p.id !== self.id) this.participants.set(p.id, { ...p, tracks: new Map() })
    }
    this.emit("joined", { self: this.self })
    for (const t of (m.tracks as Published[]) ?? []) void this.subscribe(t)
  }

  private onMessage(m: Message): void {
    const waiter = this.waiting.get(m.type)
    if (waiter) {
      this.waiting.delete(m.type)
      this.waiting.delete("error")
      waiter(m)
      return
    }
    switch (m.type) {
      case "participant_joined": {
        const p = m.participant as { id: string; name: string; preset: string }
        this.participants.set(p.id, { ...p, tracks: new Map() })
        this.emit("participantJoined", this.participants.get(p.id))
        break
      }
      case "participant_left": {
        const id = String(m.participant)
        const p = this.participants.get(id)
        this.participants.delete(id)
        if (p) this.emit("participantLeft", p)
        break
      }
      case "track_published":
        void this.subscribe(m.track as Published)
        break
      case "track_unpublished": {
        const t = m.track as Published
        this.participants.get(t.participant)?.tracks.delete(t.source)
        this.published.delete(t.trackName)
        this.emit("trackRemoved", t)
        break
      }
      case "chat": {
        const message = m as unknown as ChatMessage
        this.chat.messages.push(message)
        this.emit("chat", message)
        break
      }
      case "kicked":
        this.emit("kicked", undefined)
        break
      case "error":
        this.emit("error", m)
        break
    }
  }

  private onTrack(e: RTCTrackEvent): void {
    const mid = e.transceiver.mid ?? ""
    const name = this.midNames.get(mid)
    const t = name ? this.published.get(name) : undefined
    if (!t) return
    const p = this.participants.get(t.participant)
    p?.tracks.set(t.source, e.track)
    this.emit("trackAdded", { participant: p, source: t.source, track: e.track })
  }

  /** Publishes a local track; answers its mid. */
  publishTrack(source: Source, track: MediaStreamTrack): Promise<string> {
    return this.serial(async () => {
      const pc = this.pc
      if (!pc) throw new Error("join first")
      const transceiver = pc.addTransceiver(track, { direction: "sendonly" })
      await pc.setLocalDescription(await pc.createOffer())
      const mid = transceiver.mid ?? ""
      const answer = await this.request(
        {
          type: "publish",
          sdp: pc.localDescription?.sdp,
          tracks: [{ mid, kind: track.kind, source }],
        },
        "answer",
      )
      await pc.setRemoteDescription({ type: "answer", sdp: String(answer.sdp) })
      return mid
    })
  }

  /** Stops publishing a mid. */
  unpublishMid(mid: string): Promise<void> {
    return this.serial(() => {
      const transceiver = this.pc?.getTransceivers().find((t) => t.mid === mid)
      transceiver?.stop()
      this.send({ type: "unpublish", mids: [mid] })
      return Promise.resolve()
    })
  }

  private subscribe(t: Published): Promise<void> {
    if (t.participant === this.self.id || this.published.has(t.trackName)) return Promise.resolve()
    this.published.set(t.trackName, t)
    return this.serial(async () => {
      const pc = this.pc
      if (!pc) return
      const offer = await this.request(
        { type: "subscribe", tracks: [{ trackName: t.trackName }] },
        "offer",
      )
      for (const r of (offer.tracks as { trackName: string; mid: string }[]) ?? []) {
        this.midNames.set(r.mid, r.trackName)
      }
      await pc.setRemoteDescription({ type: "offer", sdp: String(offer.sdp) })
      await pc.setLocalDescription(await pc.createAnswer())
      this.send({ type: "answer", sdp: pc.localDescription?.sdp })
    }).catch((error: unknown) => {
      this.published.delete(t.trackName)
      this.emit("error", error)
    })
  }

  /** Removes a participant (needs `can_kick`). */
  kick(participantId: string): void {
    this.send({ type: "kick", participant: participantId })
  }

  /** Leaves the meeting. */
  leave(): void {
    this.send({ type: "leave" })
    for (const t of this.self.tracks.values()) t.stop()
    this.pc?.close()
    this.socket?.close()
  }
}

/** Entry point like `@cloudflare/realtimekit`. */
export const RealtimeKit = {
  /** A meeting for the token; call `join()` to enter it. */
  init(options: KitOptions): Promise<Meeting> {
    return Promise.resolve(new Meeting(options))
  },
}

/**
 * Web Components that render a whole meeting from a participant token (opngw ADR-0156 §3):
 *
 * ```html
 * <script type="module" src="https://cdn.example/@opngw/realtime-kit/dist/ui.js"></script>
 * <opngw-meeting token="…" base-uri="https://api.example.com"></opngw-meeting>
 * ```
 *
 * `<opngw-meeting>` joins, shows a tile per participant (`<opngw-participant-tile>`), a control
 * bar (`<opngw-controlbar>`: microphone, camera, screen, leave) and the chat (`<opngw-chat>`).
 * Framework-neutral: usable from React, Vue or plain HTML. Style it through CSS custom
 * properties (`--opngw-bg`, `--opngw-fg`, `--opngw-tile`, `--opngw-accent`).
 */

import {
  type ChatMessage,
  type Meeting,
  type Participant,
  RealtimeKit,
  type Source,
} from "./index.js"

const STYLE = `
:host { display: grid; grid-template-rows: 1fr auto; gap: 8px; height: 100%;
  background: var(--opngw-bg, #0b0b0c); color: var(--opngw-fg, #f4f4f5); font: 14px system-ui, sans-serif; }
.grid { display: grid; gap: 8px; grid-template-columns: repeat(auto-fill, minmax(240px, 1fr)); padding: 8px; overflow: auto; }
.bar { display: flex; gap: 8px; padding: 8px; align-items: center; }
button { background: var(--opngw-tile, #27272a); color: inherit; border: 1px solid #3f3f46; border-radius: 8px; padding: 6px 12px; cursor: pointer; }
button[aria-pressed="true"] { border-color: var(--opngw-accent, #3b82f6); }
.chat { display: flex; gap: 8px; flex: 1; justify-content: flex-end; }
input { background: var(--opngw-tile, #27272a); color: inherit; border: 1px solid #3f3f46; border-radius: 8px; padding: 6px; min-width: 0; }
`

/** One participant: its camera (or screen) and its name; audio plays hidden. */
export class ParticipantTile extends HTMLElement {
  private video = document.createElement("video")
  private audio = document.createElement("audio")
  private label = document.createElement("div")

  constructor() {
    super()
    const root = this.attachShadow({ mode: "open" })
    const style = document.createElement("style")
    style.textContent = `:host { display: block; position: relative; aspect-ratio: 16/9; border-radius: 12px; overflow: hidden;
      background: var(--opngw-tile, #27272a); } video { width: 100%; height: 100%; object-fit: cover; }
      div { position: absolute; left: 8px; bottom: 8px; font-size: 12px; background: #000a; padding: 2px 6px; border-radius: 6px; }`
    this.video.autoplay = true
    this.video.playsInline = true
    this.video.muted = true
    this.audio.autoplay = true
    root.append(style, this.video, this.audio, this.label)
  }

  /** Shows a participant's tracks. */
  show(name: string, tracks: Map<Source, MediaStreamTrack>, local = false): void {
    this.label.textContent = local ? `${name} (you)` : name
    const video = tracks.get("screen") ?? tracks.get("camera")
    this.video.srcObject = video ? new MediaStream([video]) : null
    const audio = tracks.get("mic")
    this.audio.srcObject = audio && !local ? new MediaStream([audio]) : null
  }
}

/** Microphone, camera, screen and leave buttons for a meeting. */
export class ControlBar extends HTMLElement {
  meeting: Meeting | undefined

  connectedCallback(): void {
    this.render()
  }

  render(): void {
    const m = this.meeting
    this.replaceChildren()
    if (!m) return
    const button = (
      label: string,
      pressed: boolean,
      allowed: boolean,
      onClick: () => Promise<void> | void,
    ) => {
      const b = document.createElement("button")
      b.textContent = label
      b.setAttribute("aria-pressed", String(pressed))
      b.disabled = !allowed
      b.onclick = async () => {
        try {
          await onClick()
        } finally {
          this.render()
        }
      }
      this.append(b)
    }
    const p = m.self.permissions
    const has = (s: Source) => m.self.tracks.has(s)
    button("Mic", has("mic"), !!p?.can_produce_audio, () =>
      has("mic") ? m.self.disableAudio() : m.self.enableAudio(),
    )
    button("Camera", has("camera"), !!p?.can_produce_video, () =>
      has("camera") ? m.self.disableVideo() : m.self.enableVideo(),
    )
    button("Screen", has("screen"), !!p?.can_produce_screenshare, () =>
      has("screen") ? m.self.disableScreenShare() : m.self.enableScreenShare(),
    )
    button("Leave", false, true, () => m.leave())
  }
}

/** The meeting's chat: the latest message and a field to send one. */
export class Chat extends HTMLElement {
  meeting: Meeting | undefined
  private last = document.createElement("span")

  connectedCallback(): void {
    const input = document.createElement("input")
    input.placeholder = "Message"
    input.onkeydown = (e) => {
      if (e.key === "Enter" && input.value.trim()) {
        this.meeting?.chat.sendTextMessage(input.value.trim())
        input.value = ""
      }
    }
    this.replaceChildren(this.last, input)
    this.meeting?.addEventListener("chat", (e) => {
      const m = (e as CustomEvent<ChatMessage>).detail
      this.last.textContent = `${m.name}: ${m.text}`
    })
  }
}

/** A whole meeting from `token` and `base-uri`. */
export class MeetingElement extends HTMLElement {
  static observedAttributes = ["token", "base-uri"]
  meeting: Meeting | undefined
  private grid = document.createElement("div")
  private bar = document.createElement("div")
  private tiles = new Map<string, ParticipantTile>()

  connectedCallback(): void {
    const root = this.shadowRoot ?? this.attachShadow({ mode: "open" })
    const style = document.createElement("style")
    style.textContent = STYLE
    this.grid.className = "grid"
    this.bar.className = "bar"
    root.replaceChildren(style, this.grid, this.bar)
    void this.start()
  }

  disconnectedCallback(): void {
    this.meeting?.leave()
  }

  private tile(id: string): ParticipantTile {
    let tile = this.tiles.get(id)
    if (!tile) {
      tile = new ParticipantTile()
      this.tiles.set(id, tile)
      this.grid.append(tile)
    }
    return tile
  }

  private refresh(): void {
    const m = this.meeting
    if (!m) return
    this.tile(m.self.id).show(m.self.name, m.self.tracks, true)
    for (const p of m.participants.values()) this.tile(p.id).show(p.name, p.tracks)
    for (const [id, tile] of this.tiles) {
      if (id !== m.self.id && !m.participants.has(id)) {
        tile.remove()
        this.tiles.delete(id)
      }
    }
  }

  private async start(): Promise<void> {
    const token = this.getAttribute("token")
    const baseURI = this.getAttribute("base-uri") ?? location.origin
    if (!token) return
    const m = await RealtimeKit.init({ authToken: token, baseURI })
    this.meeting = m
    for (const type of ["participantJoined", "participantLeft", "trackAdded", "trackRemoved"]) {
      m.addEventListener(type, () => this.refresh())
    }
    m.addEventListener("left", () => this.dispatchEvent(new CustomEvent("left")))
    await m.join()
    const controls = new ControlBar()
    controls.meeting = m
    controls.addEventListener("click", () => setTimeout(() => this.refresh(), 0))
    const chat = new Chat()
    chat.meeting = m
    chat.className = "chat"
    this.bar.replaceChildren(controls, chat)
    this.refresh()
    this.dispatchEvent(new CustomEvent("joined", { detail: m }))
  }
}

/** The participants of a meeting, for custom layouts. */
export function participantsOf(m: Meeting): Participant[] {
  return [...m.participants.values()]
}

if (typeof customElements !== "undefined") {
  if (!customElements.get("opngw-participant-tile"))
    customElements.define("opngw-participant-tile", ParticipantTile)
  if (!customElements.get("opngw-controlbar")) customElements.define("opngw-controlbar", ControlBar)
  if (!customElements.get("opngw-chat")) customElements.define("opngw-chat", Chat)
  if (!customElements.get("opngw-meeting")) customElements.define("opngw-meeting", MeetingElement)
}

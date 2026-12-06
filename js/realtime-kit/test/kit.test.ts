import { describe, expect, it } from "vitest"

import { joinURL, Meeting } from "../src/index.js"

/** A scripted join WebSocket. */
class FakeSocket {
  static last: FakeSocket | undefined
  sent: Record<string, unknown>[] = []
  onmessage: ((e: { data: string }) => void) | undefined
  onerror: (() => void) | undefined
  onclose: (() => void) | undefined
  constructor(readonly url: string) {
    FakeSocket.last = this
  }
  send(text: string): void {
    this.sent.push(JSON.parse(text) as Record<string, unknown>)
  }
  close(): void {}
  deliver(message: unknown): void {
    this.onmessage?.({ data: JSON.stringify(message) })
  }
}

/** Enough of RTCPeerConnection for signalling. */
class FakePC {
  ontrack: unknown
  localDescription: { sdp: string } | null = null
  transceivers: { mid: string | null; stop(): void }[] = []
  constructor(readonly config: unknown) {}
  addTransceiver() {
    const t = { mid: String(this.transceivers.length), stop() {} }
    this.transceivers.push(t)
    return t
  }
  getTransceivers() {
    return this.transceivers
  }
  createOffer() {
    return Promise.resolve({ type: "offer", sdp: "offer-sdp" })
  }
  createAnswer() {
    return Promise.resolve({ type: "answer", sdp: "answer-sdp" })
  }
  setLocalDescription(d: { sdp: string }) {
    this.localDescription = d
    return Promise.resolve()
  }
  setRemoteDescription() {
    return Promise.resolve()
  }
  close() {}
}

const tick = () => new Promise((r) => setTimeout(r, 0))

describe("realtime kit", () => {
  it("builds the join URL", () => {
    expect(joinURL("https://api.example.com", "t k")).toBe(
      "wss://api.example.com/realtime/v1/kit/join?token=t+k",
    )
    expect(joinURL("http://localhost:8080/x", "t")).toBe(
      "ws://localhost:8080/realtime/v1/kit/join?token=t",
    )
  })

  it("joins, publishes, subscribes and chats over the join socket", async () => {
    const track = { kind: "audio", stop() {} } as unknown as MediaStreamTrack
    const m = new Meeting({
      authToken: "tok",
      baseURI: "https://api.example.com",
      WebSocket: FakeSocket as unknown as typeof WebSocket,
      RTCPeerConnection: FakePC as unknown as typeof RTCPeerConnection,
      media: {
        getUserMedia: () =>
          Promise.resolve({ getAudioTracks: () => [track] } as unknown as MediaStream),
      },
    })
    const joined = m.join()
    const socket = FakeSocket.last!
    socket.deliver({
      type: "joined",
      self: { id: "me", name: "Ada", preset: "host", permissions: { can_produce_audio: true } },
      participants: [
        { id: "me", name: "Ada", preset: "host" },
        { id: "p2", name: "Bob", preset: "p" },
      ],
      tracks: [{ participant: "p2", trackName: "p2:camera", kind: "video", source: "camera" }],
      iceServers: [],
    })
    await joined
    expect([...m.participants.keys()]).toEqual(["p2"])
    await tick()
    expect(socket.sent[0]).toEqual({ type: "subscribe", tracks: [{ trackName: "p2:camera" }] })
    socket.deliver({
      type: "offer",
      sdp: "sfu-offer",
      tracks: [{ trackName: "p2:camera", mid: "0" }],
    })
    await tick()
    await tick()
    expect(socket.sent[1]).toEqual({ type: "answer", sdp: "answer-sdp" })

    const enabling = m.self.enableAudio()
    await tick()
    await tick()
    expect(socket.sent[2]).toMatchObject({
      type: "publish",
      sdp: "offer-sdp",
      tracks: [{ source: "mic", kind: "audio" }],
    })
    socket.deliver({ type: "answer", sdp: "sfu-answer" })
    await enabling
    expect(m.self.audioEnabled).toBe(true)

    const chats: unknown[] = []
    m.addEventListener("chat", (e) => chats.push((e as CustomEvent).detail))
    m.chat.sendTextMessage("hi")
    expect(socket.sent.at(-1)).toEqual({ type: "chat", text: "hi" })
    socket.deliver({ type: "chat", from: "p2", name: "Bob", text: "hello", at: "t" })
    expect(chats).toHaveLength(1)
    socket.deliver({ type: "participant_left", participant: "p2" })
    expect(m.participants.size).toBe(0)
  })
})

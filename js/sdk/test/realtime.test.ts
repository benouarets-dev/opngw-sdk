import { describe, expect, it } from "vitest"

import { createEnv, realtime } from "../src/env.js"
import { BindingNotFoundError, WrongKindError } from "../src/errors.js"

interface Seen {
  path: string
  method: string
  body: Record<string, unknown> | undefined
}

function fake() {
  const seen: Seen[] = []
  const fetch = async (input: string, init?: RequestInit) => {
    const text = init?.body ? await new Response(init.body).text() : ""
    const path = new URL(input).pathname
    seen.push({
      path,
      method: init?.method ?? "GET",
      body: text ? (JSON.parse(text) as Record<string, unknown>) : undefined,
    })
    if (path.endsWith("/turn/ice-servers"))
      return Response.json({ iceServers: [{ urls: ["stun:turn.example:3478"] }] })
    if (path.endsWith("/participants"))
      return Response.json({ id: "p1", meeting_id: "m1", token: "tok" }, { status: 201 })
    return Response.json({ ok: true, path })
  }
  const env = createEnv({
    url: "http://proxy",
    vars: { OPNGW_BINDINGS: JSON.stringify({ rtc: { kind: "realtime" }, db: { kind: "sqlite" } }) },
    fetch,
  })
  return { seen, env, rtc: realtime("rtc", env) }
}

describe("realtime binding", () => {
  it("calls TURN, the SFU and meetings below /v1/realtime/{name}", async () => {
    const { seen, rtc } = fake()
    const { iceServers } = await rtc.generateIceServers({ ttl: 60 })
    expect(iceServers[0]!.urls[0]).toBe("stun:turn.example:3478")
    await rtc.newSession()
    await rtc.newTracks("s/1", { tracks: [] })
    await rtc.renegotiate("s1", { type: "answer", sdp: "v=0" })
    await rtc.closeTracks("s1", { tracks: [{ mid: "0" }] })
    await rtc.newDataChannels("s1", {
      dataChannels: [{ location: "local", dataChannelName: "chat" }],
    })
    await rtc.updateTracks("s1", { tracks: [] })
    await rtc.getSession("s1")
    await rtc.createMeeting({ title: "Standup" })
    await rtc.getMeeting("m1")
    const p = await rtc.addParticipant("m1", { name: "Ada", customParticipantId: "u1" })
    expect(p.token).toBe("tok")
    await rtc.refreshParticipantToken("m1", "p1")
    expect(seen.map((s) => `${s.method} ${s.path}`)).toEqual([
      "POST /v1/realtime/rtc/turn/ice-servers",
      "POST /v1/realtime/rtc/sfu/sessions/new",
      "POST /v1/realtime/rtc/sfu/sessions/s%2F1/tracks/new",
      "PUT /v1/realtime/rtc/sfu/sessions/s1/renegotiate",
      "PUT /v1/realtime/rtc/sfu/sessions/s1/tracks/close",
      "POST /v1/realtime/rtc/sfu/sessions/s1/datachannels/new",
      "PUT /v1/realtime/rtc/sfu/sessions/s1/tracks/update",
      "GET /v1/realtime/rtc/sfu/sessions/s1",
      "POST /v1/realtime/rtc/meetings",
      "GET /v1/realtime/rtc/meetings/m1",
      "POST /v1/realtime/rtc/meetings/m1/participants",
      "POST /v1/realtime/rtc/meetings/m1/participants/p1/token",
    ])
    expect(seen[0]!.body).toEqual({ ttl: 60 })
    expect(seen[3]!.body).toEqual({ sessionDescription: { type: "answer", sdp: "v=0" } })
    expect(seen[10]!.body).toEqual({
      name: "Ada",
      preset_name: "group_call_participant",
      custom_participant_id: "u1",
    })
  })

  it("refuses missing and other bindings", () => {
    const { env } = fake()
    expect(() => realtime("nope", env)).toThrow(BindingNotFoundError)
    expect(() => realtime("db", env)).toThrow(WrongKindError)
  })
})

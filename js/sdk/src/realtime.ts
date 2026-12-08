/**
 * Realtime (opngw ADR-0154–0156): the `realtime` binding gives an environment TURN credentials
 * like Cloudflare's TURN service, calls of Cloudflare's Realtime SFU API and meetings like
 * RealtimeKit, all for the environment's own TURN key and SFU app, which opngw creates on first
 * use. The runner's bindings proxy forwards the calls below `/v1/realtime/{name}/` with the
 * environment's realtime token; components never hold a TURN key or an app secret.
 *
 * ```ts
 * const { iceServers } = await env.REALTIME.generateIceServers({ ttl: 3600 })
 * const meeting = await env.REALTIME.createMeeting({ title: "Standup" })
 * const { token } = await env.REALTIME.addParticipant(meeting.id, {
 *   name: "Ada", presetName: "group_call_host", customParticipantId: "user-1",
 * })
 * const { token, public_key } = await env.REALTIME.createChangesToken({ claims: { sub: "u1" } })
 * ```
 */

/** One entry of `iceServers`, as `RTCIceServer`. */
export interface IceServer {
  urls: string[]
  username?: string
  credential?: string
}

/** A session description as WebRTC and Cloudflare's SFU API carry it. */
export interface SessionDescription {
  type: "offer" | "answer"
  sdp: string
}

/** A meeting (RealtimeKit's shape). */
export interface Meeting {
  id: string
  app_id: string
  title: string
  status: "ACTIVE" | "INACTIVE"
  record_on_start: boolean
  created_at: string
  updated_at: string
}

/** A participant with its join token. */
export interface ParticipantWithToken {
  id: string
  meeting_id: string
  name: string
  picture: string | null
  preset_name: string
  custom_participant_id: string
  created_at: string
  token: string
}

/** A new participant. */
export interface ParticipantInput {
  name: string
  /** A preset of the app; default `group_call_participant`. */
  presetName?: string
  customParticipantId: string
  picture?: string
}

/** A changes token for a browser subscriber of realtime database changes (opngw ADR-0170). */
export interface ChangesToken {
  /** HS256 JWT (`aud: "realtime-changes"`) the browser passes as `accessToken`. */
  token: string
  /** RFC 3339 time it expires. */
  expires_at: string
  /** The environment's realtime public key (`rtpk_…`), the `apiKey` of `RealtimeClient`. */
  public_key: string
}

/** How the binding reaches opngw. */
export interface RealtimeBackend {
  /** One call below the binding: method, path and JSON body; the answer's JSON. */
  call(method: "GET" | "POST" | "PUT", path: string, body?: unknown): Promise<unknown>
}

const seg = (s: string) => encodeURIComponent(s)

/** The `realtime` binding. */
export class RealtimeBinding {
  readonly kind = "realtime" as const

  constructor(
    readonly name: string,
    private readonly backend: RealtimeBackend,
  ) {}

  /** Short-lived TURN credentials (`ttl` in seconds, 1–172800, default 86400). */
  async generateIceServers(options: { ttl?: number } = {}): Promise<{ iceServers: IceServer[] }> {
    return (await this.backend.call("POST", "turn/ice-servers", options)) as {
      iceServers: IceServer[]
    }
  }

  /** Cloudflare's `sessions/new`; answers `{sessionId, sessionDescription?}`. */
  async newSession(
    body: { sessionDescription?: SessionDescription } = {},
  ): Promise<Record<string, unknown>> {
    return (await this.backend.call("POST", "sfu/sessions/new", body)) as Record<string, unknown>
  }

  /** Cloudflare's `tracks/new` (local tracks with an offer, remote tracks by session and name). */
  async newTracks(
    sessionId: string,
    body: Record<string, unknown>,
  ): Promise<Record<string, unknown>> {
    return (await this.backend.call(
      "POST",
      `sfu/sessions/${seg(sessionId)}/tracks/new`,
      body,
    )) as Record<string, unknown>
  }

  /** Cloudflare's `renegotiate`: the client's answer (or offer). */
  async renegotiate(
    sessionId: string,
    sessionDescription: SessionDescription,
  ): Promise<Record<string, unknown>> {
    return (await this.backend.call("PUT", `sfu/sessions/${seg(sessionId)}/renegotiate`, {
      sessionDescription,
    })) as Record<string, unknown>
  }

  /** Cloudflare's `tracks/close`. */
  async closeTracks(
    sessionId: string,
    body: Record<string, unknown>,
  ): Promise<Record<string, unknown>> {
    return (await this.backend.call(
      "PUT",
      `sfu/sessions/${seg(sessionId)}/tracks/close`,
      body,
    )) as Record<string, unknown>
  }

  /**
   * Cloudflare's `datachannels/new`: publish a channel (`{location: "local", dataChannelName}`) or
   * subscribe to another session's (`{location: "remote", sessionId, dataChannelName}`); open each
   * with `negotiated: true` and the `id` of the answer.
   */
  async newDataChannels(
    sessionId: string,
    body: Record<string, unknown>,
  ): Promise<Record<string, unknown>> {
    return (await this.backend.call(
      "POST",
      `sfu/sessions/${seg(sessionId)}/datachannels/new`,
      body,
    )) as Record<string, unknown>
  }

  /** `tracks/update`: the preferred simulcast layer of pulled tracks. */
  async updateTracks(
    sessionId: string,
    body: Record<string, unknown>,
  ): Promise<Record<string, unknown>> {
    return (await this.backend.call(
      "PUT",
      `sfu/sessions/${seg(sessionId)}/tracks/update`,
      body,
    )) as Record<string, unknown>
  }

  /** Cloudflare's `GET sessions/{id}`: the session's tracks. */
  async getSession(sessionId: string): Promise<Record<string, unknown>> {
    return (await this.backend.call("GET", `sfu/sessions/${seg(sessionId)}`)) as Record<
      string,
      unknown
    >
  }

  /**
   * A changes token (opngw ADR-0170 §1) for `claims` (what the subscriber's row-level security
   * checks run with: `sub`, `role`, `scopes`, …), valid `ttl` seconds (10–3600, default 600),
   * and the public key a `RealtimeClient` connects with. Revoked for every holder by
   * `POST …/realtime/changes/tokens/revoke`.
   */
  async createChangesToken(options: {
    claims: Record<string, unknown>
    ttl?: number
  }): Promise<ChangesToken> {
    const body: Record<string, unknown> = { claims: options.claims }
    if (options.ttl !== undefined) body.ttl = options.ttl
    return (await this.backend.call("POST", "changes/tokens", body)) as ChangesToken
  }

  /** A new meeting. */
  async createMeeting(options: { title?: string; recordOnStart?: boolean } = {}): Promise<Meeting> {
    return (await this.backend.call("POST", "meetings", {
      title: options.title,
      record_on_start: options.recordOnStart,
    })) as Meeting
  }

  /** A meeting by id. */
  async getMeeting(id: string): Promise<Meeting> {
    return (await this.backend.call("GET", `meetings/${seg(id)}`)) as Meeting
  }

  /** Adds a participant; its `token` joins the meeting from a client kit. */
  async addParticipant(meetingId: string, p: ParticipantInput): Promise<ParticipantWithToken> {
    return (await this.backend.call("POST", `meetings/${seg(meetingId)}/participants`, {
      name: p.name,
      preset_name: p.presetName ?? "group_call_participant",
      custom_participant_id: p.customParticipantId,
      picture: p.picture,
    })) as ParticipantWithToken
  }

  /** A new token for a participant; older ones stop working. */
  async refreshParticipantToken(
    meetingId: string,
    participantId: string,
  ): Promise<ParticipantWithToken> {
    return (await this.backend.call(
      "POST",
      `meetings/${seg(meetingId)}/participants/${seg(participantId)}/token`,
    )) as ParticipantWithToken
  }
}

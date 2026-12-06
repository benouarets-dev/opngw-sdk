/**
 * Meetings on opngw in React Native and Expo (opngw ADR-0156 §3): the realtime kit over
 * `react-native-webrtc`, a hook that follows a meeting and views for participants.
 *
 * ```ts
 * import { useMeeting, ParticipantView } from "@opngw/realtime-kit-react-native"
 * const { meeting, participants, joined } = useMeeting({ authToken, baseURI })
 * // after joined: meeting.self.enableAudio(); participants.map((p) => ParticipantView({ participant: p }))
 * ```
 */

import { Meeting, type Participant, type Source } from "@opngw/realtime-kit"
import { createElement, type ReactElement, useMemo, useSyncExternalStore } from "react"
import { Text, View } from "react-native"
import { mediaDevices, RTCView, registerGlobals } from "react-native-webrtc"

export { Meeting, RealtimeKit, type Participant, type Source } from "@opngw/realtime-kit"

let registered = false

/** A meeting over react-native-webrtc (the globals are registered once). */
export function createMeeting(options: { authToken: string; baseURI: string }): Meeting {
  if (!registered) {
    registerGlobals()
    registered = true
  }
  return new Meeting({ ...options, media: mediaDevices })
}

interface Snapshot {
  joined: boolean
  participants: Participant[]
  version: number
}

/** Follows a meeting: joins on first use and re-renders on every change. */
export function useMeeting(options: {
  authToken: string
  baseURI: string
}): Snapshot & { meeting: Meeting } {
  const store = useMemo(() => {
    const meeting = createMeeting(options)
    let snapshot: Snapshot = { joined: false, participants: [], version: 0 }
    const listeners = new Set<() => void>()
    const update = (joined = snapshot.joined) => {
      snapshot = {
        joined,
        participants: [...meeting.participants.values()],
        version: snapshot.version + 1,
      }
      for (const l of listeners) l()
    }
    for (const type of ["participantJoined", "participantLeft", "trackAdded", "trackRemoved"]) {
      meeting.addEventListener(type, () => update())
    }
    void meeting.join().then(() => update(true))
    return {
      meeting,
      subscribe: (l: () => void) => {
        listeners.add(l)
        return () => listeners.delete(l)
      },
      get: () => snapshot,
    }
  }, [options.authToken, options.baseURI])
  const snapshot = useSyncExternalStore(store.subscribe, store.get)
  return { ...snapshot, meeting: store.meeting }
}

/** A participant's video (screen before camera) and name. */
export function ParticipantView(props: {
  participant: Participant
  source?: Source
}): ReactElement {
  const track =
    props.participant.tracks.get(props.source ?? "screen") ?? props.participant.tracks.get("camera")
  const stream = track ? new MediaStream([track]) : undefined
  const url = (stream as unknown as { toURL?: () => string } | undefined)?.toURL?.()
  return createElement(
    View,
    {
      style: {
        aspectRatio: 16 / 9,
        borderRadius: 12,
        overflow: "hidden",
        backgroundColor: "#27272a",
      },
    },
    url ? createElement(RTCView, { streamURL: url, objectFit: "cover", style: { flex: 1 } }) : null,
    createElement(
      Text,
      { style: { position: "absolute", left: 8, bottom: 8, color: "#fff" } },
      props.participant.name,
    ),
  )
}

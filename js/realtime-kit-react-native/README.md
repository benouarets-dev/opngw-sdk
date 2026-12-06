# @opngw/realtime-kit-react-native

Meetings on [opngw](https://opngw.com) in React Native and Expo (opngw ADR-0156): the realtime kit
over `react-native-webrtc` (add it to the app; with Expo a development build), a hook and a
participant view.

```ts
import { useMeeting, ParticipantView } from "@opngw/realtime-kit-react-native"

const { meeting, participants, joined } = useMeeting({ authToken: token, baseURI })
```

License: AGPL-3.0-only.

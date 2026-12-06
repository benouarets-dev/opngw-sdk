# @opngw/realtime-kit

Meetings on [opngw](https://opngw.com) like Cloudflare RealtimeKit (opngw ADR-0156). Your backend
creates a meeting and a participant with the `realtime` binding of `@opngw/sdk` and hands the
participant's token to the client:

```ts
import { RealtimeKit } from "@opngw/realtime-kit"

const meeting = await RealtimeKit.init({ authToken: token, baseURI: "https://api.example.com" })
meeting.addEventListener("trackAdded", (e) => show(e.detail.participant, e.detail.track))
await meeting.join()
await meeting.self.enableAudio()
await meeting.self.enableVideo()
```

Or render a whole meeting with the Web Components:

```html
<script type="module">
  import "@opngw/realtime-kit/ui"
</script>
<opngw-meeting token="…" base-uri="https://api.example.com"></opngw-meeting>
```

License: AGPL-3.0-only.

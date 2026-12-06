package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.opngw.sdk.FakeProxy.Answer;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Realtime (kind realtime, opngw ADR-0156 §4): calls below /v1/realtime/{name}/. */
class RealtimeTest {
  static final String BINDINGS =
      "{\"rtc\": {\"kind\": \"realtime\"}, \"cache\": {\"kind\": \"sqlite\"}}";

  @Test
  void callsBelowTheBinding() throws IOException {
    try (FakeProxy proxy = new FakeProxy();
        Env env = proxy.env(BINDINGS)) {
      proxy.on("*", "/v1/realtime/rtc/", Answer.json("{\"ok\": true, \"token\": \"tok\"}"));
      assertThrows(WrongKindException.class, () -> env.realtime("cache"));
      RealtimeBinding rtc = env.realtime("rtc");
      rtc.generateIceServers(60);
      rtc.newSession(null);
      rtc.newTracks("s1", Map.of("tracks", List.of()));
      rtc.renegotiate("s1", "answer", "v=0");
      rtc.closeTracks("s1", Map.of());
      rtc.newDataChannels("s1", Map.of());
      rtc.updateTracks("s1", Map.of());
      rtc.getSession("s1");
      rtc.createMeeting("Standup");
      rtc.getMeeting("m1");
      assertEquals("tok", rtc.addParticipant("m1", "Ada", "u1", null).getString("token"));
      rtc.refreshParticipantToken("m1", "p1");
      List<String> calls = proxy.requests.stream().map(r -> r.method() + " " + r.path()).toList();
      assertEquals(
          List.of(
              "POST /v1/realtime/rtc/turn/ice-servers",
              "POST /v1/realtime/rtc/sfu/sessions/new",
              "POST /v1/realtime/rtc/sfu/sessions/s1/tracks/new",
              "PUT /v1/realtime/rtc/sfu/sessions/s1/renegotiate",
              "PUT /v1/realtime/rtc/sfu/sessions/s1/tracks/close",
              "POST /v1/realtime/rtc/sfu/sessions/s1/datachannels/new",
              "PUT /v1/realtime/rtc/sfu/sessions/s1/tracks/update",
              "GET /v1/realtime/rtc/sfu/sessions/s1",
              "POST /v1/realtime/rtc/meetings",
              "GET /v1/realtime/rtc/meetings/m1",
              "POST /v1/realtime/rtc/meetings/m1/participants",
              "POST /v1/realtime/rtc/meetings/m1/participants/p1/token"),
          calls);
    }
  }
}

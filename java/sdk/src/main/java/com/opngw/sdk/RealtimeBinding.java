package com.opngw.sdk;

import com.opngw.sdk.internal.Call;
import com.opngw.sdk.internal.Transport;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonValue;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A realtime binding (opngw ADR-0154–0156): TURN credentials like Cloudflare's TURN service, calls
 * of Cloudflare's Realtime SFU API and meetings like RealtimeKit, for the environment's own TURN
 * key and SFU app, which opngw creates on first use. Safe for concurrent use.
 *
 * <pre>{@code
 * RealtimeBinding rtc = env.realtime("rtc");
 * JsonObject ice = rtc.generateIceServers(3600);
 * JsonObject meeting = rtc.createMeeting("Standup");
 * String token = rtc.addParticipant(meeting.getString("id"), "Ada", "user-1", null).getString("token");
 * }</pre>
 */
public final class RealtimeBinding {
  private final Env env;
  private final String name;
  private final BindingConfig config;

  RealtimeBinding(Env env, String name, BindingConfig config) {
    this.env = env;
    this.name = name;
    this.config = config;
  }

  /** The binding's name. */
  public String name() {
    return name;
  }

  /**
   * One call below the binding.
   *
   * @return the answer's JSON object
   */
  public JsonObject call(String method, String path, Map<String, ?> body) {
    String url =
        env.baseUrl(name, config.url()) + "/v1/realtime/" + Transport.segment(name) + "/" + path;
    Call call = new Call(method, url).binding(name);
    if (body != null) {
      call.json(Json.from(body));
    }
    JsonValue answer = env.transport().sendJson(call);
    return answer instanceof JsonObject o ? o : JsonObject.EMPTY;
  }

  private static String seg(String value) {
    return Transport.segment(value);
  }

  /**
   * Short-lived TURN credentials {@code {"iceServers": [...]}}; {@code ttl} 1–172800, 0: default.
   */
  public JsonObject generateIceServers(int ttl) {
    Map<String, Object> body = new LinkedHashMap<>();
    if (ttl > 0) {
      body.put("ttl", ttl);
    }
    return call("POST", "turn/ice-servers", body);
  }

  /** Cloudflare's {@code sessions/new}. */
  public JsonObject newSession(Map<String, ?> body) {
    return call("POST", "sfu/sessions/new", body == null ? Map.of() : body);
  }

  /** Cloudflare's {@code tracks/new}. */
  public JsonObject newTracks(String sessionId, Map<String, ?> body) {
    return call("POST", "sfu/sessions/" + seg(sessionId) + "/tracks/new", body);
  }

  /** Cloudflare's {@code renegotiate} with the client's answer (or offer). */
  public JsonObject renegotiate(String sessionId, String type, String sdp) {
    return call(
        "PUT",
        "sfu/sessions/" + seg(sessionId) + "/renegotiate",
        Map.of("sessionDescription", Map.of("type", type, "sdp", sdp)));
  }

  /** Cloudflare's {@code tracks/close}. */
  public JsonObject closeTracks(String sessionId, Map<String, ?> body) {
    return call("PUT", "sfu/sessions/" + seg(sessionId) + "/tracks/close", body);
  }

  /**
   * Cloudflare's {@code datachannels/new}: publish ({@code location: "local"}) or subscribe ({@code
   * location: "remote"}, {@code sessionId}); clients open each with {@code negotiated} and the
   * answer's {@code id}.
   */
  public JsonObject newDataChannels(String sessionId, Map<String, ?> body) {
    return call("POST", "sfu/sessions/" + seg(sessionId) + "/datachannels/new", body);
  }

  /** The preferred simulcast layer of pulled tracks. */
  public JsonObject updateTracks(String sessionId, Map<String, ?> body) {
    return call("PUT", "sfu/sessions/" + seg(sessionId) + "/tracks/update", body);
  }

  /** Cloudflare's {@code GET sessions/{id}}. */
  public JsonObject getSession(String sessionId) {
    return call("GET", "sfu/sessions/" + seg(sessionId), null);
  }

  /** A new meeting. */
  public JsonObject createMeeting(String title) {
    return call("POST", "meetings", Map.of("title", title == null ? "" : title));
  }

  /** A meeting by id. */
  public JsonObject getMeeting(String meetingId) {
    return call("GET", "meetings/" + seg(meetingId), null);
  }

  /**
   * Adds a participant (preset {@code group_call_participant} when {@code presetName} is null); the
   * answer's {@code token} joins the meeting from a client kit.
   */
  public JsonObject addParticipant(
      String meetingId, String participantName, String customParticipantId, String presetName) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("name", participantName);
    body.put("custom_participant_id", customParticipantId);
    body.put("preset_name", presetName == null ? "group_call_participant" : presetName);
    return call("POST", "meetings/" + seg(meetingId) + "/participants", body);
  }

  /** A new token for a participant; older ones stop working. */
  public JsonObject refreshParticipantToken(String meetingId, String participantId) {
    return call(
        "POST",
        "meetings/" + seg(meetingId) + "/participants/" + seg(participantId) + "/token",
        null);
  }
}

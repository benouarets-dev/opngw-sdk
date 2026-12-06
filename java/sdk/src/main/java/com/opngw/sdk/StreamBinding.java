package com.opngw.sdk;

import com.opngw.sdk.internal.Call;
import com.opngw.sdk.internal.Errors;
import com.opngw.sdk.internal.Response;
import com.opngw.sdk.internal.Transport;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNull;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A stream binding (kind {@code stream}) like Cloudflare's Workers stream binding (opngw ADR-0131
 * §7): {@link #upload}, {@link #createDirectUpload}, {@link #clip}, {@link #videos()}, {@link
 * #video(String)} and {@link #watermarks()}. opngw's control plane hosts the videos; the runner's
 * bindings proxy forwards the calls below {@code /v1/stream/{name}/} with the environment's token.
 *
 * <pre>{@code
 * StreamBinding stream = env.stream("STREAM");
 * StreamVideo video = stream.upload("https://example.com/talk.mp4");
 * String token = stream.video(video.id()).generateToken();
 * }</pre>
 *
 * <p>Failures throw Cloudflare's stream errors ({@link StreamBadRequestException}, {@link
 * StreamNotFoundException}, …, all {@link StreamException}). Safe for concurrent use.
 */
public final class StreamBinding {
  /** Cloudflare's number of a request refused before a call. */
  static final int BAD_REQUEST = 10006;

  private static final int MAX_ERROR_BODY = 64 << 10;

  private final Env env;
  private final String name;
  private final BindingConfig config;
  private final StreamVideos videos;
  private final StreamWatermarks watermarks;

  StreamBinding(Env env, String name, BindingConfig config) {
    this.env = env;
    this.name = name;
    this.config = config;
    this.videos = new StreamVideos(this);
    this.watermarks = new StreamWatermarks(this);
  }

  /** The binding's name. */
  public String name() {
    return name;
  }

  /** The environment's videos. */
  public StreamVideos videos() {
    return videos;
  }

  /** The watermark profiles. */
  public StreamWatermarks watermarks() {
    return watermarks;
  }

  /** One video (no call yet). */
  public StreamVideoHandle video(String id) {
    return new StreamVideoHandle(this, Objects.requireNonNull(id));
  }

  /** Copies a video from a URL. */
  public StreamVideo upload(String url) {
    return upload(url, StreamVideoParams.defaults());
  }

  /** Copies a video from a URL with these settings. */
  public StreamVideo upload(String url, StreamVideoParams params) {
    JsonObject.Builder body = params(params, false);
    body.put("url", Objects.requireNonNull(url));
    return video(call("POST", "upload", body.build()));
  }

  /**
   * A one-time upload URL for a client.
   *
   * @throws StreamBadRequestException without {@code maxDurationSeconds}, before a call
   */
  public StreamDirectUpload createDirectUpload(StreamVideoParams params) {
    if (params == null || params.maxDurationSeconds() == null) {
      throw refused("maxDurationSeconds is required");
    }
    return convert(
        call("POST", "direct_upload", params(params, true).build()), StreamDirectUpload.class);
  }

  /** A new video from part of another (opngw's addition; Cloudflare's REST API has it). */
  public StreamVideo clip(String id, double startTimeSeconds, double endTimeSeconds) {
    return clip(id, startTimeSeconds, endTimeSeconds, StreamVideoParams.defaults());
  }

  /** A new video from part of another, with the new video's settings. */
  public StreamVideo clip(
      String id, double startTimeSeconds, double endTimeSeconds, StreamVideoParams params) {
    JsonObject.Builder body = params(params, false);
    body.put("id", Objects.requireNonNull(id));
    body.put("startTimeSeconds", JsonNumber.of(startTimeSeconds));
    body.put("endTimeSeconds", JsonNumber.of(endTimeSeconds));
    return video(call("POST", "clip", body.build()));
  }

  // --- internals shared by the scoped classes ---------------------------------------------------

  StreamBadRequestException refused(String message) {
    return new StreamBadRequestException("stream_bad_request", BAD_REQUEST, message, 400, name);
  }

  /** The JSON members of a video's settings (direct uploads send {@code watermark: {id}}). */
  static JsonObject.Builder params(StreamVideoParams params, boolean direct) {
    JsonObject.Builder out = JsonObject.builder();
    if (params == null) {
      return out;
    }
    JsonValue all = Json.from(params);
    for (Map.Entry<String, JsonValue> e : ((JsonObject) all).members().entrySet()) {
      if (e.getValue() instanceof JsonNull) {
        continue;
      }
      if (direct && e.getKey().equals("watermarkId")) {
        out.put("watermark", JsonObject.builder().put("id", e.getValue()).build());
      } else {
        out.put(e.getKey(), e.getValue());
      }
    }
    return out;
  }

  StreamVideo video(JsonValue value) {
    return convert(value, StreamVideo.class);
  }

  <T> T convert(JsonValue value, Class<T> type) {
    try {
      return Json.to(value, type);
    } catch (JsonException e) {
      throw Errors.unexpected(name, 200, "the answer is not the expected JSON: " + e.getMessage());
    }
  }

  <T> List<T> list(JsonValue value, Class<T> type) {
    if (!(value instanceof JsonArray a)) {
      throw Errors.unexpected(name, 200, "the answer is not a JSON array");
    }
    List<T> out = new ArrayList<>(a.size());
    for (JsonValue v : a.elements()) {
      out.add(convert(v, type));
    }
    return List.copyOf(out);
  }

  /** A JSON call; {@code body} null sends none. */
  JsonValue call(String method, String path, JsonValue body) {
    Response response =
        body == null
            ? send(method, path, null, null)
            : send(method, path, "application/json", Json.writeBytes(body));
    return Transport.json(response, name);
  }

  /** {@code method /v1/stream/{name}/{path}}: the successful answer, else its stream error. */
  Response send(String method, String path, String contentType, byte[] body) {
    String url =
        env.baseUrl(name, config.url()) + "/v1/stream/" + Transport.segment(name) + "/" + path;
    Call call = new Call(method, url).binding(name);
    if (body != null) {
      call.header("Content-Type", contentType).body(body);
    }
    Response response = env.transport().send(call);
    if (response.status() >= 200 && response.status() <= 299) {
      return response;
    }
    throw error(response);
  }

  private StreamException error(Response response) {
    String code = "";
    String message = "";
    int number = response.status();
    try {
      if (Json.parse(response.readUpTo(MAX_ERROR_BODY)) instanceof JsonObject o
          && o.getObject("error") != null) {
        JsonObject e = o.getObject("error");
        if (e.get("code") instanceof JsonString s) {
          code = s.value();
        }
        if (e.get("message") instanceof JsonString s) {
          message = s.value();
        }
        if (e.get("status") instanceof JsonNumber n && n.isInteger()) {
          number = n.intValue();
        }
      }
    } catch (JsonException | OpngwException e) {
      // not the JSON envelope: the header names the code
    }
    if (code.isEmpty()) {
      String header = response.header(Transport.ERROR_HEADER);
      code = header == null ? "" : header;
    }
    if (message.isEmpty()) {
      message = Errors.statusText(response.status());
    }
    return StreamException.of(code, message, number, response.status(), name);
  }

  /** A query string of the non-null parameters. */
  static String query(Map<String, String> params) {
    StringBuilder out = new StringBuilder();
    for (Map.Entry<String, String> e : params.entrySet()) {
      if (e.getValue() == null) {
        continue;
      }
      out.append(out.isEmpty() ? '?' : '&');
      out.append(Transport.segment(e.getKey())).append('=').append(Transport.segment(e.getValue()));
    }
    return out.toString();
  }

  static Map<String, String> map() {
    return new LinkedHashMap<>();
  }

  @Override
  public String toString() {
    return "StreamBinding(" + name + ")";
  }
}

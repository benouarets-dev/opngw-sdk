package com.opngw.sdk;

import com.opngw.sdk.internal.Transport;
import com.opngw.sdk.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** A video's captions ({@code video(id).captions}): WebVTT per language. */
public final class StreamScopedCaptions {
  private final StreamBinding stream;
  private final String path;

  StreamScopedCaptions(StreamBinding stream, String video) {
    this.stream = stream;
    this.path = video + "/captions";
  }

  private String language(String language) {
    return path + "/" + Transport.segment(Objects.requireNonNull(language));
  }

  /** Uploads a WebVTT caption for a language. */
  public StreamCaption upload(String language, String vtt) {
    return upload(language, vtt.getBytes(StandardCharsets.UTF_8));
  }

  /** Uploads a WebVTT caption (its bytes) for a language. */
  public StreamCaption upload(String language, byte[] vtt) {
    var response = stream.send("PUT", language(language), "text/vtt", Objects.requireNonNull(vtt));
    return stream.convert(Transport.json(response, stream.name()), StreamCaption.class);
  }

  /**
   * Generated captions need AI models opngw does not run.
   *
   * @throws StreamBadRequestException always (the control plane's answer)
   */
  public StreamCaption generate(String language) {
    return stream.convert(
        stream.call("POST", language(language) + "/generate", JsonObject.EMPTY),
        StreamCaption.class);
  }

  /** Every caption of the video. */
  public List<StreamCaption> list() {
    return stream.list(stream.call("GET", path, null), StreamCaption.class);
  }

  /** The caption of one language, as a list of none or one. */
  public List<StreamCaption> list(String language) {
    Map<String, String> q = StreamBinding.map();
    q.put("language", Objects.requireNonNull(language));
    return stream.list(
        stream.call("GET", path + StreamBinding.query(q), null), StreamCaption.class);
  }

  /** The caption's WebVTT text. */
  public String get(String language) {
    byte[] data = stream.send("GET", language(language) + "/vtt", null, null).readAll();
    return new String(data, StandardCharsets.UTF_8);
  }

  /** Deletes the caption of a language. */
  public void delete(String language) {
    stream.call("DELETE", language(language), null);
  }
}

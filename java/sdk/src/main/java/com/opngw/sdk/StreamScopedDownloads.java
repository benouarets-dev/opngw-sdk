package com.opngw.sdk;

import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonValue;

/** A video's downloads ({@code video(id).downloads}); only {@code default}, the MP4, exists. */
public final class StreamScopedDownloads {
  private final StreamBinding stream;
  private final String path;

  StreamScopedDownloads(StreamBinding stream, String video) {
    this.stream = stream;
    this.path = video + "/downloads";
  }

  /** Starts the default (MP4) download. */
  public StreamDownloads generate() {
    return generate("default");
  }

  /**
   * Starts a download.
   *
   * @throws StreamBadRequestException for a type other than {@code default}, before a call
   */
  public StreamDownloads generate(String downloadType) {
    check(downloadType);
    return parse(stream.call("POST", path, JsonObject.builder().put("type", "default").build()));
  }

  /** The video's downloads. */
  public StreamDownloads get() {
    return parse(stream.call("GET", path, null));
  }

  /** Removes the default download. */
  public void delete() {
    delete("default");
  }

  /**
   * Removes a download.
   *
   * @throws StreamBadRequestException for a type other than {@code default}, before a call
   */
  public void delete(String downloadType) {
    check(downloadType);
    stream.call("DELETE", path, null);
  }

  private void check(String type) {
    if (!"default".equals(type)) {
      throw stream.refused("only the default (MP4) download exists");
    }
  }

  private StreamDownloads parse(JsonValue answer) {
    if (!(answer instanceof JsonObject o)) {
      return new StreamDownloads(null, null);
    }
    return new StreamDownloads(
        o.get("default") instanceof JsonObject d
            ? stream.convert(d, StreamDownloads.Download.class)
            : null,
        o.get("audio") instanceof JsonObject a
            ? stream.convert(a, StreamDownloads.Download.class)
            : null);
  }
}

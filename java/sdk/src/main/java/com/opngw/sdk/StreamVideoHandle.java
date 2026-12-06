package com.opngw.sdk;

import com.opngw.sdk.internal.Transport;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonValue;

/** One video of a stream binding ({@code video(id)} in Cloudflare's binding). */
public final class StreamVideoHandle {
  private final StreamBinding stream;
  private final String id;
  private final StreamScopedDownloads downloads;
  private final StreamScopedCaptions captions;

  StreamVideoHandle(StreamBinding stream, String id) {
    this.stream = stream;
    this.id = id;
    this.downloads = new StreamScopedDownloads(stream, path());
    this.captions = new StreamScopedCaptions(stream, path());
  }

  private String path() {
    return "videos/" + Transport.segment(id);
  }

  /** The video's id. */
  public String id() {
    return id;
  }

  /** The video's downloads. */
  public StreamScopedDownloads downloads() {
    return downloads;
  }

  /** The video's captions. */
  public StreamScopedCaptions captions() {
    return captions;
  }

  /**
   * The video.
   *
   * @throws StreamNotFoundException when there is none
   */
  public StreamVideo details() {
    return stream.video(stream.call("GET", path(), null));
  }

  /** Changes the video's settings. */
  public StreamVideo update(StreamVideoParams params) {
    return stream.video(stream.call("POST", path(), StreamBinding.params(params, false).build()));
  }

  /** Deletes the video. */
  public void delete() {
    stream.call("DELETE", path(), null);
  }

  /** A signed playback token with opngw's key and default lifetime. */
  public String generateToken() {
    return generateToken(StreamTokenOptions.defaults());
  }

  /** A signed playback token; times are sent as RFC 3339. */
  public String generateToken(StreamTokenOptions options) {
    JsonObject.Builder body = JsonObject.builder();
    if (options != null) {
      if (options.signingKeyId() != null) {
        body.put(
            "signingKey",
            JsonObject.builder()
                .put("id", options.signingKeyId())
                .putIfNotNull("pem", options.signingKeyPem())
                .build());
      }
      if (options.expiresAt() != null) {
        body.put("expiresAt", options.expiresAt().toString());
      }
      if (options.notBefore() != null) {
        body.put("notBefore", options.notBefore().toString());
      }
      if (options.downloadable() != null) {
        body.put("downloadable", options.downloadable());
      }
      body.putIfNotNull("accessRules", options.accessRules());
      body.putIfNotNull("flags", options.flags());
    }
    JsonValue answer = stream.call("POST", path() + "/token", body.build());
    String token = answer instanceof JsonObject o ? o.getString("token") : null;
    if (token == null) {
      throw com.opngw.sdk.internal.Errors.unexpected(stream.name(), 200, "the answer has no token");
    }
    return token;
  }

  @Override
  public String toString() {
    return "StreamVideoHandle(" + id + ")";
  }
}

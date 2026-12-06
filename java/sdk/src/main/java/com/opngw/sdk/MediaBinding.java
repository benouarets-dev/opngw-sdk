package com.opngw.sdk;

import com.opngw.sdk.internal.Call;
import com.opngw.sdk.internal.Response;
import com.opngw.sdk.internal.Transport;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonObject;
import java.io.InputStream;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A media binding (kind {@code media}) like Cloudflare's Workers media binding (opngw ADR-0131 §7):
 * {@code input(video).transform(…).output(…)}. opngw's control plane runs the job in its
 * transcoder; the runner's bindings proxy forwards {@code POST /v1/media/{name}/transform}.
 *
 * <pre>{@code
 * MediaResult frame = env.media("MEDIA").input(video)
 *     .transform(MediaTransform.defaults().withWidth(640).withFit("cover"))
 *     .output(MediaOutput.of("frame").withTime("5s").withFormat("jpg"));
 * }</pre>
 *
 * <p>Refusals throw {@link MediaException} with Cloudflare's numeric code; options Cloudflare
 * refuses (9401) and inputs over 100 MB (9402) are refused before a call. Safe for concurrent use.
 */
public final class MediaBinding {
  private static final Pattern MEDIA_CODE = Pattern.compile("media_(\\d{1,9})");

  private final Env env;
  private final String name;
  private final BindingConfig config;

  MediaBinding(Env env, String name, BindingConfig config) {
    this.env = env;
    this.name = name;
    this.config = config;
  }

  /** The binding's name. */
  public String name() {
    return name;
  }

  /** Starts a transformation of a video (or audio) input. */
  public MediaTransformer input(byte[] media) {
    return new MediaTransformer(this, Objects.requireNonNull(media), null);
  }

  /**
   * Starts a transformation of an input read from a stream (closed afterwards) when it is output.
   */
  public MediaTransformer input(InputStream media) {
    return new MediaTransformer(this, null, Objects.requireNonNull(media));
  }

  MediaResult transform(JsonObject options, byte[] input) {
    Multipart form =
        new Multipart()
            .file("options", "application/json", Json.writeBytes(options))
            .file("input", "application/octet-stream", input);
    String url =
        env.baseUrl(name, config.url()) + "/v1/media/" + Transport.segment(name) + "/transform";
    Call call =
        new Call("POST", url)
            .binding(name)
            .header("Content-Type", form.contentType())
            .body(form.bytes());
    Response response = env.transport().send(call);
    if (response.status() < 200 || response.status() > 299) {
      OpngwException error = Transport.error(response, call);
      Matcher m = MEDIA_CODE.matcher(error.code());
      if (m.matches()) {
        throw new MediaException(
            Integer.parseInt(m.group(1)), error.message(), error.status(), name);
      }
      throw error;
    }
    String type = response.header("content-type");
    byte[] data = response.readAll();
    return new MediaResult(
        data, type == null || type.isEmpty() ? "application/octet-stream" : type);
  }

  @Override
  public String toString() {
    return "MediaBinding(" + name + ")";
  }
}

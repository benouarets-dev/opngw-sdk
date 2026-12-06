package com.opngw.sdk;

/**
 * What a media transformation makes ({@code output} in Cloudflare's binding); null members are not
 * sent. Start from {@link #defaults()} (a video) or {@link #of(String)}.
 *
 * @param mode {@code video} (the default), {@code frame}, {@code spritesheet} or {@code audio}
 * @param time where to start, like {@code 5s} or {@code 2m}
 * @param duration how long, like {@code 5s}
 * @param imageCount the frames of a spritesheet (1–100)
 * @param format {@code jpg} or {@code png} for frames, {@code m4a} for audio
 * @param audio whether a video keeps its audio
 */
public record MediaOutput(
    String mode, String time, String duration, Integer imageCount, String format, Boolean audio) {

  /** A video, Cloudflare's default. */
  public static MediaOutput defaults() {
    return new MediaOutput(null, null, null, null, null, null);
  }

  /** An output of this mode. */
  public static MediaOutput of(String mode) {
    return new MediaOutput(mode, null, null, null, null, null);
  }

  /** With this start. */
  public MediaOutput withTime(String v) {
    return new MediaOutput(mode, v, duration, imageCount, format, audio);
  }

  /** With this duration. */
  public MediaOutput withDuration(String v) {
    return new MediaOutput(mode, time, v, imageCount, format, audio);
  }

  /** With this number of frames. */
  public MediaOutput withImageCount(int v) {
    return new MediaOutput(mode, time, duration, v, format, audio);
  }

  /** With this format. */
  public MediaOutput withFormat(String v) {
    return new MediaOutput(mode, time, duration, imageCount, v, audio);
  }

  /** With the audio kept or not. */
  public MediaOutput withAudio(boolean v) {
    return new MediaOutput(mode, time, duration, imageCount, format, v);
  }
}

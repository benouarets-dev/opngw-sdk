package com.opngw.sdk;

/**
 * An error of the image engine, like Cloudflare's {@code ImagesError} (opngw ADR-0131 §2). {@link
 * #imagesCode()} is Cloudflare's number (9401 bad options, 9412 not an image, 9413 too large, 9432
 * not supported, 9520 input format, …), {@link #code()} the RPC's {@code images_<number>}, and
 * {@link #getMessage()} reads {@code IMAGES_TRANSFORM_ERROR <number>: <message>}.
 */
public class ImagesException extends OpngwException {
  private static final long serialVersionUID = 1L;

  private final int imagesCode;

  /**
   * An error.
   *
   * @param imagesCode Cloudflare's number
   * @param message what happened
   * @param status the HTTP status, 0 for refusals before a call
   * @param binding the binding's name, {@code null} for none
   */
  public ImagesException(int imagesCode, String message, int status, String binding) {
    super("images_" + imagesCode, message, status, binding);
    this.imagesCode = imagesCode;
  }

  /** Cloudflare's number (9401, 9412, 9413, 9432, …). */
  public int imagesCode() {
    return imagesCode;
  }

  /** {@code IMAGES_TRANSFORM_ERROR <number>: <message>}, as Cloudflare's. */
  @Override
  public String getMessage() {
    return "IMAGES_TRANSFORM_ERROR " + imagesCode + ": " + message();
  }
}

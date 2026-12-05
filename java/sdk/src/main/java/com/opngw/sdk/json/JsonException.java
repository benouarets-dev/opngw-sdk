package com.opngw.sdk.json;

/** JSON text that does not parse, or a value that is not of the type asked for. */
public class JsonException extends IllegalArgumentException {
  private static final long serialVersionUID = 1L;

  /** An exception with this message. */
  public JsonException(String message) {
    super(message);
  }

  /** An exception with this message and cause. */
  public JsonException(String message, Throwable cause) {
    super(message, cause);
  }

  static JsonException expected(String what, JsonValue got) {
    String kind =
        switch (got) {
          case JsonNull n -> "null";
          case JsonBoolean b -> "a boolean";
          case JsonNumber n -> "a number";
          case JsonString s -> "a string";
          case JsonArray a -> "an array";
          case JsonObject o -> "an object";
        };
    return new JsonException("expected " + what + ", got " + kind);
  }
}

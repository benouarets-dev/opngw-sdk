package com.opngw.sdk.json;

import java.util.Map;

/** Writes compact JSON; non-ASCII stays as is, control characters and lone surrogates escape. */
final class JsonWriter {
  private static final char[] HEX = "0123456789abcdef".toCharArray();

  private JsonWriter() {}

  static void write(StringBuilder out, JsonValue value) {
    switch (value) {
      case JsonNull n -> out.append("null");
      case JsonBoolean b -> out.append(b.value() ? "true" : "false");
      case JsonNumber n -> out.append(n.text());
      case JsonString s -> string(out, s.value());
      case JsonArray a -> {
        out.append('[');
        boolean first = true;
        for (JsonValue v : a.elements()) {
          if (!first) {
            out.append(',');
          }
          first = false;
          write(out, v);
        }
        out.append(']');
      }
      case JsonObject o -> {
        out.append('{');
        boolean first = true;
        for (Map.Entry<String, JsonValue> e : o.members().entrySet()) {
          if (!first) {
            out.append(',');
          }
          first = false;
          string(out, e.getKey());
          out.append(':');
          write(out, e.getValue());
        }
        out.append('}');
      }
    }
  }

  static void string(StringBuilder out, String s) {
    out.append('"');
    int n = s.length();
    for (int i = 0; i < n; i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        case '\b' -> out.append("\\b");
        case '\f' -> out.append("\\f");
        default -> {
          if (c < 0x20) {
            escape(out, c);
          } else if (Character.isHighSurrogate(c)
              && i + 1 < n
              && Character.isLowSurrogate(s.charAt(i + 1))) {
            out.append(c).append(s.charAt(++i));
          } else if (Character.isSurrogate(c)) {
            escape(out, c); // a lone surrogate has no UTF-8 form
          } else {
            out.append(c);
          }
        }
      }
    }
    out.append('"');
  }

  private static void escape(StringBuilder out, char c) {
    out.append("\\u")
        .append(HEX[(c >> 12) & 15])
        .append(HEX[(c >> 8) & 15])
        .append(HEX[(c >> 4) & 15])
        .append(HEX[c & 15]);
  }
}

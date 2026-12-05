package com.opngw.sdk.json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A recursive-descent parser of RFC 8259 JSON text; numbers keep their text. */
final class JsonParser {
  private final String s;
  private int i;
  private int depth;

  JsonParser(String text) {
    this.s = text;
  }

  JsonValue parseDocument() {
    skipSpace();
    JsonValue value = value();
    skipSpace();
    if (i != s.length()) {
      throw fail("unexpected text after the value");
    }
    return value;
  }

  private JsonValue value() {
    if (i >= s.length()) {
      throw fail("unexpected end of the text");
    }
    char c = s.charAt(i);
    return switch (c) {
      case '{' -> object();
      case '[' -> array();
      case '"' -> new JsonString(string());
      case 't' -> literal("true", JsonBoolean.TRUE);
      case 'f' -> literal("false", JsonBoolean.FALSE);
      case 'n' -> literal("null", JsonNull.INSTANCE);
      default -> {
        if (c == '-' || (c >= '0' && c <= '9')) {
          yield number();
        }
        throw fail("unexpected character '" + c + "'");
      }
    };
  }

  private JsonValue literal(String word, JsonValue value) {
    if (!s.startsWith(word, i)) {
      throw fail("unexpected text");
    }
    i += word.length();
    return value;
  }

  private JsonValue number() {
    int start = i;
    while (i < s.length()) {
      char c = s.charAt(i);
      if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
        i++;
      } else {
        break;
      }
    }
    String text = s.substring(start, i);
    if (!JsonNumber.valid(text)) {
      i = start;
      throw fail("not a valid number: " + text);
    }
    return new JsonNumber(text);
  }

  private String string() {
    i++; // the opening quote
    StringBuilder out = null;
    int run = i;
    while (true) {
      if (i >= s.length()) {
        throw fail("unterminated string");
      }
      char c = s.charAt(i);
      if (c == '"') {
        String tail = s.substring(run, i);
        i++;
        return out == null ? tail : out.append(tail).toString();
      }
      if (c < 0x20) {
        throw fail("control character in a string");
      }
      if (c != '\\') {
        i++;
        continue;
      }
      if (out == null) {
        out = new StringBuilder();
      }
      out.append(s, run, i);
      i++;
      if (i >= s.length()) {
        throw fail("unterminated string");
      }
      char e = s.charAt(i++);
      switch (e) {
        case '"' -> out.append('"');
        case '\\' -> out.append('\\');
        case '/' -> out.append('/');
        case 'b' -> out.append('\b');
        case 'f' -> out.append('\f');
        case 'n' -> out.append('\n');
        case 'r' -> out.append('\r');
        case 't' -> out.append('\t');
        case 'u' -> {
          if (i + 4 > s.length()) {
            throw fail("incomplete \\u escape");
          }
          int code = 0;
          for (int k = 0; k < 4; k++) {
            int d = Character.digit(s.charAt(i + k), 16);
            if (d < 0) {
              throw fail("invalid \\u escape");
            }
            code = code * 16 + d;
          }
          i += 4;
          out.append((char) code);
        }
        default -> {
          i--;
          throw fail("invalid escape \\" + e);
        }
      }
      run = i;
    }
  }

  private JsonValue array() {
    enter();
    i++;
    List<JsonValue> elements = new ArrayList<>();
    skipSpace();
    if (peek(']')) {
      i++;
      depth--;
      return new JsonArray(elements);
    }
    while (true) {
      skipSpace();
      elements.add(value());
      skipSpace();
      if (peek(',')) {
        i++;
      } else if (peek(']')) {
        i++;
        depth--;
        return new JsonArray(elements);
      } else {
        throw fail("expected ',' or ']'");
      }
    }
  }

  private JsonValue object() {
    enter();
    i++;
    Map<String, JsonValue> members = new LinkedHashMap<>();
    skipSpace();
    if (peek('}')) {
      i++;
      depth--;
      return new JsonObject(members);
    }
    while (true) {
      skipSpace();
      if (!peek('"')) {
        throw fail("expected a member name");
      }
      String key = string();
      skipSpace();
      if (!peek(':')) {
        throw fail("expected ':'");
      }
      i++;
      skipSpace();
      members.put(key, value()); // a later member of the same name wins
      skipSpace();
      if (peek(',')) {
        i++;
      } else if (peek('}')) {
        i++;
        depth--;
        return new JsonObject(members);
      } else {
        throw fail("expected ',' or '}'");
      }
    }
  }

  private void enter() {
    if (++depth > Json.MAX_DEPTH) {
      throw fail("nested deeper than " + Json.MAX_DEPTH);
    }
  }

  private boolean peek(char c) {
    return i < s.length() && s.charAt(i) == c;
  }

  private void skipSpace() {
    while (i < s.length()) {
      char c = s.charAt(i);
      if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
        i++;
      } else {
        return;
      }
    }
  }

  private JsonException fail(String message) {
    return new JsonException("invalid JSON at offset " + i + ": " + message);
  }
}

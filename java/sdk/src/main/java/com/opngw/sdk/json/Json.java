package com.opngw.sdk.json;

import java.lang.reflect.Type;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * The SDK's own small JSON reader and writer (RFC 8259), so the SDK needs no JSON library and
 * clashes with none of an application's.
 *
 * <p>{@link #parse(String)} builds a tree of {@link JsonValue}s whose numbers keep their exact
 * text; {@link #write(JsonValue)} writes compact JSON (non-ASCII as is); {@link #from(Object)} and
 * {@link #to(JsonValue, Class)} convert between trees and Java values: strings, numbers, booleans,
 * {@code null}, lists, sets, arrays, maps with string keys, {@code Optional}, enums (by name),
 * {@code java.time} values and {@code UUID} (as their ISO text), and records (by their components'
 * names).
 */
public final class Json {
  /** Nesting deeper than this is refused (parsing and converting). */
  public static final int MAX_DEPTH = 512;

  private Json() {}

  /**
   * Parses JSON text.
   *
   * @throws JsonException when the text is not exactly one JSON value
   */
  public static JsonValue parse(String text) {
    return new JsonParser(text).parseDocument();
  }

  /**
   * Parses JSON text in UTF-8.
   *
   * @throws JsonException when the bytes are not UTF-8 or not exactly one JSON value
   */
  public static JsonValue parse(byte[] utf8) {
    String text;
    try {
      text =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(utf8))
              .toString();
    } catch (CharacterCodingException e) {
      throw new JsonException("the JSON text is not UTF-8", e);
    }
    return parse(text);
  }

  /** The compact JSON text of {@code value}. */
  public static String write(JsonValue value) {
    StringBuilder out = new StringBuilder();
    JsonWriter.write(out, value);
    return out.toString();
  }

  /** The compact JSON text of {@code value} in UTF-8. */
  public static byte[] writeBytes(JsonValue value) {
    return write(value).getBytes(StandardCharsets.UTF_8);
  }

  /**
   * The JSON tree of a Java value (see the class description for the types).
   *
   * @throws JsonException for a value without a JSON form (NaN, bytes, other objects)
   */
  public static JsonValue from(Object value) {
    return JsonMapper.from(value, 0);
  }

  /**
   * Converts a tree to {@code type}: a {@link JsonValue} type, {@code Object} (see {@link
   * #toJava(JsonValue)}), or one of the types in the class description.
   *
   * @throws JsonException when the tree does not fit the type
   */
  public static <T> T to(JsonValue value, Class<T> type) {
    @SuppressWarnings("unchecked")
    T out = (T) JsonMapper.to(value, type, "$", 0);
    return out;
  }

  /**
   * Converts a tree to a generic {@code type} such as {@code List<Order>} (from a field's or a
   * {@code TypeToken}'s {@code getGenericType()}).
   *
   * @throws JsonException when the tree does not fit the type
   */
  public static Object to(JsonValue value, Type type) {
    return JsonMapper.to(value, type, "$", 0);
  }

  /**
   * The tree as plain Java values: {@code null}, {@code Boolean}, {@code String}, {@code Long}
   * (integers within 64 bits), {@code BigInteger} (larger integers), {@code Double} (numbers with a
   * fraction or an exponent), {@code List} and {@code Map} (in the members' order).
   */
  public static Object toJava(JsonValue value) {
    return JsonMapper.toJava(value);
  }
}

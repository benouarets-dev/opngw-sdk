package com.opngw.sdk.json;

import java.math.BigDecimal;
import java.math.BigInteger;

/**
 * A JSON number with its exact text, so integers beyond 2^53 and decimals keep every digit. Read it
 * as {@code long}, {@code BigInteger}, {@code BigDecimal} or {@code double}. Two numbers are equal
 * when their texts are ({@code 1} and {@code 1.0} are not).
 *
 * @param text the number in JSON's grammar ({@code -12}, {@code 3.0}, {@code 1e-5}, …)
 */
public record JsonNumber(String text) implements JsonValue {
  /** Digits a number's exponent may move the point by before it counts as too large. */
  private static final int MAX_SCALE = 10_000;

  /**
   * Checks the text.
   *
   * @throws JsonException when it is not a JSON number
   */
  public JsonNumber {
    if (text == null || !valid(text)) {
      throw new JsonException("not a JSON number: " + text);
    }
  }

  /** The number {@code value}. */
  public static JsonNumber of(long value) {
    return new JsonNumber(Long.toString(value));
  }

  /** The number {@code value}, exactly. */
  public static JsonNumber of(BigInteger value) {
    return new JsonNumber(value.toString());
  }

  /** The number {@code value}, exactly. */
  public static JsonNumber of(BigDecimal value) {
    return new JsonNumber(value.toString());
  }

  /**
   * The number {@code value}; always with a fraction or an exponent ({@code 3.0}), so SQLite keeps
   * it a REAL.
   *
   * @throws JsonException for NaN and the infinities, which JSON cannot carry
   */
  public static JsonNumber of(double value) {
    if (Double.isNaN(value) || Double.isInfinite(value)) {
      throw new JsonException("JSON has no " + value);
    }
    return new JsonNumber(Double.toString(value));
  }

  /**
   * The number {@code value}, written as the float's shortest text ({@code 0.1}, not the double
   * nearest to it).
   *
   * @throws JsonException for NaN and the infinities
   */
  public static JsonNumber of(float value) {
    if (Float.isNaN(value) || Float.isInfinite(value)) {
      throw new JsonException("JSON has no " + value);
    }
    return new JsonNumber(Float.toString(value));
  }

  /** Whether the text is an integer: no fraction and no exponent ({@code 3}, not {@code 3.0}). */
  public boolean isInteger() {
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '.' || c == 'e' || c == 'E') {
        return false;
      }
    }
    return true;
  }

  /**
   * The number as {@code long}.
   *
   * @throws JsonException when it is no whole number or does not fit in 64 bits
   */
  public long longValue() {
    if (isInteger()) {
      try {
        return Long.parseLong(text);
      } catch (NumberFormatException e) {
        throw new JsonException("not an integer within 64 bits: " + text);
      }
    }
    try {
      return bounded().longValueExact();
    } catch (ArithmeticException e) {
      throw new JsonException("not an integer within 64 bits: " + text);
    }
  }

  /**
   * The number as {@code int}.
   *
   * @throws JsonException when it is no whole number or does not fit in 32 bits
   */
  public int intValue() {
    long value = longValue();
    if (value != (int) value) {
      throw new JsonException("not an integer within 32 bits: " + text);
    }
    return (int) value;
  }

  /** The nearest {@code double} (an infinity beyond its range). */
  public double doubleValue() {
    return Double.parseDouble(text);
  }

  /** The number exactly. */
  public BigDecimal bigDecimalValue() {
    return new BigDecimal(text);
  }

  /**
   * The number as an exact integer.
   *
   * @throws JsonException when it has a fraction
   */
  public BigInteger bigIntegerValue() {
    if (isInteger()) {
      return new BigInteger(text);
    }
    try {
      return bounded().toBigIntegerExact();
    } catch (ArithmeticException e) {
      throw new JsonException("not an integer: " + text);
    }
  }

  private BigDecimal bounded() {
    BigDecimal value = new BigDecimal(text);
    if (value.signum() != 0 && Math.abs((long) value.scale()) > MAX_SCALE) {
      throw new JsonException("number out of range: " + text);
    }
    return value;
  }

  @Override
  public String toString() {
    return text;
  }

  /** RFC 8259: {@code -? (0 | [1-9][0-9]*) (. [0-9]+)? ([eE] [+-]? [0-9]+)?}. */
  static boolean valid(String s) {
    int i = 0;
    int n = s.length();
    if (i < n && s.charAt(i) == '-') {
      i++;
    }
    if (i >= n) {
      return false;
    }
    if (s.charAt(i) == '0') {
      i++;
    } else if (digit(s.charAt(i))) {
      while (i < n && digit(s.charAt(i))) {
        i++;
      }
    } else {
      return false;
    }
    if (i < n && s.charAt(i) == '.') {
      i++;
      int start = i;
      while (i < n && digit(s.charAt(i))) {
        i++;
      }
      if (i == start) {
        return false;
      }
    }
    if (i < n && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
      i++;
      if (i < n && (s.charAt(i) == '+' || s.charAt(i) == '-')) {
        i++;
      }
      int start = i;
      while (i < n && digit(s.charAt(i))) {
        i++;
      }
      if (i == start) {
        return false;
      }
    }
    return i == n;
  }

  private static boolean digit(char c) {
    return c >= '0' && c <= '9';
  }
}

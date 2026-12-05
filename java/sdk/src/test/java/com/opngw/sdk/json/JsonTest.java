package com.opngw.sdk.json;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class JsonTest {
  @Test
  void parsesEveryKindOfValue() {
    JsonValue v =
        Json.parse(
            " {\"a\": [1, -2.5e3, true, false, null, \"x\"], \"b\": {}, \"c\": [], \"d\": 0} ");
    JsonObject o = (JsonObject) v;
    assertEquals(List.of("a", "b", "c", "d"), List.copyOf(o.members().keySet()));
    List<JsonValue> a = v.get("a").asArray();
    assertEquals(1L, a.get(0).asLong());
    assertEquals(-2500.0, a.get(1).asDouble());
    assertEquals("-2.5e3", ((JsonNumber) a.get(1)).text());
    assertTrue(a.get(2).asBoolean());
    assertFalse(a.get(3).asBoolean());
    assertTrue(a.get(4).isNull());
    assertEquals("x", a.get(5).asString());
    assertEquals(JsonObject.EMPTY, v.get("b"));
    assertEquals(JsonArray.EMPTY, v.get("c"));
    assertNull(v.get("missing"));
    assertNull(v.get(0));
    assertNull(v.get("a").get(9));
    assertEquals("x", v.get("a").get(5).asString());
  }

  @Test
  void numbersKeepTheirExactText() {
    JsonValue big =
        Json.parse(
            "[9223372036854775807, -9223372036854775808, 9223372036854775808,"
                + " 0.1000000000000000000001, 1e400, 5.0, 1E2]");
    assertEquals(Long.MAX_VALUE, big.get(0).asLong());
    assertEquals(Long.MIN_VALUE, big.get(1).asLong());
    assertThrows(JsonException.class, () -> big.get(2).asLong());
    assertEquals(new BigInteger("9223372036854775808"), big.get(2).asBigInteger());
    assertEquals(new BigDecimal("0.1000000000000000000001"), big.get(3).asBigDecimal());
    assertEquals(Double.POSITIVE_INFINITY, big.get(4).asDouble());
    assertThrows(JsonException.class, () -> big.get(4).asLong());
    assertEquals(5L, big.get(5).asLong());
    assertFalse(((JsonNumber) big.get(5)).isInteger());
    assertEquals(100L, big.get(6).asLong());
    assertThrows(JsonException.class, () -> Json.parse("1.5").asLong());
    assertThrows(JsonException.class, () -> Json.parse("1.5").asBigInteger());
    assertThrows(JsonException.class, () -> Json.parse("4294967296").asInt());
    assertEquals(
        "[9223372036854775807,-9223372036854775808,9223372036854775808,"
            + "0.1000000000000000000001,1e400,5.0,1E2]",
        Json.write(big));
    assertEquals("3.0", JsonNumber.of(3.0).text());
    assertEquals("0.1", JsonNumber.of(0.1f).text());
    assertThrows(JsonException.class, () -> JsonNumber.of(Double.NaN));
    assertThrows(JsonException.class, () -> new JsonNumber("01"));
    assertThrows(JsonException.class, () -> new JsonNumber("1."));
    assertThrows(JsonException.class, () -> new JsonNumber("+1"));
    assertThrows(JsonException.class, () -> new JsonNumber(".5"));
    assertThrows(JsonException.class, () -> new JsonNumber("1e"));
  }

  @Test
  void stringsEscapeAndUnescape() {
    String text = "\"a\\\"b\\\\c\\/d\\b\\f\\n\\r\\t\\u00e9\\ud83d\\ude00 zwölf\"";
    String value = Json.parse(text).asString();
    assertEquals("a\"b\\c/d\b\f\n\r\té😀 zwölf", value);
    assertEquals("\"a\\\"b\\\\c/d\\b\\f\\n\\r\\té😀 zwölf\"", Json.write(new JsonString(value)));
    assertEquals("\"\\u0001\"", Json.write(new JsonString("\u0001")));
    assertEquals("\"\\ud800x\"", Json.write(new JsonString("\ud800x")));
    assertEquals("\ud800x", Json.parse("\"\\ud800x\"").asString());
    byte[] utf8 = "{\"k\":\"zwölf\"}".getBytes(StandardCharsets.UTF_8);
    assertEquals("zwölf", Json.parse(utf8).get("k").asString());
    assertArrayEquals(utf8, Json.writeBytes(Json.parse(utf8)));
  }

  @Test
  void refusesInvalidText() {
    for (String bad :
        new String[] {
          "", " ", "{", "[1,]", "{\"a\":1,}", "{a:1}", "[1 2]", "\"\u0001\"", "\"\\x\"",
              "\"\\u12\"",
          "tru", "nul", "1 2", "[1]x", "'a'", "NaN", "-", "\"abc", "{\"a\" 1}", "[01]"
        }) {
      assertThrows(JsonException.class, () -> Json.parse(bad), bad);
    }
    assertThrows(JsonException.class, () -> Json.parse(new byte[] {'"', (byte) 0xff, '"'}));
    String deep = "[".repeat(Json.MAX_DEPTH + 1) + "]".repeat(Json.MAX_DEPTH + 1);
    assertThrows(JsonException.class, () -> Json.parse(deep));
    String ok = "[".repeat(Json.MAX_DEPTH) + "]".repeat(Json.MAX_DEPTH);
    assertTrue(Json.parse(ok) instanceof JsonArray);
  }

  @Test
  void laterMembersWinAndOrderIsKept() {
    JsonValue v = Json.parse("{\"b\":1,\"a\":2,\"b\":3}");
    assertEquals(3L, v.get("b").asLong());
    assertEquals("{\"b\":3,\"a\":2}", v.toString());
  }

  @Test
  void accessorsFailWithTheKind() {
    JsonException e = assertThrows(JsonException.class, () -> Json.parse("[]").asString());
    assertEquals("expected a string, got an array", e.getMessage());
    assertThrows(JsonException.class, () -> Json.parse("1").asObject());
    assertThrows(JsonException.class, () -> Json.parse("\"1\"").asLong());
  }

  enum Color {
    RED,
    GREEN
  }

  record Item(String name, long count, Optional<String> note, List<Integer> sizes) {}

  record Order(
      String id,
      BigInteger total,
      Color color,
      List<Item> items,
      Map<String, Double> prices,
      Set<String> tags,
      Instant at,
      boolean paid,
      JsonValue extra,
      int[] codes) {}

  @Test
  void recordsMapByTheirComponents() {
    Order order =
        new Order(
            "o-1",
            new BigInteger("123456789012345678901234567890"),
            Color.GREEN,
            List.of(new Item("pen", 2, Optional.of("blue"), List.of(1, 2))),
            Map.of("pen", 1.5),
            Set.of("x"),
            Instant.parse("2026-01-02T03:04:05Z"),
            true,
            Json.parse("{\"k\":[1]}"),
            new int[] {7, 8});
    JsonValue tree = Json.from(order);
    assertEquals(
        "{\"id\":\"o-1\",\"total\":123456789012345678901234567890,\"color\":\"GREEN\","
            + "\"items\":[{\"name\":\"pen\",\"count\":2,\"note\":\"blue\",\"sizes\":[1,2]}],"
            + "\"prices\":{\"pen\":1.5},\"tags\":[\"x\"],\"at\":\"2026-01-02T03:04:05Z\","
            + "\"paid\":true,\"extra\":{\"k\":[1]},\"codes\":[7,8]}",
        Json.write(tree));
    Order back = Json.to(tree, Order.class);
    assertEquals(order.id(), back.id());
    assertEquals(order.total(), back.total());
    assertEquals(order.items(), back.items());
    assertEquals(order.prices(), back.prices());
    assertEquals(order.tags(), back.tags());
    assertEquals(order.at(), back.at());
    assertEquals(order.extra(), back.extra());
    assertArrayEquals(order.codes(), back.codes());

    // Missing members: empty, zero, null; unknown members are ignored.
    Item sparse = Json.to(Json.parse("{\"name\":\"x\",\"other\":1}"), Item.class);
    assertEquals(new Item("x", 0, Optional.empty(), null), sparse);
    JsonException wrong =
        assertThrows(
            JsonException.class,
            () -> Json.to(Json.parse("{\"items\":[{\"count\":\"two\"}]}"), Order.class));
    assertTrue(wrong.getMessage().startsWith("$.items[0].count:"), wrong.getMessage());
    assertThrows(
        JsonException.class, () -> Json.to(Json.parse("{\"color\":\"BLUE\"}"), Order.class));
    assertThrows(JsonException.class, () -> Json.to(Json.parse("null"), long.class));
    assertThrows(JsonException.class, () -> Json.from(new byte[] {1}));
    assertThrows(JsonException.class, () -> Json.from(Double.NaN));
    assertThrows(JsonException.class, () -> Json.from(new Object()));
  }

  @Test
  void genericTypesAndPlainValues() throws NoSuchFieldException {
    class Holder {
      @SuppressWarnings("unused")
      List<Map<String, Long>> field;
    }
    Type type = Holder.class.getDeclaredField("field").getGenericType();
    Object out = Json.to(Json.parse("[{\"a\":1},{\"b\":2}]"), type);
    assertEquals(List.of(Map.of("a", 1L), Map.of("b", 2L)), out);
    Object plain = Json.toJava(Json.parse("{\"a\":[1,1.5,\"x\",null,true,18446744073709551616]}"));
    List<Object> expected = new ArrayList<>();
    expected.add(1L);
    expected.add(1.5);
    expected.add("x");
    expected.add(null);
    expected.add(true);
    expected.add(new BigInteger("18446744073709551616"));
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("a", expected);
    assertEquals(map, plain);
    assertEquals(
        map,
        Json.to(Json.parse("{\"a\":[1,1.5,\"x\",null,true,18446744073709551616]}"), Object.class));
    Map<String, Object> source = new LinkedHashMap<>();
    source.put("n", null);
    source.put("o", Optional.empty());
    source.put("l", List.of(1, 2L));
    assertEquals("{\"n\":null,\"o\":null,\"l\":[1,2]}", Json.write(Json.from(source)));
  }

  @Test
  void builderAndTypedGetters() {
    JsonObject o =
        JsonObject.builder()
            .put("s", "x")
            .put("n", 5)
            .put("b", true)
            .put("nil", (String) null)
            .putIfNotNull("skip", (String) null)
            .put("o", JsonObject.EMPTY)
            .put("a", JsonArray.of(JsonNumber.of(1)))
            .build();
    assertEquals("{\"s\":\"x\",\"n\":5,\"b\":true,\"nil\":null,\"o\":{},\"a\":[1]}", o.toString());
    assertEquals("x", o.getString("s"));
    assertNull(o.getString("n"));
    assertEquals(5L, o.getNumber("n").longValue());
    assertEquals(Boolean.TRUE, o.getBoolean("b"));
    assertTrue(o.has("nil"));
    assertFalse(o.has("skip"));
    assertEquals(JsonObject.EMPTY, o.getObject("o"));
    assertEquals(1, o.getArray("a").size());
    assertNull(o.getObject("a"));
  }
}

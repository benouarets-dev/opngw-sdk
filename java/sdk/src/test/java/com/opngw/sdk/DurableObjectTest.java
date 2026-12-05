package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.opngw.sdk.FakeProxy.Answer;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonValue;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Durable Object ids, values and the client (python/tests/test_objects.py's first part and
 * durable_object_test.go).
 */
class DurableObjectTest {
  static final String UK = "app1-production-C";
  static final String LOBBY = "4dd2a4f679bb2f3737da497b001bd923f5daf66bd8e387fcb2f1fcd4344644db";
  static final String BINDINGS =
      "{\"counters\": {\"kind\": \"durable_object\", \"class_name\": \"Counter\","
          + " \"component\": \"api\", \"runtime\": \"container\", \"unique_key\": \""
          + UK
          + "\"}, \"old\": {\"kind\": \"durable_object\", \"class_name\": \"Old\"}}";

  static JsonValue json(String text) {
    return Json.parse(text);
  }

  @Test
  void idsMatchWorkerd() {
    Env env =
        Env.builder()
            .environment(
                Map.of("OPNGW_BINDINGS_URL", "http://opngw-bindings", "OPNGW_BINDINGS", BINDINGS))
            .build();
    DurableObjectNamespace ns = env.durableObject("counters");
    assertSame(ns, env.durableObject("counters"));
    assertEquals(
        List.of("counters", "Counter", "api", "container", UK),
        List.of(ns.name(), ns.className(), ns.component(), ns.runtime(), ns.uniqueKey()));
    DurableObjectId lobby = ns.idFromName("lobby");
    assertEquals(LOBBY, lobby.toString());
    assertEquals("lobby", lobby.name());
    assertEquals(
        "aed86df77dd95849edc8b86303119dcb3f9114ab4c2114945a7ad55c25e1184f",
        ns.idFromName("").toString());
    DurableObjectId back = ns.idFromString(LOBBY.toUpperCase(java.util.Locale.ROOT));
    assertEquals(lobby, back);
    assertEquals(true, back.equals(lobby));
    assertNull(back.name());
    DurableObjectId unique = ns.newUniqueId();
    assertEquals(64, unique.toString().length());
    assertEquals(unique, ns.idFromString(unique.toString()));
    String hex = unique.toString();
    String broken = (hex.startsWith("00") ? "11" : "00") + hex.substring(2);
    for (String bad : List.of(broken, "xyz", hex.substring(2))) {
      assertThrows(InvalidRequestException.class, () -> ns.idFromString(bad), bad);
    }
    ConfigurationException missing =
        assertThrows(ConfigurationException.class, () -> env.durableObject("old"));
    assertEquals("not_configured", missing.code());
    assertThrows(WrongKindException.class, () -> env.kv("counters"));
    assertEquals("http://opngw-bindings/v1/objects/counters/" + LOBBY, ns.endpoint(lobby));
    assertEquals("l%C3%B6%20bby%2F1%21", DurableObjectNamespace.encodeObjectName("lö bby/1!"));
  }

  record Point(long n, byte[] b) {}

  record Typed(long n, Instant when, Map<String, Long> m) {}

  @Test
  void valuesRoundTrip() {
    Instant when = Instant.ofEpochMilli(1800000000123L);
    Map<Object, Object> wrapped = new LinkedHashMap<>();
    wrapped.put("$opngw", "x");
    wrapped.put("a", List.of(1L));
    Object[][] cases = {
      {null, "null"},
      {true, "true"},
      {42L, "42"},
      {1.5, "1.5"},
      {
        new BigInteger("123456789012345678901234567890"),
        "{\"$opngw\": \"bigint\", \"v\": \"123456789012345678901234567890\"}"
      },
      {"hé", "\"hé\""},
      {when, "{\"$opngw\": \"date\", \"v\": 1800000000123}"},
      {Undefined.INSTANCE, "{\"$opngw\": \"undefined\"}"},
      {Map.of(1L, "a"), "{\"$opngw\": \"map\", \"v\": [[1, \"a\"]]}"},
      {new LinkedHashSet<>(List.of("a", 2L)), "{\"$opngw\": \"set\", \"v\": [\"a\", 2]}"},
      {wrapped, "{\"$opngw\": \"object\", \"v\": {\"$opngw\": \"x\", \"a\": [1]}}"},
      {List.of(1L, "x"), "[1, \"x\"]"},
    };
    for (Object[] c : cases) {
      assertEquals(json((String) c[1]), RpcValues.encode(c[0]), String.valueOf(c[0]));
      assertEquals(c[0], RpcValues.decode(json((String) c[1])), (String) c[1]);
    }
    // Longs beyond 2^53 travel as bigints and come back as BigInteger.
    assertEquals(
        json("{\"$opngw\": \"bigint\", \"v\": \"1152921504606846976\"}"),
        RpcValues.encode(1L << 60));
    assertEquals(BigInteger.ONE.shiftLeft(60), RpcValues.decode(RpcValues.encode(1L << 60)));
    assertEquals(json("42"), RpcValues.encode(42));
    byte[] bytes = {1, 2, (byte) 255};
    assertEquals(json("{\"$opngw\": \"bytes\", \"v\": \"AQL/\"}"), RpcValues.encode(bytes));
    assertArrayEquals(bytes, (byte[]) RpcValues.decode(RpcValues.encode(bytes)));

    JsonValue error = RpcValues.encode(new IllegalArgumentException("no"));
    assertEquals(
        json(
            "{\"$opngw\": \"error\", \"name\": \"IllegalArgumentException\", \"message\": \"no\"}"),
        error);
    ObjectException back = assertInstanceOf(ObjectException.class, RpcValues.decode(error));
    assertEquals(List.of("IllegalArgumentException", "no"), List.of(back.name(), back.message()));
    assertEquals(
        json("{\"$opngw\": \"error\", \"name\": \"RangeError\", \"message\": \"no\"}"),
        RpcValues.encode(new ObjectException("RangeError", "no")));
    for (Object bad : List.of(new Object(), Double.NaN, (Runnable) () -> {})) {
      UnsupportedException e =
          assertThrows(UnsupportedException.class, () -> RpcValues.encode(bad), bad.toString());
      assertEquals("unsupported_value", e.code());
    }
    assertThrows(
        UnsupportedException.class, () -> RpcValues.decode(json("{\"$opngw\": \"nope\"}")));
    assertEquals(
        json("{\"n\": 3, \"b\": {\"$opngw\": \"bytes\", \"v\": \"AQI=\"}}"),
        RpcValues.encode(new Point(3, new byte[] {1, 2})));
    Typed typed =
        RpcValues.decode(
            json(
                "{\"n\": {\"$opngw\": \"bigint\", \"v\": \"9007199254740993\"},"
                    + " \"when\": {\"$opngw\": \"date\", \"v\": 1800000000123},"
                    + " \"m\": {\"$opngw\": \"map\", \"v\": [[\"x\", 1]]}}"),
            Typed.class);
    assertEquals(9007199254740993L, typed.n());
    assertEquals(when, typed.when());
    assertEquals(Map.of("x", 1L), typed.m());
    assertEquals(Set.of("a"), RpcValues.decode(json("{\"$opngw\": \"set\", \"v\": [\"a\"]}")));
  }

  @Test
  void clientCalls() throws Exception {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on(
          "*",
          "/v1/objects/counters/",
          r ->
              r.path().contains("/fetch/")
                  ? new Answer(
                      418,
                      "object says hi".getBytes(StandardCharsets.UTF_8),
                      Map.of("x-opngw-error", "teapot"))
                  : Answer.json(
                      "{\"result\": {\"$opngw\": \"bigint\", \"v\": \"9007199254740993\"}}"));
      proxy.on(
          "POST",
          "/v1/objects/counters/" + LOBBY + "/rpc/fail",
          Answer.json("{\"exception\": {\"name\": \"RangeError\", \"message\": \"too far\"}}"));
      proxy.on("POST", "/v1/objects/counters/" + LOBBY + "/rpc/nothing", Answer.json("{}"));
      proxy.on(
          "POST",
          "/v1/objects/counters/" + LOBBY + "/rpc/busy",
          FakeProxy.error(503, "overloaded"));
      DurableObjectNamespace ns = proxy.env(BINDINGS).durableObject("counters");
      DurableObjectStub stub = ns.getByName("lö bby/1!");
      Object result =
          DurableObjectNamespace.withObjectChain(
              "uk/abc", () -> stub.call("increment", 1, "x".getBytes(StandardCharsets.UTF_8)));
      assertEquals(new BigInteger("9007199254740993"), result);
      assertNull(DurableObjectNamespace.objectChain());
      FakeProxy.Request call = proxy.last();
      assertEquals("/v1/objects/counters/" + stub.id() + "/rpc/increment", call.path());
      assertEquals("{\"args\":[1,{\"$opngw\":\"bytes\",\"v\":\"eA==\"}]}", call.text());
      assertEquals("l%C3%B6%20bby%2F1%21", call.header("x-opngw-object-name"));
      assertEquals("uk/abc", call.header("x-opngw-object-chain"));
      assertEquals(9007199254740993L, stub.callAs(Long.class, "increment"));
      assertEquals("lö bby/1!", stub.name());

      DurableObjectStub lobby = ns.getByName("lobby");
      ObjectException raised = assertThrows(ObjectException.class, () -> lobby.call("fail"));
      assertEquals(List.of("RangeError", "too far"), List.of(raised.name(), raised.message()));
      assertNull(proxy.last().header("x-opngw-object-chain"));
      assertSame(Undefined.INSTANCE, lobby.call("nothing"));
      assertThrows(UnavailableException.class, () -> lobby.call("busy"));
      UnsupportedException unsupported =
          assertThrows(UnsupportedException.class, () -> lobby.call("x", new Object()));
      assertEquals("counters", unsupported.binding());

      DurableObjectStub unique = ns.get(ns.newUniqueId());
      try (ServiceResponse res =
          unique.fetch(
              "PUT",
              "http://counters/a%2Fb/c?x=1",
              RequestBody.of("body"),
              Map.of("authorization", List.of("Bearer user")))) {
        assertEquals(418, res.status());
        assertEquals("object says hi", res.text());
      }
      FakeProxy.Request f = proxy.last();
      assertEquals("PUT", f.method());
      assertEquals("/v1/objects/counters/" + unique.id() + "/fetch/a%2Fb/c?x=1", f.path());
      assertEquals("body", f.text());
      assertEquals("Bearer user", f.header("authorization"));
      assertEquals("http://counters/a%2Fb/c?x=1", f.header("x-opngw-object-url"));
      assertNull(f.header("x-opngw-object-name"));
      try (ServiceResponse res = lobby.fetch("/state")) {
        assertEquals(418, res.status());
      }
      assertEquals("http://counters/state", proxy.last().header("x-opngw-object-url"));
      assertEquals("lobby", proxy.last().header("x-opngw-object-name"));
      proxy.on(
          "GET",
          "/v1/objects/counters/" + LOBBY + "/fetch/down",
          FakeProxy.error(503, "unavailable"));
      assertThrows(UnavailableException.class, () -> lobby.fetch("http://x/down"));
    }
  }
}

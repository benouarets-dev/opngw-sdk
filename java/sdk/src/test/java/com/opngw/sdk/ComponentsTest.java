package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class ComponentsTest {
  private static final String EXAMPLE =
      "{\"version\": 1, \"extra\": true, \"components\": {"
          + "\"api\": {\"host\": \"api\", \"port\": 8080, \"protocol\": \"http\","
          + " \"url\": \"http://api:8080\", \"weight\": 3},"
          + "\"rpc\": {\"host\": \"rpc\", \"port\": 9090, \"protocol\": \"grpc\","
          + " \"url\": \"https://rpc:9090\", \"tls\": true},"
          + "\"cache\": {\"host\": \"cache\", \"port\": 6379, \"protocol\": \"tcp\"}}}";

  @Test
  void parsesHttpGrpcAndTcpEntries() {
    Map<String, Component> all = Components.parse(EXAMPLE);
    assertEquals(3, all.size());
    assertEquals(new Component("api", 8080, "http", "http://api:8080"), all.get("api"));
    assertEquals(new Component("rpc", 9090, "grpc", "https://rpc:9090", true), all.get("rpc"));
    assertTrue(all.get("rpc").tls());
    assertFalse(all.get("api").tls());
    assertEquals(new Component("cache", 6379, "tcp", null), all.get("cache"));
    assertEquals("rpc:9090", all.get("rpc").address());
    assertNull(all.get("cache").url());
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"", "  "})
  void missingOrEmptyIsNoComponents(String text) {
    assertTrue(Components.parse(text).isEmpty());
  }

  @ParameterizedTest
  @ValueSource(strings = {"{\"version\": 2, \"components\": {}}", "{not json"})
  void refusesANewerVersionAndMalformedJson(String text) {
    ConfigurationException e =
        assertThrows(ConfigurationException.class, () -> Components.parse(text));
    assertEquals("invalid", e.code());
    assertTrue(e.getMessage().contains("OPNGW_COMPONENTS"), e.getMessage());
  }

  @Test
  void refusesAnUnknownName() {
    Map<String, Component> all = Components.parse(EXAMPLE);
    assertEquals(8080, Components.find(all, "api").port());
    ConfigurationException e =
        assertThrows(ConfigurationException.class, () -> Components.find(all, "nope"));
    assertEquals("component_not_found", e.code());
    assertTrue(e.getMessage().contains("OPNGW_COMPONENTS"), e.getMessage());
    if (System.getenv("OPNGW_COMPONENTS") == null) {
      assertTrue(Components.fromEnv().isEmpty());
      assertThrows(ConfigurationException.class, () -> Components.get("api"));
    }
  }
}

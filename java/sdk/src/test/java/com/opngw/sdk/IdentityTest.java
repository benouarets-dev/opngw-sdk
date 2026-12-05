package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonValue;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class IdentityTest {
  /** The repository's root: the nearest directory up with parity.toml. */
  static Path root() {
    Path dir = Path.of("").toAbsolutePath();
    while (dir != null && !Files.exists(dir.resolve("parity.toml"))) {
      dir = dir.getParent();
    }
    if (dir == null) {
      throw new IllegalStateException("no parity.toml above " + Path.of("").toAbsolutePath());
    }
    return dir;
  }

  static final JsonValue VECTORS = load();

  static JsonValue load() {
    try {
      return Json.parse(Files.readAllBytes(root().resolve("testdata/identity.json")));
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  static Stream<JsonValue> cases() {
    return VECTORS.get("cases").asArray().stream();
  }

  static VerifyIdentityOptions options(JsonValue c) {
    return VerifyIdentityOptions.of(
            IdentityKeys.of(VECTORS.get("jwks")), VECTORS.get("audience").asString())
        .withNow(Instant.ofEpochSecond(c.get("now").asLong()));
  }

  @ParameterizedTest
  @MethodSource("cases")
  void vectors(JsonValue c) {
    String token = c.get("token").asString();
    String expect = c.get("expect").asString();
    if (!expect.equals("ok")) {
      IdentityException e =
          assertThrows(IdentityException.class, () -> Identity.verify(token, options(c)));
      assertEquals(expect, e.reason(), c.get("name").asString());
      return;
    }
    Identity got = Identity.verify(token, options(c));
    JsonValue want = c.get("identity");
    if (want == null) {
      return;
    }
    Map<String, Object> actual =
        Map.ofEntries(
            Map.entry("subject", String.valueOf(got.subject())),
            Map.entry("auth_method", String.valueOf(got.authMethod())),
            Map.entry("tenant", String.valueOf(got.tenant())),
            Map.entry("issuer", String.valueOf(got.issuer())),
            Map.entry("organization", String.valueOf(got.organization())),
            Map.entry("key_id", String.valueOf(got.keyId())),
            Map.entry("client_id", String.valueOf(got.clientId())),
            Map.entry("scopes", got.scopes()),
            Map.entry("permissions", got.permissions()),
            Map.entry("token_id", String.valueOf(got.tokenId())),
            Map.entry("request_id", String.valueOf(got.requestId())));
    for (Map.Entry<String, JsonValue> e : ((JsonObject) want).members().entrySet()) {
      assertEquals(Json.toJava(e.getValue()), actual.get(e.getKey()), e.getKey());
    }
  }

  @Test
  void theHeaderOfARequest() {
    JsonValue ok = VECTORS.get("cases").get(0);
    Map<String, String> headers = Map.of(Identity.HEADER, ok.get("token").asString());
    assertEquals("key:k_123", Identity.of(headers::get, options(ok)).subject());
    IdentityException missing =
        assertThrows(
            IdentityException.class, () -> Identity.of(Map.<String, String>of()::get, options(ok)));
    assertEquals("missing", missing.reason());
    assertEquals("opngw: identity header: missing", missing.getMessage());
    assertEquals(
        "missing",
        assertThrows(
                IdentityException.class,
                () ->
                    Identity.verify(" ", VerifyIdentityOptions.of(IdentityKeys.of(List.of()), "a")))
            .reason());
    // A leeway of its own.
    JsonValue expired = VECTORS.get("cases").get(3);
    assertEquals(
        "key:k_123",
        Identity.verify(
                expired.get("token").asString(),
                options(expired).withLeeway(Duration.ofSeconds(10)))
            .subject());
  }

  @Test
  void remoteKeysRefetchRateLimited() {
    List<String> fetches = new ArrayList<>();
    List<JsonValue> served = new ArrayList<>();
    AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
    JsonValue ok = VECTORS.get("cases").get(0);
    RemoteIdentityKeys keys =
        RemoteIdentityKeys.builder("https://gw.example/jwks")
            .refreshGap(Duration.ofHours(1))
            .clock(now::get)
            .fetch(
                url -> {
                  fetches.add(url);
                  return JsonObject.builder()
                      .put("keys", new com.opngw.sdk.json.JsonArray(served))
                      .build();
                })
            .build();
    VerifyIdentityOptions options =
        VerifyIdentityOptions.of(keys, VECTORS.get("audience").asString())
            .withNow(Instant.ofEpochSecond(ok.get("now").asLong()));
    String token = ok.get("token").asString();
    assertEquals(
        "unknown_key",
        assertThrows(IdentityException.class, () -> Identity.verify(token, options)).reason());
    served.addAll(VECTORS.get("jwks").get("keys").asArray());
    assertEquals(
        "unknown_key",
        assertThrows(IdentityException.class, () -> Identity.verify(token, options)).reason());
    assertEquals(1, fetches.size());
    now.set(now.get().plus(Duration.ofHours(2)));
    assertEquals("key:k_123", Identity.verify(token, options).subject());
    assertEquals(2, fetches.size());
    // Within the TTL the set is not fetched again.
    Identity.verify(token, options);
    assertEquals(2, fetches.size());
    assertEquals("https://gw.example/jwks", keys.url());
  }
}

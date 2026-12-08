package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonValue;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

/** Caller tokens against the vectors shared by every SDK (testdata/identity/vectors.json). */
class CallerIdentityTest {
  private static final Path IDENTITY = IdentityTest.root().resolve("testdata/identity");
  private static final JsonObject VECTORS = vectors();

  private static JsonObject vectors() {
    try {
      return (JsonObject) Json.parse(Files.readAllBytes(IDENTITY.resolve("vectors.json")));
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static long now() {
    return VECTORS.getNumber("now").longValue();
  }

  private static Clock clock(long unix) {
    return Clock.fixed(Instant.ofEpochSecond(unix), ZoneOffset.UTC);
  }

  private static CallerIdentity receiver(JsonObject c) {
    Map<String, String> env = new HashMap<>();
    env.put("OPNGW_CALLERS", VECTORS.getString("callers"));
    long now = now();
    if (c != null) {
      if (c.has("callers")) {
        env.put("OPNGW_CALLERS", c.getString("callers"));
      }
      if (Boolean.TRUE.equals(c.getBoolean("unset_callers"))) {
        env.remove("OPNGW_CALLERS");
      }
      if (c.has("now")) {
        now = c.getNumber("now").longValue();
      }
    }
    return CallerIdentity.builder()
        .dir(IDENTITY.resolve(VECTORS.getString("receiver")))
        .clock(clock(now))
        .env(env)
        .build();
  }

  private static CallerIdentity signer(long now, Map<String, String> env) {
    return CallerIdentity.builder().dir(IDENTITY.resolve("api")).clock(clock(now)).env(env).build();
  }

  private static void expect(CallerIdentity r, String token, String expect, String caller) {
    if (expect.equals("ok")) {
      Caller got = r.verify(token);
      if (caller != null) {
        assertEquals(caller, got.id());
      }
      return;
    }
    OpngwException e = assertThrows(OpngwException.class, () -> r.verify(token));
    assertEquals(expect, e.code());
    if (expect.equals("unauthorized")) {
      assertTrue(e instanceof RejectedException);
    }
  }

  static Stream<String> caseNames() {
    return VECTORS.getArray("cases").elements().stream()
        .map(c -> ((JsonObject) c).getString("name"));
  }

  @ParameterizedTest
  @MethodSource("caseNames")
  void vector(String name) {
    JsonObject c = null;
    for (JsonValue v : VECTORS.getArray("cases").elements()) {
      if (name.equals(((JsonObject) v).getString("name"))) {
        c = (JsonObject) v;
      }
    }
    CallerIdentity r = receiver(c);
    String token = c.getString("token");
    expect(r, token, c.getString("expect"), c.getString("caller"));
    if (Boolean.TRUE.equals(c.getBoolean("repeat"))) {
      expect(r, token, "unauthorized", null);
    }
  }

  @Test
  void signsAndVerifies() {
    String app = VECTORS.getString("application");
    CallerIdentity signer = signer(now(), Map.of());
    String token = signer.token("pay");
    CallerIdentity r = receiver(null);
    assertEquals(
        new Caller("spiffe://opngw/component/" + app + "/production/api", app, "production", "api"),
        r.verify(token));
    assertThrows(RejectedException.class, () -> r.verify(token));
    String full = signer.token("spiffe://opngw/component/" + app + "/production/pay");
    String parsed = CallerIdentity.parseAuthorization(CallerIdentity.authorization(full));
    assertEquals(full, parsed);
    r.verify(parsed);
    assertTrue(signer.id().endsWith("/api"));
  }

  @Test
  void refusesToSignPastTheCertificateOrForABadAudience() {
    assertThrows(
        ConfigurationException.class,
        () -> signer(now() + 200L * 365 * 86400, Map.of()).token("pay"));
    for (String bad : List.of("", "a/b", "spiffe://opngw/component/x/y")) {
      ConfigurationException e =
          assertThrows(ConfigurationException.class, () -> signer(now(), Map.of()).token(bad));
      assertEquals("invalid", e.code());
    }
    String token =
        signer(now(), Map.of("OPNGW_APPLICATION", "app", "OPNGW_ENVIRONMENT", "staging"))
            .token("pay");
    RejectedException e = assertThrows(RejectedException.class, () -> receiver(null).verify(token));
    assertTrue(e.getMessage().contains("another component"));
  }

  @ParameterizedTest
  @CsvSource(
      value = {
        "Opngw-Identity abc|abc",
        "opngw-identity   abc|abc",
        " OPNGW-IDENTITY abc |abc",
        "Bearer abc|",
        "Opngw-Identity|",
        "Opngw-Identity a b|"
      },
      delimiter = '|',
      ignoreLeadingAndTrailingWhitespace = false)
  void parsesTheAuthorizationHeader(String value, String token) {
    assertEquals(token, CallerIdentity.parseAuthorization(value));
  }

  @Test
  void parsesCallers() {
    assertNull(CallerIdentity.parseCallers(""));
    assertEquals(
        2, CallerIdentity.parseCallers("{\"version\":1,\"callers\":[\"a/\",\"b\"]}").size());
    for (String bad : List.of("{\"version\":2,\"callers\":[]}", "[", "{\"callers\":[1]}")) {
      assertEquals(
          "invalid",
          assertThrows(ConfigurationException.class, () -> CallerIdentity.parseCallers(bad))
              .code());
    }
    assertEquals("Opngw-Identity", CallerIdentity.AUTHORIZATION_SCHEME);
    assertEquals("opngw-identity", CallerIdentity.METADATA_KEY);
  }

  @Test
  void readsTheFilesAgainWhenTheyChange(@TempDir Path dir) throws IOException {
    List<String> files = List.of("tls.crt", "tls.key", "ca.pem");
    for (String n : files) {
      Files.copy(IDENTITY.resolve("api").resolve(n), dir.resolve(n));
    }
    CallerIdentity signer =
        CallerIdentity.builder().dir(dir).clock(clock(now())).env(Map.of()).build();
    assertTrue(signer.id().endsWith("/api"));
    FileTime later = FileTime.from(Instant.now().plusSeconds(60));
    for (String n : files) {
      Files.copy(
          IDENTITY.resolve("pay").resolve(n), dir.resolve(n), StandardCopyOption.REPLACE_EXISTING);
      Files.setLastModifiedTime(dir.resolve(n), later);
    }
    assertTrue(signer.id().endsWith("/pay"));
  }
}

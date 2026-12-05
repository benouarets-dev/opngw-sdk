package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonValue;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Database change events (opngw ADR-0128 §2) and claims for row-level security (ADR-0129), ported
 * from python/tests/test_database_change.py.
 */
class DatabaseChangeTest {
  // ADR-0128 §2's example.
  private static final String SQLITE =
      """
      {"id": "db:0000000000000042", "cursor": "0000000000000042", "database": "db",
       "engine": "sqlite", "type": "UPDATE", "schema": "main", "table": "orders",
       "commit_timestamp": "2026-12-05T10:00:00.123Z", "primary_key": {"id": 42},
       "record": {"id": 42, "status": "paid", "total": 1200}, "old_record": {"id": 42}}
      """;

  private static final String POSTGRES =
      """
      {"id": "shop:00000000016B3748-00000002", "cursor": "00000000016B3748-00000002",
       "database": "shop", "engine": "postgres", "type": "DELETE", "schema": "public",
       "table": "orders", "commit_timestamp": "2026-12-05T10:00:01.5Z",
       "primary_key": {"id": "9007199254740993"}, "record": null,
       "old_record": {"id": "9007199254740993"}, "too_large": true,
       "webhook": "orders-to-queue"}
      """;

  @Test
  void parseSqlite() {
    JsonValue tree = Json.parse(SQLITE);
    DatabaseChange expected =
        new DatabaseChange(
            "db:0000000000000042",
            "0000000000000042",
            "db",
            DatabaseEngine.SQLITE,
            DatabaseChangeType.UPDATE,
            "main",
            "orders",
            "2026-12-05T10:00:00.123Z",
            (JsonObject) Json.parse("{\"id\":42}"),
            (JsonObject) Json.parse("{\"id\":42,\"status\":\"paid\",\"total\":1200}"),
            (JsonObject) Json.parse("{\"id\":42}"),
            false,
            null);
    for (Object body :
        List.of(tree, SQLITE, SQLITE.getBytes(StandardCharsets.UTF_8), Json.toJava(tree))) {
      DatabaseChange change = DatabaseChange.parse(body);
      assertEquals(expected, change);
      assertFalse(change.tooLarge());
      assertNull(change.webhook());
    }
  }

  @Test
  void parsePostgres() {
    DatabaseChange change = DatabaseChange.parse(POSTGRES);
    assertEquals(DatabaseEngine.POSTGRES, change.engine());
    assertEquals("postgres", change.engine().wire());
    assertEquals(DatabaseChangeType.DELETE, change.type());
    assertNull(change.record());
    assertEquals("9007199254740993", change.oldRecord().getString("id"));
    assertTrue(change.tooLarge());
    assertEquals("orders-to-queue", change.webhook());
  }

  @Test
  void parseRejects() {
    JsonObject base = (JsonObject) Json.parse(SQLITE);
    List<Object> bodies =
        List.of(
            "not json",
            "[1]",
            with(base, "id", "42"),
            without(base, "table"),
            with(base, "engine", "\"mysql\""),
            with(base, "type", "\"UPSERT\""),
            with(base, "record", "[1]"),
            with(base, "too_large", "\"yes\""),
            with(base, "webhook", "true"),
            new byte[] {(byte) 0xff});
    for (Object body : bodies) {
      assertThrows(InvalidRequestException.class, () -> DatabaseChange.parse(body), body::toString);
    }
    assertThrows(InvalidRequestException.class, () -> DatabaseChange.parse(null));
  }

  @Test
  void identityClaims() {
    Identity identity =
        new Identity(
            "u-1",
            "oauth",
            "acme",
            "https://login.example",
            "org-1",
            null,
            "web",
            List.of("orders:read"),
            List.of("admin"),
            "jti-1",
            null);
    assertEquals(
        Json.parse(
            """
            {"sub": "u-1", "role": "authenticated", "iss": "https://login.example",
             "auth_method": "oauth", "tenant": "acme", "organization": "org-1",
             "scopes": ["orders:read"], "permissions": ["admin"], "client_id": "web"}
            """),
        Postgres.identityClaims(identity));
    Identity key =
        new Identity(
            "key:k1", "api_key", null, null, null, "k1", null, List.of(), List.of(), null, null);
    assertEquals(
        Json.parse(
            """
            {"sub": "key:k1", "role": "authenticated", "auth_method": "api_key", "scopes": [],
             "permissions": [], "key_id": "k1"}
            """),
        Postgres.identityClaims(key));
  }

  @Test
  void claimsStatement() {
    assertEquals("request.jwt.claims", Postgres.CLAIMS_SETTING);
    JsonObject claims = JsonObject.builder().put("sub", "u-1").put("role", "authenticated").build();
    String parameter = "{\"sub\":\"u-1\",\"role\":\"authenticated\"}";
    assertEquals(
        new ClaimsStatement("SELECT set_config('request.jwt.claims', ?, true)", parameter),
        Postgres.claimsStatement(claims));
    assertEquals(
        new ClaimsStatement("SELECT set_config('request.jwt.claims', $1, true)", parameter),
        Postgres.claimsStatementNumbered(claims));
    assertThrows(InvalidRequestException.class, () -> Postgres.claimsStatement(JsonArray.of()));
  }

  private static JsonObject with(JsonObject base, String key, String json) {
    Map<String, JsonValue> members = new LinkedHashMap<>(base.members());
    members.put(key, Json.parse(json));
    return new JsonObject(members);
  }

  private static JsonObject without(JsonObject base, String key) {
    Map<String, JsonValue> members = new LinkedHashMap<>(base.members());
    members.remove(key);
    return new JsonObject(members);
  }
}

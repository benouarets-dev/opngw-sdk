package com.opngw.sdk;

import com.opngw.sdk.internal.Errors;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonBoolean;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.nio.charset.StandardCharsets;

/**
 * One change of a captured table (opngw ADR-0128 §2), with Supabase's Database Webhooks names.
 *
 * <p>Every change of a captured table is one event; a webhook delivers it as a queue message body
 * or a workflow's params. There is no binding: parse what the consumer received:
 *
 * <pre>{@code
 * for (Message message : batch.messages()) {
 *   DatabaseChange change = DatabaseChange.parse(message.body());
 *   if (change.type() == DatabaseChangeType.INSERT) { ... }
 * }
 * }</pre>
 *
 * @param id {@code <resource>:<cursor>}, unique per environment
 * @param cursor orders the events of one stream (compared as strings); treat it as opaque
 * @param database the database resource's name
 * @param engine the database's engine
 * @param type what the change did ({@link DatabaseChangeType#TRUNCATE} is PostgreSQL only)
 * @param schema the table's schema ({@code main} on SQLite)
 * @param table the table
 * @param commitTimestamp the RFC 3339 time of the commit
 * @param primaryKey the row's primary key columns; {@code null} for a table without one
 * @param record the row after the change; {@code null} for {@code DELETE}, {@code TRUNCATE} and a
 *     too large event (values as the bindings RPC gives them, ADR-0083)
 * @param oldRecord the primary key (or, with {@code REPLICA IDENTITY FULL}, the whole row) before
 *     the change
 * @param tooLarge the event exceeded 64 KiB: {@code record} and {@code oldRecord} were left out
 * @param webhook the webhook that delivered the event, {@code null} when not named
 */
public record DatabaseChange(
    String id,
    String cursor,
    String database,
    DatabaseEngine engine,
    DatabaseChangeType type,
    String schema,
    String table,
    String commitTimestamp,
    JsonObject primaryKey,
    JsonObject record,
    JsonObject oldRecord,
    boolean tooLarge,
    String webhook) {

  /**
   * The change event in a queue message body or a workflow's params: a {@link JsonValue}, the plain
   * Java values of {@link Message#body()} (a {@code Map}), or its JSON as {@code String} or UTF-8
   * {@code byte[]}.
   *
   * @throws InvalidRequestException when it is not a JSON object or a field is missing or of
   *     another type
   */
  public static DatabaseChange parse(Object body) {
    JsonValue value;
    try {
      value =
          switch (body) {
            case JsonValue v -> v;
            case String s -> Json.parse(s);
            case byte[] b -> Json.parse(new String(b, StandardCharsets.UTF_8));
            case null -> throw invalid("not a JSON object");
            default -> Json.from(body);
          };
    } catch (JsonException e) {
      throw invalid("not JSON");
    }
    if (!(value instanceof JsonObject fields)) {
      throw invalid("not a JSON object");
    }
    DatabaseEngine engine = DatabaseEngine.ofWire(text(fields, "engine"));
    if (engine == null) {
      throw invalid("unknown engine " + fields.get("engine"));
    }
    DatabaseChangeType type = DatabaseChangeType.ofWire(text(fields, "type"));
    if (type == null) {
      throw invalid("unknown type " + fields.get("type"));
    }
    JsonValue tooLarge = fields.get("too_large");
    if (tooLarge != null && !tooLarge.isNull() && !(tooLarge instanceof JsonBoolean)) {
      throw invalid("too_large is not a boolean");
    }
    JsonValue webhook = fields.get("webhook");
    return new DatabaseChange(
        text(fields, "id"),
        text(fields, "cursor"),
        text(fields, "database"),
        engine,
        type,
        text(fields, "schema"),
        text(fields, "table"),
        text(fields, "commit_timestamp"),
        row(fields, "primary_key"),
        row(fields, "record"),
        row(fields, "old_record"),
        tooLarge instanceof JsonBoolean b && b.value(),
        webhook == null || webhook.isNull() ? null : text(fields, "webhook"));
  }

  private static String text(JsonObject fields, String name) {
    if (fields.get(name) instanceof JsonString s) {
      return s.value();
    }
    throw invalid(name + " is not a string");
  }

  private static JsonObject row(JsonObject fields, String name) {
    JsonValue field = fields.get(name);
    if (field == null || field.isNull()) {
      return null;
    }
    if (field instanceof JsonObject o) {
      return o;
    }
    throw invalid(name + " is neither an object nor null");
  }

  private static InvalidRequestException invalid(String message) {
    return Errors.invalid(null, "database change: " + message);
  }
}

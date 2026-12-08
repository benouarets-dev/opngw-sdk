package com.opngw.sdk;

/**
 * A {@code postgres_changes} binding of a {@link RealtimeChannel}, with Supabase's names and filter
 * grammar.
 *
 * @param event {@code INSERT}, {@code UPDATE}, {@code DELETE} or {@code *} (default)
 * @param schema default {@code public} (SQLite's {@code main})
 * @param table {@code null} for every realtime table of the database
 * @param filter {@code column=eq.value}, {@code neq}, {@code lt}, {@code lte}, {@code gt}, {@code
 *     gte}, {@code in.(a,b)}; {@code null} for none
 */
public record PostgresChangesFilter(String event, String schema, String table, String filter) {
  /** Fills in the defaults of {@code event} and {@code schema}. */
  public PostgresChangesFilter {
    event = event == null ? "*" : event;
    schema = schema == null ? "public" : schema;
  }

  /** Every change of {@code table} in the schema {@code public}. */
  public static PostgresChangesFilter table(String table) {
    return new PostgresChangesFilter(null, null, table, null);
  }

  /** This filter with an event. */
  public PostgresChangesFilter withEvent(String event) {
    return new PostgresChangesFilter(event, schema, table, filter);
  }

  /** This filter with a schema. */
  public PostgresChangesFilter withSchema(String schema) {
    return new PostgresChangesFilter(event, schema, table, filter);
  }

  /** This filter with a row filter. */
  public PostgresChangesFilter withFilter(String filter) {
    return new PostgresChangesFilter(event, schema, table, filter);
  }
}

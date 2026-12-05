package com.opngw.sdk;

/** What a database change did (opngw ADR-0128 §2; Supabase's Database Webhooks names). */
public enum DatabaseChangeType {
  /** A row was inserted. */
  INSERT,
  /** A row was updated. */
  UPDATE,
  /** A row was deleted. */
  DELETE,
  /** The table was truncated (PostgreSQL only; the row fields are {@code null}). */
  TRUNCATE;

  /** The type named {@code wire}; {@code null} for another name. */
  static DatabaseChangeType ofWire(String wire) {
    for (DatabaseChangeType t : values()) {
      if (t.name().equals(wire)) {
        return t;
      }
    }
    return null;
  }
}

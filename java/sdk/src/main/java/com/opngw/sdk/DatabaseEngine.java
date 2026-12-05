package com.opngw.sdk;

/** The engine of a database whose changes are captured (opngw ADR-0128). */
public enum DatabaseEngine {
  /** SQLite (schema {@code main}). */
  SQLITE("sqlite"),
  /** PostgreSQL. */
  POSTGRES("postgres");

  private final String wire;

  DatabaseEngine(String wire) {
    this.wire = wire;
  }

  /** The engine's name in an event ({@code sqlite}, {@code postgres}). */
  public String wire() {
    return wire;
  }

  /** The engine named {@code wire}; {@code null} for another name. */
  static DatabaseEngine ofWire(String wire) {
    for (DatabaseEngine e : values()) {
      if (e.wire.equals(wire)) {
        return e;
      }
    }
    return null;
  }
}

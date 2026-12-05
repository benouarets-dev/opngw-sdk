package com.opngw.sdk;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A session of a SQLite binding (D1's {@code D1DatabaseSession}, opngw ADR-0125): a sequence of
 * queries with sequential consistency over read replicas. The session sends the largest bookmark it
 * has seen with every query, so its position only moves forward. Safe for concurrent use.
 */
public final class SQLiteSession {
  private final SQLite db;
  private final String initial;
  private final ReentrantLock lock = new ReentrantLock();
  private String bookmark;

  SQLiteSession(SQLite db, String initial) {
    this.db = db;
    this.initial = initial;
  }

  /** A statement that runs in this session. */
  public Statement prepare(String sql) {
    return new Statement(db, sql, List.of(), this);
  }

  /** Runs the statements in one transaction in this session: all of them or none. */
  public List<Result> batch(List<Statement> statements) {
    return db.batch(statements, this);
  }

  /** Runs the statements in one transaction in this session: all of them or none. */
  public List<Result> batch(Statement... statements) {
    return batch(List.of(statements));
  }

  /**
   * The latest state the session has seen, for {@link SQLite#withSession(String)}; empty before the
   * first query (and from servers before read replicas).
   */
  public Optional<String> bookmark() {
    lock.lock();
    try {
      return Optional.ofNullable(bookmark);
    } finally {
      lock.unlock();
    }
  }

  /** The {@code x-opngw-session} value: the constraint first, then the largest bookmark seen. */
  String header() {
    lock.lock();
    try {
      if (bookmark == null) {
        return initial;
      }
      if (!initial.equals(SQLite.FIRST_PRIMARY)
          && !initial.equals(SQLite.FIRST_UNCONSTRAINED)
          && initial.compareTo(bookmark) > 0) {
        return initial;
      }
      return bookmark;
    } finally {
      lock.unlock();
    }
  }

  void saw(String seen) {
    lock.lock();
    try {
      if (bookmark == null || seen.compareTo(bookmark) > 0) {
        bookmark = seen;
      }
    } finally {
      lock.unlock();
    }
  }

  @Override
  public String toString() {
    return "SQLiteSession[" + db.name() + ", bookmark=" + bookmark().orElse(null) + "]";
  }
}

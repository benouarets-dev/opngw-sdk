package com.opngw.sdk;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/**
 * The statement that sets the claims for row-level security in a transaction (opngw ADR-0129), from
 * {@link Postgres#claimsStatement(com.opngw.sdk.json.JsonValue)}.
 *
 * @param sql {@code SELECT set_config('request.jwt.claims', ?, true)} ({@code $1} from {@link
 *     Postgres#claimsStatementNumbered})
 * @param parameter the claims as JSON text, the statement's one parameter
 */
public record ClaimsStatement(String sql, String parameter) {
  /**
   * Runs the statement on a JDBC connection; call it first in a transaction (auto-commit off), so
   * the claims stay local to it.
   *
   * @throws SQLException the driver's error
   */
  public void execute(Connection connection) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, parameter);
      statement.execute();
    }
  }
}

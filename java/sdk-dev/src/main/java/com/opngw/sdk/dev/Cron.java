package com.opngw.sdk.dev;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

/**
 * A cron expression as opngw evaluates it (opngw ADR-0087): five fields (minute hour day-of-month
 * month day-of-week) with {@code *}, numbers, lists, ranges and steps; day of week 0 and 7 are
 * Sunday; when both day fields are restricted, either matches; in UTC.
 */
public final class Cron {
  private static final int[][] BOUNDS = {{0, 59}, {0, 23}, {1, 31}, {1, 12}, {0, 7}};

  private final String expression;
  private final long minute;
  private final long hour;
  private final long dom;
  private final long month;
  private final long dow;
  private final boolean domRestricted;
  private final boolean dowRestricted;

  private Cron(String expression, long[] sets, boolean domRestricted, boolean dowRestricted) {
    this.expression = expression;
    this.minute = sets[0];
    this.hour = sets[1];
    this.dom = sets[2];
    this.month = sets[3];
    this.dow = (sets[4] & (1L << 7)) != 0 ? sets[4] | 1L : sets[4];
    this.domRestricted = domRestricted;
    this.dowRestricted = dowRestricted;
  }

  /**
   * Parses a cron expression.
   *
   * @throws IllegalArgumentException when it is not one
   */
  public static Cron parse(String expression) {
    String[] fields = expression.trim().split("\\s+");
    if (expression.isBlank() || fields.length != 5) {
      throw new IllegalArgumentException(
          "dev: cron \""
              + expression
              + "\": five fields (minute hour day-of-month month day-of-week)");
    }
    long[] sets = new long[5];
    for (int i = 0; i < 5; i++) {
      try {
        sets[i] = field(fields[i], BOUNDS[i][0], BOUNDS[i][1]);
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException(
            "dev: cron \"" + expression + "\": " + e.getMessage(), e);
      }
    }
    return new Cron(expression, sets, !fields[2].equals("*"), !fields[4].equals("*"));
  }

  private static int number(String text, String what) {
    if (text.isEmpty() || !text.chars().allMatch(c -> c >= '0' && c <= '9') || text.length() > 9) {
      throw new IllegalArgumentException(what);
    }
    return Integer.parseInt(text);
  }

  private static long field(String field, int lo, int hi) {
    long set = 0;
    for (String part : field.split(",", -1)) {
      String range = part;
      int step = 1;
      boolean hasStep = false;
      int slash = part.indexOf('/');
      if (slash >= 0) {
        range = part.substring(0, slash);
        step = number(part.substring(slash + 1), "bad step in \"" + part + "\"");
        if (step < 1) {
          throw new IllegalArgumentException("bad step in \"" + part + "\"");
        }
        hasStep = true;
      }
      int from = lo;
      int to = hi;
      if (range.equals("*")) {
        // every value
      } else if (range.contains("-")) {
        int dash = range.indexOf('-');
        String bad = "bad range \"" + range + "\"";
        from = number(range.substring(0, dash), bad);
        to = number(range.substring(dash + 1), bad);
        if (from > to) {
          throw new IllegalArgumentException(bad);
        }
      } else {
        from = number(range, "bad value \"" + range + "\"");
        to = hasStep ? hi : from;
      }
      if (from < lo || to > hi) {
        throw new IllegalArgumentException("\"" + part + "\" is outside " + lo + "-" + hi);
      }
      for (int v = from; v <= to; v += step) {
        set |= 1L << v;
      }
    }
    return set;
  }

  /** The expression as it was given. */
  public String expression() {
    return expression;
  }

  /** Whether the minute of {@code t} (in UTC) is a fire of the expression. */
  public boolean matches(Instant t) {
    return matches(LocalDateTime.ofInstant(t, ZoneOffset.UTC));
  }

  private boolean matches(LocalDateTime t) {
    if ((minute & (1L << t.getMinute())) == 0
        || (hour & (1L << t.getHour())) == 0
        || (month & (1L << t.getMonthValue())) == 0) {
      return false;
    }
    return dayMatches(t);
  }

  private boolean dayMatches(LocalDateTime t) {
    boolean d = (dom & (1L << t.getDayOfMonth())) != 0;
    boolean w = (dow & (1L << (t.getDayOfWeek().getValue() % 7))) != 0;
    if (domRestricted && dowRestricted) {
      return d || w;
    }
    return d && w;
  }

  /** The first fire after {@code t} (at the start of its minute), within five years. */
  public Optional<Instant> next(Instant t) {
    LocalDateTime m =
        LocalDateTime.ofInstant(t, ZoneOffset.UTC).truncatedTo(ChronoUnit.MINUTES).plusMinutes(1);
    LocalDateTime end = m.plusYears(5);
    while (m.isBefore(end)) {
      if ((month & (1L << m.getMonthValue())) == 0) {
        m = m.toLocalDate().withDayOfMonth(1).plusMonths(1).atStartOfDay();
        continue;
      }
      if (!dayMatches(m)) {
        m = m.toLocalDate().plusDays(1).atStartOfDay();
        continue;
      }
      if (matches(m)) {
        return Optional.of(m.toInstant(ZoneOffset.UTC));
      }
      if ((hour & (1L << m.getHour())) == 0) {
        m = m.truncatedTo(ChronoUnit.HOURS).plusHours(1);
        continue;
      }
      m = m.plusMinutes(1);
    }
    return Optional.empty();
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof Cron c && c.expression.equals(expression);
  }

  @Override
  public int hashCode() {
    return expression.hashCode();
  }

  @Override
  public String toString() {
    return expression;
  }
}

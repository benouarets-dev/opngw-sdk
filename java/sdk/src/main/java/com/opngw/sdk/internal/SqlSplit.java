package com.opngw.sdk.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Splitting SQL text into statements at top-level semicolons (like the other SDKs). */
public final class SqlSplit {
  private static final Pattern DOLLAR_TAG = Pattern.compile("\\$([A-Za-z_][A-Za-z0-9_]*)?\\$");

  private SqlSplit() {}

  /**
   * Splits SQL text at top-level semicolons, respecting quotes ({@code '…'}, {@code "…"}, {@code
   * `…`}, {@code […]}), comments and PostgreSQL dollar quotes. Empty statements and pure comments
   * are dropped. {@code CREATE TRIGGER … BEGIN …; END} bodies are not recognized.
   */
  public static List<String> statements(String text) {
    List<String> out = new ArrayList<>();
    int start = 0;
    int i = 0;
    boolean meaningful = false;
    int n = text.length();
    Matcher dollar = DOLLAR_TAG.matcher(text);
    while (i < n) {
      char c = text.charAt(i);
      char next = i + 1 < n ? text.charAt(i + 1) : '\0';
      if (c == '-' && next == '-') {
        int nl = text.indexOf('\n', i);
        i = nl < 0 ? n : nl + 1;
        continue;
      }
      if (c == '/' && next == '*') {
        int end = text.indexOf("*/", i + 2);
        i = end < 0 ? n : end + 2;
        continue;
      }
      if (c == '\'' || c == '"' || c == '`' || c == '[') {
        char closing = c == '[' ? ']' : c;
        int j = i + 1;
        while (j < n) {
          if (text.charAt(j) == closing) {
            if (closing != ']' && j + 1 < n && text.charAt(j + 1) == closing) {
              j += 2;
              continue;
            }
            break;
          }
          j++;
        }
        meaningful = true;
        i = j + 1;
        continue;
      }
      if (c == '$') {
        dollar.region(i, n);
        if (dollar.lookingAt()) {
          String tag = dollar.group();
          meaningful = true;
          int end = text.indexOf(tag, i + tag.length());
          i = end < 0 ? n : end + tag.length();
          continue;
        }
      }
      if (c == ';') {
        push(out, text, start, i, meaningful);
        meaningful = false;
        start = i + 1;
        i++;
        continue;
      }
      if (!Character.isWhitespace(c)) {
        meaningful = true;
      }
      i++;
    }
    push(out, text, start, n, meaningful);
    return out;
  }

  private static void push(List<String> out, String text, int start, int end, boolean meaningful) {
    String statement = text.substring(start, Math.min(end, text.length())).strip();
    if (meaningful && !statement.isEmpty()) {
      out.add(statement);
    }
  }
}

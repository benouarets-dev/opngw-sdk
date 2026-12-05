package com.opngw.sdk.internal;

import com.opngw.sdk.OpngwException;
import com.opngw.sdk.TimeoutException;
import com.opngw.sdk.UnavailableException;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpTimeoutException;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * An answer of the bindings RPC whose body streams. Read it to the end or close it: the connection
 * goes back to the pool only once the body is read completely.
 */
public final class Response implements AutoCloseable {
  private final int status;
  private final Headers headers;
  private final InputStream body;
  private final String binding;

  /**
   * An answer.
   *
   * @param status the HTTP status
   * @param headers the headers
   * @param body the body (empty for none)
   * @param binding the binding of the call, for errors while reading
   */
  public Response(int status, Headers headers, InputStream body, String binding) {
    this.status = status;
    this.headers = headers;
    this.body = body == null ? InputStream.nullInputStream() : body;
    this.binding = binding;
  }

  /** The HTTP status. */
  public int status() {
    return status;
  }

  /** The headers. */
  public Headers headers() {
    return headers;
  }

  /** The header {@code name} (case-insensitive; several values joined with ", "), or null. */
  public String header(String name) {
    return headers.get(name);
  }

  /** The body as it streams; reading it may throw {@link java.io.IOException}s. */
  public InputStream body() {
    return body;
  }

  /** Reads the whole body and closes it. */
  public byte[] readAll() {
    try (InputStream in = body) {
      return in.readAllBytes();
    } catch (IOException e) {
      throw readError(binding, e);
    }
  }

  /** Reads at most {@code max} bytes of the body and closes it. */
  public byte[] readUpTo(int max) {
    try (InputStream in = body) {
      return in.readNBytes(max);
    } catch (IOException e) {
      throw readError(binding, e);
    }
  }

  /** Drops the rest of the body. */
  @Override
  public void close() {
    try {
      body.close();
    } catch (IOException e) {
      // nothing to do: the connection is dropped
    }
  }

  /** The error of a body that failed while it was read. */
  public static OpngwException readError(String binding, IOException e) {
    if (e instanceof HttpTimeoutException) {
      return new TimeoutException(
          "timeout", "the call timed out: " + e.getMessage(), 0, binding, e);
    }
    return new UnavailableException(
        "unavailable", "the answer broke off: " + e.getMessage(), 0, binding, e);
  }

  /** HTTP headers, case-insensitive. */
  public static final class Headers {
    private final Map<String, List<String>> values;

    /** Headers from a map of names to values (names in any case). */
    public Headers(Map<String, List<String>> values) {
      TreeMap<String, List<String>> copy = new TreeMap<>();
      for (Map.Entry<String, List<String>> e : values.entrySet()) {
        copy.merge(
            e.getKey().toLowerCase(Locale.ROOT),
            List.copyOf(e.getValue()),
            (a, b) -> {
              var both = new java.util.ArrayList<>(a);
              both.addAll(b);
              return List.copyOf(both);
            });
      }
      this.values = Collections.unmodifiableMap(copy);
    }

    /** The header {@code name}; several values joined with ", "; {@code null} when absent. */
    public String get(String name) {
      List<String> all = values.get(name.toLowerCase(Locale.ROOT));
      return all == null || all.isEmpty() ? null : String.join(", ", all);
    }

    /** Every value of the header {@code name}, in order. */
    public List<String> all(String name) {
      return values.getOrDefault(name.toLowerCase(Locale.ROOT), List.of());
    }

    /** Every header, names in lower case, sorted. */
    public Map<String, List<String>> map() {
      return values;
    }
  }
}

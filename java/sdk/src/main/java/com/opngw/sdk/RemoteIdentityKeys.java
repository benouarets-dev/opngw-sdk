package com.opngw.sdk;

import com.opngw.sdk.internal.Call;
import com.opngw.sdk.internal.Response;
import com.opngw.sdk.internal.Transport;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonValue;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * The key set behind a URL (any gateway's {@code https://<host>/.well-known/opngw/jwks.json}), kept
 * for a TTL (5 minutes) and fetched again for an unknown {@code kid} at most every refresh gap (30
 * seconds), so made-up ids cannot flood the gateway. Thread-safe; concurrent callers share one
 * fetch.
 */
public final class RemoteIdentityKeys implements IdentityKeys {
  private static final int MAX_BODY = 1 << 20;

  private final String url;
  private final Duration ttl;
  private final Duration refreshGap;
  private final Function<String, JsonValue> fetch;
  private final InstantSource clock;
  private final ReentrantLock lock = new ReentrantLock();
  private List<Jwk> keys = List.of();
  private Instant at;

  /** The key set behind {@code url}, with the default TTL and refresh gap. */
  public RemoteIdentityKeys(String url) {
    this(builder(url));
  }

  private RemoteIdentityKeys(Builder b) {
    this.url = b.url;
    this.ttl = b.ttl;
    this.refreshGap = b.refreshGap;
    this.clock = b.clock;
    this.fetch = b.fetch != null ? b.fetch : httpFetch(b.httpClient);
  }

  /** A builder for the key set behind {@code url}. */
  public static Builder builder(String url) {
    return new Builder(url);
  }

  /** The key set's URL. */
  public String url() {
    return url;
  }

  /**
   * The cached set, or a fresh one.
   *
   * @throws UnavailableException when the set cannot be fetched
   */
  @Override
  public List<Jwk> keys(boolean refresh) {
    lock.lock();
    try {
      Duration limit = refresh ? refreshGap : ttl;
      Instant now = clock.instant();
      if (at != null && Duration.between(at, now).compareTo(limit) < 0) {
        return keys;
      }
      keys = List.copyOf(Jwk.parseSet(fetch.apply(url)));
      at = clock.instant();
      return keys;
    } finally {
      lock.unlock();
    }
  }

  private static Function<String, JsonValue> httpFetch(HttpClient client) {
    return url -> {
      Transport transport = new Transport(client, Duration.ofSeconds(10));
      try (transport) {
        Call call = new Call("GET", url).header("Accept", "application/json");
        try (Response response = transport.send(call)) {
          if (response.status() != 200) {
            throw new UnavailableException(
                "unavailable",
                "JWKS " + url + ": status " + response.status(),
                response.status(),
                null);
          }
          return Json.parse(response.readUpTo(MAX_BODY));
        }
      } catch (JsonException e) {
        throw new UnavailableException(
            "unavailable", "JWKS " + url + ": " + e.getMessage(), 200, null, e);
      }
    };
  }

  /** Builds a {@link RemoteIdentityKeys}. */
  public static final class Builder {
    private final String url;
    private Duration ttl = Duration.ofMinutes(5);
    private Duration refreshGap = Duration.ofSeconds(30);
    private Function<String, JsonValue> fetch;
    private HttpClient httpClient;
    private InstantSource clock = InstantSource.system();

    Builder(String url) {
      this.url = Objects.requireNonNull(url, "url");
    }

    /** How long a fetched set is kept; default 5 minutes. */
    public Builder ttl(Duration value) {
      this.ttl = Objects.requireNonNull(value, "ttl");
      return this;
    }

    /** How often an unknown {@code kid} may fetch the set again; default 30 seconds. */
    public Builder refreshGap(Duration value) {
      this.refreshGap = Objects.requireNonNull(value, "refreshGap");
      return this;
    }

    /** Replaces the HTTP call: URL to the key set's JSON. */
    public Builder fetch(Function<String, JsonValue> value) {
      this.fetch = value;
      return this;
    }

    /** The HTTP client to fetch with; default one of its own per fetch. */
    public Builder httpClient(HttpClient client) {
      this.httpClient = client;
      return this;
    }

    /** The clock the TTL and the refresh gap are measured with (tests). */
    public Builder clock(InstantSource value) {
      this.clock = Objects.requireNonNull(value, "clock");
      return this;
    }

    /** The key source. */
    public RemoteIdentityKeys build() {
      return new RemoteIdentityKeys(this);
    }
  }
}

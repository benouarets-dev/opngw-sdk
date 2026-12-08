package com.opngw.sdk;

import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * A channel {@code realtime:<name>} of a {@link RealtimeClient} (opngw ADR-0170 §7): add bindings
 * with {@link #onPostgresChanges} and {@link #onSystem}, then {@link #subscribe}. Safe for
 * concurrent use; callbacks run one at a time on the client's loop.
 */
public final class RealtimeChannel {
  enum State {
    IDLE,
    JOINING,
    JOINED,
    ERRORED,
    LEAVING,
    CLOSED
  }

  static final class Binding {
    final PostgresChangesFilter filter;
    final Consumer<DatabaseChange> callback;
    Long id;

    Binding(PostgresChangesFilter filter, Consumer<DatabaseChange> callback) {
      this.filter = filter;
      this.callback = callback;
    }
  }

  private final RealtimeClient client;
  private final String name;
  private final String topic;
  private final RealtimeChannelOptions options;
  private final Object lock = new Object();
  private final List<Binding> bindings = new ArrayList<>();
  private final List<Consumer<RealtimeSystemNotice>> systems = new ArrayList<>();
  private String cursor;

  // The client's loop only.
  State state = State.IDLE;
  String joinRef;
  String leaveRef;
  int tries;
  String lastCode;
  RealtimeClient.Timer rejoin;
  BiConsumer<RealtimeChannelStatus, RealtimeChangesException> statusCallback;

  RealtimeChannel(RealtimeClient client, String name, RealtimeChannelOptions options) {
    this.client = client;
    this.name = name;
    this.topic = "realtime:" + name;
    this.options = options;
    this.cursor = options.after();
  }

  /** The channel's name (its topic without {@code realtime:}). */
  public String name() {
    return name;
  }

  /** {@code realtime:<name>}. */
  public String topic() {
    return topic;
  }

  /** The channel's options. */
  public RealtimeChannelOptions options() {
    return options;
  }

  /**
   * The last cursor received (or the {@code after} option); a rejoin resumes after it. {@code
   * null}: none.
   */
  public String cursor() {
    synchronized (lock) {
      return cursor;
    }
  }

  /** Calls {@code callback} with every change of the binding's tables the subscriber may read. */
  public RealtimeChannel onPostgresChanges(
      PostgresChangesFilter filter, Consumer<DatabaseChange> callback) {
    Objects.requireNonNull(filter, "filter");
    Objects.requireNonNull(callback, "callback");
    synchronized (lock) {
      bindings.add(new Binding(filter, callback));
    }
    return this;
  }

  /** Calls {@code callback} with every {@code system} notice ({@code refetch}: reload the data). */
  public RealtimeChannel onSystem(Consumer<RealtimeSystemNotice> callback) {
    Objects.requireNonNull(callback, "callback");
    synchronized (lock) {
      systems.add(callback);
    }
    return this;
  }

  /** Joins the channel, connecting the client when needed. */
  public RealtimeChannel subscribe() {
    return subscribe(null);
  }

  /**
   * Joins the channel, connecting the client when needed; {@code callback} gets every status change
   * (with the error, {@code null} without one).
   */
  public RealtimeChannel subscribe(
      BiConsumer<RealtimeChannelStatus, RealtimeChangesException> callback) {
    client.post(
        () -> {
          if (callback != null) {
            statusCallback = callback;
          }
          client.join(this);
        });
    return this;
  }

  /** Leaves the channel: {@code phx_leave}, then {@link RealtimeChannelStatus#CLOSED}. */
  public void unsubscribe() {
    client.post(() -> client.leave(this));
  }

  void setCursor(String value) {
    synchronized (lock) {
      cursor = value;
    }
  }

  List<Binding> bindings() {
    synchronized (lock) {
      return List.copyOf(bindings);
    }
  }

  List<Consumer<RealtimeSystemNotice>> systems() {
    synchronized (lock) {
      return List.copyOf(systems);
    }
  }

  void emit(RealtimeChannelStatus status, RealtimeChangesException error) {
    if (statusCallback != null) {
      statusCallback.accept(status, error);
    }
  }

  JsonObject joinPayload(String token) {
    List<JsonValue> list = new ArrayList<>();
    for (Binding b : bindings()) {
      list.add(
          JsonObject.builder()
              .put("event", b.filter.event())
              .put("schema", b.filter.schema())
              .putIfNotNull("table", b.filter.table())
              .putIfNotNull("filter", b.filter.filter())
              .build());
    }
    JsonObject.Builder config = JsonObject.builder().put("postgres_changes", new JsonArray(list));
    JsonObject opngw =
        JsonObject.builder()
            .putIfNotNull("database", options.database())
            .putIfNotNull("after", cursor())
            .build();
    if (!opngw.members().isEmpty()) {
      config.put("opngw", opngw);
    }
    JsonObject.Builder payload = JsonObject.builder().put("config", config.build());
    if (token != null) {
      payload.put("access_token", new JsonString(token));
    }
    return payload.build();
  }
}

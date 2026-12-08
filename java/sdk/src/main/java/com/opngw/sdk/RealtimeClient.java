package com.opngw.sdk;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonBoolean;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNull;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * A connection to the realtime listener of an environment ({@code wss://<api host>/realtime/v1})
 * with its public key ({@code rtpk_…}, from {@link RealtimeBinding#createChangesToken} or the
 * console), opngw ADR-0170 §7. It speaks Phoenix channels as {@code @supabase/realtime-js} does
 * ({@code vsn} 1.0.0 JSON objects or 2.0.0 JSON arrays), subscribes to {@code postgres_changes} of
 * tables, receives each change as ADR-0128's {@link DatabaseChange} after the server checked it
 * against the subscriber's row-level security, and resumes from the last cursor after a reconnect.
 *
 * <p>One socket carries every channel; it reconnects with backoff (1, 2, 5, 10 s) and rejoins each
 * channel after its last cursor. Safe for concurrent use; callbacks run one at a time on the
 * client's own loop, so they may call the client's methods. The shared vectors in {@code
 * testdata/realtime-changes/} pin its behaviour in every SDK.
 *
 * <pre>{@code
 * ChangesToken token = env.realtime("rtc").createChangesToken(Map.of("sub", userId));
 * RealtimeClient client = new RealtimeClient("wss://api.example.com/realtime/v1",
 *     token.publicKey(), RealtimeClientOptions.defaults().withAccessToken(token.token()));
 * client.channel("todos", RealtimeChannelOptions.defaults().withDatabase("app"))
 *     .onPostgresChanges(PostgresChangesFilter.table("todos"), change -> System.out.println(change))
 *     .subscribe((status, error) -> System.out.println(status));
 * }</pre>
 */
public final class RealtimeClient {
  /** A timer of the client's loop: a cancelled or fired one does nothing more. */
  static final class Timer {
    Runnable cancel = () -> {};
    boolean live = true;
  }

  /** Test hook: the timers of the client. */
  @FunctionalInterface
  interface Scheduler {
    /**
     * Runs {@code fn} after {@code delayMs}; {@code kind} names the timer ({@code heartbeat},
     * {@code reconnect}, {@code refresh}, {@code rejoin:<channel>}). Returns a cancel function.
     */
    Runnable set(String kind, long delayMs, Runnable fn);
  }

  private static final int[] DELAYS = {1000, 2000, 5000, 10000};
  private static final long REFRESH_MARGIN_MS = 60_000;

  private static final class Timers {
    static final ScheduledExecutorService EXECUTOR =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "opngw-realtime-timers");
              t.setDaemon(true);
              return t;
            });
  }

  private final String endpoint;
  private final RealtimeClientOptions options;
  private final RealtimeSocket.Factory socketFactory;
  private final Object queueLock = new Object();
  private final ArrayDeque<Runnable> queue = new ArrayDeque<>();
  private boolean running;

  /** Test hook: the timers. */
  Scheduler scheduler =
      (kind, delayMs, fn) -> {
        ScheduledFuture<?> f = Timers.EXECUTOR.schedule(fn, delayMs, TimeUnit.MILLISECONDS);
        return () -> f.cancel(false);
      };

  /** Test hook: milliseconds since the Unix epoch. */
  LongSupplier clock = System::currentTimeMillis;

  // The client's loop only.
  private final List<RealtimeChannel> channels = new ArrayList<>();
  private String token;
  private RealtimeSocket socket;
  private boolean connected;
  private boolean connecting;
  private int generation;
  private int ref;
  private int tries;
  private String beatRef;
  private Timer heartbeat;
  private Timer reconnect;
  private Timer refresh;
  private boolean refreshing;

  /**
   * A client with the default options; see {@link #RealtimeClient(String, String,
   * RealtimeClientOptions)}.
   */
  public RealtimeClient(String url, String apiKey) {
    this(url, apiKey, RealtimeClientOptions.defaults());
  }

  /**
   * A client of the realtime listener at {@code url} ({@code wss://<api host>/realtime/v1}; {@code
   * /websocket} is added) for the environment's public key. It connects when the first channel
   * subscribes.
   */
  public RealtimeClient(String url, String apiKey, RealtimeClientOptions options) {
    Objects.requireNonNull(url, "url");
    Objects.requireNonNull(apiKey, "apiKey");
    this.options = options == null ? RealtimeClientOptions.defaults() : options;
    this.socketFactory =
        this.options.socketFactory() == null
            ? RealtimeWebSocket::open
            : this.options.socketFactory();
    this.token = this.options.accessToken();
    String base = url;
    while (base.endsWith("/")) {
      base = base.substring(0, base.length() - 1);
    }
    if (!base.endsWith("/websocket")) {
      base += "/websocket";
    }
    this.endpoint =
        base
            + (base.contains("?") ? "&" : "?")
            + "apikey="
            + URLEncoder.encode(apiKey, StandardCharsets.UTF_8)
            + "&vsn="
            + this.options.vsn();
  }

  /** The socket URL with {@code apikey} and {@code vsn}. */
  public String endpoint() {
    return endpoint;
  }

  /** A channel {@code realtime:<name>} with no options; add bindings, then subscribe. */
  public RealtimeChannel channel(String name) {
    return channel(name, RealtimeChannelOptions.defaults());
  }

  /** A channel {@code realtime:<name>}; add bindings, then subscribe. */
  public RealtimeChannel channel(String name, RealtimeChannelOptions channelOptions) {
    Objects.requireNonNull(name, "name");
    return new RealtimeChannel(
        this, name, channelOptions == null ? RealtimeChannelOptions.defaults() : channelOptions);
  }

  /**
   * Replaces the token: it goes to every joined channel ({@code access_token}) and to later joins.
   */
  public void setAuth(String newToken) {
    post(() -> setAuthNow(newToken));
  }

  /** Closes the socket; every channel ends ({@code CLOSED}) and nothing reconnects. */
  public void disconnect() {
    post(this::disconnectNow);
  }

  // --- the loop ----------------------------------------------------------------------------------

  /** Runs {@code action} on the client's loop, after everything posted before. */
  void post(Runnable action) {
    synchronized (queueLock) {
      queue.add(action);
      if (running) {
        return;
      }
      running = true;
    }
    Thread.ofVirtual().name("opngw-realtime").start(this::drain);
  }

  private void drain() {
    while (true) {
      Runnable action;
      synchronized (queueLock) {
        action = queue.poll();
        if (action == null) {
          running = false;
          return;
        }
      }
      try {
        action.run();
      } catch (RuntimeException e) {
        // An application callback threw; the client goes on.
      }
    }
  }

  /** Waits until everything posted so far ran (tests). */
  void sync() throws InterruptedException {
    CountDownLatch done = new CountDownLatch(1);
    post(done::countDown);
    if (!done.await(10, TimeUnit.SECONDS)) {
      throw new IllegalStateException("the realtime loop is stuck");
    }
  }

  private Timer setTimer(String kind, long delayMs, Runnable fn) {
    Timer timer = new Timer();
    timer.cancel =
        scheduler.set(
            kind,
            delayMs,
            () ->
                post(
                    () -> {
                      if (timer.live) {
                        timer.live = false;
                        fn.run();
                      }
                    }));
    return timer;
  }

  private static void stop(Timer timer) {
    if (timer != null) {
      timer.live = false;
      timer.cancel.run();
    }
  }

  private static void stopRejoin(RealtimeChannel channel) {
    stop(channel.rejoin);
    channel.rejoin = null;
  }

  private static int backoff(int tries) {
    return DELAYS[Math.min(tries, DELAYS.length - 1)];
  }

  private String nextRef() {
    ref++;
    return Integer.toString(ref);
  }

  private static JsonValue text(String value) {
    return value == null ? JsonNull.INSTANCE : new JsonString(value);
  }

  private void push(String joinRef, String reference, String topic, String event, JsonValue body) {
    if (socket == null) {
      return;
    }
    JsonValue frame =
        options.vsn().equals("1.0.0")
            ? JsonObject.builder()
                .put("join_ref", text(joinRef))
                .put("ref", text(reference))
                .put("topic", topic)
                .put("event", event)
                .put("payload", body)
                .build()
            : new JsonArray(
                List.of(
                    text(joinRef),
                    text(reference),
                    new JsonString(topic),
                    new JsonString(event),
                    body));
    try {
      socket.send(Json.write(frame));
    } catch (RuntimeException e) {
      // A failed send shows as a close of the socket.
    }
  }

  private static void closeQuietly(RealtimeSocket s, int code, String reason) {
    if (s == null) {
      return;
    }
    try {
      s.close(code, reason);
    } catch (RuntimeException e) {
      // Gone already.
    }
  }

  private void sendJoin(RealtimeChannel channel) {
    channel.state = RealtimeChannel.State.JOINING;
    channel.joinRef = nextRef();
    push(channel.joinRef, channel.joinRef, channel.topic(), "phx_join", channel.joinPayload(token));
  }

  private void setAuthNow(String newToken) {
    if (Objects.equals(newToken, token)) {
      return;
    }
    token = newToken;
    if (newToken == null || !connected) {
      return;
    }
    for (RealtimeChannel c : channels) {
      if (c.state == RealtimeChannel.State.JOINED) {
        push(
            c.joinRef,
            nextRef(),
            c.topic(),
            "access_token",
            JsonObject.builder().put("access_token", newToken).build());
      }
    }
  }

  void join(RealtimeChannel channel) {
    if (!channels.contains(channel)) {
      channels.add(channel);
    }
    stopRejoin(channel);
    channel.state = RealtimeChannel.State.JOINING;
    if (connected) {
      sendJoin(channel);
    } else {
      connect();
    }
  }

  void leave(RealtimeChannel channel) {
    stopRejoin(channel);
    if (channel.state == RealtimeChannel.State.JOINED && connected) {
      channel.state = RealtimeChannel.State.LEAVING;
      channel.leaveRef = nextRef();
      push(channel.joinRef, channel.leaveRef, channel.topic(), "phx_leave", JsonObject.EMPTY);
      return;
    }
    end(channel, null);
  }

  private void end(RealtimeChannel channel, RealtimeChangesException error) {
    channels.remove(channel);
    channel.state = RealtimeChannel.State.CLOSED;
    channel.emit(RealtimeChannelStatus.CLOSED, error);
  }

  private void cancelTimers() {
    stop(heartbeat);
    heartbeat = null;
    stop(reconnect);
    reconnect = null;
    stop(refresh);
    refresh = null;
  }

  /** Forgets the socket: whatever it still reports is ignored. */
  private RealtimeSocket dropSocket() {
    generation++;
    RealtimeSocket dropped = socket;
    socket = null;
    connected = false;
    connecting = false;
    beatRef = null;
    stop(heartbeat);
    heartbeat = null;
    return dropped;
  }

  private void disconnectNow() {
    cancelTimers();
    closeQuietly(dropSocket(), 1000, "client disconnect");
    List<RealtimeChannel> all = List.copyOf(channels);
    channels.clear();
    for (RealtimeChannel c : all) {
      stopRejoin(c);
      c.state = RealtimeChannel.State.CLOSED;
      c.emit(RealtimeChannelStatus.CLOSED, null);
    }
  }

  /**
   * Asks getAccessToken off the loop, then runs {@code then} with the result on it (ok false: no
   * token came).
   */
  private void fetchToken(BiConsumer<String, Boolean> then) {
    Supplier<String> get = options.getAccessToken();
    Thread.ofVirtual()
        .name("opngw-realtime-token")
        .start(
            () -> {
              String fetched = null;
              boolean ok = false;
              try {
                fetched = get.get();
                ok = true;
              } catch (RuntimeException e) {
                // The current token stays.
              }
              String result = fetched;
              boolean success = ok;
              post(() -> then.accept(result, success));
            });
  }

  private void scheduleRefresh() {
    stop(refresh);
    refresh = null;
    if (options.getAccessToken() == null || token == null) {
      return;
    }
    Long exp = expiry(token);
    if (exp == null) {
      return;
    }
    long delay = Math.max(0, exp * 1000 - REFRESH_MARGIN_MS - clock.getAsLong());
    refresh = setTimer("refresh", delay, this::refreshToken);
  }

  private void refreshToken() {
    if (refreshing || options.getAccessToken() == null) {
      return;
    }
    refreshing = true;
    fetchToken(
        (fetched, ok) -> {
          refreshing = false;
          if (ok) {
            setAuthNow(fetched);
          }
          scheduleRefresh();
        });
  }

  private void connect() {
    if (connecting || connected) {
      return;
    }
    connecting = true;
    stop(reconnect);
    reconnect = null;
    int gen = ++generation;
    if (options.getAccessToken() == null) {
      dial(gen);
      return;
    }
    fetchToken(
        (fetched, ok) -> {
          if (gen != generation) {
            return;
          }
          if (ok) {
            token = fetched;
          }
          scheduleRefresh();
          dial(gen);
        });
  }

  private void dial(int gen) {
    RealtimeSocket.Listener listener =
        new RealtimeSocket.Listener() {
          @Override
          public void onText(String frame) {
            post(
                () -> {
                  if (gen == generation) {
                    message(frame);
                  }
                });
          }

          @Override
          public void onClose(int code, String reason) {
            post(() -> closed(gen, code, reason));
          }
        };
    CompletionStage<RealtimeSocket> stage;
    try {
      stage = Objects.requireNonNull(socketFactory.open(endpoint, listener), "socket factory");
    } catch (RuntimeException e) {
      stage = CompletableFuture.failedFuture(e);
    }
    stage.whenComplete(
        (opened, error) ->
            post(
                () -> {
                  if (gen != generation) {
                    closeQuietly(opened, 1000, "client disconnect");
                    return;
                  }
                  if (opened == null) {
                    String reason = error == null ? null : error.getMessage();
                    closed(gen, 1006, reason == null ? "" : reason);
                    return;
                  }
                  socket = opened;
                  opened();
                }));
  }

  private void opened() {
    connecting = false;
    connected = true;
    tries = 0;
    armHeartbeat();
    for (RealtimeChannel c : List.copyOf(channels)) {
      if (c.state == RealtimeChannel.State.JOINING) {
        sendJoin(c);
      }
    }
  }

  private void armHeartbeat() {
    stop(heartbeat);
    heartbeat =
        setTimer(
            "heartbeat",
            options.heartbeatInterval().toMillis(),
            () -> {
              heartbeat = null;
              beat();
            });
  }

  private void onError(RealtimeChangesException error) {
    if (options.onError() != null) {
      options.onError().accept(error);
    }
  }

  private void beat() {
    if (!connected) {
      return;
    }
    if (beatRef != null) {
      onError(
          new RealtimeChangesException(
              "heartbeat_timeout", "no reply to the last heartbeat", false, null));
      closeQuietly(dropSocket(), 1000, "heartbeat_timeout");
      lost();
      return;
    }
    beatRef = nextRef();
    push(null, beatRef, "phoenix", "heartbeat", JsonObject.EMPTY);
    armHeartbeat();
  }

  private static String closeKind(int code) {
    return switch (code) {
      case 4000 -> "heartbeat_timeout";
      case 4001 -> "kicked";
      case 4003 -> "key_rotated";
      case 4008 -> "slow_consumer";
      case 4009 -> "join_timeout";
      default -> "connection_lost";
    };
  }

  private void closed(int gen, int code, String reason) {
    if (gen != generation) {
      return;
    }
    dropSocket();
    String kind = closeKind(code);
    boolean fatal = kind.equals("kicked") || kind.equals("key_rotated");
    RealtimeChangesException error =
        new RealtimeChangesException(
            kind,
            reason == null || reason.isEmpty()
                ? "the realtime socket closed (" + code + ")"
                : reason,
            fatal,
            code);
    onError(error);
    if (fatal) {
      cancelTimers();
      List<RealtimeChannel> all = List.copyOf(channels);
      channels.clear();
      for (RealtimeChannel c : all) {
        stopRejoin(c);
        c.state = RealtimeChannel.State.CLOSED;
        c.emit(RealtimeChannelStatus.CLOSED, error);
      }
      return;
    }
    lost();
  }

  /** The socket is gone without a fatal reason: everything rejoins on the next one. */
  private void lost() {
    for (RealtimeChannel c : List.copyOf(channels)) {
      if (c.state == RealtimeChannel.State.LEAVING) {
        end(c, null);
        continue;
      }
      stopRejoin(c);
      c.state = RealtimeChannel.State.JOINING;
    }
    if (channels.isEmpty()) {
      return;
    }
    int delay = backoff(tries);
    tries++;
    stop(reconnect);
    reconnect =
        setTimer(
            "reconnect",
            delay,
            () -> {
              reconnect = null;
              connect();
            });
  }

  private record Frame(
      String joinRef, String ref, String topic, String event, JsonObject payload) {}

  private static String refOf(JsonValue value) {
    return switch (value) {
      case JsonString s -> s.value();
      case JsonNumber n -> n.text();
      case null, default -> null;
    };
  }

  private Frame decode(String frameText) {
    JsonValue value;
    try {
      value = Json.parse(frameText);
    } catch (JsonException e) {
      return null;
    }
    JsonValue joinRef;
    JsonValue reference;
    JsonValue topic;
    JsonValue event;
    JsonValue payload;
    if (options.vsn().equals("1.0.0")) {
      if (!(value instanceof JsonObject o)) {
        return null;
      }
      joinRef = o.get("join_ref");
      reference = o.get("ref");
      topic = o.get("topic");
      event = o.get("event");
      payload = o.get("payload");
    } else {
      if (!(value instanceof JsonArray a) || a.size() != 5) {
        return null;
      }
      joinRef = a.get(0);
      reference = a.get(1);
      topic = a.get(2);
      event = a.get(3);
      payload = a.get(4);
    }
    if (!(topic instanceof JsonString t) || !(event instanceof JsonString e)) {
      return null;
    }
    return new Frame(
        refOf(joinRef),
        refOf(reference),
        t.value(),
        e.value(),
        payload instanceof JsonObject p ? p : JsonObject.EMPTY);
  }

  private static JsonObject object(JsonValue value) {
    return value instanceof JsonObject o ? o : JsonObject.EMPTY;
  }

  private static String str(JsonObject obj, String key) {
    String value = obj.getString(key);
    return value == null ? "" : value;
  }

  private void message(String frameText) {
    Frame frame = decode(frameText);
    if (frame == null) {
      return;
    }
    if (frame.topic().equals("phoenix")) {
      if (frame.event().equals("phx_reply") && frame.ref() != null && frame.ref().equals(beatRef)) {
        beatRef = null;
      }
      return;
    }
    RealtimeChannel channel = null;
    for (RealtimeChannel c : channels) {
      if (c.topic().equals(frame.topic())) {
        channel = c;
        break;
      }
    }
    if (channel == null || (frame.joinRef() != null && !frame.joinRef().equals(channel.joinRef))) {
      return;
    }
    switch (frame.event()) {
      case "phx_reply" -> reply(channel, frame.ref(), frame.payload());
      case "postgres_changes" -> change(channel, frame.payload());
      case "system" -> notice(channel, frame.payload());
      case "phx_close" -> serverClose(channel);
      default -> {
        // Other events are not for this client.
      }
    }
  }

  private void reply(RealtimeChannel channel, String reference, JsonObject payload) {
    if (channel.state == RealtimeChannel.State.LEAVING
        && reference != null
        && reference.equals(channel.leaveRef)) {
      end(channel, null);
      return;
    }
    if (channel.state != RealtimeChannel.State.JOINING
        || reference == null
        || !reference.equals(channel.joinRef)) {
      return;
    }
    JsonObject response = object(payload.get("response"));
    if ("ok".equals(payload.getString("status"))) {
      JsonValue echoed = response.get("postgres_changes");
      List<RealtimeChannel.Binding> bindings = channel.bindings();
      for (int i = 0; i < bindings.size(); i++) {
        RealtimeChannel.Binding b = bindings.get(i);
        b.id = null;
        if (echoed instanceof JsonArray list
            && list.get(i) instanceof JsonObject e
            && e.get("id") instanceof JsonNumber n
            && n.isInteger()) {
          b.id = n.longValue();
        }
      }
      channel.state = RealtimeChannel.State.JOINED;
      channel.tries = 0;
      channel.lastCode = null;
      channel.emit(RealtimeChannelStatus.SUBSCRIBED, null);
      return;
    }
    String reason = str(response, "reason");
    if (reason.isEmpty()) {
      reason = "join refused";
    }
    int colon = reason.indexOf(':');
    String kind = (colon < 0 ? reason : reason.substring(0, colon)).trim();
    RealtimeChangesException error = new RealtimeChangesException(kind, reason, false, null);
    if (kind.equals("rate_limited") || kind.equals("unavailable")) {
      channel.state = RealtimeChannel.State.ERRORED;
      channel.emit(RealtimeChannelStatus.CHANNEL_ERROR, error);
      scheduleRejoin(channel);
      return;
    }
    channels.remove(channel);
    channel.state = RealtimeChannel.State.CLOSED;
    channel.emit(RealtimeChannelStatus.CHANNEL_ERROR, error);
  }

  private void scheduleRejoin(RealtimeChannel channel) {
    int delay = backoff(channel.tries);
    channel.tries++;
    stopRejoin(channel);
    channel.rejoin =
        setTimer(
            "rejoin:" + channel.name(),
            delay,
            () -> {
              channel.rejoin = null;
              if (channel.state != RealtimeChannel.State.ERRORED) {
                return;
              }
              channel.state = RealtimeChannel.State.JOINING;
              if (connected) {
                sendJoin(channel);
              } else {
                connect();
              }
            });
  }

  private static void change(RealtimeChannel channel, JsonObject payload) {
    if (channel.state != RealtimeChannel.State.JOINED) {
      return;
    }
    JsonObject data = object(payload.get("data"));
    if (data.get("cursor") instanceof JsonString cursor) {
      channel.setCursor(cursor.value());
    }
    Set<Long> ids = new HashSet<>();
    if (payload.get("ids") instanceof JsonArray list) {
      for (JsonValue id : list.elements()) {
        if (id instanceof JsonNumber n && n.isInteger()) {
          ids.add(n.longValue());
        }
      }
    }
    List<RealtimeChannel.Binding> matched = new ArrayList<>();
    for (RealtimeChannel.Binding b : channel.bindings()) {
      if (b.id != null && ids.contains(b.id)) {
        matched.add(b);
      }
    }
    if (matched.isEmpty()) {
      return;
    }
    String database = channel.options().database();
    DatabaseChange change = changeOf(data, database == null ? "" : database);
    if (change == null) {
      return;
    }
    for (RealtimeChannel.Binding b : matched) {
      b.callback.accept(change);
    }
  }

  /**
   * The DatabaseChange of a {@code postgres_changes} frame's {@code data} (see
   * testdata/realtime-changes/README.md); {@code null} for a type this SDK does not know.
   */
  static DatabaseChange changeOf(JsonObject data, String database) {
    DatabaseChangeType type = DatabaseChangeType.ofWire(str(data, "type"));
    if (type == null) {
      return null;
    }
    String cursor = str(data, "cursor");
    return new DatabaseChange(
        database.isEmpty() ? cursor : database + ":" + cursor,
        cursor,
        database,
        cursor.contains("-") ? DatabaseEngine.POSTGRES : DatabaseEngine.SQLITE,
        type,
        str(data, "schema"),
        str(data, "table"),
        str(data, "commit_timestamp"),
        null,
        data.get("record") instanceof JsonObject r ? r : null,
        data.get("old_record") instanceof JsonObject o ? o : null,
        data.get("too_large") instanceof JsonBoolean b && b.value(),
        null);
  }

  private void notice(RealtimeChannel channel, JsonObject payload) {
    Long dropped =
        payload.get("dropped") instanceof JsonNumber n && n.isInteger() ? n.longValue() : null;
    String reason = payload.getString("reason");
    RealtimeSystemNotice notice =
        new RealtimeSystemNotice(
            str(payload, "status"),
            str(payload, "code"),
            str(payload, "message"),
            reason,
            dropped,
            payload);
    channel.lastCode = notice.code().isEmpty() ? null : notice.code();
    for (var callback : channel.systems()) {
      callback.accept(notice);
    }
    if (notice.code().equals("refetch") && !"truncate".equals(reason)) {
      channel.setCursor(null);
    }
    if (notice.code().equals("token_expired")) {
      refreshToken();
    }
  }

  private void serverClose(RealtimeChannel channel) {
    if (channel.state == RealtimeChannel.State.LEAVING) {
      end(channel, null);
      return;
    }
    String kind = channel.lastCode == null ? "closed" : channel.lastCode;
    RealtimeChangesException error =
        new RealtimeChangesException(
            kind, "the server closed " + channel.topic() + " (" + kind + ")", false, null);
    boolean rejoin =
        kind.equals("identity_changed")
            || kind.equals("checks_behind")
            || kind.equals("unavailable")
            || (kind.equals("token_expired") && options.getAccessToken() != null);
    if (!rejoin) {
      end(channel, error);
      return;
    }
    channel.state = RealtimeChannel.State.ERRORED;
    channel.emit(RealtimeChannelStatus.CLOSED, error);
    scheduleRejoin(channel);
  }

  /** The {@code exp} (Unix seconds) of a JWT, if it has one. */
  static Long expiry(String jwt) {
    String[] parts = jwt.split("\\.", -1);
    if (parts.length < 2) {
      return null;
    }
    try {
      String body =
          new String(
              Base64.getUrlDecoder().decode(parts[1].replace("=", "")), StandardCharsets.UTF_8);
      return Json.parse(body).get("exp") instanceof JsonNumber n
          ? (long) Math.floor(n.doubleValue())
          : null;
    } catch (IllegalArgumentException e) {
      // Not base64url or not JSON (JsonException is one).
      return null;
    }
  }
}

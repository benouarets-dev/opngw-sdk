package com.opngw.sdk.objects;

import com.opngw.sdk.DurableObjectId;
import com.opngw.sdk.DurableObjectNamespace;
import com.opngw.sdk.Env;
import com.opngw.sdk.InvocationResponse;
import com.opngw.sdk.Invocations;
import com.opngw.sdk.ObjectException;
import com.opngw.sdk.OpngwException;
import com.opngw.sdk.RpcValues;
import com.opngw.sdk.Sdk;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonBoolean;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNull;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Array;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * The classes a class host serves and their live objects: the object protocol of opngw ADR-0121 §4
 * under {@link Invocations#OBJECTS_PATH}. The class host is the component's program, run once more
 * by the runner with {@code OPNGW_OBJECT_HOST=1}; register the classes where the application
 * answers invocations:
 *
 * <pre>{@code
 * Env env = Env.fromEnv();
 * ObjectHost objects = ObjectHost.builder(env).register(Counter.class, Counter::new).build();
 * Invocations invocations = Invocations.builder().objectHost(objects).build();
 * server.createContext("/", new InvocationsHttpHandler(invocations, app));
 * }</pre>
 *
 * <p>At most one instance per object id lives in the process; it is made on the object's first
 * event and evicted 10 s after its last one (closing its SQLite file). Storage is one SQLite file
 * per object in workerd's layout under {@code OPNGW_OBJECTS_DIR} or {@value #DEFAULT_OBJECTS_DIR}.
 * Safe for concurrent use; close it when the program ends.
 */
public final class ObjectHost implements Invocations.ObjectHost, AutoCloseable {
  /** Where the runner mounts the environment's objects directory. */
  public static final String DEFAULT_OBJECTS_DIR = "/var/lib/opngw-objects";

  private static final Pattern OBJECT_ID = Pattern.compile("^[0-9a-f]{64}$");
  private static final Set<String> HANDLERS =
      Set.of(
          "fetch", "alarm", "webSocketMessage", "webSocketClose", "webSocketError", "constructor");

  private record Registered(
      Class<? extends DurableObject> type,
      ObjectFactory<? extends DurableObject> factory,
      Map<String, List<Method>> methods) {}

  private record Event(
      String className,
      Registered cls,
      String uniqueKey,
      DurableObjectNamespace binding,
      String objectId,
      String name,
      String chain) {}

  private record Namespace(String uniqueKey, DurableObjectNamespace binding) {}

  private final Env env;
  private final Map<String, Registered> classes;
  private final Path dir;
  private final Duration evictAfter;
  private final Duration blockTimeout;
  private final ReentrantLock lock = new ReentrantLock();
  private final Map<String, Instance> live = new HashMap<>();
  private final Map<String, Storage.Meta> metas = new HashMap<>();
  private final Set<String> seen = new HashSet<>();
  private final ScheduledExecutorService timers;

  private ObjectHost(Builder b) {
    this.env = b.env;
    this.classes = new TreeMap<>(b.classes);
    String configured = env.getenv("OPNGW_OBJECTS_DIR");
    this.dir =
        b.directory != null
            ? b.directory
            : Path.of(
                configured == null || configured.isEmpty() ? DEFAULT_OBJECTS_DIR : configured);
    this.evictAfter = b.evictAfter;
    this.blockTimeout = b.blockTimeout;
    this.timers =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "opngw-objects-evict");
              t.setDaemon(true);
              return t;
            });
  }

  /** A builder of a class host for the application's environment. */
  public static Builder builder(Env env) {
    return new Builder(env);
  }

  /** Whether this process is a class host ({@code OPNGW_OBJECT_HOST=1}). */
  public static boolean isObjectHost() {
    return "1".equals(System.getenv("OPNGW_OBJECT_HOST"));
  }

  /** Whether {@code env} describes a class host ({@code OPNGW_OBJECT_HOST=1}). */
  public static boolean isObjectHost(Env env) {
    return "1".equals(env.getenv("OPNGW_OBJECT_HOST"));
  }

  /** The registered class names, sorted. */
  public List<String> classNames() {
    return List.copyOf(classes.keySet());
  }

  /** The objects directory. */
  public Path directory() {
    return dir;
  }

  /** Evicts every object and closes the namespaces' metadata databases. */
  @Override
  public void close() {
    List<Instance> instances;
    List<Storage.Meta> databases;
    lock.lock();
    try {
      instances = new ArrayList<>(live.values());
      databases = new ArrayList<>(metas.values());
      live.clear();
      metas.clear();
    } finally {
      lock.unlock();
    }
    for (Instance instance : instances) {
      instance.close();
    }
    for (Storage.Meta meta : databases) {
      meta.lock().lock();
      try {
        meta.db().close();
      } catch (SQLException e) {
        // closing a connection that failed already
      } finally {
        meta.lock().unlock();
      }
    }
    timers.shutdownNow();
  }

  @Override
  public InvocationResponse handleObject(
      String method, String target, Map<String, List<String>> headers, byte[] body) {
    return handle(method, target, headers, body);
  }

  // --- the protocol ----------------------------------------------------------------------------

  /**
   * Answers a request of the object protocol whose token was checked ({@link Invocations} does):
   * the registry, the alarms, and the events fetch, rpc, alarm and the WebSocket's message, close
   * and error.
   *
   * @param method the HTTP method
   * @param target the path under {@link Invocations#OBJECTS_PATH}, with or without its query
   * @param headers the request's header fields (names in any case)
   * @param body the request's body
   */
  public InvocationResponse handle(
      String method, String target, Map<String, List<String>> headers, byte[] body) {
    Map<String, List<String>> h = headers == null ? Map.of() : headers;
    byte[] data = body == null ? new byte[0] : body;
    String path = target == null ? "" : target;
    int q = path.indexOf('?');
    if (q >= 0) {
      path = path.substring(0, q);
    }
    if (!path.startsWith(Invocations.OBJECTS_PATH)) {
      return problem(404, "unknown_call", "not an object protocol path");
    }
    String rest = path.substring(Invocations.OBJECTS_PATH.length());
    if (rest.isEmpty() || rest.equals("/")) {
      if (!"GET".equals(method)) {
        return problem(405, "method_not_allowed", "GET only");
      }
      JsonArray names =
          new JsonArray(classNames().stream().map(n -> (JsonValue) JsonString.of(n)).toList());
      return answer(
          200,
          JsonObject.builder()
              .put(
                  "sdk",
                  JsonObject.builder().put("language", "java").put("version", Sdk.VERSION).build())
              .put("classes", names)
              .build(),
          Map.of());
    }
    if (rest.equals("/alarms")) {
      if (!"GET".equals(method)) {
        return problem(405, "method_not_allowed", "GET only");
      }
      return answer(200, JsonObject.builder().put("alarms", alarms()).build(), Map.of());
    }
    String[] parts = rest.substring(1).split("/", -1);
    if (parts.length != 3 && parts.length != 4) {
      return problem(404, "unknown_call", "not an object protocol path");
    }
    String className = percentDecode(parts[0]);
    String objectId = parts[1];
    String kind = parts[2];
    String name = parts.length == 4 ? percentDecode(parts[3]) : "";
    Registered cls = classes.get(className);
    if (cls == null) {
      return problem(
          404,
          "class_not_found",
          "class "
              + className
              + " is not registered (registered: "
              + String.join(", ", classNames())
              + ")");
    }
    if (!OBJECT_ID.matcher(objectId).matches()) {
      return problem(400, "invalid", "an object id is 64 lowercase hex digits");
    }
    boolean post = "POST".equals(method);
    boolean known =
        (kind.equals("fetch") && name.isEmpty())
            || (kind.equals("rpc") && !name.isEmpty() && post)
            || (kind.equals("alarm") && name.isEmpty() && post)
            || (kind.equals("websocket")
                && (name.equals("message") || name.equals("close") || name.equals("error"))
                && post);
    if (!known) {
      return problem(404, "unknown_call", "not an object protocol path");
    }
    Namespace ns;
    try {
      ns = namespaceOf(className, header(h, "x-opngw-object-namespace"));
    } catch (IllegalArgumentException e) {
      return problem(400, "invalid", e.getMessage());
    }
    String rawName = header(h, "x-opngw-object-name");
    String chain = header(h, "x-opngw-object-chain");
    Event ev =
        new Event(
            className,
            cls,
            ns.uniqueKey(),
            ns.binding(),
            objectId,
            rawName == null ? null : percentDecode(rawName),
            chain == null || chain.isEmpty() ? null : chain);
    Instance instance;
    try {
      instance = acquire(ev);
    } catch (Throwable e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      return answer(500, exception(e), Map.of());
    }
    try {
      return DurableObjectNamespace.withObjectChain(
          ev.chain(), () -> deliver(instance, cls.methods(), kind, name, method, h, data));
    } catch (Exception e) {
      return answer(500, exception(e), Map.of());
    } finally {
      instance.release();
    }
  }

  private InvocationResponse deliver(
      Instance instance,
      Map<String, List<Method>> methods,
      String kind,
      String name,
      String method,
      Map<String, List<String>> headers,
      byte[] body) {
    State state = instance.state;
    DurableObject obj = instance.object;
    if (kind.equals("fetch")) {
      return fetch(instance, method, headers, body);
    }
    JsonObject fields;
    try {
      fields = body.length > 0 && Json.parse(body) instanceof JsonObject o ? o : JsonObject.EMPTY;
    } catch (JsonException e) {
      fields = JsonObject.EMPTY;
    }
    try {
      switch (kind) {
        case "rpc" -> {
          List<JsonValue> args =
              fields.get("args") instanceof JsonArray a ? a.elements() : List.of();
          JsonValue result = invoke(instance, methods, name, args);
          return answer(state, 200, JsonObject.builder().put("result", result).build());
        }
        case "alarm" -> {
          Long before = state.storage().alarmNanos();
          int retryCount =
              fields.get("retry_count") instanceof JsonNumber n
                  ? n.bigDecimalValue().intValue()
                  : 0;
          boolean isRetry = fields.get("is_retry") instanceof JsonBoolean b && b.value();
          obj.alarm(new AlarmInfo(retryCount, isRetry));
          Long after = state.storage().alarmNanos();
          if (after != null && after.equals(before)) {
            state.storage().deleteAlarm();
          }
          return answer(state, 204, null);
        }
        default -> {
          JsonValue described = fields.get("websocket");
          if (!(described instanceof JsonObject w)
              || !(w.get("id") instanceof JsonString wsId)
              || wsId.value().isEmpty()) {
            return problem(400, "invalid", "the body names no websocket");
          }
          List<String> tags = new ArrayList<>();
          if (w.get("tags") instanceof JsonArray t) {
            for (JsonValue v : t.elements()) {
              if (v instanceof JsonString s) {
                tags.add(s.value());
              }
            }
          }
          WebSocket ws = new WebSocket(state, wsId.value(), tags, w.get("attachment"), false);
          switch (name) {
            case "message" -> {
              JsonValue wire = fields.get("message");
              Object message = wire == null ? null : RpcValues.decode(wire);
              if (message instanceof String text) {
                obj.webSocketMessage(ws, text);
              } else if (message instanceof byte[] bytes) {
                obj.webSocketMessage(ws, bytes);
              } else {
                throw new ObjectException("TypeError", "a WebSocket message is text or bytes");
              }
            }
            case "close" -> {
              int code =
                  fields.get("code") instanceof JsonNumber n && n.bigDecimalValue().intValue() != 0
                      ? n.bigDecimalValue().intValue()
                      : 1005;
              String reason = fields.get("reason") instanceof JsonString s ? s.value() : "";
              boolean wasClean = fields.get("was_clean") instanceof JsonBoolean b && b.value();
              obj.webSocketClose(ws, code, reason, wasClean);
            }
            default -> {
              String error = fields.get("error") instanceof JsonString s ? s.value() : "";
              obj.webSocketError(ws, new ObjectException("Error", error));
            }
          }
          return answer(state, 204, null);
        }
      }
    } catch (Exception e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      return answer(state, kind.equals("rpc") ? 200 : 500, exception(e));
    }
  }

  private InvocationResponse fetch(
      Instance instance, String method, Map<String, List<String>> headers, byte[] body) {
    State state = instance.state;
    Map<String, List<String>> inner = new LinkedHashMap<>();
    for (Map.Entry<String, List<String>> e : headers.entrySet()) {
      String lower = e.getKey().toLowerCase(Locale.ROOT);
      if (lower.equals("authorization") || lower.startsWith("x-opngw-")) {
        continue;
      }
      inner.computeIfAbsent(lower, k -> new ArrayList<>()).addAll(e.getValue());
    }
    String authorization = header(headers, "x-opngw-object-authorization");
    if (authorization != null) {
      inner.put("authorization", List.of(authorization));
    }
    String url = header(headers, "x-opngw-object-url");
    String wsId = header(headers, "x-opngw-websocket-id");
    Request request =
        new Request(
            method,
            url == null || url.isEmpty() ? "http://object/" : url,
            inner,
            body,
            wsId == null || wsId.isEmpty() ? null : wsId);
    Throwable failure = null;
    Response response = null;
    try {
      response = instance.object.fetch(request);
    } catch (Exception e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      failure = e;
    }
    if (failure == null && state.failed() != null) {
      failure = state.failed();
    }
    Map<String, List<String>> alarm = Map.of("x-opngw-alarm", List.of(alarmHeader(state)));
    if (failure != null) {
      return answer(500, exception(failure), alarm);
    }
    WebSocket ws = request.accepted();
    if (ws != null) {
      ws.accepted();
      JsonObject accept =
          JsonObject.builder()
              .put("tags", strings(ws.tags()))
              .put(
                  "attachment",
                  ws.attachmentWire() == null ? JsonNull.INSTANCE : ws.attachmentWire())
              .build();
      Map<String, List<String>> out = new LinkedHashMap<>(alarm);
      out.put("x-opngw-websocket-accept", List.of(Json.write(accept)));
      return new InvocationResponse(200, out, null);
    }
    if (response == null) {
      return answer(
          500,
          JsonObject.builder()
              .put(
                  "exception",
                  JsonObject.builder()
                      .put("name", "TypeError")
                      .put("message", "fetch() did not return a Response")
                      .build())
              .build(),
          alarm);
    }
    Map<String, List<String>> out = new LinkedHashMap<>(response.headers());
    out.putAll(alarm);
    return new InvocationResponse(response.status(), out, response.body());
  }

  // --- RPC -------------------------------------------------------------------------------------

  private static JsonValue invoke(
      Instance instance, Map<String, List<Method>> methods, String name, List<JsonValue> args)
      throws Exception {
    List<Method> candidates = methods.get(name);
    if (candidates == null || candidates.isEmpty()) {
      throw new ObjectException(
          "TypeError", "The RPC receiver does not implement the method \"" + name + "\".");
    }
    Method m = pick(candidates, args.size());
    Object[] params = arguments(m, args, name);
    Object result;
    try {
      result = m.invoke(instance.object, params);
    } catch (InvocationTargetException e) {
      throw unwrap(e.getCause());
    } catch (IllegalAccessException e) {
      throw new ObjectException(
          "TypeError",
          "the method \""
              + name
              + "\" cannot be called: open or export its package to com.opngw.sdk.objects");
    } catch (IllegalArgumentException e) {
      throw new ObjectException("TypeError", "the method \"" + name + "\": " + e.getMessage());
    }
    if (m.getReturnType() == void.class) {
      return JsonObject.builder().put("$opngw", "undefined").build();
    }
    if (result instanceof CompletionStage<?> stage) {
      result = await(stage.toCompletableFuture());
    } else if (result instanceof Future<?> future) {
      result = await(future);
    }
    return RpcValues.encode(result);
  }

  private static Object await(Future<?> future) throws Exception {
    try {
      return future.get();
    } catch (ExecutionException e) {
      throw unwrap(e.getCause());
    }
  }

  private static Exception unwrap(Throwable cause) {
    Throwable c = cause;
    while ((c instanceof CompletionException || c instanceof ExecutionException)
        && c.getCause() != null) {
      c = c.getCause();
    }
    if (c instanceof Exception e) {
      return e;
    }
    if (c instanceof Error e) {
      throw e;
    }
    return new ObjectException("Error", String.valueOf(c));
  }

  private static Method pick(List<Method> candidates, int count) {
    for (Method m : candidates) {
      if (!m.isVarArgs() && m.getParameterCount() == count) {
        return m;
      }
    }
    for (Method m : candidates) {
      if (m.isVarArgs() && count >= m.getParameterCount() - 1) {
        return m;
      }
    }
    return candidates.get(0);
  }

  private static Object[] arguments(Method m, List<JsonValue> args, String name) {
    Type[] types = m.getGenericParameterTypes();
    Class<?>[] raw = m.getParameterTypes();
    int fixed = m.isVarArgs() ? raw.length - 1 : raw.length;
    Object[] out = new Object[raw.length];
    for (int i = 0; i < fixed; i++) {
      out[i] = i < args.size() ? convert(args.get(i), types[i], raw[i], i, name) : zero(raw[i]);
    }
    if (m.isVarArgs()) {
      Class<?> element = raw[fixed].getComponentType();
      Type elementType =
          types[fixed] instanceof GenericArrayType g ? g.getGenericComponentType() : element;
      int count = Math.max(0, args.size() - fixed);
      Object array = Array.newInstance(element, count);
      for (int j = 0; j < count; j++) {
        Array.set(array, j, convert(args.get(fixed + j), elementType, element, fixed + j, name));
      }
      out[fixed] = array;
    }
    return out;
  }

  private static Object convert(JsonValue wire, Type type, Class<?> raw, int index, String name) {
    if (raw.isPrimitive() && (wire.isNull() || isUndefined(wire))) {
      return zero(raw);
    }
    try {
      return RpcValues.decode(wire, type);
    } catch (JsonException | OpngwException e) {
      throw new ObjectException(
          "TypeError",
          "argument "
              + (index + 1)
              + " of "
              + name
              + ": "
              + (e instanceof OpngwException o ? o.message() : e.getMessage()));
    }
  }

  private static boolean isUndefined(JsonValue wire) {
    return wire instanceof JsonObject o
        && o.members().size() == 1
        && o.get("$opngw") instanceof JsonString s
        && s.value().equals("undefined");
  }

  private static Object zero(Class<?> type) {
    if (!type.isPrimitive()) {
      return null;
    }
    return Array.get(Array.newInstance(type, 1), 0);
  }

  /** The RPC methods of a class: its public instance methods but the handlers and Object's. */
  static Map<String, List<Method>> rpcMethods(Class<?> type) {
    Map<String, List<Method>> out = new HashMap<>();
    for (Method m : type.getMethods()) {
      Class<?> declaring = m.getDeclaringClass();
      if (declaring == Object.class
          || declaring == DurableObject.class
          || declaring.getName().startsWith("java.")
          || Modifier.isStatic(m.getModifiers())
          || m.isSynthetic()
          || m.isBridge()
          || HANDLERS.contains(m.getName())) {
        continue;
      }
      m.trySetAccessible();
      out.computeIfAbsent(m.getName(), k -> new ArrayList<>()).add(m);
    }
    return out;
  }

  // --- instances -------------------------------------------------------------------------------

  private Instance acquire(Event ev) throws Throwable {
    String key = ev.uniqueKey() + "/" + ev.objectId();
    while (true) {
      Instance instance;
      boolean created;
      lock.lock();
      try {
        seen.add(ev.uniqueKey());
        instance = live.get(key);
        created = instance == null;
        if (created) {
          instance = new Instance(key, this);
          live.put(key, instance);
        }
      } finally {
        lock.unlock();
      }
      if (created) {
        construct(instance, ev);
      }
      instance.ready.await();
      if (instance.error != null) {
        drop(instance);
        throw instance.error;
      }
      while (true) {
        var gate = instance.gate;
        if (gate == null || instance.dead()) {
          break;
        }
        gate.await();
      }
      if (instance.enter()) {
        return instance;
      }
    }
  }

  private void construct(Instance instance, Event ev) {
    Storage storage = null;
    try {
      storage = openStorage(ev.uniqueKey(), ev.objectId(), ev.name());
      State state =
          new State(instance, DurableObjectId.of(ev.objectId(), ev.name()), storage, ev.binding());
      instance.state = state;
      DurableObject obj =
          DurableObjectNamespace.withObjectChain(
              ev.chain(), () -> ev.cls().factory().create(state, env));
      instance.object = Objects.requireNonNull(obj, "the class's factory returned null");
      if (state.failed() != null) {
        throw state.failed();
      }
    } catch (Throwable e) {
      instance.error = e;
      if (storage != null) {
        storage.close();
      }
    } finally {
      instance.ready.countDown();
    }
  }

  void drop(Instance instance) {
    lock.lock();
    try {
      if (live.get(instance.key) == instance) {
        live.remove(instance.key);
      }
    } finally {
      lock.unlock();
    }
  }

  /** The live instance of an object, {@code null} without (for tests). */
  Instance live(String uniqueKey, String objectId) {
    lock.lock();
    try {
      return live.get(uniqueKey + "/" + objectId);
    } finally {
      lock.unlock();
    }
  }

  /** How many objects are live (for tests). */
  int liveCount() {
    lock.lock();
    try {
      return live.size();
    } finally {
      lock.unlock();
    }
  }

  /** Schedules an eviction; {@code null} once the host is closed. */
  ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit) {
    try {
      return timers.schedule(task, delay, unit);
    } catch (RejectedExecutionException e) {
      return null;
    }
  }

  Duration evictAfter() {
    return evictAfter;
  }

  Duration blockTimeout() {
    return blockTimeout;
  }

  // --- namespaces and storage ------------------------------------------------------------------

  private List<DurableObjectNamespace> namespaces() {
    List<DurableObjectNamespace> out = new ArrayList<>();
    for (String name : env.names()) {
      if (!env.kind(name).map("durable_object"::equals).orElse(false)) {
        continue;
      }
      try {
        out.add(env.durableObject(name));
      } catch (OpngwException e) {
        // not usable from here
      }
    }
    return out;
  }

  private Namespace namespaceOf(String className, String uniqueKey) {
    String component = env.getenv("OPNGW_COMPONENT");
    DurableObjectNamespace byClass = null;
    for (DurableObjectNamespace ns : namespaces()) {
      if (uniqueKey != null && !uniqueKey.isEmpty() && uniqueKey.equals(ns.uniqueKey())) {
        return new Namespace(uniqueKey, ns);
      }
      if (className.equals(ns.className())
          && "container".equals(ns.runtime())
          && (component == null || component.isEmpty() || component.equals(ns.component()))) {
        byClass = ns;
      }
    }
    String key =
        uniqueKey != null && !uniqueKey.isEmpty()
            ? uniqueKey
            : byClass != null && byClass.uniqueKey() != null ? byClass.uniqueKey() : "";
    if (key.isEmpty()
        || key.equals(".")
        || key.equals("..")
        || key.contains("/")
        || key.contains("\\")
        || key.contains("\0")) {
      throw new IllegalArgumentException(
          "the event names no valid namespace (x-opngw-object-namespace)");
    }
    return new Namespace(key, byClass);
  }

  private Storage.Meta meta(String uniqueKey) throws IOException, SQLException {
    lock.lock();
    try {
      Storage.Meta found = metas.get(uniqueKey);
      if (found == null) {
        Path directory = namespaceDir(uniqueKey);
        Connection db = open(directory.resolve("metadata.sqlite"));
        try {
          Storage.update(
              db,
              "CREATE TABLE IF NOT EXISTS _cf_ALARM (actor_id TEXT PRIMARY KEY, "
                  + "scheduled_time INTEGER, actor_name TEXT) WITHOUT ROWID");
        } catch (SQLException e) {
          db.close();
          throw e;
        }
        found = new Storage.Meta(db, new ReentrantLock());
        metas.put(uniqueKey, found);
      }
      return found;
    } finally {
      lock.unlock();
    }
  }

  private Path namespaceDir(String uniqueKey) throws IOException {
    Path directory = dir.resolve(uniqueKey);
    if (!Files.isDirectory(directory)) {
      Files.createDirectories(directory);
      try {
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
      } catch (UnsupportedOperationException | IOException e) {
        // a file system without POSIX permissions, or a directory the runner prepared
      }
    }
    return directory;
  }

  /** An object's storage, opened outside an event (for tests and tools); close it with the host. */
  Storage openStorage(String uniqueKey, String objectId, String name)
      throws IOException, SQLException {
    Storage.Meta meta = meta(uniqueKey);
    Connection db = open(dir.resolve(uniqueKey).resolve(objectId + ".sqlite"));
    try {
      return new Storage(db, meta, objectId, name);
    } catch (RuntimeException e) {
      db.close();
      throw e;
    }
  }

  private static Connection open(Path path) throws SQLException {
    Connection db = new org.sqlite.JDBC().connect("jdbc:sqlite:" + path, new Properties());
    try {
      for (String pragma :
          List.of(
              "PRAGMA busy_timeout = 5000",
              "PRAGMA journal_mode = WAL",
              "PRAGMA synchronous = NORMAL")) {
        try (var statement = db.createStatement()) {
          statement.execute(pragma);
        }
      }
    } catch (SQLException e) {
      db.close();
      throw e;
    }
    return db;
  }

  private JsonArray alarms() {
    String component = env.getenv("OPNGW_COMPONENT");
    Set<String> keys = new TreeSet<>();
    lock.lock();
    try {
      keys.addAll(seen);
    } finally {
      lock.unlock();
    }
    for (DurableObjectNamespace ns : namespaces()) {
      if ("container".equals(ns.runtime())
          && classes.containsKey(ns.className())
          && ns.uniqueKey() != null
          && (component == null || component.isEmpty() || component.equals(ns.component()))) {
        keys.add(ns.uniqueKey());
      }
    }
    List<JsonValue> out = new ArrayList<>();
    for (String uniqueKey : keys) {
      if (!Files.exists(dir.resolve(uniqueKey).resolve("metadata.sqlite"))) {
        continue;
      }
      Storage.Meta meta;
      List<Object[]> rows;
      try {
        meta = meta(uniqueKey);
        meta.lock().lock();
        try {
          rows =
              Storage.rows(
                  meta.db(),
                  "SELECT actor_id, scheduled_time, actor_name FROM _cf_ALARM ORDER BY actor_id");
        } finally {
          meta.lock().unlock();
        }
      } catch (IOException | SQLException e) {
        continue;
      }
      for (Object[] row : rows) {
        out.add(
            JsonObject.builder()
                .put("namespace", uniqueKey)
                .put("id", (String) row[0])
                .put("name", row[2] == null ? JsonNull.INSTANCE : JsonString.of((String) row[2]))
                .put("time", Math.floorDiv(((Number) row[1]).longValue(), 1_000_000L))
                .build());
      }
    }
    return new JsonArray(out);
  }

  // --- answers ---------------------------------------------------------------------------------

  private static String alarmHeader(State state) {
    Long ns = state.storage().alarmNanos();
    return ns == null ? "none" : Long.toString(Math.floorDiv(ns, 1_000_000L));
  }

  private static InvocationResponse answer(State state, int status, JsonValue value) {
    Map<String, List<String>> alarm = Map.of("x-opngw-alarm", List.of(alarmHeader(state)));
    if (state.failed() != null) {
      return answer(500, exception(state.failed()), alarm);
    }
    return answer(status, value, alarm);
  }

  private static InvocationResponse answer(
      int status, JsonValue value, Map<String, List<String>> headers) {
    Map<String, List<String>> out = new LinkedHashMap<>(headers);
    if (value == null) {
      return new InvocationResponse(status, out, null);
    }
    out.put("content-type", List.of("application/json"));
    return new InvocationResponse(status, out, Json.writeBytes(value));
  }

  private static InvocationResponse problem(int status, String code, String message) {
    return answer(
        status,
        JsonObject.builder()
            .put("error", JsonObject.builder().put("code", code).put("message", message).build())
            .build(),
        Map.of());
  }

  private static JsonObject exception(Throwable error) {
    String name;
    String message;
    if (error instanceof ObjectException o) {
      name = o.name() == null || o.name().isEmpty() ? "Error" : o.name();
      message = o.message() == null ? "" : o.message();
    } else {
      name = error.getClass().getSimpleName();
      message = error.getMessage() == null ? "" : error.getMessage();
    }
    return JsonObject.builder()
        .put("exception", JsonObject.builder().put("name", name).put("message", message).build())
        .build();
  }

  private static JsonArray strings(List<String> values) {
    return new JsonArray(values.stream().map(v -> (JsonValue) JsonString.of(v)).toList());
  }

  private static String header(Map<String, List<String>> headers, String name) {
    for (Map.Entry<String, List<String>> h : headers.entrySet()) {
      if (h.getKey() != null && h.getKey().equalsIgnoreCase(name) && !h.getValue().isEmpty()) {
        return h.getValue().get(0);
      }
    }
    return null;
  }

  /** Percent-decodes UTF-8 (a malformed escape stays as it is). */
  static String percentDecode(String s) {
    if (s.indexOf('%') < 0) {
      return s;
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] in = s.getBytes(StandardCharsets.UTF_8);
    for (int i = 0; i < in.length; i++) {
      if (in[i] == '%' && i + 2 < in.length) {
        int hi = Character.digit(in[i + 1], 16);
        int lo = Character.digit(in[i + 2], 16);
        if (hi >= 0 && lo >= 0) {
          out.write(hi * 16 + lo);
          i += 2;
          continue;
        }
      }
      out.write(in[i]);
    }
    return out.toString(StandardCharsets.UTF_8);
  }

  @Override
  public String toString() {
    return "ObjectHost(" + classNames() + ")";
  }

  /** A builder of an {@link ObjectHost}. */
  public static final class Builder {
    private final Env env;
    private final Map<String, Registered> classes = new LinkedHashMap<>();
    private Path directory;
    private Duration evictAfter = Duration.ofSeconds(10);
    private Duration blockTimeout = Duration.ofSeconds(30);

    private Builder(Env env) {
      this.env = Objects.requireNonNull(env, "env");
    }

    /**
     * Registers a class under its simple name ({@code Counter}), the {@code class_name} of its
     * namespaces.
     *
     * @param type the class
     * @param factory makes its instances, usually its constructor ({@code Counter::new})
     */
    public <T extends DurableObject> Builder register(Class<T> type, ObjectFactory<T> factory) {
      return register(type.getSimpleName(), type, factory);
    }

    /**
     * Registers a class under {@code className}.
     *
     * @param className the {@code class_name} of its namespaces
     * @param type the class
     * @param factory makes its instances, usually its constructor ({@code Counter::new})
     */
    public <T extends DurableObject> Builder register(
        String className, Class<T> type, ObjectFactory<T> factory) {
      Objects.requireNonNull(className, "className");
      Objects.requireNonNull(factory, "factory");
      classes.put(className, new Registered(type, factory, rpcMethods(type)));
      return this;
    }

    /**
     * The objects directory (default {@code OPNGW_OBJECTS_DIR} or {@value
     * ObjectHost#DEFAULT_OBJECTS_DIR}).
     */
    public Builder directory(Path value) {
      this.directory = value;
      return this;
    }

    /** How long an object stays in memory after its last event (workerd's 10 s; for tests). */
    public Builder evictAfter(Duration value) {
      this.evictAfter = Objects.requireNonNull(value, "evictAfter");
      return this;
    }

    /** How long {@link State#blockConcurrencyWhile} may run (Cloudflare's 30 s; for tests). */
    public Builder blockConcurrencyTimeout(Duration value) {
      this.blockTimeout = Objects.requireNonNull(value, "blockConcurrencyTimeout");
      return this;
    }

    /** The class host. */
    public ObjectHost build() {
      return new ObjectHost(this);
    }
  }
}

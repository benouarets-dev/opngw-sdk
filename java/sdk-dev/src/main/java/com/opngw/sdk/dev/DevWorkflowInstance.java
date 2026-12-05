package com.opngw.sdk.dev;

import com.opngw.sdk.BusyException;
import com.opngw.sdk.InstanceFinishedException;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNull;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One instance of a workflow in a {@link WorkflowEngine}: its status, steps, events and answers,
 * with the calls of opngw's workflow binding ({@link #sendEvent}, {@link #pause}, {@link #resume},
 * {@link #terminate}, {@link #restart}) and {@link #run()}, which sees it through on the engine's
 * clock. Safe for concurrent use.
 *
 * <p>Statuses: {@code queued}, {@code running}, {@code sleeping}, {@code waiting}, {@code
 * retrying}, {@code paused}, {@code complete}, {@code errored} and {@code terminated}; the bindings
 * RPC reports sleeping as {@code waiting} and retrying as {@code running}.
 */
public final class DevWorkflowInstance {
  /** The most calls one instance gets (opngw's engine: then it errors). */
  static final int MAX_CALLS = 10_000;

  private static final long RETRY_DELAY_MS = 10_000;
  private static final long MIN_RETRY_MS = 1_000;
  private static final long MAX_RETRY_MS = 3_600_000;
  private static final int MAX_STEP_RETRIES = 100;
  private static final long WAIT_TIMEOUT_MS = 86_400_000;
  private static final Duration MAX_SLEEP = Duration.ofDays(365);
  private static final int MAX_STEPS = 1024;

  private record Event(String type, JsonValue payload) {}

  private final WorkflowEngine engine;
  private final String id;
  private final JsonValue params;
  private final Instant createdAt;
  private final ReentrantLock lock = new ReentrantLock();
  private String status = "queued";
  private JsonValue output;
  private String error;
  private int attempt;
  private int calls;
  private Instant nextAt;
  private String waitStep;
  private String waitEvent;
  private Map<String, DevWorkflowStep> steps = new LinkedHashMap<>();
  private List<Event> events = new ArrayList<>();
  private List<JsonObject> answers = new ArrayList<>();
  private String pausedFrom = "queued";
  private boolean busy;

  DevWorkflowInstance(WorkflowEngine engine, String id, JsonValue params) {
    this.engine = engine;
    this.id = id;
    this.params = params;
    this.createdAt = engine.clock().now();
    this.nextAt = createdAt;
  }

  /** The engine. */
  public WorkflowEngine engine() {
    return engine;
  }

  /** The instance's id. */
  public String id() {
    return id;
  }

  /** The params it was created with ({@link JsonNull} for none). */
  public JsonValue params() {
    return params;
  }

  /** When it was created, on the engine's clock. */
  public Instant createdAt() {
    return createdAt;
  }

  /** The status (see the class description). */
  public String status() {
    lock.lock();
    try {
      return status;
    } finally {
      lock.unlock();
    }
  }

  /** The output once {@code complete}; {@code null} before. */
  public JsonValue output() {
    lock.lock();
    try {
      return output;
    } finally {
      lock.unlock();
    }
  }

  /** The output converted to {@code type}; {@code null} before it completed. */
  public <T> T outputAs(Class<T> type) {
    JsonValue out = output();
    return out == null ? null : Json.to(out, type);
  }

  /** Why it errored, or the failure of the last call while it is retried; {@code null} else. */
  public String error() {
    lock.lock();
    try {
      return error;
    } finally {
      lock.unlock();
    }
  }

  /** How often it was called. */
  public int calls() {
    lock.lock();
    try {
      return calls;
    } finally {
      lock.unlock();
    }
  }

  /** When it is called next (a sleep's end, a retry, a wait's timeout); empty when never. */
  public Optional<Instant> nextAt() {
    lock.lock();
    try {
      return Optional.ofNullable(nextAt);
    } finally {
      lock.unlock();
    }
  }

  /** The steps as recorded, in the order they first appeared. */
  public List<DevWorkflowStep> steps() {
    lock.lock();
    try {
      return List.copyOf(steps.values());
    } finally {
      lock.unlock();
    }
  }

  /** The answers of the calls (each {@code {steps, next}}), oldest first. */
  public List<JsonObject> answers() {
    lock.lock();
    try {
      return List.copyOf(answers);
    } finally {
      lock.unlock();
    }
  }

  /** Whether it is {@code complete}, {@code errored} or {@code terminated}. */
  public boolean ended() {
    String s = status();
    return ended(s);
  }

  private static boolean ended(String s) {
    return s.equals("complete") || s.equals("errored") || s.equals("terminated");
  }

  /** Whether a call is due at the engine's time. */
  public boolean due() {
    lock.lock();
    try {
      if (busy || ended(status) || status.equals("paused") || nextAt == null) {
        return false;
      }
      return !nextAt.isAfter(engine.clock().now());
    } finally {
      lock.unlock();
    }
  }

  private InstanceFinishedException finished() {
    return new InstanceFinishedException(
        "instance_finished", "instance " + id + " has ended", 409, null);
  }

  /**
   * Delivers an event, as {@code POST …/instances/{id}/events} does; {@code payload} is any value
   * with a JSON form.
   *
   * @throws InstanceFinishedException after the instance ended
   */
  public void sendEvent(String type, Object payload) {
    JsonValue value = payload == null ? JsonNull.INSTANCE : Json.from(payload);
    lock.lock();
    try {
      if (ended(status)) {
        throw finished();
      }
      events.add(new Event(type, value));
      if (status.equals("waiting") && type.equals(waitEvent)) {
        nextAt = engine.clock().now();
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * Pauses it: no calls until {@link #resume()} (a call under way finishes).
   *
   * @throws InstanceFinishedException after the instance ended
   */
  public void pause() {
    lock.lock();
    try {
      if (ended(status)) {
        throw finished();
      }
      if (!status.equals("paused")) {
        pausedFrom = status;
        status = "paused";
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * Resumes a paused instance.
   *
   * @throws InstanceFinishedException after the instance ended
   */
  public void resume() {
    lock.lock();
    try {
      if (ended(status)) {
        throw finished();
      }
      if (status.equals("paused")) {
        status = pausedFrom;
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * Ends it as {@code terminated}.
   *
   * @throws InstanceFinishedException after the instance ended
   */
  public void terminate() {
    lock.lock();
    try {
      if (ended(status)) {
        throw finished();
      }
      status = "terminated";
      nextAt = null;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Starts it over with its params: no steps, events or answers, {@code queued} now.
   *
   * @throws BusyException while a call is under way
   */
  public void restart() {
    lock.lock();
    try {
      if (busy) {
        throw new BusyException("busy", "instance " + id + " is busy", 409, null);
      }
      status = "queued";
      output = null;
      error = null;
      attempt = 0;
      calls = 0;
      nextAt = engine.clock().now();
      waitStep = null;
      waitEvent = null;
      steps = new LinkedHashMap<>();
      events = new ArrayList<>();
      answers = new ArrayList<>();
    } finally {
      lock.unlock();
    }
  }

  private void record(DevWorkflowStep step) {
    steps.put(step.name(), step);
    if (steps.size() > MAX_STEPS) {
      throw new IllegalStateException("more than " + MAX_STEPS + " steps");
    }
  }

  private Event take(String type) {
    for (int i = 0; i < events.size(); i++) {
      if (events.get(i).type().equals(type)) {
        return events.remove(i);
      }
    }
    return null;
  }

  private void finish(String s) {
    status = s;
    nextAt = null;
  }

  private static long clamp(long ms) {
    return Math.min(Math.max(ms, MIN_RETRY_MS), MAX_RETRY_MS);
  }

  static long backoff(long baseMs, String backoff, int attempt) {
    int n = Math.max(attempt, 1);
    long start = clamp(baseMs);
    if (backoff.equals("constant")) {
      return start;
    }
    if (backoff.equals("linear")) {
      return clamp(saturate((double) start * n));
    }
    return clamp(saturate(start * Math.pow(2, Math.min(n - 1, 30))));
  }

  private static long saturate(double ms) {
    return ms >= Long.MAX_VALUE ? Long.MAX_VALUE : (long) ms;
  }

  /** One call of the engine, and what follows from its answer. */
  public void call() {
    Instant now;
    byte[] body;
    lock.lock();
    try {
      if (busy || ended(status) || status.equals("paused")) {
        return;
      }
      now = engine.clock().now();
      if (calls >= MAX_CALLS) {
        error =
            "invocation_limit: the instance was called "
                + calls
                + " times, the most one instance may be called; retry or restart it to go on";
        finish("errored");
        return;
      }
      if (waitStep != null) {
        String name = waitStep;
        if (status.equals("sleeping")) {
          record(new DevWorkflowStep(name, "complete", JsonNull.INSTANCE, null, 1));
        } else if (status.equals("waiting")) {
          Event found = take(waitEvent);
          if (found != null) {
            record(new DevWorkflowStep(name, "complete", found.payload(), null, 1));
          } else if (nextAt != null && !nextAt.isAfter(now)) {
            record(new DevWorkflowStep(name, "failed", null, "timeout", 1));
          } else {
            return;
          }
        }
        waitStep = null;
        waitEvent = null;
      }
      calls++;
      busy = true;
      status = "running";
      JsonObject.Builder done = JsonObject.builder();
      for (DevWorkflowStep s : steps.values()) {
        if (s.status().equals("complete")) {
          done.put(
              s.name(),
              JsonObject.builder()
                  .put("output", s.output() == null ? JsonNull.INSTANCE : s.output())
                  .build());
        } else if (s.status().equals("failed")) {
          JsonObject.Builder f = JsonObject.builder();
          if (s.error() != null) {
            f.put("error", s.error());
          }
          done.put(s.name(), f.put("attempts", s.attempts()).build());
        }
      }
      body =
          Json.writeBytes(
              JsonObject.builder()
                  .put("version", 1)
                  .put("workflow", engine.name())
                  .put(
                      "instance",
                      JsonObject.builder()
                          .put("id", id)
                          .put("params", params)
                          .put("created_at", Util.iso(createdAt.toEpochMilli()))
                          .build())
                  .put("steps", done.build())
                  .build());
    } finally {
      lock.unlock();
    }
    JsonObject answer = null;
    String problem = "";
    try {
      InvocationTarget.Answer a = engine.caller().call(body);
      if (a == null) {
        problem = "no answer";
      } else if (a.status() != 200) {
        problem = "status " + a.status() + ": " + new String(a.body(), StandardCharsets.UTF_8);
      } else {
        try {
          if (Json.parse(a.body()) instanceof JsonObject o) {
            answer = o;
          }
        } catch (JsonException e) {
          problem = "the answer is not JSON: " + e.getMessage();
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      problem = "interrupted";
    } catch (Exception e) {
      problem = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }
    lock.lock();
    try {
      busy = false;
      if (status.equals("terminated")) {
        return;
      }
      boolean paused = status.equals("paused");
      if (answer == null || !(answer.get("next") instanceof JsonObject)) {
        attempt++;
        error = problem.isEmpty() ? "invalid answer" : problem;
        if (attempt > engine.retries()) {
          finish("errored");
        } else {
          status = "retrying";
          nextAt = now.plusMillis(backoff(RETRY_DELAY_MS, "exponential", attempt));
        }
      } else {
        answers.add(answer);
        attempt = 0;
        error = null;
        try {
          apply(answer, now);
        } catch (RuntimeException e) {
          error = e.getMessage() != null ? e.getMessage() : e.toString();
          finish("errored");
        }
      }
      if (paused && !ended(status)) {
        pausedFrom = status;
        status = "paused";
      }
    } finally {
      lock.unlock();
    }
  }

  private int attempts(String name) {
    DevWorkflowStep s = steps.get(name);
    return s != null ? s.attempts() + 1 : 1;
  }

  private static String text(JsonValue v, String what) {
    if (v instanceof JsonString s) {
      return s.value();
    }
    throw new IllegalStateException("the answer's " + what + " is not a string");
  }

  private static String message(JsonValue v) {
    if (v == null || v.isNull()) {
      return null;
    }
    return v instanceof JsonString s ? s.value() : Json.write(v);
  }

  private static double number(JsonValue v, String what) {
    if (v instanceof JsonNumber n) {
      return n.doubleValue();
    }
    throw new IllegalStateException("the answer's " + what + " is not a number");
  }

  private void apply(JsonObject answer, Instant now) {
    int finished = 0;
    if (answer.get("steps") instanceof JsonArray list) {
      for (JsonValue d : list.elements()) {
        String name = text(d.get("name"), "step name");
        DevWorkflowStep previous = steps.get(name);
        if (previous != null && previous.status().equals("complete")) {
          continue;
        }
        JsonValue out = d.get("output");
        record(
            new DevWorkflowStep(
                name, "complete", out == null ? JsonNull.INSTANCE : out, null, attempts(name)));
        finished++;
      }
    }
    JsonObject n = (JsonObject) answer.get("next");
    String kind = n.get("kind") instanceof JsonString s ? s.value() : null;
    if (kind == null) {
      throw new IllegalStateException("unknown next kind null");
    }
    switch (kind) {
      case "continue" -> {
        status = "queued";
        nextAt = finished > 0 ? now : now.plusMillis(MIN_RETRY_MS);
      }
      case "sleep" -> {
        String name = text(n.get("name"), "sleep name");
        Instant until;
        try {
          until = OffsetDateTime.parse(text(n.get("until"), "until")).toInstant();
        } catch (DateTimeParseException e) {
          throw new IllegalStateException("the answer's until is no time: " + e.getMessage(), e);
        }
        if (until.isBefore(now)) {
          until = now;
        }
        if (until.isAfter(now.plus(MAX_SLEEP))) {
          until = now.plus(MAX_SLEEP);
        }
        record(new DevWorkflowStep(name, "sleeping", null, null, attempts(name)));
        status = "sleeping";
        nextAt = until;
        waitStep = name;
      }
      case "wait" -> {
        String name = text(n.get("name"), "wait name");
        String event = text(n.get("event"), "event");
        Event found = take(event);
        if (found != null) {
          record(new DevWorkflowStep(name, "complete", found.payload(), null, attempts(name)));
          status = "queued";
          nextAt = now;
          return;
        }
        record(new DevWorkflowStep(name, "waiting", null, null, attempts(name)));
        JsonValue t = n.get("timeout_ms");
        double timeout = t != null && !t.isNull() ? number(t, "timeout_ms") : WAIT_TIMEOUT_MS;
        status = "waiting";
        nextAt = now.plusMillis(saturate(Math.min(timeout, MAX_SLEEP.toMillis())));
        waitStep = name;
        waitEvent = event;
      }
      case "retry" -> {
        String name = text(n.get("name"), "retry name");
        DevWorkflowStep previous = steps.get(name);
        String why = message(n.get("error"));
        if (previous != null && previous.status().equals("failed") && previous.error() != null) {
          throw new IllegalStateException(
              "retries_exhausted: step '"
                  + name
                  + "' failed for good after "
                  + previous.attempts()
                  + " attempts and was answered with retry again: "
                  + why);
        }
        if (previous != null && previous.status().equals("complete")) {
          throw new IllegalStateException(
              "step '" + name + "' finished already and cannot be retried");
        }
        int failed = attempts(name);
        JsonValue retries = n.get("retries");
        JsonValue limitValue = retries == null ? null : retries.get("limit");
        long limit =
            limitValue == null ? engine.retries() : (long) number(limitValue, "retries.limit");
        limit = Math.min(limit, MAX_STEP_RETRIES);
        boolean exhausted = failed > limit;
        record(new DevWorkflowStep(name, "failed", null, exhausted ? why : null, failed));
        if (exhausted) {
          status = "queued";
          nextAt = now;
        } else {
          status = "retrying";
          error = why;
          JsonValue delay = retries == null ? null : retries.get("delay_ms");
          long base = delay == null ? RETRY_DELAY_MS : saturate(number(delay, "retries.delay_ms"));
          String backoff =
              retries != null && retries.get("backoff") instanceof JsonString b
                  ? b.value()
                  : "exponential";
          nextAt = now.plusMillis(backoff(base, backoff, failed));
        }
      }
      case "complete" -> {
        JsonValue out = n.get("output");
        output = out == null ? JsonNull.INSTANCE : out;
        finish("complete");
      }
      case "fail" -> {
        error = message(n.get("error"));
        finish("errored");
      }
      default -> throw new IllegalStateException("unknown next kind '" + kind + "'");
    }
  }

  /** {@link #run(boolean, int)} without timeouts and with the engine's limit of calls. */
  public DevWorkflowInstance run() {
    return run(false, MAX_CALLS + 1);
  }

  /** {@link #run(boolean, int)} with the engine's limit of calls. */
  public DevWorkflowInstance run(boolean timeouts) {
    return run(timeouts, MAX_CALLS + 1);
  }

  /**
   * Calls the instance until it ends or waits for an event that has not come. On a virtual clock it
   * moves the clock to each sleep's or retry's end; on the real clock it waits for them.
   *
   * @param timeouts let a wait for an event that has not come run into its timeout as well
   * @param maxCalls bounds the calls
   * @return this instance
   * @throws IllegalStateException when it made more than {@code maxCalls} calls, or the thread was
   *     interrupted while it waited (the interrupt flag is kept)
   */
  public DevWorkflowInstance run(boolean timeouts, int maxCalls) {
    DevClock clock = engine.clock();
    for (int i = 0; i < maxCalls; i++) {
      String s;
      Instant next;
      boolean pending = false;
      lock.lock();
      try {
        s = status;
        next = nextAt;
        for (Event e : events) {
          pending = pending || e.type().equals(waitEvent);
        }
      } finally {
        lock.unlock();
      }
      if (ended(s) || s.equals("paused")) {
        return this;
      }
      boolean later = next != null && next.isAfter(clock.now());
      if (s.equals("waiting") && !pending && !timeouts && later) {
        return this;
      }
      if (later && !(s.equals("waiting") && pending)) {
        if (clock.isVirtual()) {
          clock.set(next);
        } else {
          try {
            Thread.sleep(Math.max(0, Duration.between(clock.now(), next).toMillis()));
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("dev: interrupted", e);
          }
        }
      }
      call();
    }
    if (ended()) {
      return this;
    }
    throw new IllegalStateException("dev: the workflow made more than " + maxCalls + " calls");
  }

  @Override
  public String toString() {
    return "DevWorkflowInstance[" + id + ", " + status() + "]";
  }
}

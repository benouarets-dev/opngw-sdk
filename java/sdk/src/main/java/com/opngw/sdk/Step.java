package com.opngw.sdk;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNull;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The durable points of one call of a workflow (Cloudflare's {@code WorkflowStep}): {@link
 * #run(String, Callable)} ({@code step.do}), {@link #sleep(String, Duration)}, {@link
 * #sleepUntil(String, Instant)} and {@link #waitForEvent(String, String, Duration)}. Safe to use
 * from several threads: steps may run in parallel (on virtual threads, for example); a step whose
 * name already runs in another thread waits for that one's outcome.
 *
 * <p>A step's output goes through JSON ({@link Json#from(Object)}), so the first run returns what a
 * replay will. Step names and event types are 1–256 characters.
 */
public final class Step {
  /** The longest step name, in characters. */
  public static final int MAX_STEP_NAME = 256;

  /** The largest output of one step (JSON): the answer must fit in 1 MiB with its envelope. */
  public static final int MAX_STEP_OUTPUT = Invocations.MAX_INVOCATION_BODY - 4096;

  /** Once new steps of a call produced this much output, the next new step waits for a new call. */
  static final int CALL_OUTPUT_BUDGET = 256 << 10;

  private static final JsonObject CONTINUE = JsonObject.builder().put("kind", "continue").build();
  private static final DateTimeFormatter UNTIL =
      DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
          .withZone(ZoneOffset.UTC);
  private static final Pattern DURATION =
      Pattern.compile("^\\s*(\\d+(?:\\.\\d+)?)\\s*([a-z]+?)s?\\s*$", Pattern.CASE_INSENSITIVE);
  private static final Map<String, Long> UNITS =
      Map.of(
          "millisecond", 0L,
          "second", 1L,
          "minute", 60L,
          "hour", 3600L,
          "day", 86400L,
          "week", 7 * 86400L,
          "month", 30 * 86400L,
          "year", 365 * 86400L);

  /** A step this call finished: its name, output and share of the answer's size. */
  record Done(String name, JsonValue output, int size) {}

  private final Map<String, JsonValue> recorded;
  private final Clock clock;
  private final ReentrantLock lock = new ReentrantLock();
  private final Condition idle = lock.newCondition();
  private final List<Done> done = new ArrayList<>();
  private final Map<String, JsonValue> outputs = new HashMap<>();
  private final Map<String, CountDownLatch> started = new HashMap<>();
  private int spent;
  private int running;
  private JsonObject next;

  Step(Map<String, JsonValue> recorded, Clock clock) {
    this.recorded = recorded;
    this.clock = clock;
  }

  // --- steps -----------------------------------------------------------------------------------

  /**
   * Runs {@code fn} once as the step {@code name} (with the component's retries) and returns its
   * output as JSON; later calls return the recorded output without calling {@code fn}. A step out
   * of retries throws {@link WorkflowStepException} here, in this and every later call.
   *
   * @throws IllegalArgumentException for a name that is not 1–256 characters
   */
  public JsonValue run(String name, Callable<?> fn) {
    return run(name, StepConfig.defaults(), fn);
  }

  /**
   * Runs {@code fn} once as the step {@code name} with its own retries and timeout; see {@link
   * #run(String, Callable)}. A {@link NonRetryableException} (also as a cause) fails the step at
   * once.
   */
  public JsonValue run(String name, StepConfig config, Callable<?> fn) {
    checkName(name);
    Objects.requireNonNull(fn, "fn");
    StepConfig c = config == null ? StepConfig.defaults() : config;
    CountDownLatch mine = null;
    while (mine == null) {
      JsonValue found = replayed(name);
      if (found != null) {
        return found;
      }
      CountDownLatch other;
      lock.lock();
      try {
        if (next != null) {
          throw new WorkflowSuspended();
        }
        other = started.get(name);
        if (other == null) {
          if (spent >= CALL_OUTPUT_BUDGET) {
            next = CONTINUE;
            throw new WorkflowSuspended();
          }
          mine = new CountDownLatch(1);
          started.put(name, mine);
          running++;
        }
      } finally {
        lock.unlock();
      }
      if (other != null) {
        // The same name runs in another thread: its outcome is this one's.
        awaitUninterruptibly(other);
      }
    }
    return attempt(name, fn, c, mine);
  }

  /**
   * {@link #run(String, Callable)} with the output as {@code type} (see {@link Json#to(JsonValue,
   * Class)}).
   *
   * @throws com.opngw.sdk.json.JsonException when the output does not fit the type
   */
  public <T> T run(String name, Class<T> type, Callable<? extends T> fn) {
    return Json.to(run(name, StepConfig.defaults(), fn), type);
  }

  /** {@link #run(String, StepConfig, Callable)} with the output as {@code type}. */
  public <T> T run(String name, Class<T> type, StepConfig config, Callable<? extends T> fn) {
    return Json.to(run(name, config, fn), type);
  }

  private JsonValue attempt(
      String name, Callable<?> fn, StepConfig config, CountDownLatch finished) {
    Throwable failure = null;
    JsonValue value = null;
    int size = 0;
    try {
      Object result =
          config.timeout() != null ? callWithTimeout(name, fn, config.timeout()) : fn.call();
      try {
        value = Json.from(result);
      } catch (JsonException e) {
        throw new NonRetryableException(
            "the output of step " + name + " is not JSON: " + e.getMessage(), e);
      }
      size = Json.writeBytes(value).length;
      if (size > MAX_STEP_OUTPUT) {
        throw new NonRetryableException("the output of step " + name + " is larger than 1 MiB");
      }
    } catch (WorkflowSuspended | VirtualMachineError e) {
      value = null;
      throw e;
    } catch (Throwable e) {
      failure = e;
    } finally {
      lock.lock();
      try {
        if (failure == null && value != null) {
          // Kept even when another step suspended the call meanwhile: it ran.
          done.add(new Done(name, value, size + utf8Length(name) + 32));
          outputs.put(name, value);
          spent += size;
        }
        running--;
        idle.signalAll();
      } finally {
        lock.unlock();
      }
      finished.countDown();
    }
    if (failure != null) {
      throw suspend(failure(name, failure, config));
    }
    return value;
  }

  /**
   * Sleeps for {@code duration} (at most 365 days); nothing runs meanwhile.
   *
   * @throws IllegalArgumentException for a negative duration
   */
  public void sleep(String name, Duration duration) {
    checkName(name);
    if (duration == null || duration.isNegative()) {
      throw new IllegalArgumentException("invalid duration " + duration);
    }
    if (replayed(name) != null) {
      return;
    }
    throw suspend(sleepNext(name, clock.instant().plus(duration)));
  }

  /**
   * Sleeps for a duration written as text, as on Cloudflare: {@code "10 seconds"}, {@code "5
   * minutes"}, {@code "1 day"} (see {@link #parseDuration(String)}).
   */
  public void sleep(String name, String duration) {
    sleep(name, parseDuration(duration));
  }

  /** Sleeps until {@code at}. */
  public void sleepUntil(String name, Instant at) {
    checkName(name);
    Objects.requireNonNull(at, "at");
    if (replayed(name) != null) {
      return;
    }
    throw suspend(sleepNext(name, at));
  }

  /**
   * Waits for an event of {@code type} sent to the instance ({@link
   * WorkflowInstance#sendEvent(String, Object)}) for the engine's 24 hours; see {@link
   * #waitForEvent(String, String, Duration)}.
   */
  public StepEvent waitForEvent(String name, String type) {
    return waitForEvent(name, type, null);
  }

  /**
   * Waits for an event of {@code type} sent to the instance; after {@code timeout} ({@code null}:
   * the engine's 24 hours) it throws {@link WorkflowStepException} ({@link
   * WorkflowStepException#isTimeout()}).
   *
   * @throws IllegalArgumentException for a name or type that is not 1–256 characters
   */
  public StepEvent waitForEvent(String name, String type, Duration timeout) {
    checkName(name);
    if (type == null || type.isEmpty() || type.codePointCount(0, type.length()) > MAX_STEP_NAME) {
      throw new IllegalArgumentException(
          "waitForEvent " + name + ": a type of 1–" + MAX_STEP_NAME + " characters");
    }
    if (timeout != null && timeout.isNegative()) {
      throw new IllegalArgumentException("invalid duration " + timeout);
    }
    JsonObject.Builder wait =
        JsonObject.builder().put("kind", "wait").put("name", name).put("event", type);
    if (timeout != null) {
      wait.put("timeout_ms", millis(timeout));
    }
    JsonValue payload = replayed(name);
    if (payload != null) {
      return new StepEvent(type, payload);
    }
    throw suspend(wait.build());
  }

  /**
   * A duration written as text: a number and a unit ({@code millisecond}, {@code second}, {@code
   * minute}, {@code hour}, {@code day}, {@code week}, {@code month} of 30 days, {@code year} of 365
   * days; singular or plural, any case), e.g. {@code "1.5 hours"} or {@code "500 milliseconds"}.
   *
   * @throws IllegalArgumentException for other text
   */
  public static Duration parseDuration(String text) {
    Matcher m = text == null ? null : DURATION.matcher(text);
    Long unit = m != null && m.matches() ? UNITS.get(m.group(2).toLowerCase(Locale.ROOT)) : null;
    if (unit == null) {
      throw new IllegalArgumentException("invalid duration " + text);
    }
    BigDecimal number = new BigDecimal(m.group(1));
    BigDecimal nanos =
        unit == 0
            ? number.multiply(BigDecimal.valueOf(1_000_000L))
            : number
                .multiply(BigDecimal.valueOf(unit))
                .multiply(BigDecimal.valueOf(1_000_000_000L));
    BigDecimal[] parts =
        nanos
            .setScale(0, RoundingMode.HALF_UP)
            .divideAndRemainder(BigDecimal.valueOf(1_000_000_000L));
    return Duration.ofSeconds(parts[0].longValueExact(), parts[1].longValueExact());
  }

  // --- the call's state ------------------------------------------------------------------------

  /** The recorded output of a step ({@code null}: none), or its recorded error thrown. */
  private JsonValue replayed(String name) {
    lock.lock();
    try {
      JsonValue mine = outputs.get(name);
      if (mine != null) {
        return mine;
      }
    } finally {
      lock.unlock();
    }
    if (recorded.get(name) instanceof JsonObject step) {
      if (step.has("output")) {
        return step.get("output");
      }
      JsonValue error = step.get("error");
      if (error != null && !error.isNull()) {
        int attempts = 1;
        if (step.get("attempts") instanceof JsonNumber n && n.isInteger()) {
          try {
            attempts = n.intValue();
          } catch (JsonException e) {
            attempts = 1;
          }
        }
        String message = error instanceof JsonString s ? s.value() : Json.write(error);
        throw new WorkflowStepException(name, message, attempts == 0 ? 1 : attempts);
      }
    }
    return null;
  }

  /** Records what comes next (the first one wins) and returns the error that ends the code. */
  private WorkflowSuspended suspend(JsonObject what) {
    lock.lock();
    try {
      if (next == null) {
        next = what;
      }
    } finally {
      lock.unlock();
    }
    return new WorkflowSuspended();
  }

  /** Waits until no step runs any more (steps of other threads finish first). */
  void awaitIdle() {
    lock.lock();
    try {
      boolean interrupted = false;
      while (running > 0) {
        try {
          idle.await();
        } catch (InterruptedException e) {
          interrupted = true;
        }
      }
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * The answer once the workflow returned ({@code ok} with {@code value}), threw ({@code error}) or
   * was suspended ({@code suspended}).
   */
  JsonObject answer(boolean suspended, Object value, Throwable error) {
    JsonObject nxt;
    List<Done> finished;
    lock.lock();
    try {
      nxt = next;
      finished = new ArrayList<>(done);
    } finally {
      lock.unlock();
    }
    JsonObject result;
    if (nxt != null) {
      result = nxt;
    } else if (suspended) {
      result = CONTINUE;
    } else if (error != null) {
      result = fail(message(error));
    } else {
      result = complete(value);
    }
    // Keep the answer within 1 MiB: steps that do not fit run again in the next call.
    long size = Json.writeBytes(result).length + 64L;
    for (Done d : finished) {
      size += d.size();
    }
    while (size > Invocations.MAX_INVOCATION_BODY && finished.size() > 1) {
      size -= finished.remove(finished.size() - 1).size();
      result = CONTINUE;
    }
    List<JsonValue> steps = new ArrayList<>(finished.size());
    for (Done d : finished) {
      steps.add(JsonObject.builder().put("name", d.name()).put("output", d.output()).build());
    }
    return JsonObject.builder().put("steps", new JsonArray(steps)).put("next", result).build();
  }

  // --- helpers ---------------------------------------------------------------------------------

  private static JsonObject complete(Object value) {
    JsonValue output;
    try {
      output = Json.from(value);
    } catch (JsonException e) {
      return fail("the output is not JSON: " + e.getMessage());
    }
    if (Json.writeBytes(output).length > MAX_STEP_OUTPUT) {
      return fail("the output is larger than 1 MiB");
    }
    return JsonObject.builder().put("kind", "complete").put("output", output).build();
  }

  private static JsonObject fail(String error) {
    return JsonObject.builder().put("kind", "fail").put("error", error).build();
  }

  private static JsonObject failure(String name, Throwable error, StepConfig config) {
    JsonObject.Builder out =
        JsonObject.builder().put("kind", "retry").put("name", name).put("error", message(error));
    for (Throwable e = error; e != null; e = e.getCause() == e ? null : e.getCause()) {
      if (e instanceof NonRetryableException) {
        // Limit 0: the engine records the error at once and the next call throws it here.
        return out.put("retries", JsonObject.builder().put("limit", 0).build()).build();
      }
    }
    RetryConfig retries = config.retries();
    if (retries != null) {
      JsonObject.Builder wire = JsonObject.builder().put("limit", retries.limit());
      if (retries.delay() != null) {
        wire.put("delay_ms", millis(retries.delay()));
      }
      if (retries.backoff() != null) {
        wire.put("backoff", retries.backoff().wireName());
      }
      out.put("retries", wire.build());
    }
    return out.build();
  }

  private static JsonObject sleepNext(String name, Instant at) {
    return JsonObject.builder()
        .put("kind", "sleep")
        .put("name", name)
        .put("until", UNTIL.format(at))
        .build();
  }

  /** An error's text as the engine keeps it: its message (else its class), at most 4 KiB. */
  static String message(Throwable error) {
    String text = error.getMessage();
    if (text == null || text.isEmpty()) {
      text = error.getClass().getSimpleName();
    }
    if (text.length() > 4096) {
      int end = Character.isHighSurrogate(text.charAt(4095)) ? 4095 : 4096;
      text = text.substring(0, end);
    }
    return text;
  }

  /** A duration in milliseconds, rounded. */
  static long millis(Duration d) {
    return Math.addExact(
        Math.multiplyExact(d.getSeconds(), 1000L), (d.getNano() + 500_000L) / 1_000_000L);
  }

  private static void checkName(String name) {
    if (name == null || name.isEmpty() || name.codePointCount(0, name.length()) > MAX_STEP_NAME) {
      throw new IllegalArgumentException(
          "step names are strings of 1–" + MAX_STEP_NAME + " characters");
    }
  }

  private static int utf8Length(String s) {
    return s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
  }

  private static void awaitUninterruptibly(CountDownLatch latch) {
    boolean interrupted = false;
    while (true) {
      try {
        latch.await();
        break;
      } catch (InterruptedException e) {
        interrupted = true;
      }
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  /** Runs {@code fn} on a virtual thread and gives up (interrupting it) after {@code timeout}. */
  private static Object callWithTimeout(String name, Callable<?> fn, Duration timeout)
      throws Exception {
    Object[] value = new Object[1];
    Throwable[] error = new Throwable[1];
    Thread thread =
        Thread.ofVirtual()
            .name("opngw-step-" + name)
            .start(
                () -> {
                  try {
                    value[0] = fn.call();
                  } catch (Throwable e) {
                    error[0] = e;
                  }
                });
    boolean finished;
    try {
      finished = thread.join(timeout);
    } catch (InterruptedException e) {
      thread.interrupt();
      Thread.currentThread().interrupt();
      throw e;
    }
    if (!finished) {
      thread.interrupt();
      throw new java.util.concurrent.TimeoutException(
          "step " + name + " took longer than " + seconds(timeout) + " s");
    }
    if (error[0] instanceof Exception e) {
      throw e;
    }
    if (error[0] instanceof Error e) {
      throw e;
    }
    return value[0];
  }

  private static String seconds(Duration d) {
    return BigDecimal.valueOf(d.getSeconds())
        .add(BigDecimal.valueOf(d.getNano(), 9))
        .stripTrailingZeros()
        .toPlainString();
  }

  /** An empty recorded-steps map for a call without steps. */
  static Map<String, JsonValue> steps(JsonValue value) {
    return value instanceof JsonObject o ? o.members() : Map.of();
  }

  /** JSON null for a missing value. */
  static JsonValue orNull(JsonValue value) {
    return value == null ? JsonNull.INSTANCE : value;
  }
}

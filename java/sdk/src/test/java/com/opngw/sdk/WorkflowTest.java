package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonNull;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Workflows against a small copy of opngw's engine (replay and apply, as workflows.rs does), the
 * cases of python/tests/test_workflows.py and workflow_test.go.
 */
class WorkflowTest {
  static final Instant NOW = Instant.parse("2026-12-04T10:00:00Z");

  /** The engine: records answers, sleeps at once, delivers events, counts retries. */
  static final class Engine {
    final Workflow workflow;
    final JsonValue params;
    final Map<String, JsonValue> events;
    final Map<String, JsonValue> steps = new LinkedHashMap<>();
    final Map<String, Integer> attempts = new LinkedHashMap<>();
    final List<JsonValue> log = new ArrayList<>();

    Engine(Workflow workflow, Object params, Map<String, JsonValue> events) {
      this.workflow = workflow;
      this.params = Json.from(params);
      this.events = events;
    }

    Engine(Workflow workflow) {
      this(workflow, null, Map.of());
    }

    JsonObject body() {
      return JsonObject.builder()
          .put("version", 1)
          .put("workflow", "checkout")
          .put(
              "instance",
              JsonObject.builder()
                  .put("id", "i1")
                  .put("params", params)
                  .put("created_at", "2026-12-04T09:00:00.000Z")
                  .build())
          .put("steps", new JsonObject(steps))
          .build();
    }

    JsonObject call() {
      return WorkflowRunner.run(workflow, body(), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    JsonValue run() {
      for (int i = 0; i < 30; i++) {
        JsonObject answer = call();
        for (JsonValue s : answer.getArray("steps").elements()) {
          String name = s.get("name").asString();
          assertTrue(!steps.containsKey(name), "step " + name + " ran twice");
          steps.put(name, JsonObject.builder().put("output", s.get("output")).build());
        }
        JsonValue next = answer.get("next");
        log.add(next);
        String kind = next.get("kind").asString();
        switch (kind) {
          case "complete", "fail" -> {
            return next;
          }
          case "sleep" ->
              steps.put(
                  next.get("name").asString(),
                  JsonObject.builder().put("output", JsonNull.INSTANCE).build());
          case "wait" -> {
            JsonValue payload = events.get(next.get("event").asString());
            steps.put(
                next.get("name").asString(),
                payload != null
                    ? JsonObject.builder().put("output", payload).build()
                    : JsonObject.builder().put("error", "timeout").put("attempts", 1).build());
          }
          case "retry" -> {
            String name = next.get("name").asString();
            int n = attempts.merge(name, 1, Integer::sum);
            JsonValue retries = next.get("retries");
            int limit = retries == null ? 2 : retries.get("limit").asInt();
            if (n > limit) {
              steps.put(
                  name,
                  JsonObject.builder().put("error", next.get("error")).put("attempts", n).build());
            }
          }
          default -> {}
        }
      }
      throw new AssertionError("the workflow did not end");
    }
  }

  static JsonValue json(String text) {
    return Json.parse(text);
  }

  @Test
  void stepsSleepWaitAndComplete() {
    Map<String, Integer> counts = new ConcurrentHashMap<>();
    Workflow flow =
        (event, step) -> {
          JsonValue reservation =
              step.run(
                  "reserve",
                  () -> {
                    counts.merge("reserve", 1, Integer::sum);
                    return Map.of("id", event.payload().get("order"));
                  });
          step.sleep("cool-off", "10 minutes");
          StepEvent approval = step.waitForEvent("approval", "approved", Duration.ofDays(1));
          step.sleepUntil("later", NOW.plus(Duration.ofDays(1)));
          Map<String, Object> out = new LinkedHashMap<>();
          out.put("reservation", reservation);
          out.put("by", approval.payload().get("by"));
          out.put("instance", event.instanceId());
          out.put("workflow", event.workflow());
          out.put("created", event.timestamp().toString());
          return out;
        };
    Engine engine =
        new Engine(flow, Map.of("order", 7), Map.of("approved", json("{\"by\": \"ops\"}")));
    assertEquals(
        json(
            "{\"kind\": \"complete\", \"output\": {\"reservation\": {\"id\": 7}, \"by\": \"ops\","
                + " \"instance\": \"i1\", \"workflow\": \"checkout\","
                + " \"created\": \"2026-12-04T09:00:00Z\"}}"),
        engine.run());
    assertEquals(Map.of("reserve", 1), counts);
    assertEquals(
        List.of(
            json(
                "{\"kind\": \"sleep\", \"name\": \"cool-off\","
                    + " \"until\": \"2026-12-04T10:10:00.000Z\"}"),
            json(
                "{\"kind\": \"wait\", \"name\": \"approval\", \"event\": \"approved\","
                    + " \"timeout_ms\": 86400000}"),
            json(
                "{\"kind\": \"sleep\", \"name\": \"later\","
                    + " \"until\": \"2026-12-05T10:00:00.000Z\"}")),
        engine.log.subList(0, 3));
  }

  @Test
  void retriesAndFailures() {
    AtomicInteger flaky = new AtomicInteger();
    AtomicInteger fatal = new AtomicInteger();
    List<Object> caught = new ArrayList<>();
    Workflow flow =
        (event, step) -> {
          try {
            step.run(
                "flaky",
                StepConfig.defaults()
                    .withRetries(2, Duration.ofSeconds(30), RetryConfig.Backoff.LINEAR),
                () -> {
                  throw new IllegalStateException("flaky " + flaky.incrementAndGet());
                });
          } catch (WorkflowStepException e) {
            caught.clear();
            caught.addAll(List.of(e.step(), e.message(), e.attempts()));
          }
          try {
            step.waitForEvent("never", "nothing", Duration.ofSeconds(60));
          } catch (WorkflowStepException e) {
            assertTrue(e.isTimeout());
          }
          step.run(
              "fatal",
              () -> {
                fatal.incrementAndGet();
                throw new NonRetryableException("no way");
              });
          return caught;
        };
    Engine engine = new Engine(flow);
    assertEquals(json("{\"kind\": \"fail\", \"error\": \"step fatal: no way\"}"), engine.run());
    assertEquals(3, flaky.get());
    assertEquals(1, fatal.get());
    assertEquals(List.of("flaky", "flaky 3", 3), caught);
    assertEquals(
        json(
            "{\"kind\": \"retry\", \"name\": \"flaky\", \"error\": \"flaky 1\","
                + " \"retries\": {\"limit\": 2, \"delay_ms\": 30000, \"backoff\": \"linear\"}}"),
        engine.log.get(0));
    assertEquals(
        json(
            "{\"kind\": \"wait\", \"name\": \"never\", \"event\": \"nothing\","
                + " \"timeout_ms\": 60000}"),
        engine.log.get(3));
    assertEquals(
        json(
            "{\"kind\": \"retry\", \"name\": \"fatal\", \"error\": \"no way\","
                + " \"retries\": {\"limit\": 0}}"),
        engine.log.get(4));
    assertEquals(json("{\"error\": \"flaky 3\", \"attempts\": 3}"), engine.steps.get("flaky"));
  }

  @Test
  void stepErrorsCanBeHandledAndCausesCount() {
    // workflow_test.go: a step out of retries is handled with another step.
    Workflow flow =
        (event, step) -> {
          try {
            return step.run(
                "ship",
                StepConfig.defaults().withRetries(RetryConfig.of(1)),
                () -> {
                  throw new IllegalStateException("no stock");
                });
          } catch (WorkflowStepException e) {
            assertEquals(2, e.attempts());
            return step.run("refund", () -> "refunded");
          }
        };
    assertEquals(
        json("{\"kind\": \"complete\", \"output\": \"refunded\"}"), new Engine(flow).run());
    // A NonRetryableException as the cause of another exception fails the step at once.
    Workflow wrapped =
        (event, step) ->
            step.run(
                "check",
                () -> {
                  throw new IllegalStateException(
                      "wrapped", new NonRetryableException("invalid order"));
                });
    Engine engine = new Engine(wrapped);
    assertEquals(json("{\"kind\": \"fail\", \"error\": \"step check: wrapped\"}"), engine.run());
    assertEquals(json("{\"limit\": 0}"), engine.log.get(0).get("retries"));
    Workflow boom =
        (event, step) -> {
          throw new IllegalStateException("boom");
        };
    assertEquals(json("{\"kind\": \"fail\", \"error\": \"boom\"}"), new Engine(boom).run());
  }

  @Test
  void timeoutsAndOutputs() {
    Workflow slow =
        (event, step) -> {
          step.run(
              "slow",
              StepConfig.defaults()
                  .withRetries(RetryConfig.of(0))
                  .withTimeout(Duration.ofMillis(50)),
              () -> {
                Thread.sleep(300);
                return "late";
              });
          return null;
        };
    JsonValue first = new Engine(slow).call().get("next");
    assertEquals("retry", first.get("kind").asString());
    assertTrue(first.get("error").asString().contains("took longer than 0.05 s"), first.toString());

    Workflow notJson =
        (event, step) -> {
          step.run("set", () -> new Object());
          return null;
        };
    assertEquals(json("{\"limit\": 0}"), new Engine(notJson).call().get("next").get("retries"));
    Workflow nan = (event, step) -> Double.NaN;
    assertEquals("fail", new Engine(nan).call().get("next").get("kind").asString());
    Workflow none = (event, step) -> null;
    assertEquals(
        json("{\"kind\": \"complete\", \"output\": null}"), new Engine(none).call().get("next"));
  }

  @Test
  void parallelStepsInThreads() {
    CyclicBarrier started = new CyclicBarrier(2);
    Workflow flow =
        (event, step) -> {
          try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<JsonValue>> futures = new ArrayList<>();
            for (String name : List.of("a", "b")) {
              futures.add(
                  pool.submit(
                      () ->
                          step.run(
                              name,
                              () -> {
                                started.await(5, TimeUnit.SECONDS);
                                if (name.equals("b")) {
                                  throw new IllegalStateException("b failed");
                                }
                                Thread.sleep(50);
                                return name;
                              })));
            }
            List<JsonValue> out = new ArrayList<>();
            for (Future<JsonValue> f : futures) {
              out.add(f.get());
            }
            return out;
          }
        };
    JsonObject answer = new Engine(flow).call();
    // b's failure suspends the call, a still finishes and its output is kept.
    assertEquals(json("[{\"name\": \"a\", \"output\": \"a\"}]"), answer.get("steps"));
    assertEquals("retry", answer.get("next").get("kind").asString());
    assertEquals("b", answer.get("next").get("name").asString());
  }

  @Test
  void entrypointTypedStepsAndEvents() {
    final class Checkout extends WorkflowEntrypoint<String> {
      Checkout(String env) {
        super(env);
      }

      @Override
      public Object run(WorkflowEvent event, Step step) {
        int doubled =
            step.run(
                "double",
                Integer.class,
                StepConfig.defaults().withRetries(RetryConfig.of(1)),
                () -> event.payloadAs(Integer.class) * 2);
        return List.of(doubled, env());
      }
    }
    assertEquals(
        json("{\"kind\": \"complete\", \"output\": [42, \"env\"]}"),
        new Engine(new Checkout("env"), 21, Map.of()).run());
    // A recorded null output replays as JSON null; a recorded event as its payload.
    Workflow replayed =
        (event, step) -> {
          JsonValue nothing = step.run("nothing", () -> 1);
          StepEvent e = step.waitForEvent("approval", "approved");
          return List.of(nothing, e.type(), e.payloadAs(String.class));
        };
    Engine engine = new Engine(replayed);
    engine.steps.put("nothing", json("{\"output\": null}"));
    engine.steps.put("approval", json("{\"output\": \"yes\"}"));
    engine.steps.put("other", json("{\"attempts\": 2}"));
    assertEquals(
        json("{\"kind\": \"complete\", \"output\": [null, \"approved\", \"yes\"]}"),
        engine.call().get("next"));
  }

  @Test
  void outputBudgetAndAnswerSize() {
    String big = "x".repeat(200 << 10);
    Workflow flow =
        (event, step) -> {
          List<Integer> out = new ArrayList<>();
          for (int i = 0; i < 4; i++) {
            out.add(step.run("s" + i, String.class, () -> big).length());
          }
          return out;
        };
    Engine engine = new Engine(flow);
    JsonObject first = engine.call();
    assertEquals(json("[\"s0\", \"s1\"]"), names(first));
    assertEquals(json("{\"kind\": \"continue\"}"), first.get("next"));
    assertEquals(
        json("{\"kind\": \"complete\", \"output\": [204800, 204800, 204800, 204800]}"),
        engine.run());

    String huge = "y".repeat(700 << 10);
    Workflow flow2 =
        (event, step) -> {
          step.run("one", () -> huge);
          step.run("two", () -> huge);
          return null;
        };
    JsonObject answer = new Engine(flow2).call();
    assertEquals(json("[\"one\"]"), names(answer));
    assertEquals(json("{\"kind\": \"continue\"}"), answer.get("next"));
    assertTrue(Json.writeBytes(answer).length <= Invocations.MAX_INVOCATION_BODY);
  }

  private static JsonValue names(JsonObject answer) {
    List<JsonValue> out = new ArrayList<>();
    for (JsonValue s : answer.getArray("steps").elements()) {
      out.add(s.get("name"));
    }
    return Json.from(out);
  }

  @Test
  void badCalls() {
    Workflow flow = (event, step) -> 1;
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> WorkflowRunner.run(flow, json("{\"version\": 2, \"instance\": {}}")));
    assertTrue(e.getMessage().contains("version"));
    e =
        assertThrows(
            IllegalArgumentException.class,
            () -> WorkflowRunner.run(flow, json("{\"version\": 1}")));
    assertTrue(e.getMessage().contains("instance"));
    e =
        assertThrows(
            IllegalArgumentException.class,
            () -> WorkflowRunner.run(flow, "{".getBytes(StandardCharsets.UTF_8)));
    assertTrue(e.getMessage().contains("JSON"));
    assertThrows(
        NullPointerException.class,
        () -> WorkflowRunner.run(null, json("{\"version\": 1, \"instance\": {}}")));

    Workflow badName = (event, step) -> step.run("", () -> 1);
    assertEquals("fail", new Engine(badName).call().get("next").get("kind").asString());
    Workflow badType = (event, step) -> step.waitForEvent("w", "");
    assertEquals("fail", new Engine(badType).call().get("next").get("kind").asString());

    assertEquals(Duration.ofSeconds(5400), Step.parseDuration("1.5 hours"));
    assertEquals(Duration.ofMillis(500), Step.parseDuration("500 milliseconds"));
    assertEquals(Duration.ofDays(1), Step.parseDuration(" 1 Day "));
    for (String bad : List.of("soon", "-1", "1 fortnight", "")) {
      assertThrows(IllegalArgumentException.class, () -> Step.parseDuration(bad), bad);
    }
    // The answer's payload and event fields.
    JsonObject answer =
        WorkflowRunner.run(
            (event, step) -> List.of(event.instanceId(), event.payload(), event.workflow()),
            json("{\"version\": 1, \"instance\": {\"id\": 5}}"));
    assertEquals(
        json("{\"kind\": \"complete\", \"output\": [\"5\", null, \"\"]}"), answer.get("next"));
    assertEquals(new JsonString("x"), Json.from("x"));
    assertEquals(JsonNumber.of(1), Json.from(1));
  }
}

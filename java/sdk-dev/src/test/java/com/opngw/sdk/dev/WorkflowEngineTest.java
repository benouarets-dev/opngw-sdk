package com.opngw.sdk.dev;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.opngw.sdk.BusyException;
import com.opngw.sdk.Env;
import com.opngw.sdk.InstanceExistsException;
import com.opngw.sdk.InstanceFinishedException;
import com.opngw.sdk.InstanceStatus;
import com.opngw.sdk.InvalidRequestException;
import com.opngw.sdk.Invocations;
import com.opngw.sdk.Kind;
import com.opngw.sdk.RetryConfig;
import com.opngw.sdk.StepConfig;
import com.opngw.sdk.StepEvent;
import com.opngw.sdk.Workflow;
import com.opngw.sdk.WorkflowInstance;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonValue;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The workflow test engine and the runtime's workflow bindings (test_dev.py, dev_test.go). */
class WorkflowEngineTest {
  static final Instant START = Instant.parse("2026-12-04T10:00:00Z");

  static final Workflow CHECKOUT =
      (event, step) -> {
        String id = event.payload().get("id").asString();
        JsonValue charged = step.run("charge", () -> "charged " + id);
        step.sleep("cool down", "1 hour");
        StepEvent approved = step.waitForEvent("approval", "approved", Duration.ofDays(1));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("charged", charged);
        out.put("approved", approved.payload());
        return out;
      };

  @Test
  void workflowsCronAndServiceBindings() {
    List<String> fires = Collections.synchronizedList(new ArrayList<>());
    Invocations inv =
        Invocations.builder()
            .token("tok")
            .scheduled(c -> fires.add(c.cron() + "@" + c.scheduledTime()))
            .workflow("checkout", CHECKOUT)
            .build();
    try (DevRuntime dev =
            DevRuntime.builder()
                .clock(DevClock.virtual(START))
                .token("tok")
                .invocations(inv)
                .cron("*/15 * * * *")
                .binding("checkout", DevBinding.of(Kind.WORKFLOW))
                .start();
        Env env = dev.env()) {
      WorkflowInstance instance = env.workflow("checkout").create("o-1", Map.of("id", "o-1"));
      dev.drain();
      assertEquals("waiting", instance.status().status());
      instance.sendEvent("approved", true);
      dev.drain();
      InstanceStatus status = instance.status();
      assertEquals("complete", status.status());
      assertEquals("{\"charged\":\"charged o-1\",\"approved\":true}", Json.write(status.output()));
      // The clock moved an hour (the sleep): the first tick noted 10:00, the next fires the
      // quarters of the last five minutes only, as opngw catches up.
      dev.tick();
      dev.scheduled("0 3 * * *");
      assertEquals("0 3 * * *@2026-12-04T11:00:00Z", fires.get(fires.size() - 1));
      DevWorkflowInstance kept = dev.workflow("checkout").instance("o-1");
      assertEquals(List.of("charge", "cool down", "approval"), names(kept));
      assertThrows(IllegalArgumentException.class, () -> dev.workflow("nope"));
    }
  }

  static List<String> names(DevWorkflowInstance i) {
    return i.steps().stream().map(DevWorkflowStep::name).toList();
  }

  @Test
  void workflowEngineRetries() {
    AtomicInteger attempts = new AtomicInteger();
    WorkflowEngine engine =
        WorkflowEngine.of(
            (event, step) ->
                step.run(
                    "flaky",
                    StepConfig.defaults()
                        .withRetries(2, Duration.ofMinutes(1), RetryConfig.Backoff.CONSTANT),
                    () -> {
                      if (attempts.incrementAndGet() < 3) {
                        throw new IllegalStateException("not yet");
                      }
                      return attempts.get();
                    }));
    Instant start = engine.clock().now();
    DevWorkflowInstance instance = engine.create().run();
    assertEquals("complete", instance.status());
    assertEquals(3, instance.outputAs(Integer.class));
    assertEquals(Duration.ofMinutes(2), Duration.between(start, engine.clock().now()));
    DevWorkflowStep flaky = instance.steps().get(0);
    assertEquals("complete", flaky.status());
    assertEquals(3, flaky.attempts());
  }

  @Test
  void stepsThatFailForGoodAndCallsThatFail() {
    WorkflowEngine engine =
        WorkflowEngine.of(
            (event, step) ->
                step.run(
                    "never",
                    StepConfig.defaults().withRetries(RetryConfig.of(1)),
                    () -> {
                      throw new IllegalStateException("broken");
                    }));
    DevWorkflowInstance i = engine.create("i-1", null).run();
    assertEquals("errored", i.status());
    assertTrue(i.error().contains("broken"), i.error());
    assertEquals("failed", i.steps().get(0).status());
    assertEquals(2, i.steps().get(0).attempts());

    // A caller that keeps failing: the engine retries the call (10 s, 20 s, 40 s), then errors.
    AtomicInteger calls = new AtomicInteger();
    WorkflowEngine failing =
        WorkflowEngine.builder()
            .clock(DevClock.virtual(START))
            .retries(3)
            .caller(
                body -> {
                  calls.incrementAndGet();
                  return new InvocationTarget.Answer(500, "down".getBytes(StandardCharsets.UTF_8));
                })
            .build();
    DevWorkflowInstance f = failing.create().run();
    assertEquals("errored", f.status());
    assertEquals("status 500: down", f.error());
    assertEquals(4, calls.get());
    assertEquals(START.plusSeconds(70), failing.clock().now());
    assertThrows(IllegalArgumentException.class, () -> WorkflowEngine.builder().build());
  }

  @Test
  void eventsPauseResumeTerminateRestart() {
    WorkflowEngine engine =
        WorkflowEngine.builder()
            .clock(DevClock.virtual(START))
            .name("approvals")
            .workflow(
                (event, step) -> {
                  StepEvent e = step.waitForEvent("wait", "go", Duration.ofMinutes(5));
                  return e.payload();
                })
            .build();
    DevWorkflowInstance i = engine.create("a-1", Map.of("n", 1));
    assertEquals("{\"n\":1}", Json.write(i.params()));
    i.run();
    assertEquals("waiting", i.status());
    assertEquals(START.plus(Duration.ofMinutes(5)), i.nextAt().orElseThrow());
    i.pause();
    assertEquals("paused", i.status());
    i.sendEvent("go", "early");
    i.run();
    assertEquals("paused", i.status());
    i.resume();
    i.run();
    assertEquals("complete", i.status());
    assertEquals("\"early\"", Json.write(i.output()));
    assertThrows(InstanceFinishedException.class, () -> i.sendEvent("go", null));
    assertThrows(InstanceFinishedException.class, i::pause);
    i.restart();
    assertEquals("queued", i.status());
    assertTrue(i.steps().isEmpty());
    i.run(true);
    assertEquals("errored", i.status());
    assertEquals(START.plus(Duration.ofMinutes(5)), engine.clock().now());
    assertEquals("timeout", i.steps().get(0).error());

    DevWorkflowInstance t = engine.create("a-2", null);
    t.terminate();
    assertEquals("terminated", t.status());
    assertTrue(t.nextAt().isEmpty());
    assertThrows(InstanceFinishedException.class, t::terminate);
    assertThrows(InstanceExistsException.class, () -> engine.create("a-2", null));
    assertThrows(InvalidRequestException.class, () -> engine.create("-bad", null));
    assertEquals(2, engine.instances().size());
    assertNull(engine.instance("zz"));
    assertEquals(0, engine.runDue());
    // A restart while a call is under way is refused.
    WorkflowEngine slow =
        WorkflowEngine.builder()
            .caller(
                body -> {
                  BusyException e =
                      assertThrows(BusyException.class, () -> slowInstance.get(0).restart());
                  assertEquals(409, e.status());
                  return new InvocationTarget.Answer(
                      200,
                      "{\"steps\":[],\"next\":{\"kind\":\"complete\",\"output\":1}}"
                          .getBytes(StandardCharsets.UTF_8));
                })
            .build();
    slowInstance.add(slow.create());
    slowInstance.get(0).call();
    assertEquals("complete", slowInstance.get(0).status());
    assertEquals(1, slowInstance.get(0).answers().size());
  }

  private final List<DevWorkflowInstance> slowInstance = new ArrayList<>();

  @Test
  void theRuntimesWorkflowRpc() {
    List<String> bodies = Collections.synchronizedList(new ArrayList<>());
    // Without the workflow in this process, each call reaches the invocations target.
    InvocationTarget target =
        (path, headers, body) -> {
          assertEquals(InvocationTarget.WORKFLOW_PATH, path);
          String text = new String(body, StandardCharsets.UTF_8);
          bodies.add(text);
          JsonValue call = Json.parse(text);
          if (call.get("steps").get("ask") == null) {
            return new InvocationTarget.Answer(
                200,
                "{\"steps\":[],\"next\":{\"kind\":\"wait\",\"name\":\"ask\",\"event\":\"answer\"}}"
                    .getBytes(StandardCharsets.UTF_8));
          }
          return new InvocationTarget.Answer(
              200,
              ("{\"steps\":[],\"next\":{\"kind\":\"complete\",\"output\":"
                      + Json.write(call.get("steps").get("ask").get("output"))
                      + "}}")
                  .getBytes(StandardCharsets.UTF_8));
        };
    try (DevRuntime dev =
            DevRuntime.builder()
                .clock(DevClock.virtual(START))
                .invocations(target)
                .binding(
                    "flow", DevBinding.builder(Kind.WORKFLOW).workflow("ask").retries(1).build())
                .start();
        Env env = dev.env()) {
      assertEquals("{\"flow\":{\"kind\":\"workflow\",\"workflow\":\"ask\"}}", dev.bindingsJson());
      WorkflowInstance i = env.workflow("flow").create("q-1", List.of(1, 2));
      assertThrows(InstanceExistsException.class, () -> env.workflow("flow").create("q-1"));
      dev.drain();
      assertEquals("waiting", i.status().status());
      assertTrue(bodies.get(0).contains("\"workflow\":\"ask\""), bodies.get(0));
      assertTrue(bodies.get(0).contains("\"params\":[1,2]"), bodies.get(0));
      i.pause();
      assertEquals("paused", i.status().status());
      i.resume();
      i.sendEvent("answer", Map.of("ok", true));
      dev.drain();
      assertEquals("complete", i.status().status());
      assertEquals("{\"ok\":true}", Json.write(i.status().output()));
      assertThrows(InstanceFinishedException.class, i::terminate);
      i.restart();
      assertEquals("waiting", runAndStatus(dev, i));
      i.terminate();
      assertEquals("terminated", i.status().status());
      assertEquals(
          404, dev.answer("GET", "/v1/workflow/flow/instances/zz", Map.of(), new byte[0]).status());
      assertEquals(
          404, dev.answer("POST", "/v1/workflow/flow/nope", Map.of(), new byte[0]).status());
      assertEquals(
          404,
          dev.answer("POST", "/v1/workflow/flow/instances/q-1/nope", Map.of(), new byte[0])
              .status());
      DevRuntime.Reply bad =
          dev.answer(
              "POST",
              "/v1/workflow/flow/instances/q-1/events",
              Map.of(),
              "{\"type\":\"\"}".getBytes(StandardCharsets.UTF_8));
      assertEquals(400, bad.status());
      DevRuntime.Reply finished =
          dev.answer(
              "POST",
              "/v1/workflow/flow/instances/q-1/events",
              Map.of(),
              "{\"type\":\"answer\"}".getBytes(StandardCharsets.UTF_8));
      assertEquals(409, finished.status());
      assertEquals("instance_finished", finished.headers().get("x-opngw-error"));
    }
  }

  private static String runAndStatus(DevRuntime dev, WorkflowInstance i) {
    dev.drain();
    return i.status().status();
  }

  @Test
  void aWorkflowThatErrorsReportsItsError() {
    Invocations inv =
        Invocations.builder()
            .token("tok")
            .workflow(
                (event, step) -> {
                  throw new IllegalStateException("no stock");
                })
            .build();
    try (DevRuntime dev =
            DevRuntime.builder()
                .clock(DevClock.virtual(START))
                .token("tok")
                .invocations(inv)
                .binding("orders", DevBinding.of(Kind.WORKFLOW))
                .start();
        Env env = dev.env()) {
      WorkflowInstance i = env.workflow("orders").create();
      dev.drain();
      InstanceStatus s = i.status();
      assertEquals("errored", s.status());
      assertTrue(s.error().message().contains("no stock"), s.error().message());
    }
  }
}

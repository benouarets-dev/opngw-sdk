package com.opngw.sdk;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Objects;

/**
 * Answers one call of opngw's workflow engine (the body of {@code POST /.opngw/v1/workflow}, opngw
 * ADR-0087): it replays the workflow against the recorded steps and runs new work until the first
 * step that sleeps, waits or fails. The answer is {@code {"steps": [{"name", "output"}], "next":
 * {"kind": "continue" | "sleep" | "wait" | "retry" | "complete" | "fail", …}}}, within 1 MiB: new
 * steps stop once they produced 256 KiB, and steps that do not fit run again in the next call.
 *
 * <p>{@link Invocations} calls it; use it directly to serve the path yourself.
 */
public final class WorkflowRunner {
  private WorkflowRunner() {}

  /**
   * Answers a call from its body's bytes.
   *
   * @throws IllegalArgumentException when the body is not a workflow call of version 1
   */
  public static JsonObject run(Workflow workflow, byte[] body) {
    JsonValue tree;
    try {
      tree = Json.parse(body);
    } catch (JsonException e) {
      throw new IllegalArgumentException(
          "the workflow call is not valid JSON: " + e.getMessage(), e);
    }
    return run(workflow, tree, Clock.systemUTC());
  }

  /**
   * Answers a call from its body's JSON.
   *
   * @throws IllegalArgumentException when the body is not a workflow call of version 1
   */
  public static JsonObject run(Workflow workflow, JsonValue body) {
    return run(workflow, body, Clock.systemUTC());
  }

  /**
   * Answers a call with the time the steps see (sleeps, waits): a test engine's virtual clock.
   *
   * @throws IllegalArgumentException when the body is not a workflow call of version 1
   */
  public static JsonObject run(Workflow workflow, JsonValue body, Clock clock) {
    Objects.requireNonNull(workflow, "workflow");
    Objects.requireNonNull(clock, "clock");
    if (!(body instanceof JsonObject call)) {
      throw new IllegalArgumentException("the workflow call is not a JSON object");
    }
    JsonValue version = call.get("version");
    if (!(version instanceof JsonNumber n && n.isInteger() && n.text().equals("1"))) {
      throw new IllegalArgumentException(
          "workflow call version "
              + (version == null ? "null" : Json.write(version))
              + " is not supported");
    }
    if (!(call.get("instance") instanceof JsonObject instance)) {
      throw new IllegalArgumentException("the workflow call has no instance");
    }
    JsonValue id = instance.get("id");
    WorkflowEvent event =
        new WorkflowEvent(
            Step.orNull(instance.get("params")),
            time(instance.get("created_at"), clock),
            id instanceof JsonString s
                ? s.value()
                : id == null || id.isNull() ? "" : Json.write(id),
            call.get("workflow") instanceof JsonString w ? w.value() : "");
    Step step = new Step(Step.steps(call.get("steps")), clock);
    boolean suspended = false;
    Object value = null;
    Throwable error = null;
    try {
      value = workflow.run(event, step);
    } catch (WorkflowSuspended e) {
      suspended = true;
    } catch (VirtualMachineError e) {
      throw e;
    } catch (Throwable e) {
      error = e;
    }
    // Steps still running (in other threads) finish first, so their outputs are kept.
    step.awaitIdle();
    return step.answer(suspended, value, error);
  }

  private static Instant time(JsonValue value, Clock clock) {
    if (value instanceof JsonString s) {
      try {
        return OffsetDateTime.parse(s.value()).toInstant();
      } catch (DateTimeParseException e) {
        // the engine's clock then
      }
    }
    return clock.instant();
  }
}

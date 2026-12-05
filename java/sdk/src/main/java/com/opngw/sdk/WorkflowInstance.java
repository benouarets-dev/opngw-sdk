package com.opngw.sdk;

import com.opngw.sdk.internal.Errors;
import com.opngw.sdk.internal.Transport;
import com.opngw.sdk.json.JsonNull;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonValue;

/** An instance of a workflow ({@link WorkflowBinding}); safe for concurrent use. */
public final class WorkflowInstance {
  private final WorkflowBinding binding;
  private final String id;

  WorkflowInstance(WorkflowBinding binding, String id) {
    this.binding = binding;
    this.id = id;
  }

  /** The instance's id. */
  public String id() {
    return id;
  }

  private String path(String action) {
    String path = "/" + Transport.segment(id);
    return action.isEmpty() ? path : path + "/" + action;
  }

  /**
   * The status, with the output once complete and the error once errored.
   *
   * @throws InstanceNotFoundException for an instance that does not exist
   */
  public InstanceStatus status() {
    JsonObject out = binding.call("GET", path(""), null, true);
    InstanceError error = null;
    if (out.getObject("error") instanceof JsonObject e) {
      error =
          new InstanceError(
              WorkflowBinding.text(e.get("name")), WorkflowBinding.text(e.get("message")));
    }
    JsonValue output = out.get("output");
    return new InstanceStatus(
        WorkflowBinding.text(out.get("status")),
        output == null || output instanceof JsonNull ? null : output,
        error);
  }

  /**
   * Pauses the instance (a call in flight finishes first: {@code waitingForPause}).
   *
   * @throws InstanceFinishedException once the instance ended
   */
  public void pause() {
    binding.call("POST", path("pause"), JsonObject.EMPTY, true);
  }

  /**
   * Resumes a paused instance.
   *
   * @throws InstanceFinishedException once the instance ended
   */
  public void resume() {
    binding.call("POST", path("resume"), JsonObject.EMPTY, true);
  }

  /** Ends the instance as {@code terminated}. */
  public void terminate() {
    binding.call("POST", path("terminate"), JsonObject.EMPTY, true);
  }

  /**
   * Starts the instance again with its params, dropping its steps and events (also once it ended).
   *
   * @throws BusyException while a call of the engine holds it
   */
  public void restart() {
    binding.call("POST", path("restart"), JsonObject.EMPTY, true);
  }

  /** Delivers an event without a payload ({@link #sendEvent(String, Object)}). */
  public void sendEvent(String type) {
    sendEvent(type, null, false);
  }

  /**
   * Delivers an event to a {@code waitForEvent} of that type (1–256 characters). The payload (any
   * value {@link com.opngw.sdk.json.Json#from(Object)} takes, at most 1 MiB as JSON; {@code null}
   * is JSON {@code null}) is kept until a step waits for it.
   *
   * @throws InstanceFinishedException once the instance ended
   * @throws InvalidRequestException for a bad type or a payload without a JSON form
   * @throws TooLargeException for a payload over 1 MiB
   */
  public void sendEvent(String type, Object payload) {
    sendEvent(type, payload, true);
  }

  private void sendEvent(String type, Object payload, boolean withPayload) {
    if (type == null || type.isBlank() || type.length() > WorkflowBinding.MAX_EVENT_TYPE) {
      throw Errors.invalid(binding.name(), "an event's type has 1–256 characters");
    }
    JsonObject.Builder body = JsonObject.builder().put("type", type);
    if (withPayload) {
      body.put("payload", binding.json(payload, "an event's payload"));
    }
    binding.call("POST", path("events"), body.build(), false);
  }

  @Override
  public String toString() {
    return "WorkflowInstance(" + id + ")";
  }
}

package com.opngw.sdk;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonValue;
import java.lang.reflect.Type;
import java.time.Instant;

/**
 * What {@link Workflow#run(WorkflowEvent, Step)} gets: the instance and its params.
 *
 * @param payload the instance's params ({@link com.opngw.sdk.json.JsonNull} without)
 * @param timestamp when the instance was created
 * @param instanceId the instance's id
 * @param workflow the workflow's (the component's) name
 */
public record WorkflowEvent(
    JsonValue payload, Instant timestamp, String instanceId, String workflow) {
  /**
   * The params as {@code type} (see {@link Json#to(JsonValue, Class)}).
   *
   * @throws com.opngw.sdk.json.JsonException when the params do not fit the type
   */
  public <T> T payloadAs(Class<T> type) {
    return Json.to(payload, type);
  }

  /**
   * The params as a generic {@code type} such as {@code List<Order>}.
   *
   * @throws com.opngw.sdk.json.JsonException when the params do not fit the type
   */
  public Object payloadAs(Type type) {
    return Json.to(payload, type);
  }
}

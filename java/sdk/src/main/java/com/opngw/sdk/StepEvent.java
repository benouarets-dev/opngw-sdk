package com.opngw.sdk;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonValue;

/**
 * What {@link Step#waitForEvent(String, String, java.time.Duration)} returns: an event sent to the
 * instance ({@link WorkflowInstance#sendEvent(String, Object)}).
 *
 * @param type the event's type
 * @param payload its payload ({@link com.opngw.sdk.json.JsonNull} without)
 */
public record StepEvent(String type, JsonValue payload) {
  /**
   * The payload as {@code type} (see {@link Json#to(JsonValue, Class)}).
   *
   * @throws com.opngw.sdk.json.JsonException when the payload does not fit the type
   */
  public <T> T payloadAs(Class<T> type) {
    return Json.to(payload, type);
  }
}

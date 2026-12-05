package com.opngw.sdk;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonValue;

/**
 * What {@link WorkflowBinding#create(WorkflowCreateOptions)} and {@link
 * WorkflowBinding#createBatch(java.util.List)} start, like Cloudflare's {@code {id, params}}.
 *
 * <pre>{@code
 * checkout.create(WorkflowCreateOptions.defaults().withId("order-7").withParams(Map.of("order", 7)));
 * }</pre>
 *
 * @param id the instance's id (1–100 characters of {@code [A-Za-z0-9_-]}, not starting with {@code
 *     -}); {@code null} for the engine's UUID
 * @param params the params as JSON (at most 1 MiB); {@code null} for none ({@link
 *     com.opngw.sdk.json.JsonNull} sends JSON {@code null})
 */
public record WorkflowCreateOptions(String id, JsonValue params) {
  /** No id and no params. */
  public static WorkflowCreateOptions defaults() {
    return new WorkflowCreateOptions(null, null);
  }

  /** These options with an id. */
  public WorkflowCreateOptions withId(String value) {
    return new WorkflowCreateOptions(value, params);
  }

  /**
   * These options with params: any value {@link Json#from(Object)} takes ({@code null} is JSON
   * {@code null}).
   *
   * @throws com.opngw.sdk.json.JsonException when the value has no JSON form
   */
  public WorkflowCreateOptions withParams(Object value) {
    return new WorkflowCreateOptions(id, Json.from(value));
  }
}

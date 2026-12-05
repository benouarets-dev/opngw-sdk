package com.opngw.sdk;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonValue;

/**
 * What {@link WorkflowInstance#status()} returns.
 *
 * @param status one of Cloudflare's statuses: {@code queued}, {@code running}, {@code waiting},
 *     {@code paused}, {@code waitingForPause}, {@code complete}, {@code errored}, {@code
 *     terminated}; a newer engine may add others, passed on as they are
 * @param output the workflow's result once it is complete, else {@code null}
 * @param error why it failed once it errored, else {@code null}
 */
public record InstanceStatus(String status, JsonValue output, InstanceError error) {
  /**
   * The output as {@code type} (see {@link Json#to(JsonValue, Class)}); {@code null} without one.
   *
   * @throws com.opngw.sdk.json.JsonException when the output does not fit the type
   */
  public <T> T outputAs(Class<T> type) {
    return output == null ? null : Json.to(output, type);
  }
}

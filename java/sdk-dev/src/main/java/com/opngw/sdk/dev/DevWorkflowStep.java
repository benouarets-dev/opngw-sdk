package com.opngw.sdk.dev;

import com.opngw.sdk.json.JsonValue;

/**
 * A step as the {@link WorkflowEngine} recorded it.
 *
 * @param name the step's name
 * @param status {@code complete}, {@code failed}, {@code sleeping} or {@code waiting}
 * @param output a complete step's output (an event's payload for a wait); {@code null} otherwise
 * @param error why a failed step failed for good; {@code null} while it is retried
 * @param attempts the attempts so far
 */
public record DevWorkflowStep(
    String name, String status, JsonValue output, String error, int attempts) {}

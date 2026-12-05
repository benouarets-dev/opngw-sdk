package com.opngw.sdk;

import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.util.ArrayList;
import java.util.List;

/**
 * A push consumer's answer to {@code POST /.opngw/v1/queue} (ADR-0090): {@code 200 {"ack": [id],
 * "retry": [{"id", "delay_seconds"?}], "error"?}}, from {@link MessageBatch#answer(Throwable)}.
 *
 * @param ack the acknowledged messages' ids
 * @param retry the retried messages
 * @param error the handler's error (at most 4096 characters); {@code null} when it returned
 */
public record QueueAnswer(List<String> ack, List<QueueRetry> retry, String error) {
  /** Copies the lists. */
  public QueueAnswer {
    ack = List.copyOf(ack);
    retry = List.copyOf(retry);
  }

  /** The answer as JSON. */
  public JsonObject toJson() {
    List<JsonValue> acks = new ArrayList<>();
    for (String id : ack) {
      acks.add(new JsonString(id));
    }
    List<JsonValue> retries = new ArrayList<>();
    for (QueueRetry r : retry) {
      JsonObject.Builder b = JsonObject.builder().put("id", r.id());
      if (r.delaySeconds() != null) {
        b.put("delay_seconds", JsonNumber.of(r.delaySeconds()));
      }
      retries.add(b.build());
    }
    return JsonObject.builder()
        .put("ack", new JsonArray(acks))
        .put("retry", new JsonArray(retries))
        .putIfNotNull("error", error)
        .build();
  }
}

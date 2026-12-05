package com.opngw.sdk.dev;

import com.opngw.sdk.InvocationResponse;
import com.opngw.sdk.Invocations;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The component in this process that cron fires and queue batches reach: it answers an invocation
 * ({@code POST /.opngw/v1/scheduled} or {@code /.opngw/v1/queue}, opngw's invocation protocol) like
 * the component's HTTP server would ({@link #of(Invocations)} for the SDK's {@link Invocations}).
 * {@link DevRuntime.Builder#target(String)} reaches a component at a URL instead.
 *
 * <pre>{@code
 * InvocationTarget target = (path, headers, body) -> {
 *   if (path.equals(InvocationTarget.QUEUE_PATH)) {
 *     MessageBatch batch = MessageBatch.fromJson(body);
 *     batch.messages().forEach(m -> handle(m));
 *     return new InvocationTarget.Answer(200, Json.writeBytes(batch.answer().toJson()));
 *   }
 *   return new InvocationTarget.Answer(200, new byte[0]);
 * };
 * }</pre>
 */
@FunctionalInterface
public interface InvocationTarget {
  /** The path of cron fires: {@code {"cron": …, "scheduled_time": <ms>}}. */
  String SCHEDULED_PATH = "/.opngw/v1/scheduled";

  /** The path of queue batches: {@code {"version": 1, "queue": …, "messages": […]}}. */
  String QUEUE_PATH = "/.opngw/v1/queue";

  /** The path of workflow calls. */
  String WORKFLOW_PATH = "/.opngw/v1/workflow";

  /**
   * The SDK's {@link Invocations} in this process as a target: cron fires reach its scheduled
   * handler and queue batches its queue handler. Its token must be the runtime's ({@link
   * DevRuntime.Builder#token(String)} or {@code OPNGW_INVOCATION_TOKEN} for both).
   */
  static InvocationTarget of(Invocations invocations) {
    Objects.requireNonNull(invocations, "invocations");
    return (path, headers, body) -> {
      InvocationResponse r = invocations.handle("POST", path, headers, body);
      return new Answer(r.status(), r.body());
    };
  }

  /**
   * Answers one invocation.
   *
   * @param path the invocation's path ({@link #SCHEDULED_PATH}, {@link #QUEUE_PATH}, …)
   * @param headers its headers ({@code content-type}, {@code authorization: Bearer <token>})
   * @param body its JSON body
   * @return the status and body of the answer (a queue batch: the queue answer as JSON)
   * @throws Exception a failure, which counts like an answer of 500
   */
  Answer invoke(String path, Map<String, List<String>> headers, byte[] body) throws Exception;

  /**
   * An invocation's answer.
   *
   * @param status the HTTP status
   * @param body the body
   */
  record Answer(int status, byte[] body) {
    /** Copies the body. */
    public Answer {
      body = Objects.requireNonNullElse(body, new byte[0]).clone();
    }

    /** The body (a copy). */
    @Override
    public byte[] body() {
      return body.clone();
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Answer a && a.status == status && Arrays.equals(a.body, body);
    }

    @Override
    public int hashCode() {
      return 31 * status + Arrays.hashCode(body);
    }

    @Override
    public String toString() {
      return "Answer[status=" + status + ", " + body.length + " bytes]";
    }
  }
}

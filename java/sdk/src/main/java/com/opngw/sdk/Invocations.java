package com.opngw.sdk;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Answers the calls opngw makes to a component (opngw ADR-0087, ADR-0090, ADR-0111, ADR-0121): cron
 * fires ({@code POST /.opngw/v1/scheduled}), queue batches ({@code POST /.opngw/v1/queue}),
 * received mail ({@code POST /.opngw/v1/email}) and workflow calls ({@code POST
 * /.opngw/v1/workflow}). The runner sends them to the component's own port, never through a route,
 * with {@code authorization: Bearer $OPNGW_INVOCATION_TOKEN}.
 *
 * <pre>{@code
 * Invocations invocations = Invocations.builder()
 *     .scheduled(c -> cleanUp())
 *     .queue(batch -> batch.messages().forEach(m -> ship(m.json())))
 *     .workflow(new Checkout(env))
 *     .build();
 * // The JDK's server: new InvocationsHttpHandler(invocations, app); a servlet container:
 * // com.opngw:sdk-servlet's InvocationsFilter; anything else: handle(method, path, headers, body).
 * }</pre>
 *
 * <p>The bearer token is compared in constant time with {@link Builder#token(String)} (default the
 * variable {@code OPNGW_INVOCATION_TOKEN}, read per request); a missing or wrong token, or none
 * configured, is 401. A fire answers {@code 200 {"ok": true}} when the handler returns and 500 with
 * the error when it throws (a failed fire is not retried; the next fire is the next attempt); a
 * missing handler is 501; a body over 1 MiB is 413, one that is no JSON object 400. Safe for
 * concurrent use.
 */
public final class Invocations {
  /** The path of cron fires. */
  public static final String SCHEDULED_PATH = "/.opngw/v1/scheduled";

  /** The path of workflow calls. */
  public static final String WORKFLOW_PATH = "/.opngw/v1/workflow";

  /** The path of queue batches. */
  public static final String QUEUE_PATH = "/.opngw/v1/queue";

  /** The path of received mail. */
  public static final String EMAIL_PATH = "/.opngw/v1/email";

  /** The root of the object protocol a class host serves (opngw ADR-0121 §4). */
  public static final String OBJECTS_PATH = "/.opngw/v1/objects";

  /** The variable that holds the token the runner sends. */
  public static final String TOKEN_VARIABLE = "OPNGW_INVOCATION_TOKEN";

  /** The largest body of an invocation, in each direction. */
  public static final int MAX_INVOCATION_BODY = 1 << 20;

  /** Answers cron fires. */
  @FunctionalInterface
  public interface ScheduledHandler {
    /**
     * Handles a fire.
     *
     * @throws Exception to answer 500
     */
    void scheduled(ScheduledController controller) throws Exception;
  }

  /** Answers queue batches. */
  @FunctionalInterface
  public interface QueueHandler {
    /**
     * Handles a batch; messages it neither acknowledged nor retried are acknowledged when it
     * returns and retried when it throws.
     *
     * @throws Exception to retry the undecided messages
     */
    void queue(MessageBatch batch) throws Exception;
  }

  /** Answers received mail. */
  @FunctionalInterface
  public interface EmailHandler {
    /**
     * Handles a message; its calls become the answer when it returns.
     *
     * @throws Exception for a temporary failure (the sender delivers again)
     */
    void email(EmailMessage message) throws Exception;
  }

  /**
   * Serves the object protocol of a class host (opngw ADR-0121 §4): {@code com.opngw:sdk-objects}
   * implements it. {@link Invocations} hands it the requests under {@link #OBJECTS_PATH} whose
   * token it checked; without a host those paths are the application's.
   */
  @FunctionalInterface
  public interface ObjectHost {
    /**
     * Answers a call of the object protocol.
     *
     * @param method the HTTP method
     * @param target the path with its query
     * @param headers the request's header fields
     * @param body the request's body
     * @throws Exception for a failure the host did not answer itself (answered 500)
     */
    InvocationResponse handleObject(
        String method, String target, Map<String, List<String>> headers, byte[] body)
        throws Exception;
  }

  private final ScheduledHandler scheduled;
  private final QueueHandler queue;
  private final EmailHandler email;
  private final Workflow workflow;
  private final Map<String, Workflow> workflows;
  private final ObjectHost objectHost;
  private final String token;
  private final Function<String, String> getenv;

  private Invocations(Builder b) {
    this.scheduled = b.scheduled;
    this.queue = b.queue;
    this.email = b.email;
    this.workflow = b.workflow;
    this.workflows = Map.copyOf(b.workflows);
    this.objectHost = b.objectHost;
    this.token = b.token;
    this.getenv = b.getenv;
  }

  /** A builder of the handlers. */
  public static Builder builder() {
    return new Builder();
  }

  /** Whether a request is one of opngw's invocations (by method and path only). */
  public static boolean isInvocation(String method, String path) {
    if (method == null || path == null || !method.equalsIgnoreCase("POST")) {
      return false;
    }
    String p = pathOf(path);
    return p.equals(SCHEDULED_PATH)
        || p.equals(WORKFLOW_PATH)
        || p.equals(QUEUE_PATH)
        || p.equals(EMAIL_PATH);
  }

  /**
   * Whether a request belongs to the object protocol: an {@link ObjectHost} configured, the path
   * under {@link #OBJECTS_PATH} and the token valid.
   */
  public boolean isObjectCall(String path, Map<String, List<String>> headers) {
    if (objectHost == null || path == null) {
      return false;
    }
    String p = pathOf(path);
    return (p.equals(OBJECTS_PATH) || p.startsWith(OBJECTS_PATH + "/")) && validToken(headers);
  }

  /**
   * The workflow that answers calls of the workflow {@code name}: the component's {@link
   * Builder#workflow(Workflow)}, else the one registered under {@code name}; {@code null} for none
   * (the dev runtime runs it in process on its clock).
   */
  public Workflow workflowFor(String name) {
    if (workflow != null) {
      return workflow;
    }
    return name == null ? null : workflows.get(name);
  }

  /** The class host, {@code null} without one. */
  public ObjectHost objectHost() {
    return objectHost;
  }

  /**
   * Answers an invocation; {@code null} for any other request (pass it to the application).
   *
   * @param method the HTTP method
   * @param target the path (with or without its query)
   * @param headers the request's header fields (names in any case)
   * @param body the request's body (callers may stop reading after {@link #MAX_INVOCATION_BODY} + 1
   *     bytes)
   */
  public InvocationResponse handle(
      String method, String target, Map<String, List<String>> headers, byte[] body) {
    Map<String, List<String>> h = headers == null ? Map.of() : headers;
    byte[] data = body == null ? new byte[0] : body;
    if (isObjectCall(target, h)) {
      try {
        return Objects.requireNonNull(
            objectHost.handleObject(method, target, h, data), "the object host's answer");
      } catch (Exception e) {
        return problem(500, "failed", Step.message(e));
      }
    }
    if (!isInvocation(method, target)) {
      return null;
    }
    if (!validToken(h)) {
      return problem(401, "unauthorized", "the invocation token is missing or wrong");
    }
    if (data.length > MAX_INVOCATION_BODY) {
      return problem(413, "too_large", "the body is larger than 1 MiB");
    }
    JsonObject fields;
    try {
      fields = Json.parse(data) instanceof JsonObject o ? o : null;
    } catch (JsonException e) {
      fields = null;
    }
    if (fields == null) {
      return problem(400, "bad_request", "the body is not a JSON object");
    }
    return switch (pathOf(target)) {
      case SCHEDULED_PATH -> scheduled(fields);
      case QUEUE_PATH -> queue(fields);
      case EMAIL_PATH -> email(fields);
      default -> workflow(fields);
    };
  }

  private InvocationResponse scheduled(JsonObject fields) {
    if (scheduled == null) {
      return problem(501, "no_handler", "this component has no scheduled handler");
    }
    Instant at = null;
    if (fields.get("scheduled_time") instanceof JsonNumber n) {
      try {
        long ms = n.bigDecimalValue().longValue();
        at = ms > 0 ? Instant.ofEpochMilli(ms) : null;
      } catch (JsonException | ArithmeticException e) {
        at = null;
      }
    }
    String cron = fields.get("cron") instanceof JsonString s ? s.value() : "";
    try {
      scheduled.scheduled(new ScheduledController(cron, at == null ? Instant.now() : at));
    } catch (Exception e) {
      return problem(500, "failed", Step.message(e));
    }
    return InvocationResponse.json(200, JsonObject.builder().put("ok", true).build());
  }

  private InvocationResponse queue(JsonObject fields) {
    if (queue == null) {
      return problem(501, "no_handler", "this component has no queue handler");
    }
    MessageBatch batch;
    try {
      batch = MessageBatch.fromJson(fields);
    } catch (OpngwException | IllegalArgumentException e) {
      return problem(400, "bad_request", "the body is not a queue batch");
    }
    Exception failure = null;
    try {
      queue.queue(batch);
    } catch (Exception e) {
      failure = e;
    }
    return InvocationResponse.json(200, batch.answer(failure).toJson());
  }

  private InvocationResponse email(JsonObject fields) {
    if (email == null) {
      return problem(501, "no_handler", "this component has no email handler");
    }
    EmailMessage message;
    try {
      message = EmailMessage.fromJson(fields);
    } catch (IllegalArgumentException e) {
      return problem(400, "bad_request", "the body is not a received message");
    }
    try {
      email.email(message);
    } catch (Exception e) {
      return problem(500, "failed", Step.message(e));
    }
    return InvocationResponse.json(200, message.answer());
  }

  private InvocationResponse workflow(JsonObject fields) {
    Workflow found = workflow;
    if (found == null) {
      String name = fields.get("workflow") instanceof JsonString s ? s.value() : null;
      found = name == null ? null : workflows.get(name);
      if (found == null && !workflows.isEmpty()) {
        return problem(500, "failed", "no workflow named " + name + " in this component");
      }
    }
    if (found == null) {
      return problem(501, "no_handler", "this component has no workflow handler");
    }
    try {
      return InvocationResponse.json(200, WorkflowRunner.run(found, fields));
    } catch (RuntimeException e) {
      return problem(500, "failed", Step.message(e));
    }
  }

  private boolean validToken(Map<String, List<String>> headers) {
    String expected = token != null ? token : getenv.apply(TOKEN_VARIABLE);
    if (expected == null || expected.isEmpty()) {
      return false;
    }
    String given = "";
    for (Map.Entry<String, List<String>> h : headers.entrySet()) {
      if (h.getKey() != null && h.getKey().equalsIgnoreCase("authorization")) {
        given = h.getValue().isEmpty() ? "" : h.getValue().get(0);
        break;
      }
    }
    return MessageDigest.isEqual(
        given.getBytes(StandardCharsets.UTF_8),
        ("Bearer " + expected).getBytes(StandardCharsets.UTF_8));
  }

  private static String pathOf(String target) {
    int q = target.indexOf('?');
    return q < 0 ? target : target.substring(0, q);
  }

  /** An error answer {@code {"error": {"code", "message"}}}. */
  static InvocationResponse problem(int status, String code, String message) {
    JsonValue body =
        JsonObject.builder()
            .put("error", JsonObject.builder().put("code", code).put("message", message).build())
            .build();
    return InvocationResponse.json(status, body);
  }

  /** A builder of {@link Invocations}; every handler is optional (its calls answer 501). */
  public static final class Builder {
    private ScheduledHandler scheduled;
    private QueueHandler queue;
    private EmailHandler email;
    private Workflow workflow;
    private final Map<String, Workflow> workflows = new LinkedHashMap<>();
    private ObjectHost objectHost;
    private String token;
    private Function<String, String> getenv = System::getenv;

    private Builder() {}

    /** Called for cron fires with a {@link ScheduledController}. */
    public Builder scheduled(ScheduledHandler handler) {
      this.scheduled = handler;
      return this;
    }

    /**
     * Called with a {@link MessageBatch} for the queues the component consumes ({@code
     * triggers.queues}).
     */
    public Builder queue(QueueHandler handler) {
      this.queue = handler;
      return this;
    }

    /**
     * Called with an {@link EmailMessage} for received mail ({@code triggers.email: true}, opngw
     * ADR-0111).
     */
    public Builder email(EmailHandler handler) {
      this.email = handler;
      return this;
    }

    /** Runs the component's workflow (a {@code kind: workflow} component has one). */
    public Builder workflow(Workflow value) {
      this.workflow = value;
      return this;
    }

    /** Runs a workflow by its name, when one component serves several; {@link #workflow} wins. */
    public Builder workflow(String name, Workflow value) {
      workflows.put(Objects.requireNonNull(name, "name"), Objects.requireNonNull(value, "value"));
      return this;
    }

    /** Runs workflows by their names; see {@link #workflow(String, Workflow)}. */
    public Builder workflows(Map<String, ? extends Workflow> values) {
      values.forEach(this::workflow);
      return this;
    }

    /**
     * The class host whose object protocol is answered under {@link #OBJECTS_PATH} (opngw
     * ADR-0121).
     */
    public Builder objectHost(ObjectHost host) {
      this.objectHost = host;
      return this;
    }

    /**
     * The expected token; default the variable {@code OPNGW_INVOCATION_TOKEN}, read per request.
     */
    public Builder token(String value) {
      this.token = value;
      return this;
    }

    /** Where {@code OPNGW_INVOCATION_TOKEN} is read without a {@link #token(String)}. */
    public Builder environment(Map<String, String> variables) {
      Map<String, String> copy = Map.copyOf(variables);
      this.getenv = copy::get;
      return this;
    }

    /** The invocations. */
    public Invocations build() {
      return new Invocations(this);
    }
  }
}

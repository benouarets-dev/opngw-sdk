package com.opngw.sdk;

import com.opngw.sdk.internal.Call;
import com.opngw.sdk.internal.Errors;
import com.opngw.sdk.internal.Response;
import com.opngw.sdk.internal.Text;
import com.opngw.sdk.internal.Transport;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * A workflow binding (kind {@code workflow}), like a Cloudflare Workflows binding (opngw ADR-0091):
 * start and steer instances of a workflow of the same application and environment.
 *
 * <pre>{@code
 * WorkflowBinding checkout = env.workflow("checkout");
 * WorkflowInstance instance = checkout.create("order-7", Map.of("order", 7));
 * instance.status().status(); // "queued", "running", …, "complete"
 * }</pre>
 *
 * <p>Params, event payloads and outputs are JSON of at most 1 MiB each; the SDK checks ids and
 * sizes before a call. Safe for concurrent use.
 */
public final class WorkflowBinding {
  /** The most instances of {@link #createBatch(List)}. */
  public static final int MAX_BATCH = 100;

  /** The largest params or event payload as JSON, in bytes. */
  public static final int MAX_JSON = 1 << 20;

  /** The longest event type. */
  public static final int MAX_EVENT_TYPE = 256;

  private static final Pattern ID = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_-]{0,99}");

  private final Env env;
  private final String name;
  private final BindingConfig config;

  WorkflowBinding(Env env, String name, BindingConfig config) {
    this.env = env;
    this.name = name;
    this.config = config;
  }

  /** The binding's name. */
  public String name() {
    return name;
  }

  /**
   * Whether {@code id} can be an instance's id: 1–100 characters of {@code [A-Za-z0-9_-]}, not
   * starting with {@code -}.
   */
  public static boolean validInstanceId(String id) {
    return id != null && ID.matcher(id).matches();
  }

  // --- for the instances -----------------------------------------------------------------------

  static String text(JsonValue value) {
    if (value instanceof JsonString s) {
      return s.value();
    }
    if (value instanceof JsonNumber n) {
      return n.text();
    }
    return "";
  }

  /** A value as JSON of at most 1 MiB. */
  JsonValue json(Object value, String what) {
    JsonValue tree;
    try {
      tree = value instanceof JsonValue v ? v : Json.from(value);
    } catch (JsonException e) {
      throw Errors.invalid(name, what + " is not JSON: " + e.getMessage());
    }
    if (Text.utf8Length(Json.write(tree)) > MAX_JSON) {
      throw Errors.tooLarge(name, what + " has at most 1 MiB as JSON");
    }
    return tree;
  }

  /** Calls {@code /v1/workflow/<name>/instances<rest>}; the JSON object of the answer or {}. */
  JsonObject call(String method, String rest, JsonObject body, boolean expectJson) {
    String url =
        env.baseUrl(name, config.url()) + "/v1/workflow/" + Transport.segment(name) + "/instances";
    Call call = new Call(method, url + rest).binding(name);
    if (body != null) {
      call.json(body);
    }
    Response response = env.transport().sendOk(call);
    if (!expectJson) {
      response.close();
      return JsonObject.EMPTY;
    }
    return Transport.json(response, name) instanceof JsonObject o ? o : JsonObject.EMPTY;
  }

  private void checkId(String id) {
    if (!validInstanceId(id)) {
      throw Errors.invalid(
          name, "an instance id has 1–100 characters of [A-Za-z0-9_-] and does not start with -");
    }
  }

  private JsonObject body(WorkflowCreateOptions options) {
    JsonObject.Builder body = JsonObject.builder();
    if (options != null && options.id() != null) {
      checkId(options.id());
      body.put("id", options.id());
    }
    if (options != null && options.params() != null) {
      body.put("params", json(options.params(), "params"));
    }
    return body.build();
  }

  private WorkflowInstance create(JsonObject body) {
    String id = call("POST", "", body, true).getString("id");
    if (id == null || id.isEmpty()) {
      throw Errors.unexpected(name, 201, "the proxy returned no instance id");
    }
    return new WorkflowInstance(this, id);
  }

  // --- calls -----------------------------------------------------------------------------------

  /** Starts an instance with the engine's UUID as its id and no params. */
  public WorkflowInstance create() {
    return create(WorkflowCreateOptions.defaults());
  }

  /**
   * Starts an instance of that id without params; {@code null} for the engine's UUID.
   *
   * @throws InstanceExistsException when the id is taken
   * @throws InvalidRequestException for a bad id
   */
  public WorkflowInstance create(String id) {
    return create(WorkflowCreateOptions.defaults().withId(id));
  }

  /**
   * Starts an instance of that id ({@code null} for the engine's UUID) with params: any value
   * {@link Json#from(Object)} takes ({@code null} is JSON {@code null}), at most 1 MiB as JSON.
   *
   * @throws InstanceExistsException when the id is taken
   * @throws InvalidRequestException for a bad id or params without a JSON form
   * @throws TooLargeException for params over 1 MiB
   */
  public WorkflowInstance create(String id, Object params) {
    return create(new WorkflowCreateOptions(id, json(params, "params")));
  }

  /**
   * Starts an instance.
   *
   * @throws InstanceExistsException when the id is taken
   * @throws WorkflowNotFoundException when no live deployment has the workflow
   * @throws InvalidRequestException for a bad id
   * @throws TooLargeException for params over 1 MiB
   */
  public WorkflowInstance create(WorkflowCreateOptions options) {
    return create(body(options));
  }

  /**
   * Starts up to 100 instances, one after another. Like Cloudflare's {@code createBatch} it is
   * idempotent: an id that exists already gives that instance instead of an error.
   *
   * @throws InvalidRequestException for more than 100 instances or a bad id (before any call)
   */
  public List<WorkflowInstance> createBatch(List<WorkflowCreateOptions> batch) {
    if (batch.size() > MAX_BATCH) {
      throw Errors.invalid(name, "createBatch takes at most 100 instances");
    }
    List<JsonObject> bodies = new ArrayList<>(batch.size());
    for (WorkflowCreateOptions options : batch) {
      bodies.add(body(options));
    }
    List<WorkflowInstance> instances = new ArrayList<>(bodies.size());
    for (JsonObject body : bodies) {
      try {
        instances.add(create(body));
      } catch (InstanceExistsException e) {
        String id = body.getString("id");
        if (id == null) {
          throw e;
        }
        instances.add(new WorkflowInstance(this, id));
      }
    }
    return instances;
  }

  /**
   * The instance of that id, after asking for its status.
   *
   * @throws InstanceNotFoundException when there is none
   * @throws InvalidRequestException for a bad id
   */
  public WorkflowInstance get(String id) {
    WorkflowInstance instance = instance(id);
    instance.status();
    return instance;
  }

  /**
   * The instance of that id without a call (its methods fail for an instance that does not exist).
   *
   * @throws InvalidRequestException for a bad id
   */
  public WorkflowInstance instance(String id) {
    checkId(id);
    return new WorkflowInstance(this, id);
  }

  @Override
  public String toString() {
    return "WorkflowBinding(" + name + ")";
  }
}

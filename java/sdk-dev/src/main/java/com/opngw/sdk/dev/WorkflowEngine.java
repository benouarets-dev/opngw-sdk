package com.opngw.sdk.dev;

import com.opngw.sdk.InstanceExistsException;
import com.opngw.sdk.InvalidRequestException;
import com.opngw.sdk.Workflow;
import com.opngw.sdk.WorkflowRunner;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonNull;
import com.opngw.sdk.json.JsonValue;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * A local stand-in for opngw's workflow engine: it keeps each instance's steps, calls the workflow
 * the way the engine does (replay plus new work) and applies the answer's {@code next} (sleeps,
 * waits for events, retries with backoff, pause, resume, terminate, restart) on a {@link DevClock}
 * (virtual by default, so a test sees a workflow through to its end in milliseconds).
 *
 * <pre>{@code
 * WorkflowEngine engine = WorkflowEngine.of((event, step) -> step.run("charge", () -> 42));
 * DevWorkflowInstance i = engine.create(Map.of("id", 1)).run();
 * assertEquals("complete", i.status());
 * }</pre>
 *
 * <p>The workflow runs in this process ({@link WorkflowRunner} on the engine's clock), or a {@link
 * Caller} sends each call itself (a component's {@code POST /.opngw/v1/workflow}). A {@link
 * DevRuntime} keeps one engine per workflow binding ({@link DevRuntime#workflow(String)}). Safe for
 * concurrent use.
 */
public final class WorkflowEngine {
  private static final Pattern ID = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_-]{0,99}");

  /** Sends one engine call: the body of {@code POST /.opngw/v1/workflow}, answered. */
  @FunctionalInterface
  public interface Caller {
    /**
     * Sends a call.
     *
     * @param body the call as JSON ({@code {version, workflow, instance, steps}})
     * @return the answer's status and body ({@code {steps, next}} with 200)
     * @throws Exception a failure, which the engine retries like a bad answer
     */
    InvocationTarget.Answer call(byte[] body) throws Exception;
  }

  private final String name;
  private final int retries;
  private final DevClock clock;
  private final Caller caller;
  private final ReentrantLock lock = new ReentrantLock();
  private final Map<String, DevWorkflowInstance> instances = new LinkedHashMap<>();

  private WorkflowEngine(Builder b) {
    this.name = b.name;
    this.retries = b.retries;
    this.clock = b.clock != null ? b.clock : DevClock.virtual(Instant.now());
    if (b.caller != null) {
      this.caller = b.caller;
    } else if (b.workflow != null) {
      this.caller = inProcess(b.workflow, clock);
    } else {
      throw new IllegalArgumentException("dev: a workflow engine needs a workflow or a caller");
    }
  }

  /**
   * An engine that runs {@code workflow} in this process on a virtual clock at the current time.
   */
  public static WorkflowEngine of(Workflow workflow) {
    return builder().workflow(workflow).build();
  }

  /** A builder for an engine. */
  public static Builder builder() {
    return new Builder();
  }

  /** A caller that runs {@code workflow} with {@link WorkflowRunner} on {@code clock}. */
  static Caller inProcess(Workflow workflow, DevClock clock) {
    Objects.requireNonNull(workflow, "workflow");
    Clock time = clockOf(clock);
    return body ->
        new InvocationTarget.Answer(
            200, Json.writeBytes(WorkflowRunner.run(workflow, Json.parse(body), time)));
  }

  /** {@code clock} as a {@link Clock} (UTC) for the SDK's workflow steps. */
  static Clock clockOf(DevClock clock) {
    return new Clock() {
      @Override
      public ZoneId getZone() {
        return ZoneOffset.UTC;
      }

      @Override
      public Clock withZone(ZoneId zone) {
        return Clock.fixed(clock.now(), zone);
      }

      @Override
      public Instant instant() {
        return clock.now();
      }
    };
  }

  /** The workflow's name in each call ({@code workflow} by default). */
  public String name() {
    return name;
  }

  /** The retries of a failed call (the component's {@code workflow.retries}; 3 by default). */
  public int retries() {
    return retries;
  }

  /** The engine's time. */
  public DevClock clock() {
    return clock;
  }

  Caller caller() {
    return caller;
  }

  /** {@link #create(String, Object)} with a random id and no params. */
  public DevWorkflowInstance create() {
    return create(null, null);
  }

  /** {@link #create(String, Object)} with a random id. */
  public DevWorkflowInstance create(Object params) {
    return create(null, params);
  }

  /**
   * Starts an instance, {@code queued} now.
   *
   * @param id its id ({@code [A-Za-z0-9_][A-Za-z0-9_-]{0,99}}); {@code null} is a random UUID
   * @param params any value with a JSON form; {@code null} is JSON null
   * @throws InvalidRequestException for an id that is not valid
   * @throws InstanceExistsException for an id that is taken
   */
  public DevWorkflowInstance create(String id, Object params) {
    String instanceId = id == null || id.isEmpty() ? Util.uuid4() : id;
    if (!ID.matcher(instanceId).matches()) {
      throw new InvalidRequestException(
          "invalid", "'" + instanceId + "' is not an instance id", 400, null);
    }
    JsonValue value = params == null ? JsonNull.INSTANCE : Json.from(params);
    lock.lock();
    try {
      if (instances.containsKey(instanceId)) {
        throw new InstanceExistsException(
            "instance_exists", "instance " + instanceId + " exists", 409, null);
      }
      DevWorkflowInstance instance = new DevWorkflowInstance(this, instanceId, value);
      instances.put(instanceId, instance);
      return instance;
    } finally {
      lock.unlock();
    }
  }

  /** The instance {@code id}; {@code null} for none. */
  public DevWorkflowInstance instance(String id) {
    lock.lock();
    try {
      return instances.get(id);
    } finally {
      lock.unlock();
    }
  }

  /** The instances, oldest first. */
  public List<DevWorkflowInstance> instances() {
    lock.lock();
    try {
      return List.copyOf(instances.values());
    } finally {
      lock.unlock();
    }
  }

  /** Calls every instance due at the engine's time once; returns how many. */
  public int runDue() {
    List<DevWorkflowInstance> due = new ArrayList<>();
    for (DevWorkflowInstance i : instances()) {
      if (i.due()) {
        due.add(i);
      }
    }
    for (DevWorkflowInstance i : due) {
      i.call();
    }
    return due.size();
  }

  @Override
  public String toString() {
    return "WorkflowEngine[" + name + "]";
  }

  /** Builds a {@link WorkflowEngine}. */
  public static final class Builder {
    private Workflow workflow;
    private Caller caller;
    private String name = "workflow";
    private int retries = 3;
    private DevClock clock;

    Builder() {}

    /** Runs {@code value} in this process (the engine's clock is its steps' time). */
    public Builder workflow(Workflow value) {
      this.workflow = value;
      return this;
    }

    /** Sends each call through {@code value} instead; wins over {@link #workflow(Workflow)}. */
    public Builder caller(Caller value) {
      this.caller = value;
      return this;
    }

    /** The workflow's name in each call; default {@code workflow}. */
    public Builder name(String value) {
      this.name = Objects.requireNonNull(value, "name");
      return this;
    }

    /** The retries of a failed call; default 3. */
    public Builder retries(int value) {
      if (value < 0) {
        throw new IllegalArgumentException("retries are 0 or more");
      }
      this.retries = value;
      return this;
    }

    /** The engine's time; default a virtual clock at the current time. */
    public Builder clock(DevClock value) {
      this.clock = value;
      return this;
    }

    /**
     * The engine.
     *
     * @throws IllegalArgumentException without a workflow or a caller
     */
    public WorkflowEngine build() {
      return new WorkflowEngine(this);
    }
  }
}

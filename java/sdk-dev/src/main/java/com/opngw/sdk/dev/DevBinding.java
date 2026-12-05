package com.opngw.sdk.dev;

import java.time.Duration;
import java.util.Objects;

/**
 * One binding of the dev runtime: its kind ({@link com.opngw.sdk.Kind}) and the settings of that
 * kind. Build one with {@link #of(String)} or {@link #builder(String)}.
 *
 * <pre>{@code
 * DevBinding.builder(Kind.QUEUE)
 *     .consumer(DevConsumer.defaults().withRetries(1).withDeadLetter("jobs-dlq"))
 *     .build();
 * }</pre>
 */
public final class DevBinding {
  private final String kind;
  private final String file;
  private final boolean versioning;
  private final DevConsumer consumer;
  private final Duration deliveryDelay;
  private final String workflow;
  private final String target;
  private final String connectionString;
  private final String ownerConnectionString;

  private DevBinding(Builder b) {
    this.kind = b.kind;
    this.file = b.file;
    this.versioning = b.versioning;
    this.consumer = b.consumer;
    this.deliveryDelay = b.deliveryDelay;
    this.workflow = b.workflow;
    this.target = b.target;
    this.connectionString = b.connectionString;
    this.ownerConnectionString = b.ownerConnectionString;
  }

  /** A binding of {@code kind} with the default settings. */
  public static DevBinding of(String kind) {
    return builder(kind).build();
  }

  /** A builder for a binding of {@code kind}. */
  public static Builder builder(String kind) {
    return new Builder(kind);
  }

  /** The kind ({@link com.opngw.sdk.Kind}). */
  public String kind() {
    return kind;
  }

  /**
   * A SQLite binding's database file; {@code null} is {@code <dir>/<name>.sqlite}, or an in-memory
   * database without a directory ({@code :memory:} is always in memory).
   */
  public String file() {
    return file;
  }

  /** Whether a bucket keeps every version of its objects (opngw ADR-0107, "Enabled"). */
  public boolean versioning() {
    return versioning;
  }

  /**
   * A queue's consumer: its messages are delivered to the runtime's invocations target; {@code
   * null} leaves the queue to be pulled.
   */
  public DevConsumer consumer() {
    return consumer;
  }

  /** How long every message of a queue is delayed that names no delay of its own. */
  public Duration deliveryDelay() {
    return deliveryDelay;
  }

  /** A workflow binding's workflow name in each call; {@code null} is the binding's name. */
  public String workflow() {
    return workflow;
  }

  /** The URL a service binding reaches ({@code http://localhost:8081}). */
  public String target() {
    return target;
  }

  /** What a PostgreSQL binding answers ({@code postgres://user:password@host:port/db}). */
  public String connectionString() {
    return connectionString;
  }

  /** What a PostgreSQL binding answers for {@code role=owner}; {@code null} is the other one. */
  public String ownerConnectionString() {
    return ownerConnectionString;
  }

  /** A builder with this binding's values. */
  public Builder toBuilder() {
    Builder b = new Builder(kind);
    b.file = file;
    b.versioning = versioning;
    b.consumer = consumer;
    b.deliveryDelay = deliveryDelay;
    b.workflow = workflow;
    b.target = target;
    b.connectionString = connectionString;
    b.ownerConnectionString = ownerConnectionString;
    return b;
  }

  @Override
  public String toString() {
    return "DevBinding[kind=" + kind + "]";
  }

  /** Builds a {@link DevBinding}. */
  public static final class Builder {
    private final String kind;
    private String file;
    private boolean versioning;
    private DevConsumer consumer;
    private Duration deliveryDelay = Duration.ZERO;
    private String workflow;
    private String target;
    private String connectionString;
    private String ownerConnectionString;

    Builder(String kind) {
      this.kind = Objects.requireNonNull(kind, "kind");
    }

    /** See {@link DevBinding#file()}. */
    public Builder file(String value) {
      this.file = value;
      return this;
    }

    /** See {@link DevBinding#versioning()}. */
    public Builder versioning(boolean value) {
      this.versioning = value;
      return this;
    }

    /** See {@link DevBinding#consumer()}. */
    public Builder consumer(DevConsumer value) {
      this.consumer = value;
      return this;
    }

    /** See {@link DevBinding#deliveryDelay()}. */
    public Builder deliveryDelay(Duration value) {
      Objects.requireNonNull(value, "deliveryDelay");
      if (value.isNegative() || value.compareTo(Duration.ofHours(12)) > 0) {
        throw new IllegalArgumentException("deliveryDelay is 0 to 12 hours");
      }
      this.deliveryDelay = value;
      return this;
    }

    /** See {@link DevBinding#workflow()}. */
    public Builder workflow(String value) {
      this.workflow = value;
      return this;
    }

    /** See {@link DevBinding#target()}. */
    public Builder target(String value) {
      this.target = value;
      return this;
    }

    /** See {@link DevBinding#connectionString()}. */
    public Builder connectionString(String value) {
      this.connectionString = value;
      return this;
    }

    /** See {@link DevBinding#ownerConnectionString()}. */
    public Builder ownerConnectionString(String value) {
      this.ownerConnectionString = value;
      return this;
    }

    /** The binding. */
    public DevBinding build() {
      return new DevBinding(this);
    }
  }
}

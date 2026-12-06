package com.opngw.sdk.dev;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * One binding of the dev runtime: its kind ({@link com.opngw.sdk.Kind}) and the settings of that
 * kind. Build one with {@link #of(String)} or {@link #builder(String)}.
 *
 * <pre>{@code
 * DevBinding.builder(Kind.QUEUE)
 *     .consumer(DevConsumer.defaults().withRetries(1).withDeadLetter("jobs-dlq"))
 *     .build();
 * }</pre>
 *
 * <p>Email bindings take the manifest's policy ({@link Builder#allowedSenderAddresses}, {@link
 * Builder#destinationAddress} or {@link Builder#allowedDestinationAddresses}); vector indexes their
 * {@link Builder#dimensions}, {@link Builder#metric} and {@link Builder#metadataIndexes}; Analytics
 * Engine datasets their {@link Builder#dataset}.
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
  private final int retries;
  private final List<String> allowedSenderAddresses;
  private final String destinationAddress;
  private final List<String> allowedDestinationAddresses;
  private final Integer dimensions;
  private final String metric;
  private final Map<String, String> metadataIndexes;
  private final String dataset;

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
    this.retries = b.retries;
    this.allowedSenderAddresses = b.allowedSenderAddresses;
    this.destinationAddress = b.destinationAddress;
    this.allowedDestinationAddresses = b.allowedDestinationAddresses;
    this.dimensions = b.dimensions;
    this.metric = b.metric;
    this.metadataIndexes = b.metadataIndexes;
    this.dataset = b.dataset;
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

  /** A workflow's retries of a failed call (the component's {@code workflow.retries}; 3). */
  public int retries() {
    return retries;
  }

  /**
   * The From addresses (or bare domains for any address there) an email binding may send from;
   * {@code null} allows any.
   */
  public List<String> allowedSenderAddresses() {
    return allowedSenderAddresses;
  }

  /** The one recipient every message of an email binding must have; {@code null} for none. */
  public String destinationAddress() {
    return destinationAddress;
  }

  /** The recipients a message of an email binding may have; {@code null} allows any. */
  public List<String> allowedDestinationAddresses() {
    return allowedDestinationAddresses;
  }

  /**
   * A vector index's dimensions (1–1536); {@code null} lets the first write fix them (opngw
   * ADR-0126).
   */
  public Integer dimensions() {
    return dimensions;
  }

  /**
   * A vector index's metric: {@code cosine} (the default, also for {@code null}), {@code euclidean}
   * or {@code dot-product}.
   */
  public String metric() {
    return metric;
  }

  /**
   * A vector index's metadata indexes, property (a dot path) to type ({@code string}, {@code
   * number} or {@code boolean}): what {@code returnMetadata: "indexed"} returns; {@code null} for
   * none.
   */
  public Map<String, String> metadataIndexes() {
    return metadataIndexes;
  }

  /**
   * An Analytics Engine binding's dataset (opngw ADR-0140); {@code null}: the binding's name. Its
   * rows are kept in {@code state.sqlite}, table {@code data_points}.
   */
  public String dataset() {
    return dataset;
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
    b.retries = retries;
    b.allowedSenderAddresses = allowedSenderAddresses;
    b.destinationAddress = destinationAddress;
    b.allowedDestinationAddresses = allowedDestinationAddresses;
    b.dimensions = dimensions;
    b.metric = metric;
    b.metadataIndexes = metadataIndexes;
    b.dataset = dataset;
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
    private int retries = 3;
    private List<String> allowedSenderAddresses;
    private String destinationAddress;
    private List<String> allowedDestinationAddresses;
    private Integer dimensions;
    private String metric;
    private String dataset;
    private Map<String, String> metadataIndexes;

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

    /** See {@link DevBinding#retries()}. */
    public Builder retries(int value) {
      if (value < 0) {
        throw new IllegalArgumentException("retries are 0 or more");
      }
      this.retries = value;
      return this;
    }

    /** See {@link DevBinding#allowedSenderAddresses()}. */
    public Builder allowedSenderAddresses(List<String> value) {
      this.allowedSenderAddresses = value == null ? null : List.copyOf(value);
      return this;
    }

    /** See {@link DevBinding#destinationAddress()}. */
    public Builder destinationAddress(String value) {
      this.destinationAddress = value;
      return this;
    }

    /** See {@link DevBinding#allowedDestinationAddresses()}. */
    public Builder allowedDestinationAddresses(List<String> value) {
      this.allowedDestinationAddresses = value == null ? null : List.copyOf(value);
      return this;
    }

    /** See {@link DevBinding#dimensions()}. */
    public Builder dimensions(Integer value) {
      this.dimensions = value;
      return this;
    }

    /** See {@link DevBinding#metric()}. */
    public Builder metric(String value) {
      this.metric = value;
      return this;
    }

    /** See {@link DevBinding#dataset()}. */
    public Builder dataset(String value) {
      this.dataset = value;
      return this;
    }

    /** See {@link DevBinding#metadataIndexes()}. */
    public Builder metadataIndexes(Map<String, String> value) {
      this.metadataIndexes =
          value == null ? null : Collections.unmodifiableMap(new TreeMap<>(value));
      return this;
    }

    /** The binding. */
    public DevBinding build() {
      return new DevBinding(this);
    }
  }
}

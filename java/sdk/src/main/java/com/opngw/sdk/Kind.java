package com.opngw.sdk;

import java.util.List;

/**
 * The kinds of bindings ({@link BindingConfig#kind()}). Other strings may come from a newer runner;
 * the accessors of {@link Env} check a binding's kind against these.
 */
public final class Kind {
  /** A SQLite database (like D1): {@link Env#sqlite(String)}. */
  public static final String SQLITE = "sqlite";

  /** A bucket (like R2). */
  public static final String BUCKET = "bucket";

  /** A PostgreSQL database (like Hyperdrive). */
  public static final String POSTGRES = "postgres";

  /** A service binding (like a Workers service binding). */
  public static final String SERVICE = "service";

  /** A KV namespace (like Workers KV). */
  public static final String KV = "kv";

  /** A queue (like Cloudflare Queues). */
  public static final String QUEUE = "queue";

  /** A workflow binding (like a Cloudflare Workflows binding). */
  public static final String WORKFLOW = "workflow";

  /** A Durable Object namespace (opngw ADR-0091, ADR-0121). */
  public static final String DURABLE_OBJECT = "durable_object";

  /** An email binding (opngw ADR-0108). */
  public static final String EMAIL = "email";

  /** A vector index like Cloudflare Vectorize (opngw ADR-0126). */
  public static final String VECTORIZE = "vectorize";

  /** An images binding like Cloudflare's (opngw ADR-0131). */
  public static final String IMAGES = "images";

  /** A headless browser like Cloudflare Browser Rendering (opngw ADR-0130). */
  public static final String BROWSER = "browser";

  /** Video streaming like Cloudflare's stream binding (opngw ADR-0131 §7). */
  public static final String STREAM = "stream";

  /** Media transformations like Cloudflare's media binding (opngw ADR-0131 §7). */
  public static final String MEDIA = "media";

  /** TURN credentials, SFU calls and meetings (opngw ADR-0156 §4). */
  public static final String REALTIME = "realtime";

  /** Data points into a dataset like Workers Analytics Engine (opngw ADR-0140). */
  public static final String ANALYTICS_ENGINE = "analytics_engine";

  /** Every kind this SDK knows, in the order of the other SDKs. */
  public static final List<String> ALL =
      List.of(
          SQLITE,
          BUCKET,
          POSTGRES,
          SERVICE,
          KV,
          QUEUE,
          WORKFLOW,
          DURABLE_OBJECT,
          EMAIL,
          VECTORIZE,
          IMAGES,
          BROWSER,
          STREAM,
          MEDIA,
          REALTIME,
          ANALYTICS_ENGINE);

  private Kind() {}
}

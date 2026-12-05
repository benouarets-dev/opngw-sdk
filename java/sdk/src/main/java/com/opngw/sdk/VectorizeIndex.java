package com.opngw.sdk;

import com.opngw.sdk.internal.Call;
import com.opngw.sdk.internal.Errors;
import com.opngw.sdk.internal.Text;
import com.opngw.sdk.internal.Transport;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.util.ArrayList;
import java.util.List;

/**
 * A vector index (kind {@code vectorize}) like Cloudflare Vectorize (opngw ADR-0126 §5–§8): insert,
 * upsert, query by vector or by id with namespaces and metadata filters, get and delete by ids,
 * describe. The bindings proxy keeps the vectors in pgvector in the environment's own PostgreSQL
 * instance; mutations are visible to the next query.
 *
 * <pre>{@code
 * VectorizeIndex index = env.vectorize("docs");
 * index.upsert(List.of(Vector.of("a", embedding).withMetadata(Map.of("genre", "doc"))));
 * VectorMatches found = index.query(embedding,
 *     VectorQuery.defaults().withTopK(3).withFilter(Map.of("genre", "doc")));
 * }</pre>
 *
 * <p>The SDK checks Vectorize's limits before it sends a call ({@link InvalidRequestException}, or
 * {@link TooLargeException} for a batch). Safe for concurrent use.
 */
public final class VectorizeIndex {
  /** The most vectors per insert or upsert. */
  public static final int MAX_BATCH = 1000;

  /** The most ids per getByIds or deleteByIds. */
  public static final int MAX_IDS = 1000;

  /** The longest id and namespace, in bytes. */
  public static final int MAX_ID = 64;

  /** The most values of a vector. */
  public static final int MAX_DIMENSIONS = 1536;

  /** The largest metadata of a vector, as compact JSON in bytes. */
  public static final int MAX_METADATA = 10 << 10;

  /** The most matches of a query. */
  public static final int MAX_TOP_K = 100;

  /** The most matches of a query with values or all metadata. */
  public static final int MAX_TOP_K_WITH_DATA = 50;

  private final Env env;
  private final String name;
  private final BindingConfig config;

  VectorizeIndex(Env env, String name, BindingConfig config) {
    this.env = env;
    this.name = name;
    this.config = config;
  }

  /** The binding's name. */
  public String name() {
    return name;
  }

  private JsonObject call(String rest, JsonObject body) {
    String url = env.baseUrl(name, config.url()) + "/v1/vectorize/" + Transport.segment(name);
    Call call = new Call(body == null ? "GET" : "POST", url + rest).binding(name);
    if (body != null) {
      call.json(body);
    }
    if (env.transport().sendJson(call) instanceof JsonObject o) {
      return o;
    }
    throw Errors.unexpected(name, 200, "the answer is not the expected JSON object");
  }

  // --- checks ----------------------------------------------------------------------------------

  private String checkId(String value, String what) {
    if (value == null || value.isEmpty() || Text.utf8Length(value) > MAX_ID) {
      throw Errors.invalid(name, what + " is 1–64 bytes of text");
    }
    return value;
  }

  private String checkNamespace(String value, String what) {
    if (value != null && Text.utf8Length(value) > MAX_ID) {
      throw Errors.invalid(name, what + " is text of at most 64 bytes");
    }
    return value;
  }

  private JsonArray values(float[] values, String what) {
    if (values == null || values.length < 1 || values.length > MAX_DIMENSIONS) {
      throw Errors.invalid(name, what + ": 1–" + MAX_DIMENSIONS + " values");
    }
    List<JsonValue> out = new ArrayList<>(values.length);
    for (float v : values) {
      if (!Float.isFinite(v)) {
        throw Errors.invalid(name, what + ": values are finite numbers");
      }
      out.add(JsonNumber.of(v));
    }
    return new JsonArray(out);
  }

  private JsonArray ids(List<String> ids) {
    if (ids == null) {
      throw Errors.invalid(name, "ids is a list of ids");
    }
    if (ids.size() > MAX_IDS) {
      throw Errors.tooLarge(name, "at most " + MAX_IDS + " ids per call");
    }
    List<JsonValue> out = new ArrayList<>(ids.size());
    for (String id : ids) {
      out.add(new JsonString(checkId(id, "an id")));
    }
    return new JsonArray(out);
  }

  private JsonObject wire(int i, Vector vector) {
    String what = "vectors[" + i + "]";
    if (vector == null) {
      throw Errors.invalid(name, what + ": a vector is a Vector");
    }
    JsonObject.Builder out =
        JsonObject.builder()
            .put("id", checkId(vector.id(), what + ": id"))
            .put("values", values(vector.values(), what));
    if (vector.namespace() != null) {
      out.put("namespace", checkNamespace(vector.namespace(), what + ": namespace"));
    }
    if (vector.metadata() != null) {
      if (!(vector.metadata() instanceof JsonObject metadata)) {
        throw Errors.invalid(name, what + ": metadata is an object");
      }
      if (Text.utf8Length(Json.write(metadata)) > MAX_METADATA) {
        throw Errors.invalid(name, what + ": metadata is at most 10 KiB");
      }
      out.put("metadata", metadata);
    }
    return out.build();
  }

  private VectorMutation write(String call, List<Vector> vectors) {
    if (vectors.size() > MAX_BATCH) {
      throw Errors.tooLarge(name, "at most " + MAX_BATCH + " vectors per call");
    }
    List<JsonValue> wire = new ArrayList<>(vectors.size());
    for (int i = 0; i < vectors.size(); i++) {
      wire.add(wire(i, vectors.get(i)));
    }
    return mutation(
        call("/" + call, JsonObject.builder().put("vectors", new JsonArray(wire)).build()));
  }

  private JsonObject.Builder queryBody(VectorQuery options) {
    VectorQuery o = options == null ? VectorQuery.defaults() : options;
    VectorQuery.ReturnMetadata metadata =
        o.returnMetadata() == null ? VectorQuery.ReturnMetadata.NONE : o.returnMetadata();
    boolean data = o.returnValues() || metadata == VectorQuery.ReturnMetadata.ALL;
    int most = data ? MAX_TOP_K_WITH_DATA : MAX_TOP_K;
    if (o.topK() < 1 || o.topK() > most) {
      throw Errors.invalid(
          name, "topK is 1–" + most + (data ? " with returnValues or returnMetadata all" : ""));
    }
    JsonObject.Builder body = JsonObject.builder().put("topK", o.topK());
    if (o.namespace() != null) {
      body.put("namespace", checkNamespace(o.namespace(), "namespace"));
    }
    if (o.returnValues()) {
      body.put("returnValues", true);
    }
    if (metadata != VectorQuery.ReturnMetadata.NONE) {
      body.put("returnMetadata", metadata.wire());
    }
    if (o.filter() != null) {
      if (!(o.filter() instanceof JsonObject filter)) {
        throw Errors.invalid(name, "filter is an object");
      }
      body.put("filter", filter);
    }
    return body;
  }

  private VectorMatches query(JsonObject body) {
    JsonObject answer = call("/query", body);
    List<VectorMatch> matches = new ArrayList<>();
    JsonArray list = answer.getArray("matches");
    if (list != null) {
      for (JsonValue m : list.elements()) {
        if (m instanceof JsonObject o) {
          JsonNumber score = o.getNumber("score");
          matches.add(
              new VectorMatch(
                  WorkflowBinding.text(o.get("id")),
                  score == null ? Double.NaN : score.doubleValue(),
                  floats(o.get("values")),
                  o.getString("namespace"),
                  o.getObject("metadata")));
        }
      }
    }
    return new VectorMatches(integer(answer.get("count")), matches);
  }

  private static float[] floats(JsonValue value) {
    if (!(value instanceof JsonArray a)) {
      return null;
    }
    List<JsonValue> numbers = a.elements().stream().filter(v -> v instanceof JsonNumber).toList();
    float[] out = new float[numbers.size()];
    for (int i = 0; i < out.length; i++) {
      out[i] = (float) ((JsonNumber) numbers.get(i)).doubleValue();
    }
    return out;
  }

  private static long integer(JsonValue value) {
    if (value instanceof JsonNumber n && n.isInteger()) {
      try {
        return n.longValue();
      } catch (RuntimeException e) {
        return 0;
      }
    }
    return 0;
  }

  private static VectorMutation mutation(JsonObject v) {
    List<String> ids = new ArrayList<>();
    if (v.getArray("ids") != null) {
      for (JsonValue id : v.getArray("ids").elements()) {
        ids.add(WorkflowBinding.text(id));
      }
    }
    return new VectorMutation(
        WorkflowBinding.text(v.get("mutationId")), integer(v.get("count")), ids);
  }

  // --- calls -----------------------------------------------------------------------------------

  /**
   * Adds vectors; an id the index has already stays unchanged and is not in the answer's ids.
   *
   * @throws InvalidRequestException for a vector outside the limits or of other dimensions than the
   *     index's
   * @throws TooLargeException for more than 1000 vectors
   */
  public VectorMutation insert(List<Vector> vectors) {
    return write("insert", vectors);
  }

  /**
   * Adds vectors and replaces those with the same id in full (values, namespace and metadata).
   *
   * @throws InvalidRequestException for a vector outside the limits or of other dimensions than the
   *     index's
   * @throws TooLargeException for more than 1000 vectors
   */
  public VectorMutation upsert(List<Vector> vectors) {
    return write("upsert", vectors);
  }

  /** The five vectors closest to {@code vector} ({@link #query(float[], VectorQuery)}). */
  public VectorMatches query(float[] vector) {
    return query(vector, null);
  }

  /**
   * The vectors closest to {@code vector}, best first: in the options' namespace if given, among
   * those whose metadata matches its filter.
   *
   * @throws InvalidRequestException for a vector of other dimensions than the index's, options
   *     outside the limits or an invalid filter
   */
  public VectorMatches query(float[] vector, VectorQuery options) {
    JsonArray values = values(vector, "vector");
    return query(queryBody(options).put("vector", values).build());
  }

  /**
   * Queries with the values of the vector with that id ({@link #queryById(String, VectorQuery)}).
   */
  public VectorMatches queryById(String id) {
    return queryById(id, null);
  }

  /**
   * Queries with the values of the vector with that id (Vectorize's {@code queryById}); an unknown
   * id finds nothing.
   */
  public VectorMatches queryById(String id, VectorQuery options) {
    JsonObject.Builder body = queryBody(options);
    return query(body.put("id", checkId(id, "id")).build());
  }

  /**
   * The vectors with those ids (values, namespace and all metadata) in the order asked for; unknown
   * ids are left out.
   *
   * @throws TooLargeException for more than 1000 ids
   */
  public List<Vector> getByIds(List<String> ids) {
    JsonObject answer = call("/get_by_ids", JsonObject.builder().put("ids", ids(ids)).build());
    List<Vector> out = new ArrayList<>();
    JsonArray list = answer.getArray("vectors");
    if (list != null) {
      for (JsonValue v : list.elements()) {
        JsonObject o = v instanceof JsonObject obj ? obj : JsonObject.EMPTY;
        float[] values = floats(o.get("values"));
        out.add(
            new Vector(
                WorkflowBinding.text(o.get("id")),
                values == null ? new float[0] : values,
                o.getString("namespace"),
                o.getObject("metadata")));
      }
    }
    return out;
  }

  /**
   * Deletes the vectors with those ids; the answer names those that were there.
   *
   * @throws TooLargeException for more than 1000 ids
   */
  public VectorMutation deleteByIds(List<String> ids) {
    return mutation(call("/delete_by_ids", JsonObject.builder().put("ids", ids(ids)).build()));
  }

  /** The index's dimensions, metric, vector count and last mutation. */
  public VectorIndexInfo describe() {
    JsonObject answer = call("", null);
    return new VectorIndexInfo(
        integer(answer.get("dimensions")),
        WorkflowBinding.text(answer.get("metric")),
        integer(answer.get("vectorCount")),
        integer(answer.get("processedUpToDatetime")),
        integer(answer.get("processedUpToMutation")));
  }

  @Override
  public String toString() {
    return "VectorizeIndex(" + name + ")";
  }
}

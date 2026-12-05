package com.opngw.sdk.dev;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonBoolean;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNull;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.IntPredicate;
import java.util.function.Predicate;

/**
 * One vector index binding's calls on the runtime's state (opngw ADR-0126 §8): the binding's
 * dimensions (or the first write's), metric and metadata indexes, exhaustive search with the
 * proxy's scores (pgvector's operators), metadata filters and Vectorize's limits.
 */
final class VectorIndex {
  static final int MAX_DIMENSIONS = 1536;
  static final int MAX_BATCH = 1000;
  static final int MAX_IDS = 1000;
  static final int MAX_ID = 64;
  static final int MAX_METADATA = 10 << 10;
  static final int MAX_TOP_K = 100;
  static final int MAX_TOP_K_WITH_DATA = 50;
  static final int DEFAULT_TOP_K = 5;
  static final int MAX_FILTER = 2048;
  static final int MAX_KEY = 512;
  static final int INDEXED_STRING = 64;
  static final int MAX_INDEXES = 10;
  static final int MAX_REQUEST = 24 << 20;
  static final List<String> METRICS = List.of("cosine", "euclidean", "dot-product");

  private final State state;
  private final String name;
  private final Integer dimensions;
  private final String metric;
  private final Map<String, String> indexes;

  VectorIndex(State state, String name, DevBinding config) {
    this.state = state;
    this.name = name;
    this.dimensions = config.dimensions();
    this.metric = config.metric() != null ? config.metric() : "cosine";
    this.indexes = config.metadataIndexes() != null ? config.metadataIndexes() : Map.of();
  }

  /** Checks a vector index binding when the runtime starts. */
  static void checkBinding(String name, DevBinding b) {
    String metric = b.metric() != null ? b.metric() : "cosine";
    if (!METRICS.contains(metric)) {
      throw new IllegalArgumentException(
          "dev: binding " + name + ": metric is cosine, euclidean or dot-product");
    }
    if (b.dimensions() != null && (b.dimensions() < 1 || b.dimensions() > MAX_DIMENSIONS)) {
      throw new IllegalArgumentException(
          "dev: binding " + name + ": dimensions are 1–" + MAX_DIMENSIONS);
    }
    Map<String, String> indexes = b.metadataIndexes() != null ? b.metadataIndexes() : Map.of();
    if (indexes.size() > MAX_INDEXES) {
      throw new IllegalArgumentException(
          "dev: binding " + name + ": at most " + MAX_INDEXES + " metadata indexes");
    }
    indexes.forEach(
        (prop, kind) -> {
          if (!validFilterKey(prop)) {
            throw new IllegalArgumentException(
                "dev: binding " + name + ": metadata index '" + prop + "' is no valid property");
          }
          if (!List.of("string", "number", "boolean").contains(kind)) {
            throw new IllegalArgumentException(
                "dev: binding "
                    + name
                    + ": metadata index "
                    + prop
                    + " is string, number or boolean, not '"
                    + kind
                    + "'");
          }
        });
  }

  // --- the RPC -----------------------------------------------------------------------------------

  /** {@code GET /v1/vectorize/{name}} and {@code POST …/{insert,upsert,query,…}}. */
  JsonObject serve(String method, String call, byte[] body) throws SQLException {
    if (call.isEmpty()) {
      DevRuntime.allow(method, "GET");
      return describe();
    }
    if (!List.of("insert", "upsert", "query", "get_by_ids", "delete_by_ids").contains(call)) {
      throw Fail.unknownCall();
    }
    DevRuntime.allow(method, "POST");
    if (body.length > MAX_REQUEST) {
      throw new Fail(413, "too_large", "the request is too large");
    }
    JsonValue data;
    try {
      data = Json.parse(body);
    } catch (JsonException e) {
      throw Fail.invalid("the body is no JSON: " + e.getMessage());
    }
    return switch (call) {
      case "insert" -> write(data, false);
      case "upsert" -> write(data, true);
      case "query" -> query(data);
      case "get_by_ids" -> get(data);
      default -> delete(data);
    };
  }

  // --- values and ids ----------------------------------------------------------------------------

  private static int utf8(String s) {
    return s.getBytes(StandardCharsets.UTF_8).length;
  }

  static boolean validId(JsonValue v) {
    return v instanceof JsonString s && utf8(s.value()) >= 1 && utf8(s.value()) <= MAX_ID;
  }

  /** 1–1536 finite numbers, as the 32-bit floats the index keeps. */
  static float[] values(JsonValue value) {
    if (!(value instanceof JsonArray list)) {
      throw new IllegalArgumentException("values are a list of numbers");
    }
    int n = list.size();
    if (n < 1 || n > MAX_DIMENSIONS) {
      throw new IllegalArgumentException("1–" + MAX_DIMENSIONS + " values");
    }
    float[] out = new float[n];
    for (int i = 0; i < n; i++) {
      if (!(list.elements().get(i) instanceof JsonNumber num)) {
        throw new IllegalArgumentException("values are finite numbers");
      }
      float f = (float) num.doubleValue();
      if (!Float.isFinite(f)) {
        throw new IllegalArgumentException("values are finite numbers");
      }
      out[i] = f;
    }
    return out;
  }

  static byte[] pack(float[] values) {
    ByteBuffer b = ByteBuffer.allocate(values.length * 4).order(ByteOrder.LITTLE_ENDIAN);
    for (float f : values) {
      b.putFloat(f);
    }
    return b.array();
  }

  static float[] unpack(byte[] data) {
    ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
    float[] out = new float[data.length / 4];
    for (int i = 0; i < out.length; i++) {
      out[i] = b.getFloat();
    }
    return out;
  }

  private static JsonArray wire(float[] values) {
    List<JsonValue> out = new ArrayList<>(values.length);
    for (float f : values) {
      out.add(JsonNumber.of((double) f));
    }
    return new JsonArray(out);
  }

  /** A vector to write: id, namespace, values, metadata as compact JSON. */
  private record Entry(String id, String namespace, float[] values, String metadata) {}

  private static Entry parseVector(JsonValue value) {
    if (!(value instanceof JsonObject o)) {
      throw new IllegalArgumentException("a vector is an object");
    }
    for (String key : new TreeSet<>(o.members().keySet())) {
      if (!List.of("id", "values", "namespace", "metadata").contains(key)) {
        throw new IllegalArgumentException("unknown field " + key);
      }
    }
    if (!validId(o.get("id"))) {
      throw new IllegalArgumentException("id is 1–64 bytes of text");
    }
    if (!o.has("values")) {
      throw new IllegalArgumentException("values are missing");
    }
    float[] values = values(o.get("values"));
    JsonValue ns = o.get("namespace");
    String namespace = null;
    if (ns != null && !ns.isNull()) {
      if (!(ns instanceof JsonString s) || utf8(s.value()) > MAX_ID) {
        throw new IllegalArgumentException("namespace is text of at most 64 bytes");
      }
      namespace = s.value();
    }
    JsonValue metadata = o.get("metadata");
    String text = null;
    if (metadata != null && !metadata.isNull()) {
      if (!(metadata instanceof JsonObject)) {
        throw new IllegalArgumentException("metadata is an object");
      }
      text = Json.write(metadata);
      if (utf8(text) > MAX_METADATA) {
        throw new IllegalArgumentException("metadata is at most 10 KiB");
      }
    }
    return new Entry(((JsonString) o.get("id")).value(), namespace, values, text);
  }

  private static List<String> ids(JsonValue data) {
    if (!(data.get("ids") instanceof JsonArray list) || !(data instanceof JsonObject)) {
      throw Fail.invalid("ids is a list of ids");
    }
    if (list.size() > MAX_IDS) {
      throw new Fail(413, "too_large", "at most " + MAX_IDS + " ids per call");
    }
    Set<String> out = new LinkedHashSet<>();
    for (JsonValue v : list.elements()) {
      if (!validId(v)) {
        throw Fail.invalid("an id is 1–64 bytes of text");
      }
      out.add(((JsonString) v).value());
    }
    return List.copyOf(out);
  }

  // --- filters -----------------------------------------------------------------------------------

  static boolean validFilterKey(String key) {
    if (key.isEmpty() || key.length() > MAX_KEY || key.startsWith("$")) {
      return false;
    }
    if (key.contains("\"") || key.contains("|")) {
      return false;
    }
    for (String part : key.split("\\.", -1)) {
      if (part.isEmpty()) {
        return false;
      }
    }
    return true;
  }

  /** {@code metadata #> path}: object keys and array positions; Java null when missing. */
  static JsonValue lookupPath(JsonValue metadata, String[] path) {
    JsonValue v = metadata;
    if (v == null || v.isNull()) {
      return null;
    }
    for (String part : path) {
      if (v instanceof JsonObject o) {
        if (!o.has(part)) {
          return null;
        }
        v = o.get(part);
      } else if (v instanceof JsonArray a) {
        int i;
        try {
          i = Integer.parseInt(part.strip());
        } catch (NumberFormatException e) {
          return null;
        }
        if (i < 0) {
          i += a.size();
        }
        if (i < 0 || i >= a.size()) {
          return null;
        }
        v = a.elements().get(i);
      } else {
        return null;
      }
    }
    return v;
  }

  private static int compareNumbers(JsonNumber a, JsonNumber b) {
    return new BigDecimal(a.text()).compareTo(new BigDecimal(b.text()));
  }

  /** Code point order, which is UTF-8's byte order (COLLATE "C"). */
  static int compareText(String a, String b) {
    int i = 0;
    int j = 0;
    while (i < a.length() && j < b.length()) {
      int x = a.codePointAt(i);
      int y = b.codePointAt(j);
      if (x != y) {
        return Integer.compare(x, y);
      }
      i += Character.charCount(x);
      j += Character.charCount(y);
    }
    return Integer.compare(a.length() - i, b.length() - j);
  }

  /** jsonb equality of a stored value and a filter's scalar (numbers by value). */
  private static boolean jsonEqual(JsonValue stored, JsonValue want) {
    if (want instanceof JsonNumber w) {
      return stored instanceof JsonNumber s && compareNumbers(s, w) == 0;
    }
    if (want instanceof JsonBoolean w) {
      return stored instanceof JsonBoolean s && s.value() == w.value();
    }
    if (want instanceof JsonString w) {
      return stored instanceof JsonString s && s.value().equals(w.value());
    }
    return false;
  }

  private static boolean isScalar(JsonValue v) {
    return v.isNull()
        || v instanceof JsonString
        || v instanceof JsonBoolean
        || v instanceof JsonNumber;
  }

  /** The conditions of a Vectorize filter (ADR-0126 §6, the proxy's {@code filter_sql}). */
  static List<Predicate<JsonValue>> compileFilter(JsonObject spec) {
    List<Predicate<JsonValue>> out = new ArrayList<>();
    for (Map.Entry<String, JsonValue> e : new TreeMap<>(spec.members()).entrySet()) {
      String key = e.getKey();
      if (!validFilterKey(key)) {
        throw Fail.invalid(
            "filter key '" + key + "': 1–512 characters, without \" or |, not starting with $");
      }
      String[] path = key.split("\\.", -1);
      Map<String, JsonValue> ops =
          e.getValue() instanceof JsonObject o ? o.members() : Map.of("$eq", e.getValue());
      if (ops.isEmpty()) {
        throw Fail.invalid("filter key " + key + ": no operator");
      }
      int equality = 0;
      int lower = 0;
      int upper = 0;
      for (String op : ops.keySet()) {
        switch (op) {
          case "$eq", "$ne", "$in", "$nin" -> equality++;
          case "$gt", "$gte" -> lower++;
          case "$lt", "$lte" -> upper++;
          default -> {
            // counted as none of them
          }
        }
      }
      if (equality + lower + upper != ops.size()) {
        throw Fail.invalid(
            "filter key " + key + ": operators are $eq, $ne, $in, $nin, $lt, $lte, $gt and $gte");
      }
      if ((equality > 0 && ops.size() > 1) || lower > 1 || upper > 1) {
        throw Fail.invalid(
            "filter key " + key + ": one of $eq, $ne, $in, $nin, or a lower and/or an upper bound");
      }
      for (String op : new TreeSet<>(ops.keySet())) {
        out.add(condition(key, path, op, ops.get(op)));
      }
    }
    return out;
  }

  private static Predicate<JsonValue> condition(
      String key, String[] path, String op, JsonValue value) {
    if (op.equals("$eq") || op.equals("$ne")) {
      if (!isScalar(value)) {
        throw Fail.invalid(
            "filter key " + key + ": " + op + " takes a string, number, boolean or null");
      }
      Predicate<JsonValue> eq =
          m -> {
            JsonValue v = lookupPath(m, path);
            if (value.isNull()) {
              return v == null || v.isNull();
            }
            return v != null && jsonEqual(v, value);
          };
      return op.equals("$eq") ? eq : eq.negate();
    }
    if (op.equals("$in") || op.equals("$nin")) {
      if (!(value instanceof JsonArray list)
          || !list.elements().stream().allMatch(VectorIndex::isScalar)) {
        throw Fail.invalid(
            "filter key "
                + key
                + ": "
                + op
                + " takes a list of strings, numbers, booleans or null");
      }
      boolean nulls = list.elements().stream().anyMatch(JsonValue::isNull);
      List<JsonValue> listed = list.elements().stream().filter(x -> !x.isNull()).toList();
      Predicate<JsonValue> contained =
          m -> {
            JsonValue v = lookupPath(m, path);
            if (nulls && (v == null || v.isNull())) {
              return true;
            }
            return v != null && listed.stream().anyMatch(x -> jsonEqual(v, x));
          };
      return op.equals("$in") ? contained : contained.negate();
    }
    IntPredicate holds =
        switch (op) {
          case "$lt" -> c -> c < 0;
          case "$lte" -> c -> c <= 0;
          case "$gt" -> c -> c > 0;
          default -> c -> c >= 0;
        };
    if (value instanceof JsonNumber want) {
      return m ->
          lookupPath(m, path) instanceof JsonNumber v && holds.test(compareNumbers(v, want));
    }
    if (value instanceof JsonString want) {
      return m ->
          lookupPath(m, path) instanceof JsonString v
              && holds.test(compareText(v.value(), want.value()));
    }
    throw Fail.invalid("filter key " + key + ": " + op + " takes a string or a number");
  }

  // --- metadata, distances -----------------------------------------------------------------------

  /** The first {@code max} bytes of {@code s} on a character boundary. */
  private static String cut(String s, int max) {
    byte[] b = s.getBytes(StandardCharsets.UTF_8);
    if (b.length <= max) {
      return s;
    }
    CharsetDecoder d =
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.IGNORE)
            .onUnmappableCharacter(CodingErrorAction.IGNORE);
    try {
      CharBuffer c = d.decode(ByteBuffer.wrap(b, 0, max));
      return c.toString();
    } catch (java.nio.charset.CharacterCodingException e) {
      return "";
    }
  }

  /**
   * The indexed properties of {@code metadata}, strings cut to their first 64 bytes on a character
   * boundary ({@code returnMetadata: "indexed"}).
   */
  static JsonObject indexed(JsonObject metadata, Map<String, String> indexes) {
    Map<String, Object> out = new LinkedHashMap<>();
    for (String prop : new TreeSet<>(indexes.keySet())) {
      String[] path = prop.split("\\.", -1);
      JsonValue v = metadata;
      for (String part : path) {
        v = v instanceof JsonObject o ? o.get(part) : null;
        if (v == null) {
          break;
        }
      }
      if (v == null) {
        continue;
      }
      if (v instanceof JsonString s && utf8(s.value()) > INDEXED_STRING) {
        v = new JsonString(cut(s.value(), INDEXED_STRING));
      }
      Map<String, Object> target = out;
      for (int i = 0; i < path.length; i++) {
        if (i + 1 == path.length) {
          target.put(path[i], v);
          break;
        }
        Object next = target.computeIfAbsent(path[i], k -> new LinkedHashMap<String, Object>());
        if (!(next instanceof Map)) {
          break;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> nested = (Map<String, Object>) next;
        target = nested;
      }
    }
    return (JsonObject) tree(out);
  }

  private static JsonValue tree(Object value) {
    if (value instanceof Map<?, ?> map) {
      JsonObject.Builder b = JsonObject.builder();
      map.forEach((k, v) -> b.put((String) k, tree(v)));
      return b.build();
    }
    return (JsonValue) value;
  }

  /**
   * pgvector's operator for the metric: cosine distance, L2 distance, negative inner product (lower
   * is closer); NaN for a cosine with a zero vector.
   */
  static double distance(String metric, float[] a, float[] b) {
    if (metric.equals("euclidean")) {
      double sum = 0;
      for (int i = 0; i < a.length; i++) {
        double d = (double) a[i] - (double) b[i];
        sum += d * d;
      }
      return Math.sqrt(sum);
    }
    double dot = 0;
    for (int i = 0; i < a.length; i++) {
      dot += (double) a[i] * (double) b[i];
    }
    if (metric.equals("dot-product")) {
      return -dot;
    }
    double na = 0;
    double nb = 0;
    for (int i = 0; i < a.length; i++) {
      na += (double) a[i] * (double) a[i];
      nb += (double) b[i] * (double) b[i];
    }
    double norms = Math.sqrt(na * nb);
    if (norms == 0) {
      return Double.NaN;
    }
    return 1 - Math.max(-1.0, Math.min(1.0, dot / norms));
  }

  static JsonValue score(String metric, double distance) {
    double score = metric.equals("cosine") ? 1 - distance : distance;
    return Double.isFinite(score) ? JsonNumber.of(score) : JsonNull.INSTANCE;
  }

  // --- the state ---------------------------------------------------------------------------------

  private static Long scalarLong(Connection c, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = State.prepare(c, sql, args);
        ResultSet rs = ps.executeQuery()) {
      if (!rs.next()) {
        return null;
      }
      long v = rs.getLong(1);
      return rs.wasNull() ? null : v;
    }
  }

  /**
   * The index's dimensions ({@code null} while none are fixed), fixing them to {@code first} when
   * neither the state nor the binding has any. Runs in the state's transaction.
   */
  private Integer ensure(Connection c, Integer first) throws SQLException {
    Long stored = scalarLong(c, "SELECT dimensions FROM vector_indexes WHERE name = ?", name);
    if (stored != null && dimensions != null && stored.intValue() != dimensions) {
      throw Fail.invalid(
          "the index "
              + name
              + " stores "
              + stored
              + " dimensions, its manifest asks for "
              + dimensions
              + "; an index's dimensions do not change");
    }
    Integer out = stored != null ? Integer.valueOf(stored.intValue()) : dimensions;
    if (out == null) {
      out = first;
    }
    State.update(
        c,
        "INSERT INTO vector_indexes (name, dimensions) VALUES (?, ?) ON CONFLICT (name) "
            + "DO UPDATE SET dimensions = coalesce(vector_indexes.dimensions, excluded.dimensions)",
        name,
        out);
    return out;
  }

  private long mutation(Connection c) throws SQLException {
    State.update(
        c,
        "UPDATE vector_indexes SET mutation = mutation + 1, processed_at = ? WHERE name = ?",
        state.ms(),
        name);
    return scalarLong(c, "SELECT mutation FROM vector_indexes WHERE name = ?", name);
  }

  private static JsonObject mutationAnswer(long mutation, List<String> ids) {
    List<JsonValue> list = new ArrayList<>();
    ids.forEach(i -> list.add(new JsonString(i)));
    return JsonObject.builder()
        .put("mutationId", Long.toString(mutation))
        .put("count", ids.size())
        .put("ids", new JsonArray(list))
        .build();
  }

  JsonObject write(JsonValue data, boolean upsert) throws SQLException {
    if (!(data instanceof JsonObject) || !(data.get("vectors") instanceof JsonArray vectors)) {
      throw Fail.invalid("vectors is a list of vectors");
    }
    if (vectors.size() > MAX_BATCH) {
      throw new Fail(413, "too_large", "at most " + MAX_BATCH + " vectors per call");
    }
    List<Entry> parsed = new ArrayList<>();
    for (int i = 0; i < vectors.size(); i++) {
      try {
        parsed.add(parseVector(vectors.elements().get(i)));
      } catch (IllegalArgumentException e) {
        throw Fail.invalid("vectors[" + i + "]: " + e.getMessage());
      }
    }
    // One per id: an insert keeps the first, an upsert the last (at the place of the last).
    Map<String, Entry> kept = new LinkedHashMap<>();
    List<Entry> order = new ArrayList<>(parsed);
    if (upsert) {
      Collections.reverse(order);
    }
    for (Entry v : order) {
      kept.putIfAbsent(v.id(), v);
    }
    List<Entry> rows = new ArrayList<>(kept.values());
    if (upsert) {
      Collections.reverse(rows);
    }
    Integer first = rows.isEmpty() ? null : rows.get(0).values().length;
    for (Entry v : rows) {
      if (v.values().length != first) {
        throw Fail.invalid(
            "vector " + v.id() + " has " + v.values().length + " dimensions, the others " + first);
      }
    }
    String conflict =
        upsert
            ? "DO UPDATE SET namespace = excluded.namespace, vector = excluded.vector, "
                + "metadata = excluded.metadata"
            : "DO NOTHING";
    return state.tx(
        c -> {
          Integer dims = ensure(c, first);
          if (dims != null && first != null && !dims.equals(first)) {
            throw Fail.invalid("the index has " + dims + " dimensions, the vectors " + first);
          }
          List<String> ids = new ArrayList<>();
          for (Entry v : rows) {
            int n =
                State.update(
                    c,
                    "INSERT INTO vectors (vector_index, id, namespace, vector, metadata) "
                        + "VALUES (?, ?, ?, ?, ?) ON CONFLICT (vector_index, id) "
                        + conflict,
                    name,
                    v.id(),
                    v.namespace(),
                    pack(v.values()),
                    v.metadata());
            if (n > 0) {
              ids.add(v.id());
            }
          }
          return mutationAnswer(mutation(c), ids);
        });
  }

  /** topK, namespace, returnValues, returnMetadata and filter of a query. */
  private record Options(
      int topK, String namespace, boolean values, String metadata, JsonObject filter) {}

  private static Options options(JsonObject data) {
    for (String key : new TreeSet<>(data.members().keySet())) {
      if (!List.of("vector", "id", "topK", "namespace", "returnValues", "returnMetadata", "filter")
          .contains(key)) {
        throw Fail.invalid("unknown field " + key);
      }
    }
    JsonValue rv = data.get("returnValues");
    boolean values;
    if (rv == null || rv.isNull()) {
      values = false;
    } else if (rv instanceof JsonBoolean b) {
      values = b.value();
    } else {
      throw Fail.invalid("returnValues is true or false");
    }
    JsonValue rm = data.get("returnMetadata");
    String metadata;
    if (rm == null || rm.isNull() || JsonBoolean.FALSE.equals(rm)) {
      metadata = "none";
    } else if (JsonBoolean.TRUE.equals(rm)) {
      metadata = "all";
    } else if (rm instanceof JsonString s
        && List.of("none", "indexed", "all").contains(s.value())) {
      metadata = s.value();
    } else {
      throw Fail.invalid("returnMetadata is none, indexed or all");
    }
    int most = values || metadata.equals("all") ? MAX_TOP_K_WITH_DATA : MAX_TOP_K;
    JsonValue k = data.get("topK");
    int topK;
    if (k == null || k.isNull()) {
      topK = DEFAULT_TOP_K;
    } else if (k instanceof JsonNumber n
        && n.isInteger()
        && new BigDecimal(n.text()).compareTo(BigDecimal.ONE) >= 0
        && new BigDecimal(n.text()).compareTo(BigDecimal.valueOf(most)) <= 0) {
      topK = n.intValue();
    } else {
      String suffix = most < MAX_TOP_K ? " with returnValues or returnMetadata: all" : "";
      throw Fail.invalid("topK is 1–" + most + suffix);
    }
    JsonValue ns = data.get("namespace");
    String namespace = null;
    if (ns != null && !ns.isNull()) {
      if (!(ns instanceof JsonString s) || utf8(s.value()) > MAX_ID) {
        throw Fail.invalid("namespace is text of at most 64 bytes");
      }
      namespace = s.value();
    }
    JsonValue f = data.get("filter");
    JsonObject filter = null;
    if (f != null && !f.isNull()) {
      if (!(f instanceof JsonObject o)) {
        throw Fail.invalid("filter is an object");
      }
      if (o.members().isEmpty() || utf8(Json.write(o)) >= MAX_FILTER) {
        throw Fail.invalid("a filter is non-empty and under 2048 bytes");
      }
      filter = o;
    }
    return new Options(topK, namespace, values, metadata, filter);
  }

  private record Found(
      double distance, String id, String namespace, float[] values, JsonValue meta) {}

  private record Row(String id, String namespace, byte[] vector, String metadata) {}

  private static JsonValue parseMeta(String text) {
    return text == null ? null : Json.parse(text);
  }

  JsonObject query(JsonValue data) throws SQLException {
    if (!(data instanceof JsonObject q)) {
      throw Fail.invalid("the query is an object");
    }
    Options o = options(q);
    float[] given = null;
    if (q.has("vector") && !q.has("id")) {
      try {
        given = values(q.get("vector"));
      } catch (IllegalArgumentException e) {
        throw Fail.invalid("vector: " + e.getMessage());
      }
    } else if (q.has("id") && !q.has("vector")) {
      if (!validId(q.get("id"))) {
        throw Fail.invalid("id is 1–64 bytes of text");
      }
    } else {
      throw Fail.invalid("give vector or id");
    }
    JsonObject empty = JsonObject.builder().put("count", 0).put("matches", JsonArray.EMPTY).build();
    float[] queryVector = given;
    Object[] result =
        state.tx(
            c -> {
              Integer dims = ensure(c, null);
              if (dims == null) {
                return null;
              }
              float[] vector = queryVector;
              if (vector != null) {
                if (vector.length != dims) {
                  throw Fail.invalid(
                      "the index has " + dims + " dimensions, the query vector " + vector.length);
                }
              } else {
                try (PreparedStatement ps =
                        State.prepare(
                            c,
                            "SELECT vector FROM vectors WHERE vector_index = ? AND id = ?",
                            name,
                            q.getString("id"));
                    ResultSet rs = ps.executeQuery()) {
                  if (!rs.next()) {
                    return null;
                  }
                  vector = unpack(rs.getBytes(1));
                }
              }
              List<Predicate<JsonValue>> conditions =
                  o.filter() != null ? compileFilter(o.filter()) : List.of();
              String sql =
                  "SELECT id, namespace, vector, metadata FROM vectors WHERE vector_index = ?";
              List<Object> args = new ArrayList<>(List.of(name));
              if (o.namespace() != null) {
                sql += " AND namespace = ?";
                args.add(o.namespace());
              }
              List<Row> rows = new ArrayList<>();
              try (PreparedStatement ps = State.prepare(c, sql, args.toArray());
                  ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                  rows.add(
                      new Row(rs.getString(1), rs.getString(2), rs.getBytes(3), rs.getString(4)));
                }
              }
              return new Object[] {vector, conditions, rows};
            });
    if (result == null) {
      return empty;
    }
    float[] vector = (float[]) result[0];
    @SuppressWarnings("unchecked")
    List<Predicate<JsonValue>> conditions = (List<Predicate<JsonValue>>) result[1];
    @SuppressWarnings("unchecked")
    List<Row> rows = (List<Row>) result[2];
    List<Found> found = new ArrayList<>();
    for (Row r : rows) {
      JsonValue meta = parseMeta(r.metadata());
      if (!conditions.stream().allMatch(p -> p.test(meta))) {
        continue;
      }
      float[] stored = unpack(r.vector());
      if (stored.length != vector.length) {
        continue;
      }
      found.add(new Found(distance(metric, stored, vector), r.id(), r.namespace(), stored, meta));
    }
    found.sort(
        Comparator.comparing((Found f) -> Double.isNaN(f.distance()))
            .thenComparingDouble(f -> Double.isNaN(f.distance()) ? 0.0 : f.distance())
            .thenComparing(Found::id, VectorIndex::compareText));
    List<JsonValue> matches = new ArrayList<>();
    for (Found f : found.subList(0, Math.min(o.topK(), found.size()))) {
      JsonObject.Builder m =
          JsonObject.builder().put("id", f.id()).put("score", score(metric, f.distance()));
      if (o.values()) {
        m.put("values", wire(f.values()));
      }
      if (f.namespace() != null) {
        m.put("namespace", f.namespace());
      }
      if (!o.metadata().equals("none") && f.meta() != null) {
        m.put(
            "metadata",
            o.metadata().equals("indexed") && f.meta() instanceof JsonObject obj
                ? indexed(obj, indexes)
                : f.meta());
      }
      matches.add(m.build());
    }
    return JsonObject.builder()
        .put("count", matches.size())
        .put("matches", new JsonArray(matches))
        .build();
  }

  JsonObject get(JsonValue data) throws SQLException {
    List<String> ids = ids(data);
    return state.tx(
        c -> {
          List<JsonValue> vectors = new ArrayList<>();
          if (ensure(c, null) == null) {
            return JsonObject.builder().put("vectors", JsonArray.EMPTY).build();
          }
          for (String id : ids) {
            try (PreparedStatement ps =
                    State.prepare(
                        c,
                        "SELECT namespace, vector, metadata FROM vectors "
                            + "WHERE vector_index = ? AND id = ?",
                        name,
                        id);
                ResultSet rs = ps.executeQuery()) {
              if (!rs.next()) {
                continue;
              }
              JsonObject.Builder v =
                  JsonObject.builder().put("id", id).put("values", wire(unpack(rs.getBytes(2))));
              String ns = rs.getString(1);
              if (ns != null) {
                v.put("namespace", ns);
              }
              String meta = rs.getString(3);
              if (meta != null) {
                v.put("metadata", Json.parse(meta));
              }
              vectors.add(v.build());
            }
          }
          return JsonObject.builder().put("vectors", new JsonArray(vectors)).build();
        });
  }

  JsonObject delete(JsonValue data) throws SQLException {
    List<String> ids = ids(data);
    return state.tx(
        c -> {
          ensure(c, null);
          List<String> deleted = new ArrayList<>();
          for (String id : ids) {
            if (State.update(c, "DELETE FROM vectors WHERE vector_index = ? AND id = ?", name, id)
                > 0) {
              deleted.add(id);
            }
          }
          return mutationAnswer(mutation(c), deleted);
        });
  }

  JsonObject describe() throws SQLException {
    return state.tx(
        c -> {
          Integer dims = ensure(c, null);
          long mutation;
          long at;
          try (PreparedStatement ps =
                  State.prepare(
                      c, "SELECT mutation, processed_at FROM vector_indexes WHERE name = ?", name);
              ResultSet rs = ps.executeQuery()) {
            rs.next();
            mutation = rs.getLong(1);
            at = rs.getLong(2);
          }
          Long count = scalarLong(c, "SELECT count(*) FROM vectors WHERE vector_index = ?", name);
          return JsonObject.builder()
              .put("dimensions", dims != null ? dims : 0)
              .put("metric", metric)
              .put("vectorCount", count != null ? count : 0)
              .put("processedUpToDatetime", at)
              .put("processedUpToMutation", mutation)
              .build();
        });
  }
}

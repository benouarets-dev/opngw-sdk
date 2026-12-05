package com.opngw.sdk;

import com.opngw.sdk.internal.Call;
import com.opngw.sdk.internal.Errors;
import com.opngw.sdk.internal.Response;
import com.opngw.sdk.internal.Text;
import com.opngw.sdk.internal.Transport;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * A bucket binding (kind {@code bucket}), shaped like Cloudflare R2 (opngw ADR-0083 and its
 * addendum, ADR-0107 for versions).
 *
 * <pre>{@code
 * Bucket files = env.bucket("files");
 * files.put("receipts/1.pdf", RequestBody.of(path),
 *     BucketPutOptions.defaults().withHttpMetadata(HttpMetadata.none().withContentType("application/pdf")));
 * try (BucketObjectBody obj = files.get("receipts/1.pdf",
 *     BucketGetOptions.defaults().withRange(BucketRange.of(0, 1024)))) {
 *   byte[] head = obj.bytes();
 * }
 * files.listAll(BucketListOptions.defaults().withPrefix("receipts/")).forEach(o -> ...);
 * }</pre>
 *
 * <p>Keys have 1 to 1024 bytes of UTF-8; custom metadata at most 2 KiB; the SDK checks these before
 * a call. Safe for concurrent use.
 */
public final class Bucket {
  /** The longest key in UTF-8 bytes. */
  public static final int MAX_KEY = 1024;

  /** The most bytes of custom metadata names and values together. */
  public static final int MAX_METADATA = 2048;

  private static final String META_PREFIX = "x-opngw-meta-";
  private static final String VERSION_HEADER = "x-opngw-version-id";
  private static final Pattern TOKEN = Pattern.compile("^[!#$%&'*+\\-.^_`|~0-9A-Za-z]+$");
  private static final Pattern CONTENT_RANGE = Pattern.compile("^bytes (\\d+)-(\\d+)/(\\d+|\\*)$");

  private final Env env;
  private final String name;
  private final BindingConfig config;

  Bucket(Env env, String name, BindingConfig config) {
    this.env = env;
    this.name = name;
    this.config = config;
  }

  /** The binding's name. */
  public String name() {
    return name;
  }

  /**
   * Percent-encodes a key per segment: every byte but RFC 3986's unreserved ones; {@code /} stays.
   */
  static String encodeKey(String key) {
    StringBuilder out = new StringBuilder(key.length() + 8);
    int start = 0;
    while (true) {
      int slash = key.indexOf('/', start);
      if (slash < 0) {
        out.append(Transport.segment(key.substring(start)));
        return out.toString();
      }
      out.append(Transport.segment(key.substring(start, slash))).append('/');
      start = slash + 1;
    }
  }

  private void checkKey(String key) {
    if (key == null || !Text.validUtf16(key)) {
      throw Errors.invalid(name, "an object key is valid UTF-8");
    }
    int size = Text.utf8Length(key);
    if (size < 1 || size > MAX_KEY) {
      throw Errors.invalid(name, "an object key has 1 to " + MAX_KEY + " bytes");
    }
  }

  private String base() {
    return env.baseUrl(name, config.url()) + "/v1/buckets/" + Transport.segment(name);
  }

  private Response object(String method, String key, Call call, String versionId) {
    checkKey(key);
    String url = base() + "/objects/" + encodeKey(key);
    if (versionId != null) {
      if (versionId.isEmpty()) {
        throw Errors.invalid(name, "a version id is not empty");
      }
      url += "?version_id=" + Transport.segment(versionId);
    }
    Call c = call == null ? new Call(method, url) : rebase(call, method, url);
    c.binding(name);
    // Only GET and HEAD look for an existing object: a 404 on PUT or DELETE is the binding.
    if (method.equals("GET") || method.equals("HEAD")) {
      c.object();
    }
    Response response = env.transport().send(c);
    int s = response.status();
    if (s != 200 && s != 204 && s != 206) {
      throw Transport.error(response, c);
    }
    return response;
  }

  /** The prepared call's headers and body on the object URL. */
  private static Call rebase(Call prepared, String method, String url) {
    Call c = new Call(method, url);
    prepared.headers().forEach((k, values) -> values.forEach(v -> c.addHeader(k, v)));
    if (prepared.bodyPublisher() != null) {
      c.body(prepared.bodyPublisher());
    }
    if (prepared.waitsForContinue()) {
      c.expectContinue();
    }
    return c;
  }

  private static String quoteEtag(String etag) {
    if (etag.equals("*") || etag.startsWith("\"") || etag.startsWith("W/\"")) {
      return etag;
    }
    return "\"" + etag + "\"";
  }

  private static boolean conditions(
      Call call, String ifMatch, String ifNoneMatch, Instant before, Instant after) {
    boolean any = false;
    if (ifMatch != null && !ifMatch.isEmpty()) {
      call.header("If-Match", quoteEtag(ifMatch));
      any = true;
    }
    if (ifNoneMatch != null && !ifNoneMatch.isEmpty()) {
      call.header("If-None-Match", quoteEtag(ifNoneMatch));
      any = true;
    }
    if (before != null) {
      call.header("If-Unmodified-Since", Text.httpDate(before));
      any = true;
    }
    if (after != null) {
      call.header("If-Modified-Since", Text.httpDate(after));
      any = true;
    }
    return any;
  }

  /** The object of a get or head answer. */
  static BucketObject fromHeaders(String key, Response.Headers headers) {
    String etag = headers.get("etag");
    etag = etag == null ? "" : etag;
    if (etag.startsWith("W/")) {
      etag = etag.substring(2);
    }
    etag = trimQuotes(etag);
    HttpMetadata meta =
        new HttpMetadata(
            headers.get("content-type"),
            headers.get("content-language"),
            headers.get("content-disposition"),
            headers.get("content-encoding"),
            headers.get("cache-control"));
    long size = 0;
    String length = headers.get("content-length");
    if (length != null) {
      try {
        size = Long.parseLong(length.trim());
      } catch (NumberFormatException e) {
        size = 0;
      }
    }
    Map<String, String> custom = new LinkedHashMap<>();
    for (Map.Entry<String, List<String>> h : headers.map().entrySet()) {
      if (h.getKey().startsWith(META_PREFIX)) {
        custom.put(h.getKey().substring(META_PREFIX.length()), String.join(", ", h.getValue()));
      }
    }
    ObjectRange part = null;
    String contentRange = headers.get("content-range");
    Matcher m = CONTENT_RANGE.matcher(contentRange == null ? "" : contentRange);
    if (m.matches()) {
      long first = Long.parseLong(m.group(1));
      long last = Long.parseLong(m.group(2));
      part = new ObjectRange(first, last - first + 1);
      if (!m.group(3).equals("*")) {
        size = Long.parseLong(m.group(3));
      }
    }
    String version = headers.get(VERSION_HEADER);
    return new BucketObject(
        key,
        size,
        etag,
        Text.parseHttpDate(headers.get("last-modified")),
        meta,
        custom,
        part,
        version == null || version.isEmpty() ? null : version);
  }

  private static String trimQuotes(String s) {
    int start = 0;
    int end = s.length();
    while (start < end && s.charAt(start) == '"') {
      start++;
    }
    while (end > start && s.charAt(end - 1) == '"') {
      end--;
    }
    return s.substring(start, end);
  }

  /**
   * The object with a streamed body; close it when done.
   *
   * @throws ObjectNotFoundException for a missing object
   */
  public BucketObjectBody get(String key) {
    return get(key, null);
  }

  /**
   * The object (or a part of it, or a version) with a streamed body; close it when done.
   *
   * @param options range, conditions and version; {@code null} for none
   * @throws ObjectNotFoundException for a missing object or version
   * @throws RangeNotSatisfiableException (with the object's size) for a range outside it
   * @throws PreconditionFailedException when {@code ifMatch} or {@code uploadedBefore} does not
   *     hold
   * @throws NotModifiedException when {@code ifNoneMatch} or {@code uploadedAfter} does not hold
   *     (to the second; an entity tag condition wins over the date of its side, RFC 9110)
   */
  public BucketObjectBody get(String key, BucketGetOptions options) {
    BucketGetOptions o = options == null ? BucketGetOptions.defaults() : options;
    Call call = new Call("GET", "").header("Accept-Encoding", "identity");
    if (o.range() != null) {
      try {
        call.header("Range", o.range().header());
      } catch (IllegalArgumentException e) {
        throw Errors.invalid(name, e.getMessage());
      }
    }
    conditions(call, o.ifMatch(), o.ifNoneMatch(), o.uploadedBefore(), o.uploadedAfter());
    Response response = object("GET", key, call, o.versionId());
    return new BucketObjectBody(fromHeaders(key, response.headers()), response.body(), name);
  }

  /**
   * The object's metadata.
   *
   * @throws ObjectNotFoundException for a missing object
   */
  public BucketObject head(String key) {
    return head(key, null);
  }

  /**
   * The metadata of a version (opngw ADR-0107); a missing version, or a delete marker, is {@link
   * ObjectNotFoundException} too.
   */
  public BucketObject headVersion(String key, String versionId) {
    if (versionId == null || versionId.isEmpty()) {
      throw Errors.invalid(name, "a version id is not empty");
    }
    return head(key, versionId);
  }

  private BucketObject head(String key, String versionId) {
    Response response = object("HEAD", key, null, versionId);
    response.close();
    return fromHeaders(key, response.headers());
  }

  /** Stores text (UTF-8). */
  public BucketObject put(String key, String body) {
    return put(key, RequestBody.of(body), null);
  }

  /** Stores bytes. */
  public BucketObject put(String key, byte[] body) {
    return put(key, RequestBody.of(body), null);
  }

  /** Stores a body ({@link RequestBody}: bytes, text, a file or a stream). */
  public BucketObject put(String key, RequestBody body) {
    return put(key, body, null);
  }

  /**
   * Stores an object (at most 5 GiB). A body with a known length goes in one request; a stream
   * without one is sent chunked, and the proxy stores a long body in parts of 8 MiB (a multipart
   * upload).
   *
   * <p>A conditional upload sends {@code Expect: 100-continue}: the proxy answers a failed
   * condition before it reads the body, which is then not sent.
   *
   * @param body the body; {@code null} for an empty object
   * @param options metadata and conditions; {@code null} for none
   * @throws PreconditionFailedException when a condition does not hold (nothing is stored)
   * @throws InvalidRequestException for custom metadata names that are not HTTP tokens or values
   *     that are not printable ASCII without surrounding spaces
   * @throws TooLargeException for more than 2 KiB of custom metadata
   */
  public BucketObject put(String key, RequestBody body, BucketPutOptions options) {
    BucketPutOptions o = options == null ? BucketPutOptions.defaults() : options;
    RequestBody b = body == null ? RequestBody.empty() : body;
    HttpMetadata meta = o.httpMetadata() == null ? HttpMetadata.none() : o.httpMetadata();
    Call call = new Call("PUT", "");
    meta.headers().forEach(call::header);
    Map<String, String> custom = new LinkedHashMap<>();
    int total = 0;
    for (Map.Entry<String, String> e : o.customMetadata().entrySet()) {
      String metaName = e.getKey();
      String value = e.getValue() == null ? "" : e.getValue();
      if (!TOKEN.matcher(metaName).matches()) {
        throw Errors.invalid(name, "metadata name \"" + metaName + "\" is not an HTTP token");
      }
      if (!value.chars().allMatch(c -> c >= 0x20 && c < 0x7f) || !value.equals(value.strip())) {
        throw Errors.invalid(
            name,
            "metadata value of \"" + metaName + "\" is printable ASCII without surrounding spaces");
      }
      String lower = metaName.toLowerCase(Locale.ROOT);
      call.header(META_PREFIX + lower, value);
      custom.put(lower, value);
      total += metaName.length() + value.length();
    }
    if (total > MAX_METADATA) {
      throw Errors.tooLarge(name, "custom metadata has at most 2 KiB of names and values");
    }
    boolean conditional =
        conditions(call, o.ifMatch(), o.ifNoneMatch(), o.uploadedBefore(), o.uploadedAfter());
    call.body(b.publisher());
    if (conditional && b.length() != 0) {
      // A failed condition is answered before the body is read, and the proxy closes the
      // connection: the body goes only after "100 Continue".
      call.expectContinue();
    }
    Response response = object("PUT", key, call, null);
    String headerVersion = response.header(VERSION_HEADER);
    JsonValue answer = Transport.json(response, name);
    JsonObject stored = answer instanceof JsonObject j ? j : JsonObject.EMPTY;
    String etag = trimQuotes(stored.getString("etag") == null ? "" : stored.getString("etag"));
    String storedKey = stored.getString("key");
    String version = stored.getString("version_id");
    if (version == null || version.isEmpty()) {
      version = headerVersion == null || headerVersion.isEmpty() ? null : headerVersion;
    }
    return new BucketObject(
        storedKey == null || storedKey.isEmpty() ? key : storedKey,
        number(stored.get("size")),
        etag,
        Instant.now(),
        meta,
        custom,
        null,
        version);
  }

  /**
   * Deletes objects; missing objects are not an error. Every key is checked before the first call.
   */
  public void delete(String... keys) {
    for (String key : keys) {
      checkKey(key);
    }
    for (String key : keys) {
      object("DELETE", key, null, null).readAll();
    }
  }

  /**
   * Removes one version of an object for good (opngw ADR-0107); the newest remaining version
   * becomes current. A missing version is not an error.
   */
  public void deleteVersion(String key, String versionId) {
    if (versionId == null || versionId.isEmpty()) {
      throw Errors.invalid(name, "a version id is needed; delete removes the current object");
    }
    object("DELETE", key, null, versionId).readAll();
  }

  /** The first page of objects (up to 1000). */
  public BucketListing list() {
    return list(null);
  }

  /**
   * One page of objects; continue with {@link BucketListing#cursor()}.
   *
   * @param options prefix, delimiter, cursor and limit (1 to 1000); {@code null} for none
   * @throws InvalidRequestException for a limit outside 1 to 1000
   */
  public BucketListing list(BucketListOptions options) {
    BucketListOptions o = options == null ? BucketListOptions.defaults() : options;
    checkLimit(o.limit());
    String query =
        Text.query(
            Text.params(
                "prefix", empty(o.prefix()),
                "delimiter", empty(o.delimiter()),
                "cursor", empty(o.cursor()),
                "limit", o.limit() == null ? null : o.limit().toString()));
    JsonObject page = page(base() + "/objects" + query);
    List<BucketObject> objects = new ArrayList<>();
    JsonArray list = page.getArray("objects");
    if (list != null) {
      for (JsonValue v : list.elements()) {
        if (v instanceof JsonObject e) {
          String key = e.getString("key");
          String etag = e.getString("etag");
          objects.add(
              new BucketObject(
                  key == null ? "" : key,
                  number(e.get("size")),
                  trimQuotes(etag == null ? "" : etag),
                  Text.parseIso(e.getString("uploaded")),
                  null,
                  null,
                  null,
                  null));
        }
      }
    }
    List<String> prefixes = new ArrayList<>();
    JsonArray p = page.getArray("prefixes");
    if (p != null) {
      for (JsonValue v : p.elements()) {
        if (v instanceof JsonString s) {
          prefixes.add(s.value());
        }
      }
    }
    return new BucketListing(
        objects,
        prefixes,
        Boolean.TRUE.equals(page.getBoolean("truncated")),
        empty(page.getString("cursor")));
  }

  /** Every object, page by page ({@link #listAll(BucketListOptions)}). */
  public Stream<BucketObject> listAll() {
    return listAll(null);
  }

  /**
   * Every object, page by page ({@code limit} per page), starting at {@code cursor}. The stream is
   * lazy: a page is fetched when the stream reaches it.
   */
  public Stream<BucketObject> listAll(BucketListOptions options) {
    BucketListOptions first = options == null ? BucketListOptions.defaults() : options;
    checkLimit(first.limit());
    Iterator<BucketObject> it =
        new Iterator<>() {
          private BucketListOptions next = first;
          private Iterator<BucketObject> current = List.<BucketObject>of().iterator();

          @Override
          public boolean hasNext() {
            while (!current.hasNext()) {
              if (next == null) {
                return false;
              }
              BucketListing page = list(next);
              current = page.objects().iterator();
              next =
                  page.truncated() && page.cursor() != null ? next.withCursor(page.cursor()) : null;
            }
            return true;
          }

          @Override
          public BucketObject next() {
            if (!hasNext()) {
              throw new NoSuchElementException();
            }
            return current.next();
          }
        };
    return StreamSupport.stream(
        Spliterators.spliteratorUnknownSize(it, Spliterator.ORDERED | Spliterator.NONNULL), false);
  }

  /** The first page of versions ({@link #listVersions(BucketListVersionsOptions)}). */
  public BucketVersionListing listVersions() {
    return listVersions(null);
  }

  /**
   * One page of every version and delete marker (opngw ADR-0107): keys ascending, newest first
   * within a key; {@code limit} (1 to 1000) counts keys. A bucket without versioning lists its
   * objects with the version {@code "null"}.
   */
  public BucketVersionListing listVersions(BucketListVersionsOptions options) {
    BucketListVersionsOptions o = options == null ? BucketListVersionsOptions.defaults() : options;
    checkLimit(o.limit());
    String query =
        Text.query(
            Text.params(
                "prefix", empty(o.prefix()),
                "cursor", empty(o.cursor()),
                "limit", o.limit() == null ? null : o.limit().toString()));
    JsonObject page = page(base() + "/versions" + query);
    List<BucketObjectVersion> versions = new ArrayList<>();
    JsonArray list = page.getArray("versions");
    if (list != null) {
      for (JsonValue v : list.elements()) {
        if (v instanceof JsonObject e) {
          String key = e.getString("key");
          String id = e.getString("version_id");
          String etag = e.getString("etag");
          versions.add(
              new BucketObjectVersion(
                  key == null ? "" : key,
                  id == null ? "" : id,
                  Boolean.TRUE.equals(e.getBoolean("latest")),
                  Boolean.TRUE.equals(e.getBoolean("delete_marker")),
                  number(e.get("size")),
                  etag == null ? null : trimQuotes(etag),
                  Text.parseIso(e.getString("uploaded"))));
        }
      }
    }
    return new BucketVersionListing(
        versions,
        Boolean.TRUE.equals(page.getBoolean("truncated")),
        empty(page.getString("cursor")));
  }

  private JsonObject page(String url) {
    JsonValue body = env.transport().sendJson(new Call("GET", url).binding(name));
    return body instanceof JsonObject o ? o : JsonObject.EMPTY;
  }

  private void checkLimit(Integer limit) {
    if (limit != null && (limit < 1 || limit > 1000)) {
      throw Errors.invalid(name, "limit must be between 1 and 1000");
    }
  }

  private static String empty(String s) {
    return s == null || s.isEmpty() ? null : s;
  }

  private static long number(JsonValue v) {
    try {
      if (v instanceof JsonNumber n) {
        return n.longValue();
      }
      if (v instanceof JsonString s) {
        return Long.parseLong(s.value());
      }
    } catch (JsonException | NumberFormatException e) {
      return 0;
    }
    return 0;
  }

  @Override
  public String toString() {
    return "Bucket(" + name + ")";
  }
}

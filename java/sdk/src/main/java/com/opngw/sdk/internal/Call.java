package com.opngw.sdk.internal;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonValue;
import java.net.http.HttpRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One request of the bindings RPC (or a direct call of a local target). Built fluently: {@code new
 * Call("POST", url).binding(name).json(body).sqlite()}.
 */
public final class Call {
  private final String method;
  private final String url;
  private String binding;
  private final Map<String, List<String>> headers = new LinkedHashMap<>();
  private HttpRequest.BodyPublisher body;
  private boolean sqlite;
  private boolean object;
  private boolean key;
  private boolean expectContinue;

  /** A call of {@code method} on {@code url}. */
  public Call(String method, String url) {
    this.method = method;
    this.url = url;
  }

  /** The binding the call is for (errors name it). */
  public Call binding(String name) {
    this.binding = name;
    return this;
  }

  /** Sets a header (replacing the values set under that exact name). */
  public Call header(String name, String value) {
    List<String> values = new ArrayList<>();
    values.add(value);
    headers.put(name, values);
    return this;
  }

  /** Adds a value to a header. */
  public Call addHeader(String name, String value) {
    headers.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
    return this;
  }

  /** The body. */
  public Call body(HttpRequest.BodyPublisher publisher) {
    this.body = publisher;
    return this;
  }

  /** The body as bytes. */
  public Call body(byte[] data) {
    this.body = HttpRequest.BodyPublishers.ofByteArray(data);
    return this;
  }

  /** A JSON body with {@code Content-Type: application/json}. */
  public Call json(JsonValue value) {
    header("Content-Type", "application/json");
    return body(Json.writeBytes(value));
  }

  /** A SQLite call: codes without a category of their own are SQLite errors. */
  public Call sqlite() {
    this.sqlite = true;
    return this;
  }

  /** A call on a bucket object: a bare 404 is the object. */
  public Call object() {
    this.object = true;
    return this;
  }

  /** A call on a KV key: a bare 404 is the key. */
  public Call key() {
    this.key = true;
    return this;
  }

  /** Sends {@code Expect: 100-continue} and the body only after {@code 100 Continue}. */
  public Call expectContinue() {
    this.expectContinue = true;
    return this;
  }

  /** The method. */
  public String method() {
    return method;
  }

  /** The URL. */
  public String url() {
    return url;
  }

  /** The binding, {@code null} for none. */
  public String binding() {
    return binding;
  }

  /** The headers set on the call. */
  public Map<String, List<String>> headers() {
    return headers;
  }

  /** The body, {@code null} for none. */
  public HttpRequest.BodyPublisher bodyPublisher() {
    return body;
  }

  /** Whether it is a SQLite call. */
  public boolean isSqlite() {
    return sqlite;
  }

  /** Whether it is a call on a bucket object. */
  public boolean isObject() {
    return object;
  }

  /** Whether it is a call on a KV key. */
  public boolean isKey() {
    return key;
  }

  /** Whether the call waits for {@code 100 Continue}. */
  public boolean waitsForContinue() {
    return expectContinue;
  }
}

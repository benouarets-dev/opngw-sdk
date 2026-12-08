package com.opngw.sdk;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNull;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonValue;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeSet;

/**
 * Component discovery from {@code OPNGW_COMPONENTS} (opngw ADR-0162 §1): {@code {"version": 1,
 * "components": {"<name>": {"host", "port", "protocol", "url", "tls"}}}}, the environment's other
 * components, reachable inside its private network.
 *
 * <pre>{@code
 * Component api = Components.get("api");
 * URI health = URI.create(api.url() + "/health");
 * ManagedChannel rpc = ManagedChannelBuilder.forTarget(Components.get("rpc").address()).build();
 * }</pre>
 */
public final class Components {
  private static final String VARIABLE = "OPNGW_COMPONENTS";

  private Components() {}

  /**
   * Parses {@code OPNGW_COMPONENTS}. Missing or empty text means no components; unknown fields are
   * ignored.
   *
   * @param text the variable's value, {@code null} for none
   * @return the components by name
   * @throws ConfigurationException (code {@code invalid}) on malformed JSON or a version newer than
   *     1
   */
  public static Map<String, Component> parse(String text) {
    if (text == null || text.isBlank()) {
      return Map.of();
    }
    JsonValue raw;
    try {
      raw = Json.parse(text);
    } catch (JsonException e) {
      throw invalid("not valid JSON");
    }
    if (!(raw instanceof JsonObject doc)) {
      throw invalid("must be a JSON object");
    }
    JsonValue version = doc.members().get("version");
    if (version != null && !(version instanceof JsonNull)) {
      long v;
      try {
        v = version instanceof JsonNumber n && n.isInteger() ? n.longValue() : Long.MIN_VALUE;
      } catch (JsonException e) {
        v = Long.MIN_VALUE;
      }
      if (v == Long.MIN_VALUE) {
        throw invalid("version must be an integer");
      }
      if (v > 1) {
        throw invalid("version " + v + " is newer than this SDK understands (1)");
      }
    }
    JsonValue entries = doc.members().get("components");
    if (entries == null || entries instanceof JsonNull) {
      return Map.of();
    }
    if (!(entries instanceof JsonObject all)) {
      throw invalid("components must be a JSON object");
    }
    Map<String, Component> out = new LinkedHashMap<>();
    for (Map.Entry<String, JsonValue> e : all.members().entrySet()) {
      out.put(e.getKey(), entry(e.getKey(), e.getValue()));
    }
    return Collections.unmodifiableMap(out);
  }

  /**
   * The components the runner names in {@code OPNGW_COMPONENTS}; none where it is unset.
   *
   * @return the components by name
   * @throws ConfigurationException when the variable is not valid
   */
  public static Map<String, Component> fromEnv() {
    return parse(System.getenv(VARIABLE));
  }

  /**
   * The component of that name from {@code OPNGW_COMPONENTS}.
   *
   * @param name the component's name
   * @return the component
   * @throws ConfigurationException (code {@code component_not_found}) when it is unknown
   */
  public static Component get(String name) {
    return find(fromEnv(), name);
  }

  static Component find(Map<String, Component> all, String name) {
    Component found = all.get(name);
    if (found != null) {
      return found;
    }
    String hint =
        all.isEmpty()
            ? VARIABLE + " is not set"
            : "components: " + String.join(", ", new TreeSet<>(all.keySet()));
    throw new ConfigurationException(
        "component_not_found", VARIABLE + ": no component " + name + " (" + hint + ")", 0, null);
  }

  private static ConfigurationException invalid(String message) {
    return new ConfigurationException("invalid", VARIABLE + ": " + message, 0, null);
  }

  private static Component entry(String name, JsonValue value) {
    if (!(value instanceof JsonObject v)) {
      throw invalid("component " + name + " is not an object");
    }
    String host = v.getString("host");
    if (host == null || host.isEmpty()) {
      throw invalid("component " + name + " has no host");
    }
    int port;
    try {
      JsonNumber n = v.getNumber("port");
      port = n != null && n.isInteger() ? n.intValue() : 0;
    } catch (JsonException e) {
      port = 0;
    }
    if (port < 1 || port > 65535) {
      throw invalid("component " + name + " has no valid port");
    }
    String protocol = v.getString("protocol");
    if (protocol == null || protocol.isEmpty()) {
      throw invalid("component " + name + " has no protocol");
    }
    JsonValue url = v.members().get("url");
    if (url != null && !(url instanceof JsonNull) && v.getString("url") == null) {
      throw invalid("component " + name + " has a url that is not a string");
    }
    String u = v.getString("url");
    Boolean tls = v.getBoolean("tls");
    return new Component(
        host, port, protocol, u == null || u.isEmpty() ? null : u, tls != null && tls);
  }
}

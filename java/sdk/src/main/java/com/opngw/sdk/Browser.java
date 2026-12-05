package com.opngw.sdk;

import com.opngw.sdk.internal.Call;
import com.opngw.sdk.internal.Errors;
import com.opngw.sdk.internal.Response;
import com.opngw.sdk.internal.Text;
import com.opngw.sdk.internal.Transport;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.io.ByteArrayInputStream;
import java.net.http.HttpHeaders;
import java.util.ArrayList;
import java.util.List;

/**
 * A headless browser binding (kind {@code browser}) like Cloudflare Browser Rendering (opngw
 * ADR-0130): sessions of a Chromium on the environment's runners, reached over the Chrome DevTools
 * Protocol (Playwright's {@code connectOverCDP}, Selenium's CDP or any CDP client), and the quick
 * actions (content, screenshot, pdf, markdown, snapshot, scrape, json, links, accessibilityTree)
 * with Cloudflare's bodies and answers.
 *
 * <pre>{@code
 * Browser b = env.browser("browser");
 * String session = b.acquire();
 * String ws = b.webSocketUrl(session); // playwright.chromium().connectOverCDP(ws)
 * String html = b.content(Map.of("url", "https://example.com"));
 * byte[] png = b.screenshot(Map.of("url", "https://example.com"));
 * }</pre>
 *
 * <p>Bodies are any value {@link Json#from(Object)} takes (maps, records, JSON trees). A quick
 * action's failure envelope throws with the first error's code ({@code "2001"}, …) and the HTTP
 * status; {@code too_many_sessions} is a {@link RateLimitedException}. Safe for concurrent use.
 */
public final class Browser {
  /** The shortest keep-alive of {@link #acquire(long)}, in milliseconds. */
  public static final long MIN_KEEP_ALIVE = 10_000;

  /** The longest keep-alive of {@link #acquire(long)}, in milliseconds. */
  public static final long MAX_KEEP_ALIVE = 1_200_000;

  private final Env env;
  private final String name;
  private final BindingConfig config;

  Browser(Env env, String name, BindingConfig config) {
    this.env = env;
    this.name = name;
    this.config = config;
  }

  /** The binding's name. */
  public String name() {
    return name;
  }

  private String url(String rest) {
    return env.baseUrl(name, config.url()) + "/v1/browser/" + Transport.segment(name) + rest;
  }

  private static String sessionPath(String sessionId) {
    return "/v1/devtools/browser/" + Transport.segment(sessionId);
  }

  private JsonObject call(String method, String rest) {
    if (env.transport().sendJson(new Call(method, url(rest)).binding(name))
        instanceof JsonObject o) {
      return o;
    }
    throw Errors.unexpected(name, 200, "the answer is not the expected JSON object");
  }

  private static String text(JsonValue value) {
    return WorkflowBinding.text(value);
  }

  private static long integer(JsonValue value) {
    if (value instanceof JsonNumber n) {
      try {
        return n.isInteger() ? n.longValue() : (long) n.doubleValue();
      } catch (RuntimeException e) {
        return 0;
      }
    }
    return 0;
  }

  private static double decimal(JsonValue value) {
    return value instanceof JsonNumber n ? n.doubleValue() : 0;
  }

  private static List<JsonValue> list(JsonValue value) {
    return value instanceof JsonArray a ? a.elements() : List.of();
  }

  private static BrowserSession session(JsonValue value) {
    JsonNumber connected = value.get("connectionStartTime") instanceof JsonNumber n ? n : null;
    return new BrowserSession(
        text(value.get("sessionId")),
        integer(value.get("startTime")),
        value instanceof JsonObject o ? o.getString("connectionId") : null,
        connected == null ? null : integer(connected));
  }

  // --- sessions --------------------------------------------------------------------------------

  /** Opens a session with the default keep-alive and returns its id. */
  public String acquire() {
    return acquire("/v1/devtools/browser");
  }

  /**
   * Opens a session and returns its id.
   *
   * @param keepAliveMs how long it stays open without a client, 10 000–1 200 000 ms
   * @throws InvalidRequestException for a keep-alive outside that range (before a call)
   * @throws RateLimitedException when new sessions per minute are used up ({@code rate_limited}) or
   *     the most sessions are open ({@code too_many_sessions})
   */
  public String acquire(long keepAliveMs) {
    if (keepAliveMs < MIN_KEEP_ALIVE || keepAliveMs > MAX_KEEP_ALIVE) {
      throw Errors.invalid(name, "keep_alive must be 10000-1200000 ms");
    }
    return acquire("/v1/devtools/browser?keep_alive=" + keepAliveMs);
  }

  private String acquire(String rest) {
    String id = call("POST", rest).getString("sessionId");
    if (id == null) {
      throw Errors.unexpected(name, 200, "the answer has no sessionId");
    }
    return id;
  }

  /** The open sessions. */
  public List<BrowserSession> sessions() {
    List<BrowserSession> out = new ArrayList<>();
    for (JsonValue s : list(call("GET", "/v1/sessions").get("sessions"))) {
      out.add(session(s));
    }
    return out;
  }

  /** The recent sessions that have ended. */
  public List<BrowserHistoryEntry> history() {
    List<BrowserHistoryEntry> out = new ArrayList<>();
    for (JsonValue h : list(call("GET", "/v1/history").get("history"))) {
      out.add(
          new BrowserHistoryEntry(
              text(h.get("sessionId")),
              integer(h.get("startTime")),
              integer(h.get("endTime")),
              integer(h.get("closeReason")),
              text(h.get("closeReasonText"))));
    }
    return out;
  }

  /** The binding's limits now. */
  public BrowserLimits limits() {
    JsonObject out = call("GET", "/v1/limits");
    List<String> active = new ArrayList<>();
    for (JsonValue s : list(out.get("activeSessions"))) {
      active.add(text(s.get("id")));
    }
    return new BrowserLimits(
        active,
        integer(out.get("maxConcurrentSessions")),
        integer(out.get("allowedBrowserAcquisitions")),
        integer(out.get("timeUntilNextAllowedBrowserAcquisition")));
  }

  /** The session of that id, or {@code null} when there is none. */
  public BrowserSession getSession(String sessionId) {
    Call call = new Call("GET", url(sessionPath(sessionId))).binding(name);
    Response response = env.transport().send(call);
    if (response.status() < 200 || response.status() > 299) {
      OpngwException error = Transport.error(response, call);
      if (response.status() == 404 && !error.code().equals("binding_not_found")) {
        return null;
      }
      throw error;
    }
    return session(Transport.json(response, name));
  }

  /** Closes the session of that id: {@code "closing"} or {@code "closed"}. */
  public String closeSession(String sessionId) {
    return text(call("DELETE", sessionPath(sessionId)).get("status"));
  }

  /**
   * The session's Chrome DevTools Protocol WebSocket ({@code ws://}, or {@code wss://} for an https
   * bindings URL), for Playwright's {@code connectOverCDP} or another CDP client.
   */
  public String webSocketUrl(String sessionId) {
    String url = url(sessionPath(sessionId));
    if (url.startsWith("https://")) {
      return "wss://" + url.substring("https://".length());
    }
    if (url.startsWith("http://")) {
      return "ws://" + url.substring("http://".length());
    }
    return url;
  }

  /** A signed Live View URL of the session, view only, 5 minutes to connect. */
  public LiveView liveViewUrl(String sessionId) {
    return liveViewUrl(sessionId, null);
  }

  /**
   * A signed Live View URL of the session (Cloudflare's {@code getLiveView}); the interactive mode
   * lets its holder drive the page (audited).
   *
   * @throws InvalidRequestException for a mode other than view or interactive or a lifetime outside
   *     1–3 600 000 ms (before a call)
   */
  public LiveView liveViewUrl(String sessionId, LiveViewOptions options) {
    LiveViewOptions o = options == null ? LiveViewOptions.defaults() : options;
    String mode = o.mode() == null ? LiveViewOptions.VIEW : o.mode();
    if (!mode.equals(LiveViewOptions.VIEW) && !mode.equals(LiveViewOptions.INTERACTIVE)) {
      throw Errors.invalid(name, "mode is view or interactive");
    }
    if (o.expiresInMs() != null && (o.expiresInMs() < 1 || o.expiresInMs() > 3_600_000)) {
      throw Errors.invalid(name, "expires_in_ms must be 1-3600000");
    }
    String query =
        Text.query(
            Text.params(
                "mode",
                mode,
                "target_id",
                o.targetId() == null || o.targetId().isEmpty() ? null : o.targetId(),
                "expires_in_ms",
                o.expiresInMs() == null ? null : o.expiresInMs().toString()));
    JsonObject out = call("GET", sessionPath(sessionId) + "/live_view" + query);
    return new LiveView(
        text(out.get("liveViewUrl")),
        text(out.get("devtoolsFrontendUrl")),
        integer(out.get("expiresAt")));
  }

  // --- quick actions ---------------------------------------------------------------------------

  /** The error of a failure envelope, or {@code null} when the answer is none. */
  private OpngwException quickError(int status, Response.Headers headers, byte[] body) {
    JsonValue envelope;
    try {
      envelope = Json.parse(body);
    } catch (JsonException e) {
      return null;
    }
    if (!(envelope instanceof JsonObject o) || !Boolean.FALSE.equals(o.getBoolean("success"))) {
      return null;
    }
    JsonValue first = list(o.get("errors")).isEmpty() ? null : list(o.get("errors")).get(0);
    JsonValue codeValue = first == null ? null : first.get("code");
    String code =
        codeValue == null || codeValue.isNull()
            ? "http_" + status
            : codeValue instanceof JsonNumber || codeValue instanceof JsonString
                ? text(codeValue)
                : Json.write(codeValue);
    String message = first == null ? "" : text(first.get("message"));
    if (message.isEmpty()) {
      message = "HTTP " + status;
    }
    return switch (status) {
      case 400 -> new InvalidRequestException(code, message, status, name);
      case 413 -> new TooLargeException(code, message, status, name);
      case 429 -> new RateLimitedException(code, message, status, name, Errors.retryAfter(headers));
      case 502, 503 -> new UnavailableException(code, message, status, name);
      case 408, 504 -> new TimeoutException(code, message, status, name);
      default -> new OpngwException(code, message, status, name);
    };
  }

  /**
   * Runs a quick action with Cloudflare's body and returns the raw answer.
   *
   * @param action {@code content}, {@code screenshot}, {@code pdf}, {@code markdown}, {@code
   *     snapshot}, {@code scrape}, {@code json}, {@code links} or {@code accessibilityTree}
   * @param body Cloudflare's body ({@code {"url": …}}, {@code {"html": …}}, …)
   * @throws OpngwException for a failure envelope, with the first error's code ({@code "2001"}, …)
   *     and the HTTP status, or for an error of the binding
   */
  public QuickActionResponse quickAction(String action, Object body) {
    JsonValue tree;
    try {
      tree = body instanceof JsonValue v ? v : Json.from(body);
    } catch (JsonException e) {
      throw Errors.invalid(name, "the body is not JSON: " + e.getMessage());
    }
    Call call =
        new Call("POST", url("/quick/" + Transport.segment(action))).binding(name).json(tree);
    Response response = env.transport().send(call);
    byte[] data = response.readAll();
    if (response.status() < 200 || response.status() > 299) {
      OpngwException error = quickError(response.status(), response.headers(), data);
      if (error != null) {
        throw error;
      }
      throw Transport.error(
          new Response(response.status(), response.headers(), new ByteArrayInputStream(data), name),
          call);
    }
    return new QuickActionResponse(
        response.status(), HttpHeaders.of(response.headers().map(), (k, v) -> true), data);
  }

  private JsonValue result(String action, Object body) {
    QuickActionResponse res = quickAction(action, body);
    JsonValue envelope;
    try {
      envelope = Json.parse(res.body());
    } catch (JsonException e) {
      throw Errors.unexpected(
          name, res.status(), "the answer is not the expected JSON: " + e.getMessage());
    }
    if (!(envelope instanceof JsonObject o) || !o.has("result")) {
      throw Errors.unexpected(name, res.status(), "the answer has no result");
    }
    return o.get("result");
  }

  /** The page's HTML after it loaded. */
  public String content(Object body) {
    return text(result("content", body));
  }

  /** The page as Markdown. */
  public String markdown(Object body) {
    return text(result("markdown", body));
  }

  /** The page's links. */
  public List<String> links(Object body) {
    List<String> out = new ArrayList<>();
    for (JsonValue link : list(result("links", body))) {
      out.add(text(link));
    }
    return out;
  }

  /** The elements each of the body's {@code elements[].selector} matched. */
  public List<ScrapeResult> scrape(Object body) {
    List<ScrapeResult> out = new ArrayList<>();
    for (JsonValue r : list(result("scrape", body))) {
      List<ScrapedElement> elements = new ArrayList<>();
      for (JsonValue e : list(r.get("results"))) {
        List<ScrapedAttribute> attributes = new ArrayList<>();
        for (JsonValue a : list(e.get("attributes"))) {
          attributes.add(new ScrapedAttribute(text(a.get("name")), text(a.get("value"))));
        }
        elements.add(
            new ScrapedElement(
                text(e.get("text")),
                text(e.get("html")),
                attributes,
                decimal(e.get("height")),
                decimal(e.get("width")),
                decimal(e.get("top")),
                decimal(e.get("left"))));
      }
      out.add(new ScrapeResult(text(r.get("selector")), elements));
    }
    return out;
  }

  private JsonObject object(String action, Object body) {
    return result(action, body) instanceof JsonObject o ? o : JsonObject.EMPTY;
  }

  /** The page's snapshot (its content and a base64 screenshot, or the body's formats). */
  public JsonObject snapshot(Object body) {
    return object("snapshot", body);
  }

  /** The structured data a model extracted from the page. */
  public JsonObject json(Object body) {
    return object("json", body);
  }

  /** The page's accessibility tree. */
  public JsonObject accessibilityTree(Object body) {
    return object("accessibilityTree", body);
  }

  /** The screenshot's bytes ({@code image/png} or {@code image/jpeg}). */
  public byte[] screenshot(Object body) {
    return quickAction("screenshot", body).body();
  }

  /** The page as a PDF. */
  public byte[] pdf(Object body) {
    return quickAction("pdf", body).body();
  }

  @Override
  public String toString() {
    return "Browser(" + name + ")";
  }
}

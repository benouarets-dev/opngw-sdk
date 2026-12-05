package com.opngw.sdk.objects;

import com.opngw.sdk.DurableObjectId;
import com.opngw.sdk.DurableObjectNamespace;
import com.opngw.sdk.ObjectException;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.lang.System.Logger.Level;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * An object's {@code ctx} (opngw ADR-0121 §2): its id, storage, {@link #blockConcurrencyWhile},
 * {@link #waitUntil(Runnable)} and the calls of its hibernating WebSockets.
 */
public final class State {
  private static final System.Logger LOG = System.getLogger("com.opngw.sdk.objects");

  private final Instance instance;
  private final DurableObjectId id;
  private final Storage storage;
  private final DurableObjectNamespace binding;
  private volatile Throwable failed;

  State(Instance instance, DurableObjectId id, Storage storage, DurableObjectNamespace binding) {
    this.instance = instance;
    this.id = id;
    this.storage = storage;
    this.binding = binding;
  }

  /** The object's id ({@link DurableObjectId#name()} for an id made by name). */
  public DurableObjectId id() {
    return id;
  }

  /** The object's storage. */
  public Storage storage() {
    return storage;
  }

  /**
   * Runs {@code fn} and delivers no other event to the object until it returns, re-entrant calls
   * included. When it throws or runs longer than 30 s the object is reset (its instance dropped)
   * and the event it ran in fails; in the constructor that is the object's first event. A call
   * inside another one runs at once.
   *
   * @return what {@code fn} returns
   * @throws Exception what {@code fn} throws, or an {@link ObjectException} after 30 s
   */
  public <T> T blockConcurrencyWhile(Callable<T> fn) throws Exception {
    if (instance.gate != null) {
      return fn.call();
    }
    CountDownLatch gate = new CountDownLatch(1);
    instance.gate = gate;
    String chain = DurableObjectNamespace.objectChain();
    CompletableFuture<T> result = new CompletableFuture<>();
    Thread worker =
        Thread.ofVirtual()
            .name("opngw-object-block")
            .start(
                () -> {
                  try {
                    result.complete(DurableObjectNamespace.withObjectChain(chain, fn));
                  } catch (Throwable e) {
                    result.completeExceptionally(e);
                  }
                });
    Throwable error = null;
    T value = null;
    try {
      value = result.get(instance.host.blockTimeout().toNanos(), TimeUnit.NANOSECONDS);
    } catch (TimeoutException e) {
      worker.interrupt();
      error =
          new ObjectException(
              "Error",
              "blockConcurrencyWhile() did not finish within "
                  + instance.host.blockTimeout().toSeconds()
                  + " s; the object was reset");
    } catch (ExecutionException e) {
      error = e.getCause();
    } catch (InterruptedException e) {
      worker.interrupt();
      Thread.currentThread().interrupt();
      error = e;
    }
    if (error != null) {
      failed = error;
      instance.reset();
    }
    instance.gate = null;
    gate.countDown();
    if (error instanceof Exception e) {
      throw e;
    }
    if (error instanceof Error e) {
      throw e;
    }
    return value;
  }

  /**
   * Keeps the object in memory until {@code work} is done; it runs on a virtual thread of its own
   * with the current event's object chain. A failure is logged.
   */
  public void waitUntil(Runnable work) {
    instance.busy();
    String chain = DurableObjectNamespace.objectChain();
    Thread.ofVirtual()
        .name("opngw-object-wait-until")
        .start(
            () -> {
              try {
                DurableObjectNamespace.withObjectChain(
                    chain,
                    () -> {
                      work.run();
                      return null;
                    });
              } catch (Exception | Error e) {
                LOG.log(Level.WARNING, "waitUntil work of object " + id + " failed", e);
              } finally {
                instance.done();
              }
            });
  }

  /** Keeps the object in memory until {@code work} completes. */
  public void waitUntil(CompletionStage<?> work) {
    instance.busy();
    work.whenComplete((value, error) -> instance.done());
  }

  // --- WebSockets ------------------------------------------------------------------------------

  /**
   * Accepts the WebSocket of a fetch event's upgrade request with tags (at most 10 of 256
   * characters). The event then answers the upgrade; what {@code fetch} returns afterwards is
   * ignored.
   *
   * @throws ObjectException for a request without an upgrade, too many or too long tags, or a
   *     socket accepted already
   */
  public WebSocket acceptWebSocket(Request request, String... tags) {
    return acceptWebSocket(request, Arrays.asList(tags));
  }

  /**
   * Accepts the WebSocket of a fetch event's upgrade request with tags; see {@link
   * #acceptWebSocket(Request, String...)}.
   */
  public WebSocket acceptWebSocket(Request request, List<String> tags) {
    String upgrade = request.header("upgrade");
    if (request.webSocketId() == null
        || request.webSocketId().isEmpty()
        || upgrade == null
        || !upgrade.toLowerCase(Locale.ROOT).equals("websocket")) {
      throw new ObjectException(
          "TypeError", "acceptWebSocket needs the fetch event's upgrade request");
    }
    if (tags.size() > 10) {
      throw new ObjectException("Error", "a WebSocket has at most 10 tags");
    }
    for (String tag : tags) {
      if (tag.length() > 256) {
        throw new ObjectException("Error", "a WebSocket tag has at most 256 characters");
      }
    }
    if (request.accepted() != null) {
      throw new ObjectException("Error", "the WebSocket was accepted already");
    }
    WebSocket ws = new WebSocket(this, request.webSocketId(), tags, null, true);
    request.accept(ws);
    return ws;
  }

  /** The tags of a socket. */
  public List<String> getTags(WebSocket ws) {
    return ws.tags();
  }

  /** The object's open sockets. */
  public List<WebSocket> getWebSockets() {
    return getWebSockets(null);
  }

  /** The object's open sockets with {@code tag} (all for {@code null}). */
  public List<WebSocket> getWebSockets(String tag) {
    String rest =
        "/websockets"
            + (tag == null || tag.isEmpty()
                ? ""
                : "?tag=" + DurableObjectNamespace.encodeObjectName(tag));
    JsonValue answer = Json.parse(callback("GET", rest, null, null));
    List<WebSocket> out = new ArrayList<>();
    if (answer.get("websockets") instanceof JsonArray listed) {
      for (JsonValue w : listed.elements()) {
        if (!(w.get("id") instanceof JsonString wsId)) {
          continue;
        }
        List<String> wsTags = new ArrayList<>();
        if (w.get("tags") instanceof JsonArray t) {
          for (JsonValue v : t.elements()) {
            if (v instanceof JsonString s) {
              wsTags.add(s.value());
            }
          }
        }
        out.add(new WebSocket(this, wsId.value(), wsTags, w.get("attachment"), false));
      }
    }
    return out;
  }

  /**
   * Sets the automatic answer the proxy gives without waking the object, or removes it with {@code
   * null}.
   */
  public void setWebSocketAutoResponse(WebSocketRequestResponsePair pair) {
    if (pair == null) {
      callback("DELETE", "/auto-response", null, null);
      return;
    }
    JsonObject body =
        JsonObject.builder()
            .put("request", pair.request())
            .put("response", pair.response())
            .build();
    callback("PUT", "/auto-response", Json.writeBytes(body), "application/json");
  }

  /** When the proxy last answered {@code ws} automatically, {@code null} if never. */
  public Instant getWebSocketAutoResponseTimestamp(WebSocket ws) {
    JsonValue answer =
        Json.parse(
            callback(
                "GET",
                "/websockets/"
                    + DurableObjectNamespace.encodeObjectName(ws.id())
                    + "/auto-response-timestamp",
                null,
                null));
    return answer.get("time") instanceof JsonNumber ms
        ? Instant.ofEpochMilli(ms.bigDecimalValue().longValue())
        : null;
  }

  byte[] callback(String method, String rest, byte[] body, String contentType) {
    if (binding == null) {
      throw new ObjectException(
          "Error",
          "no binding of OPNGW_BINDINGS names this object's namespace; its WebSockets cannot be"
              + " reached");
    }
    return binding.callback(id, method, rest, body, contentType);
  }

  Throwable failed() {
    return failed;
  }

  @Override
  public String toString() {
    return "State(" + id + ")";
  }
}

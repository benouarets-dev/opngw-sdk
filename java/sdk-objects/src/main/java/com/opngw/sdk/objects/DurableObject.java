package com.opngw.sdk.objects;

import com.opngw.sdk.Env;
import com.opngw.sdk.ObjectException;

/**
 * The base class of a Durable Object in a class host (opngw ADR-0121): {@link #ctx} and {@link
 * #env}, and the optional handlers {@link #fetch}, {@link #alarm} and the WebSocket handlers. The
 * class's other public instance methods are its RPC methods, named as written ({@code increment},
 * {@code getCount}); arguments and results are the values of {@link com.opngw.sdk.RpcValues}, a
 * method may return a {@code CompletionStage} (its value is the result), and a {@code void} method
 * returns {@code undefined}.
 *
 * <pre>{@code
 * public class Counter extends DurableObject {
 *   public Counter(State ctx, Env env) {
 *     super(ctx, env);
 *   }
 *
 *   public long increment(long by) {          // RPC method "increment"
 *     Long n = ctx.storage().get("count", Long.class);
 *     long next = (n == null ? 0 : n) + by;
 *     ctx.storage().put("count", next);
 *     return next;
 *   }
 * }
 * }</pre>
 *
 * <p>The class host delivers one event at a time to an object (re-entrant calls of its own chain
 * excepted), so its methods need no locks of their own; storage calls are synchronous.
 */
public abstract class DurableObject {
  /** The object's state: id, storage, alarms and WebSockets. */
  protected final State ctx;

  /** The application's environment. */
  protected final Env env;

  /**
   * Keeps the state and the environment.
   *
   * @param ctx the object's state
   * @param env the application's environment
   */
  protected DurableObject(State ctx, Env env) {
    this.ctx = ctx;
    this.env = env;
  }

  /**
   * Answers a fetch event. To accept a WebSocket upgrade call {@link State#acceptWebSocket(Request,
   * String...)}; what this returns afterwards is ignored.
   *
   * @throws Exception to answer 500 with the exception's name and message
   */
  public Response fetch(Request request) throws Exception {
    throw new ObjectException("TypeError", "the object has no fetch() handler");
  }

  /**
   * Runs the object's alarm. When it throws, the alarm stays and the proxy retries it (2 s, 4 s, 8
   * s, … at most 6 times); when it returns, the alarm is cleared unless it set a new one.
   *
   * @throws Exception to have the alarm retried
   */
  public void alarm(AlarmInfo info) throws Exception {}

  /**
   * Receives a text message of one of the object's WebSockets.
   *
   * @throws Exception to fail the event
   */
  public void webSocketMessage(WebSocket ws, String message) throws Exception {}

  /**
   * Receives a binary message of one of the object's WebSockets.
   *
   * @throws Exception to fail the event
   */
  public void webSocketMessage(WebSocket ws, byte[] message) throws Exception {}

  /**
   * Is told when a client closed one of the object's WebSockets.
   *
   * @throws Exception to fail the event
   */
  public void webSocketClose(WebSocket ws, int code, String reason, boolean wasClean)
      throws Exception {}

  /**
   * Is told when one of the object's WebSockets failed.
   *
   * @throws Exception to fail the event
   */
  public void webSocketError(WebSocket ws, Throwable error) throws Exception {}
}

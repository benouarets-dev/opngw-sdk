package com.opngw.sdk.internal;

import com.opngw.sdk.BindingNotFoundException;
import com.opngw.sdk.BusyException;
import com.opngw.sdk.ConfigurationException;
import com.opngw.sdk.EmailSendException;
import com.opngw.sdk.FullException;
import com.opngw.sdk.InstanceExistsException;
import com.opngw.sdk.InstanceFinishedException;
import com.opngw.sdk.InstanceNotFoundException;
import com.opngw.sdk.InvalidRequestException;
import com.opngw.sdk.KeyNotFoundException;
import com.opngw.sdk.MessageNotFoundException;
import com.opngw.sdk.MethodNotAllowedException;
import com.opngw.sdk.NotModifiedException;
import com.opngw.sdk.ObjectNotFoundException;
import com.opngw.sdk.OpngwException;
import com.opngw.sdk.PreconditionFailedException;
import com.opngw.sdk.RangeNotSatisfiableException;
import com.opngw.sdk.RateLimitedException;
import com.opngw.sdk.RejectedException;
import com.opngw.sdk.SQLiteException;
import com.opngw.sdk.TimeoutException;
import com.opngw.sdk.TooLargeException;
import com.opngw.sdk.UnavailableException;
import com.opngw.sdk.UnknownCallException;
import com.opngw.sdk.UnsupportedException;
import com.opngw.sdk.WorkflowNotFoundException;
import com.opngw.sdk.WrongKindException;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The RPC's error codes and their categories (docs/contract.md, "Errors"), the same table as
 * Python's {@code _errors.py} and Go's {@code errors.go}.
 */
public final class Errors {
  private static final Pattern EMAIL_CODE = Pattern.compile("E_[A-Z0-9_]+");
  private static final Pattern UNSATISFIED_RANGE = Pattern.compile("^bytes \\*/(\\d+)$");

  private static final Map<Integer, String> STATUS_TEXT =
      Map.ofEntries(
          Map.entry(304, "Not Modified"),
          Map.entry(400, "Bad Request"),
          Map.entry(403, "Forbidden"),
          Map.entry(404, "Not Found"),
          Map.entry(405, "Method Not Allowed"),
          Map.entry(409, "Conflict"),
          Map.entry(412, "Precondition Failed"),
          Map.entry(413, "Content Too Large"),
          Map.entry(416, "Range Not Satisfiable"),
          Map.entry(422, "Unprocessable Content"),
          Map.entry(429, "Too Many Requests"),
          Map.entry(502, "Bad Gateway"),
          Map.entry(503, "Service Unavailable"),
          Map.entry(504, "Gateway Timeout"),
          Map.entry(507, "Insufficient Storage"));

  private Errors() {}

  /** The text of a status, for answers without a message. */
  public static String statusText(int status) {
    return STATUS_TEXT.getOrDefault(status, "HTTP " + status);
  }

  /** The code of an answer that names none (a HEAD answer, a bare status). */
  public static String codeOfStatus(int status, Call call) {
    return switch (status) {
      case 304 -> "not_modified";
      case 400 -> call.isSqlite() ? "sql" : "invalid";
      case 404 ->
          call.isObject()
              ? "object_not_found"
              : call.isKey() ? "key_not_found" : "binding_not_found";
      case 405 -> "method_not_allowed";
      case 409 -> "wrong_kind";
      case 412 -> "precondition_failed";
      case 413 -> "too_large";
      case 507 -> "full";
      case 416 -> "range_not_satisfiable";
      case 502, 503 -> "unavailable";
      case 504, 408 -> "timeout";
      case 429 -> "rate_limited";
      default -> "http_" + status;
    };
  }

  /**
   * The error of a code, of its category.
   *
   * @param code the RPC code
   * @param message what happened
   * @param status the HTTP status, 0 without an answer
   * @param binding the binding, {@code null} for none
   * @param sqlite whether it is a SQLite call (unknown codes are SQLite errors)
   * @param headers the answer's headers (size, allow, retry-after), {@code null} without
   */
  public static OpngwException of(
      String code,
      String message,
      int status,
      String binding,
      boolean sqlite,
      Response.Headers headers) {
    if (EMAIL_CODE.matcher(code).matches()) {
      return new EmailSendException(code, message, status, binding, retryAfter(headers));
    }
    OpngwException common =
        switch (code) {
          case "binding_not_found" -> new BindingNotFoundException(code, message, status, binding);
          case "object_not_found" -> new ObjectNotFoundException(code, message, status, binding);
          case "key_not_found" -> new KeyNotFoundException(code, message, status, binding);
          case "wrong_kind" -> new WrongKindException(code, message, status, binding);
          case "invalid" -> new InvalidRequestException(code, message, status, binding);
          case "precondition_failed" ->
              new PreconditionFailedException(code, message, status, binding);
          case "not_modified" -> new NotModifiedException(code, message, status, binding);
          case "range_not_satisfiable" ->
              new RangeNotSatisfiableException(code, message, status, binding, size(headers));
          case "too_large" -> new TooLargeException(code, message, status, binding);
          case "unavailable", "overloaded" ->
              new UnavailableException(code, message, status, binding);
          case "unsupported_value" -> new UnsupportedException(code, message, status, binding);
          case "timeout" -> new TimeoutException(code, message, status, binding);
          case "unknown_call" -> new UnknownCallException(code, message, status, binding);
          case "method_not_allowed" ->
              new MethodNotAllowedException(
                  code, message, status, binding, headers == null ? null : headers.get("allow"));
          default -> null;
        };
    if (common != null) {
      return common;
    }
    if (sqlite) {
      // On a SQLite call every other code is a SQLite error (a SQLite "busy" or "full" too).
      return new SQLiteException(code, message, status, binding);
    }
    return switch (code) {
      case "full" -> new FullException(code, message, status, binding);
      case "instance_not_found" -> new InstanceNotFoundException(code, message, status, binding);
      case "workflow_not_found" -> new WorkflowNotFoundException(code, message, status, binding);
      case "instance_exists" -> new InstanceExistsException(code, message, status, binding);
      case "instance_finished" -> new InstanceFinishedException(code, message, status, binding);
      case "busy" -> new BusyException(code, message, status, binding);
      case "message_not_found" -> new MessageNotFoundException(code, message, status, binding);
      case "from_not_allowed",
          "destination_not_allowed",
          "domain_not_verified",
          "recipient_suppressed" ->
          new RejectedException(code, message, status, binding);
      case "rate_limited", "queue_full", "too_many_sessions" ->
          new RateLimitedException(code, message, status, binding, retryAfter(headers));
      default -> new OpngwException(code, message, status, binding);
    };
  }

  /** An {@code invalid} error the SDK raises before sending. */
  public static InvalidRequestException invalid(String binding, String message) {
    return new InvalidRequestException("invalid", message, 0, binding);
  }

  /** A {@code too_large} error the SDK raises before sending. */
  public static TooLargeException tooLarge(String binding, String message) {
    return new TooLargeException("too_large", message, 0, binding);
  }

  /** An answer that is not what the contract says. */
  public static UnavailableException unexpected(String binding, int status, String message) {
    return new UnavailableException("unavailable", message, status, binding);
  }

  /** A configuration error. */
  public static ConfigurationException configuration(String binding, String code, String message) {
    return new ConfigurationException(code, message, 0, binding);
  }

  private static Long size(Response.Headers headers) {
    String range = headers == null ? null : headers.get("content-range");
    if (range == null) {
      return null;
    }
    var m = UNSATISFIED_RANGE.matcher(range);
    if (!m.matches()) {
      return null;
    }
    try {
      return Long.parseLong(m.group(1));
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /** The answer's {@code Retry-After} in seconds, {@code null} when it has none or an odd one. */
  public static Duration retryAfter(Response.Headers headers) {
    String value = headers == null ? null : headers.get("retry-after");
    if (value == null) {
      return null;
    }
    try {
      double seconds = Double.parseDouble(value.trim().toLowerCase(Locale.ROOT));
      if (Double.isNaN(seconds) || Double.isInfinite(seconds) || seconds < 0) {
        return null;
      }
      return Duration.ofNanos(Math.round(seconds * 1e9));
    } catch (NumberFormatException e) {
      return null;
    }
  }
}

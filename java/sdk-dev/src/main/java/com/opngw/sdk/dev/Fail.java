package com.opngw.sdk.dev;

import java.util.LinkedHashMap;
import java.util.Map;

/** An answer of the bindings RPC that is not a success: a status, a code and a message. */
final class Fail extends RuntimeException {
  private static final long serialVersionUID = 1L;

  final int status;
  final String code;
  final transient Map<String, String> headers = new LinkedHashMap<>();

  Fail(int status, String code, String message) {
    super(message, null, false, false);
    this.status = status;
    this.code = code;
  }

  static Fail invalid(String message) {
    return new Fail(400, "invalid", message);
  }

  static Fail unknownCall() {
    return new Fail(404, "unknown_call", "no such call");
  }

  static Fail methodNotAllowed(String allow) {
    return new Fail(405, "method_not_allowed", "use " + allow).header("allow", allow);
  }

  Fail header(String name, String value) {
    headers.put(name, value);
    return this;
  }
}

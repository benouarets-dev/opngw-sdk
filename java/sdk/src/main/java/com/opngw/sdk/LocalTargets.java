package com.opngw.sdk;

/**
 * Serves bindings configured with {@link BindingConfig#file()} or {@link BindingConfig#memory()}:
 * the dev runtime ({@code com.opngw:sdk-dev}) provides it as a service ({@link
 * java.util.ServiceLoader}), so such bindings work once it is on the class or module path.
 */
public interface LocalTargets {
  /**
   * Starts serving one binding and returns the URL of a bindings RPC endpoint that holds it under
   * the same name.
   *
   * @param name the binding's name
   * @param config its configuration (with {@code file} or {@code memory})
   * @throws IllegalArgumentException when the binding has no local target
   */
  String serve(String name, BindingConfig config);
}

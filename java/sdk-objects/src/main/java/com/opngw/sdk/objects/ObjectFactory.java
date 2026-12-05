package com.opngw.sdk.objects;

import com.opngw.sdk.Env;

/**
 * Makes an instance of a class on the object's first event, usually the class's constructor ({@code
 * Counter::new}). It may call {@link State#blockConcurrencyWhile} to hold the first event until its
 * setup is done.
 *
 * @param <T> the class
 */
@FunctionalInterface
public interface ObjectFactory<T extends DurableObject> {
  /**
   * Makes the instance.
   *
   * @param ctx the object's state
   * @param env the application's environment
   * @throws Exception to fail the object's first event (the next event tries again)
   */
  T create(State ctx, Env env) throws Exception;
}

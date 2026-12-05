package com.opngw.sdk;

/**
 * An optional base class of a workflow, as on Cloudflare: extend it and implement {@link
 * #run(WorkflowEvent, Step)}; {@link #env()} is what the constructor was given.
 *
 * <pre>{@code
 * final class Checkout extends WorkflowEntrypoint<Env> {
 *   Checkout(Env env) { super(env); }
 *
 *   public Object run(WorkflowEvent event, Step step) {
 *     return step.run("charge", () -> env.service("payments").fetch("/charge").status());
 *   }
 * }
 * }</pre>
 *
 * @param <E> the type of the environment the workflow uses
 */
public abstract class WorkflowEntrypoint<E> implements Workflow {
  /** The environment the workflow was made with ({@code null} without one). */
  protected final E env;

  /** A workflow without an environment. */
  protected WorkflowEntrypoint() {
    this(null);
  }

  /**
   * A workflow with an environment.
   *
   * @param env what {@link #env()} returns
   */
  protected WorkflowEntrypoint(E env) {
    this.env = env;
  }

  /** The environment the workflow was made with ({@code null} without one). */
  public E env() {
    return env;
  }
}

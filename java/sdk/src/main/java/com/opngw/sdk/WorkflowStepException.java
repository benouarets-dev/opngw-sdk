package com.opngw.sdk;

/**
 * A step that failed for good (its retries are used up, or its wait timed out), thrown again in
 * every later call at the step's place; {@link Workflow#run(WorkflowEvent, Step)} may handle it.
 * Its {@link #getMessage()} is {@code step <name>: <message>}.
 */
public class WorkflowStepException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  private final String step;
  private final String detail;
  private final int attempts;

  /**
   * An exception.
   *
   * @param step the step's name
   * @param message the step's last error
   * @param attempts how many attempts it had
   */
  public WorkflowStepException(String step, String message, int attempts) {
    super("step " + step + ": " + message);
    this.step = step;
    this.detail = message;
    this.attempts = attempts;
  }

  /** The step's name. */
  public String step() {
    return step;
  }

  /** The step's last error ({@code timeout} for a wait that ran out). */
  public String message() {
    return detail;
  }

  /** How many attempts the step had. */
  public int attempts() {
    return attempts;
  }

  /** Whether a {@link Step#waitForEvent(String, String, java.time.Duration)} ran out of time. */
  public boolean isTimeout() {
    return "timeout".equals(detail);
  }
}

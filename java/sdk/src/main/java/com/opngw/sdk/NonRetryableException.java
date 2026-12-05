package com.opngw.sdk;

/**
 * Thrown in a step (or in {@link Workflow#run(WorkflowEvent, Step)}): the step is not retried; the
 * instance fails unless {@code run} handles the {@link WorkflowStepException} it gets at the step's
 * place. Also found as the cause of another exception.
 */
public class NonRetryableException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  /**
   * An exception.
   *
   * @param message why the step failed for good
   */
  public NonRetryableException(String message) {
    super(message);
  }

  /**
   * An exception with a cause.
   *
   * @param message why the step failed for good
   * @param cause the failure
   */
  public NonRetryableException(String message, Throwable cause) {
    super(message, cause);
  }
}

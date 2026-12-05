package com.opngw.sdk;

/**
 * Ends the workflow's code once the call knows what comes next (Python's {@code _Suspended}, Go's
 * {@code runtime.Goexit}). An {@link Error}, so {@code catch (Exception e)} does not stop it.
 */
final class WorkflowSuspended extends Error {
  private static final long serialVersionUID = 1L;

  WorkflowSuspended() {
    super("the workflow call is suspended", null, false, false);
  }
}

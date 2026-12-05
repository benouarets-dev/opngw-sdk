package com.opngw.sdk;

/**
 * A durable workflow (opngw ADR-0087), shaped like Cloudflare Workflows: {@link #run} is called for
 * every piece of work and replays the steps recorded so far. {@link Step#run(String,
 * java.util.concurrent.Callable)}, {@link Step#sleep(String, java.time.Duration)}, {@link
 * Step#sleepUntil(String, java.time.Instant)} and {@link Step#waitForEvent(String, String,
 * java.time.Duration)} mark the durable points.
 *
 * <pre>{@code
 * Workflow checkout = (event, step) -> {
 *   JsonValue reservation = step.run("reserve", () -> reserve(event.payload()));
 *   step.sleep("cool-off", Duration.ofMinutes(10));
 *   StepEvent approval = step.waitForEvent("approval", "approved", Duration.ofDays(1));
 *   return step.run("pay", StepConfig.defaults().withRetries(5, Duration.ofSeconds(10),
 *       RetryConfig.Backoff.EXPONENTIAL), () -> pay(reservation));
 * };
 * }</pre>
 *
 * <p>The control plane keeps all state. Each call ({@code POST /.opngw/v1/workflow}) carries the
 * instance's params and the recorded steps; {@link WorkflowRunner#run(Workflow, byte[])} runs the
 * workflow from the start, returns recorded outputs without calling a step's function again, runs
 * new steps until the first one that sleeps, waits or fails, and answers with the steps it finished
 * and what comes next. {@link Invocations} calls it.
 *
 * <p>Code outside steps runs on every call: keep side effects and anything non-deterministic (time,
 * random values) inside steps. A suspended call ends {@code run} with an internal {@link Error}:
 * catch {@link Exception}s, not {@link Throwable}s, around steps.
 */
@FunctionalInterface
public interface Workflow {
  /**
   * Runs the workflow.
   *
   * @param event the instance and its params
   * @param step the durable points of this call
   * @return the instance's output: any value {@link com.opngw.sdk.json.Json#from(Object)} takes
   * @throws Exception to fail the instance (a {@link WorkflowStepException} not handled, too)
   */
  Object run(WorkflowEvent event, Step step) throws Exception;
}

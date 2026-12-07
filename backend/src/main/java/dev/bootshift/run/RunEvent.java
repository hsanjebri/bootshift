package dev.bootshift.run;

import java.time.Instant;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

/** One entry in a run's event log. {@code id} is monotonic across all runs. */
public record RunEvent(long id, UUID runId, String type, JsonNode payload, Instant createdAt) {

    /** Event types written by the run lifecycle. Pipelines may add their own. */
    public static final String STATE_CHANGED = "STATE_CHANGED";
    public static final String LOG = "LOG";
    public static final String CANCEL_REQUESTED = "CANCEL_REQUESTED";
    public static final String RECOVERED = "RECOVERED";
    /** A sandbox build finished; the payload summarizes its {@code build_result}. */
    public static final String BUILD_FINISHED = "BUILD_FINISHED";
    /** The scan finished; the payload summarizes its {@code scan_result}. */
    public static final String SCAN_FINISHED = "SCAN_FINISHED";
    /** An OpenRewrite step finished; the payload names its commit and counts. */
    public static final String RECIPE_STEP_FINISHED = "RECIPE_STEP_FINISHED";
    /** A build was compared with the baseline; the payload has the verdict and counts. */
    public static final String COMPARISON_FINISHED = "COMPARISON_FINISHED";
    /** The review guards checked the final diff; the payload counts findings by severity. */
    public static final String GUARDS_FINISHED = "GUARDS_FINISHED";
    /** The branch was pushed and a pull request opened or updated; the payload has its URL and number. */
    public static final String PULL_REQUEST_OPENED = "PULL_REQUEST_OPENED";

    /** True for the event that moves a run into a terminal state; nothing follows it. */
    public boolean isFinal() {
        if (!STATE_CHANGED.equals(type)) {
            return false;
        }
        JsonNode to = payload.get("to");
        return to != null && to.isString() && RunState.valueOf(to.asString()).isTerminal();
    }
}

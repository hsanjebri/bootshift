package dev.bootshift.guard;

/**
 * One thing the review guards found in the final diff.
 *
 * @param rule     a stable id, such as {@code test-disabled}
 * @param severity what the finding does to the pull request
 * @param path     the file, relative to the repository root
 * @param detail   one sentence for the report; never contains a secret's value
 */
public record GuardFinding(String rule, Severity severity, String path, String detail) {

    public enum Severity {
        /** Never pushed: the change is refused (README guardrails "Refuse"). */
        BLOCK,
        /** Pushed only as a draft pull request. */
        DRAFT,
        /** Flagged for a reviewer in the pull request. */
        REVIEW,
        /** Listed in the pull request, nothing more. */
        INFO
    }
}

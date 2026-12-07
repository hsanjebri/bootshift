package dev.bootshift.report;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.jspecify.annotations.Nullable;

import dev.bootshift.build.BaselineComparison;
import dev.bootshift.build.BuildResultStore.StoredFailure;
import dev.bootshift.guard.GuardFinding;
import dev.bootshift.guard.GuardFinding.Severity;
import dev.bootshift.guard.ReviewGuards;
import dev.bootshift.recipe.RecipeStore.StoredChange;
import dev.bootshift.recipe.RecipeStore.StoredStep;
import dev.bootshift.scan.ScanReport;

/**
 * Builds the pull request title and body from what a run stored (README section 6, "PR format").
 * The body explains every change: the versions, each recipe commit and its files, the tests before
 * and after, the guard findings, what to review by hand and what was not verified.
 *
 * <p>Text from the repository (paths, test names, messages) is escaped, so it cannot break the
 * Markdown tables or mention a GitHub user. The body stays under GitHub's size limit.
 */
public final class PullRequestBody {

    /** GitHub rejects a pull request body over 65,536 characters; keep a margin. */
    static final int MAX_LENGTH = 60_000;
    static final int MAX_FILES_PER_STEP = 50;
    static final int MAX_FAILURES = 20;
    static final int MAX_FINDINGS = 100;

    private PullRequestBody() {
    }

    /**
     * What the body is built from. Parts the run did not reach are null or empty.
     *
     * @param fromVersion    the Spring Boot version before the upgrade, if known
     * @param toVersion      the Spring Boot version after it
     * @param bootshift      the Bootshift version that made the change
     * @param recipeVersions the OpenRewrite plugin and recipe versions
     */
    public record Input(@Nullable String fromVersion, String toVersion, @Nullable ScanReport scan, List<StoredStep> steps,
                        @Nullable BaselineComparison comparison, List<GuardFinding> findings, Duration duration,
                        String bootshift, String recipeVersions) {

        public Input {
            steps = List.copyOf(steps);
            findings = List.copyOf(findings);
        }
    }

    /**
     * @param draft        open the pull request as a draft
     * @param draftReasons why, in the order the body lists them; empty when not a draft
     */
    public record Rendered(String title, String body, boolean draft, List<String> draftReasons) {
    }

    public static Rendered render(Input input) {
        List<String> reasons = draftReasons(input);
        String body = body(input, reasons);
        if (body.length() > MAX_LENGTH) {
            String notice = "\n\n_This description was cut to fit GitHub's size limit. The full report is in Bootshift._\n";
            body = body.substring(0, MAX_LENGTH - notice.length()) + notice;
        }
        return new Rendered(title(input), body, !reasons.isEmpty(), reasons);
    }

    static String title(Input input) {
        return input.fromVersion() == null
                ? "Upgrade Spring Boot to " + input.toVersion()
                : "Upgrade Spring Boot " + input.fromVersion() + " to " + input.toVersion();
    }

    static List<String> draftReasons(Input input) {
        List<String> reasons = new ArrayList<>();
        BaselineComparison comparison = input.comparison();
        if (comparison == null) {
            reasons.add("The upgraded project was not built.");
        } else if (!comparison.passes()) {
            reasons.add(switch (comparison.verdict()) {
                case NEW_FAILURES -> plural(comparison.newFailures().size(), "test fails", "tests fail")
                        + " that passed before the upgrade.";
                case DOES_NOT_COMPILE -> "The upgraded project does not compile.";
                case DID_NOT_FINISH -> "The build of the upgraded project did not finish.";
                case PASSES -> throw new IllegalStateException();
            });
        }
        Severity worst = ReviewGuards.worst(input.findings());
        if (worst == Severity.BLOCK) {
            reasons.add("A review guard refused a change; see Review guards.");
        } else if (worst == Severity.DRAFT) {
            reasons.add("A review guard requires a draft; see Review guards.");
        }
        return List.copyOf(reasons);
    }

    private static String body(Input input, List<String> reasons) {
        var md = new StringBuilder();
        md.append("## Spring Boot ").append(input.fromVersion() == null ? "(unknown)" : text(input.fromVersion()))
                .append(" → ").append(text(input.toVersion())).append("\n\n");
        result(md, input.comparison());
        if (!reasons.isEmpty()) {
            md.append("\n### Why this is a draft\n");
            reasons.forEach(r -> md.append("- ").append(r).append('\n'));
        }
        changes(md, input.steps());
        guards(md, input.findings());
        reviewByHand(md, input.scan());
        notVerified(md, input.scan(), input.comparison());
        details(md, input);
        return md.toString();
    }

    private static void result(StringBuilder md, @Nullable BaselineComparison comparison) {
        if (comparison == null) {
            md.append("**Result:** not verified; the upgraded project was not built\n");
            return;
        }
        md.append("**Result:** ").append(switch (comparison.verdict()) {
            case PASSES -> "builds, with no new test failures";
            case NEW_FAILURES -> "builds, but " + plural(comparison.newFailures().size(), "test fails", "tests fail")
                    + " that passed before";
            case DOES_NOT_COMPILE -> "does not compile yet";
            case DID_NOT_FINISH -> "the build did not finish";
        }).append("\n\n");
        var before = comparison.baseline();
        var after = comparison.after();
        md.append("| | Baseline | After |\n|---|---|---|\n");
        md.append("| Tests run | ").append(before.testsRun()).append(" | ").append(after.testsRun()).append(" |\n");
        md.append("| Failing | ").append(before.testsFailed()).append(" | ").append(failingAfter(comparison)).append(" |\n");
        md.append("| Skipped | ").append(before.testsSkipped()).append(" | ").append(after.testsSkipped()).append(" |\n");
        failures(md, "New failures", comparison.newFailures());
        failures(md, "Fixed by the upgrade", comparison.fixed());
    }

    private static String failingAfter(BaselineComparison comparison) {
        int failed = comparison.after().testsFailed();
        if (failed == 0) {
            return "0";
        }
        if (comparison.newFailures().isEmpty()) {
            return failed + " (already failing at baseline)";
        }
        return failed + " (" + comparison.newFailures().size() + " new)";
    }

    private static void failures(StringBuilder md, String heading, List<StoredFailure> failures) {
        if (failures.isEmpty()) {
            return;
        }
        md.append("\n**").append(heading).append(":**\n");
        failures.stream().limit(MAX_FAILURES).forEach(f -> md.append("- ").append(failure(f)).append('\n'));
        more(md, failures.size() - MAX_FAILURES, "failure", "failures");
    }

    private static String failure(StoredFailure f) {
        String where = f.symbol() != null ? f.symbol() : f.file() != null ? f.file() + (f.line() == null ? "" : ":" + f.line()) : f.module();
        return code(where) + " (" + f.type().name().toLowerCase(Locale.ROOT) + "): " + text(firstLine(f.message()));
    }

    private static void changes(StringBuilder md, List<StoredStep> steps) {
        md.append("\n### What changed\n");
        List<StoredStep> committed = steps.stream().filter(s -> s.commitSha() != null).toList();
        if (committed.isEmpty()) {
            md.append("- No recipe changed any file.\n");
        }
        for (StoredStep step : committed) {
            md.append("- Recipe commit ").append(code(shortSha(step.commitSha()))).append(", ").append(code(recipeName(step.recipe())))
                    .append(": ").append(plural(step.files().size(), "file", "files"))
                    .append(" (+").append(step.insertions()).append(" −").append(step.deletions()).append(")\n");
        }
        for (StoredStep step : steps) {
            if (step.commitSha() != null) {
                continue;
            }
            md.append("- Recipe ").append(code(recipeName(step.recipe())));
            if (succeeded(step)) {
                md.append(": no changes\n");
            } else {
                md.append(" did not finish (").append(text(step.outcome().toLowerCase(Locale.ROOT).replace('_', ' ')))
                        .append(step.exitCode() == null ? "" : ", exit code " + step.exitCode()).append(")\n");
            }
        }
        md.append("- Agent commits: none\n");
        for (StoredStep step : committed) {
            md.append("\n<details><summary>Files in ").append(code(shortSha(step.commitSha()))).append("</summary>\n\n");
            md.append("| File | Change | + | − |\n|---|---|---|---|\n");
            step.files().stream().limit(MAX_FILES_PER_STEP).forEach(f -> md.append("| ").append(path(f)).append(" | ")
                    .append(f.changeType().toLowerCase(Locale.ROOT)).append(" | ").append(f.insertions()).append(" | ")
                    .append(f.deletions()).append(" |\n"));
            md.append('\n');
            more(md, step.files().size() - MAX_FILES_PER_STEP, "file", "files");
            md.append("</details>\n");
        }
    }

    private static boolean succeeded(StoredStep step) {
        return "EXITED".equals(step.outcome()) && Integer.valueOf(0).equals(step.exitCode());
    }

    private static String path(StoredChange f) {
        return f.oldPath().equals(f.path())
                ? code(f.path())
                : code(f.oldPath()) + " → " + code(f.path());
    }

    private static void guards(StringBuilder md, List<GuardFinding> findings) {
        md.append("\n### Review guards\n");
        if (findings.isEmpty()) {
            md.append("No findings. The guards check for protected files, new repositories or build plugins, secrets, "
                    + "and deleted, disabled or skipped tests.\n");
            return;
        }
        md.append("Deterministic checks on the final diff, run in code.\n\n| Severity | Rule | File | Finding |\n|---|---|---|---|\n");
        findings.stream().limit(MAX_FINDINGS).forEach(f -> md.append("| ").append(severity(f.severity())).append(" | ")
                .append(code(f.rule())).append(" | ").append(code(f.path())).append(" | ").append(text(f.detail())).append(" |\n"));
        more(md, findings.size() - MAX_FINDINGS, "finding", "findings");
    }

    private static String severity(Severity severity) {
        return switch (severity) {
            case BLOCK -> "Refused";
            case DRAFT -> "Draft only";
            case REVIEW -> "Review";
            case INFO -> "Info";
        };
    }

    private static void reviewByHand(StringBuilder md, @Nullable ScanReport scan) {
        md.append("\n### Review by hand\nBehavior changes the build cannot detect.\n\n");
        if (scan == null || scan.reviewByHand().isEmpty()) {
            md.append("- Nothing found in this project's code.\n");
            return;
        }
        for (ScanReport.Risk risk : scan.reviewByHand()) {
            md.append("- **").append(text(risk.title())).append("**: ").append(text(risk.detail()));
            if (!risk.evidence().isEmpty()) {
                md.append(" Seen in ").append(String.join(", ", risk.evidence().stream().map(PullRequestBody::code).toList())).append('.');
            }
            md.append('\n');
        }
    }

    private static void notVerified(StringBuilder md, @Nullable ScanReport scan, @Nullable BaselineComparison comparison) {
        md.append("\n### Not verified\n");
        List<String> items = new ArrayList<>();
        if (comparison == null) {
            items.add("The upgraded project was not built, so no test ran after the upgrade.");
        } else if (comparison.after().testsSkipped() > 0) {
            items.add(plural(comparison.after().testsSkipped(), "test was", "tests were") + " skipped in the sandbox.");
        }
        if (scan != null) {
            scan.notVerified().forEach(item -> items.add(text(item)));
        }
        if (items.isEmpty()) {
            md.append("- Nothing known.\n");
        }
        items.forEach(item -> md.append("- ").append(item).append('\n'));
    }

    private static void details(StringBuilder md, Input input) {
        md.append("\n### Run details\n");
        md.append("- Duration: ").append(duration(input.duration())).append('\n');
        md.append("- Repair iterations: 0\n");
        md.append("- Model usage: none\n");
        md.append("- Bootshift: ").append(text(input.bootshift())).append('\n');
        md.append("- Recipes: ").append(text(input.recipeVersions())).append('\n');
        md.append("\nBootshift never merges a pull request. Review it like any other change.\n");
    }

    private static void more(StringBuilder md, int hidden, String one, String many) {
        if (hidden > 0) {
            md.append("- …and ").append(plural(hidden, one, many)).append(" more\n");
        }
    }

    static String duration(Duration duration) {
        long seconds = Math.max(0, duration.toSeconds());
        if (seconds < 60) {
            return seconds + "s";
        }
        long minutes = seconds / 60;
        return minutes < 60 ? minutes + "m " + seconds % 60 + "s" : minutes / 60 + "h " + minutes % 60 + "m";
    }

    static String recipeName(String recipe) {
        int dot = recipe.lastIndexOf('.');
        return dot < 0 ? recipe : recipe.substring(dot + 1);
    }

    private static String shortSha(@Nullable String sha) {
        return sha == null ? "" : sha.substring(0, Math.min(7, sha.length()));
    }

    private static String firstLine(String message) {
        int end = message.indexOf('\n');
        String line = (end < 0 ? message : message.substring(0, end)).strip();
        return line.length() > 200 ? line.substring(0, 200) + "…" : line;
    }

    private static String plural(int count, String one, String many) {
        return count + " " + (count == 1 ? one : many);
    }

    /**
     * Repository text inside a code span: safe in a table cell and never a mention. A backtick
     * in the value gets a longer fence, and a pipe is escaped, which GitHub honors in tables.
     */
    static String code(String value) {
        String clean = value.replaceAll("[\\r\\n]+", " ").replace("|", "\\|");
        String fence = clean.contains("``") ? "```" : clean.contains("`") ? "``" : "`";
        String pad = clean.startsWith("`") || clean.endsWith("`") ? " " : "";
        return fence + pad + clean + pad + fence;
    }

    /** Repository text as plain Markdown: one line, no table breaks, no HTML, no mentions. */
    static String text(String value) {
        return value.replaceAll("[\\r\\n]+", " ")
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("|", "\\|")
                .replace("@", "&#64;");
    }
}

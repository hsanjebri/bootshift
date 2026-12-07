package dev.bootshift.build;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import dev.bootshift.build.BuildResultStore.StoredBuild;
import dev.bootshift.build.BuildResultStore.StoredFailure;

/**
 * Compares a build with the baseline by failure fingerprint (README section 6, stage 5). A test
 * that already failed at baseline does not count against the upgrade; any other failure does.
 *
 * @param newFailures  failures the baseline did not have
 * @param fixed        baseline failures that are gone
 * @param stillFailing failures present in both builds
 */
public record BaselineComparison(Verdict verdict, Counts baseline, Counts after, List<StoredFailure> newFailures,
                                 List<StoredFailure> fixed, List<StoredFailure> stillFailing) {

    public BaselineComparison {
        newFailures = List.copyOf(newFailures);
        fixed = List.copyOf(fixed);
        stillFailing = List.copyOf(stillFailing);
    }

    public enum Verdict {
        /** Compiles, and nothing fails that passed at baseline. */
        PASSES,
        /** Compiles, but some failures are new. */
        NEW_FAILURES,
        /** Compiler or dependency errors. */
        DOES_NOT_COMPILE,
        /** Timed out or cancelled. */
        DID_NOT_FINISH
    }

    public record Counts(int testsRun, int testsFailed, int testsSkipped) {

        static Counts of(StoredBuild build) {
            return new Counts(build.testsRun(), build.testsFailed(), build.testsSkipped());
        }
    }

    public boolean passes() {
        return verdict == Verdict.PASSES;
    }

    public static BaselineComparison compare(StoredBuild baseline, StoredBuild after) {
        Map<String, StoredFailure> before = byFingerprint(baseline.failures());
        Map<String, StoredFailure> now = byFingerprint(after.failures());

        List<StoredFailure> added = new ArrayList<>();
        List<StoredFailure> still = new ArrayList<>();
        now.forEach((fingerprint, failure) -> (before.containsKey(fingerprint) ? still : added).add(failure));
        List<StoredFailure> fixed = before.entrySet().stream()
                .filter(e -> !now.containsKey(e.getKey()))
                .map(Map.Entry::getValue)
                .toList();

        Verdict verdict;
        if (!"EXITED".equals(after.outcome())) {
            verdict = Verdict.DID_NOT_FINISH;
        } else if (now.values().stream().anyMatch(f -> f.type() == FailureType.COMPILE || f.type() == FailureType.DEPENDENCY)) {
            verdict = Verdict.DOES_NOT_COMPILE;
        } else if (!added.isEmpty()) {
            verdict = Verdict.NEW_FAILURES;
        } else {
            verdict = Verdict.PASSES;
        }
        return new BaselineComparison(verdict, Counts.of(baseline), Counts.of(after), added, fixed, still);
    }

    /** One line for the run log. */
    public String describe() {
        String tests = after.testsRun() + " tests run, " + after.testsFailed() + " failing (baseline: "
                + baseline.testsRun() + " run, " + baseline.testsFailed() + " failing)";
        return switch (verdict) {
            case PASSES -> "Verify passed: " + tests + ". Nothing fails that passed at baseline"
                    + (fixed.isEmpty() ? "" : "; " + fixed.size() + " baseline failure(s) now pass");
            case NEW_FAILURES -> "Verify found " + newFailures.size() + " new failure(s): " + tests;
            case DOES_NOT_COMPILE -> "Verify: the upgraded project does not compile ("
                    + newFailures.stream().filter(f -> f.type() == FailureType.COMPILE).count() + " compiler errors, "
                    + newFailures.stream().filter(f -> f.type() == FailureType.DEPENDENCY).count() + " dependency errors)";
            case DID_NOT_FINISH -> "Verify: the build did not finish";
        };
    }

    private static Map<String, StoredFailure> byFingerprint(List<StoredFailure> failures) {
        Map<String, StoredFailure> map = new LinkedHashMap<>();
        failures.forEach(f -> map.putIfAbsent(f.fingerprint(), f));
        return map;
    }
}

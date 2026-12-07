package dev.bootshift.build;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import dev.bootshift.build.BaselineComparison.Verdict;
import dev.bootshift.build.BuildResultStore.StoredBuild;
import dev.bootshift.build.BuildResultStore.StoredFailure;

/** README section 6: old failures do not count against the upgrade; new ones do. */
class BaselineComparisonTest {

    static final StoredFailure OLD_TEST = failure("a1", FailureType.TEST);
    static final StoredFailure FLAKY_FIXED = failure("b2", FailureType.TEST);
    static final StoredFailure NEW_TEST = failure("c3", FailureType.TEST);
    static final StoredFailure COMPILE = failure("d4", FailureType.COMPILE);

    @Test
    void passesWhenOnlyBaselineFailuresRemain() {
        BaselineComparison comparison = BaselineComparison.compare(
                build("EXITED", 10, 2, OLD_TEST, FLAKY_FIXED), build("EXITED", 10, 1, OLD_TEST));

        assertThat(comparison.verdict()).isEqualTo(Verdict.PASSES);
        assertThat(comparison.stillFailing()).containsExactly(OLD_TEST);
        assertThat(comparison.fixed()).containsExactly(FLAKY_FIXED);
        assertThat(comparison.newFailures()).isEmpty();
        assertThat(comparison.describe()).contains("Nothing fails that passed at baseline", "1 baseline failure(s) now pass");
    }

    @Test
    void reportsNewTestFailures() {
        BaselineComparison comparison = BaselineComparison.compare(
                build("EXITED", 10, 1, OLD_TEST), build("EXITED", 10, 2, OLD_TEST, NEW_TEST));

        assertThat(comparison.verdict()).isEqualTo(Verdict.NEW_FAILURES);
        assertThat(comparison.newFailures()).containsExactly(NEW_TEST);
        assertThat(comparison.after().testsFailed()).isEqualTo(2);
    }

    @Test
    void compileErrorsWinOverTestResults() {
        BaselineComparison comparison = BaselineComparison.compare(build("EXITED", 10, 0), build("EXITED", 0, 0, COMPILE, COMPILE));

        assertThat(comparison.verdict()).isEqualTo(Verdict.DOES_NOT_COMPILE);
        assertThat(comparison.newFailures()).containsExactly(COMPILE);
        assertThat(comparison.describe()).contains("1 compiler errors");
    }

    @Test
    void aBuildThatDidNotFinishNeverPasses() {
        assertThat(BaselineComparison.compare(build("EXITED", 10, 0), build("TIMED_OUT", 0, 0)).verdict())
                .isEqualTo(Verdict.DID_NOT_FINISH);
    }

    static StoredFailure failure(String fingerprint, FailureType type) {
        return new StoredFailure(fingerprint, type, ".", "Foo.java", 3, "x", "message " + fingerprint, false);
    }

    static StoredBuild build(String outcome, int run, int failed, StoredFailure... failures) {
        return new StoredBuild(UUID.randomUUID(), BuildKind.BASELINE, 0, outcome, 0, 17, run, failed, 0, 1000, false,
                Instant.now(), List.of(failures));
    }
}

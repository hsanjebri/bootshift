package dev.bootshift.pipeline;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import dev.bootshift.build.BuildKind;
import dev.bootshift.build.BuildReport;
import dev.bootshift.build.Failure;
import dev.bootshift.build.FailureType;
import dev.bootshift.build.Fingerprints;
import dev.bootshift.sandbox.Sandbox.Outcome;

class RealMigrationPipelineTest {

    @Test
    void failingTestsDoNotStopTheRun() {
        assertThat(RealMigrationPipeline.ineligibility(report(Outcome.EXITED, failure(FailureType.TEST), failure(FailureType.OTHER))))
                .isNull();
    }

    @Test
    void compilerAndDependencyErrorsMakeTheProjectIneligible() {
        assertThat(RealMigrationPipeline.ineligibility(report(Outcome.EXITED, failure(FailureType.COMPILE))))
                .isEqualTo("The baseline does not compile (1 compiler errors)");
        assertThat(RealMigrationPipeline.ineligibility(report(Outcome.EXITED, failure(FailureType.DEPENDENCY))))
                .contains("cannot resolve its dependencies");
        assertThat(RealMigrationPipeline.ineligibility(report(Outcome.TIMED_OUT))).contains("did not finish");
    }

    @Test
    void describesTheBaseline() {
        assertThat(RealMigrationPipeline.describe(report(Outcome.EXITED, failure(FailureType.TEST))))
                .isEqualTo("Baseline finished in 95s: 10 tests run, 1 failing, 0 skipped."
                        + " Existing failures are recorded and will not count against the upgrade");
    }

    @Test
    void summarizesAScanForTheEventLog() {
        var scan = dev.bootshift.scan.ProjectScanner.scan(Path.of("..", "fixtures", "simple-web"));

        assertThat(RealMigrationPipeline.scanSummary(scan))
                .containsEntry("eligible", true)
                .containsEntry("bootVersion", "3.5.16")
                .containsEntry("modules", 1)
                .containsEntry("reviewByHand", 2);
    }

    @Test
    void describesGuardFindings() {
        var block = new dev.bootshift.guard.GuardFinding("protected-path", dev.bootshift.guard.GuardFinding.Severity.BLOCK, "mvnw",
                "Changes a protected file");
        var info = new dev.bootshift.guard.GuardFinding("dependency-added", dev.bootshift.guard.GuardFinding.Severity.INFO, "pom.xml",
                "Adds a:b");

        assertThat(RealMigrationPipeline.describeGuards(List.of()))
                .isEqualTo("Guards: nothing to report in the final diff");
        assertThat(RealMigrationPipeline.describeGuards(List.of(block, info)))
                .isEqualTo("Guards: 1 refused, 0 draft-only, 0 to review, 1 listed. First refusal: Changes a protected file (mvnw)");
        assertThat(RealMigrationPipeline.guardSummary(List.of(block, info)))
                .containsEntry("block", 1L).containsEntry("info", 1L).containsEntry("draft", 0L);
    }

    @Test
    void summarizesTheOpenedPullRequestForTheEventLog() {
        var opened = new dev.bootshift.github.GitHubApp.OpenedPullRequest("https://github.com/o/r/pull/12", 12, true, false);
        var rendered = new dev.bootshift.report.PullRequestBody.Rendered("Upgrade", "Body", true, List.of("Not built."));

        assertThat(RealMigrationPipeline.pullRequestSummary(opened, rendered))
                .containsEntry("url", "https://github.com/o/r/pull/12")
                .containsEntry("number", 12)
                .containsEntry("draft", true)
                .containsEntry("updated", false);
    }

    private static BuildReport report(Outcome outcome, Failure... failures) {
        int failing = (int) List.of(failures).stream().filter(f -> f.type() == FailureType.TEST).count();
        return new BuildReport(BuildKind.BASELINE, 17, outcome, 0, Duration.ofSeconds(95), 10, failing, 0, List.of(failures),
                Path.of("baseline.log"), false);
    }

    private static Failure failure(FailureType type) {
        return new Failure(type, ".", "A.java", 1, null, "boom", Fingerprints.of(type, ".", "A.java", null, "boom"));
    }
}

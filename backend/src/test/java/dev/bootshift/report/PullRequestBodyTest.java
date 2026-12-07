package dev.bootshift.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import dev.bootshift.build.BaselineComparison;
import dev.bootshift.build.BuildKind;
import dev.bootshift.build.BuildResultStore.StoredBuild;
import dev.bootshift.build.BuildResultStore.StoredFailure;
import dev.bootshift.build.FailureType;
import dev.bootshift.guard.GuardFinding;
import dev.bootshift.guard.GuardFinding.Severity;
import dev.bootshift.recipe.RecipeStore.StoredChange;
import dev.bootshift.recipe.RecipeStore.StoredStep;
import dev.bootshift.scan.ScanReport;

/**
 * Snapshot tests: each case renders a body and compares it with {@code src/test/resources/report/*.md}.
 * Run with {@code -Dsnapshots.update=true} to rewrite the files after an intended change, then
 * review the diff like any other code.
 */
class PullRequestBodyTest {

    private static final Instant AT = Instant.parse("2026-12-01T10:00:00Z");
    private static final String BOOT_4_0 = "org.openrewrite.java.spring.boot4.UpgradeSpringBoot_4_0";
    private static final String BOOT_4_1 = "dev.bootshift.UpgradeSpringBoot_4_1";

    @Test
    void passingUpgradeOpensAReadyPullRequest() throws IOException {
        var failure = failure("a1", FailureType.TEST, "com.example.LegacyTest#flaky", "expected:<1> but was:<2>");
        var comparison = BaselineComparison.compare(build(BuildKind.BASELINE, 212, List.of(failure)),
                build(BuildKind.RECIPE, 212, List.of(failure)));
        var input = input(scan(), List.of(
                        step(BOOT_4_0, "4c1f9e2aa1", List.of(
                                change("pom.xml", "MODIFY", 3, 3),
                                change("src/main/resources/application.properties", "MODIFY", 2, 1),
                                new StoredChange("src/main/java/com/example/web/Api.java", "src/main/java/com/example/Api.java",
                                        "RENAME", 1, 1))),
                        step(BOOT_4_1, "9b2e7d4c00", List.of(change("pom.xml", "MODIFY", 1, 1)))),
                comparison, List.of(
                        new GuardFinding("test-changed", Severity.INFO, "src/test/java/com/example/ApiTest.java", "Changes a test."),
                        new GuardFinding("dependency-added", Severity.INFO, "pom.xml",
                                "Adds dependency org.springframework.boot:spring-boot-jackson2.")));

        var rendered = PullRequestBody.render(input);

        assertThat(rendered.title()).isEqualTo("Upgrade Spring Boot 3.5.16 to 4.1.2");
        assertThat(rendered.draft()).isFalse();
        assertThat(rendered.draftReasons()).isEmpty();
        assertSnapshot("passing", rendered.body());
    }

    @Test
    void newFailuresAndAGuardMakeADraft() throws IOException {
        var comparison = BaselineComparison.compare(build(BuildKind.BASELINE, 40, List.of()),
                build(BuildKind.RECIPE, 39, List.of(
                        failure("b1", FailureType.TEST, "com.example.OrderApiTest#rejectsMissingQuantity",
                                "Status expected:<200> but was:<400>\n\tat org.springframework..."))));
        var input = input(scan(), List.of(step(BOOT_4_0, "4c1f9e2aa1", List.of(change("pom.xml", "MODIFY", 3, 3))),
                        new StoredStep(UUID.randomUUID(), "BOOT_4_1", BOOT_4_1, "TIMED_OUT", null, 1_800_000, null, 0, 0,
                                List.of(), AT)),
                comparison, List.of(new GuardFinding("test-disabled", Severity.DRAFT, "src/test/java/com/example/OrderApiTest.java",
                        "Adds @Disabled to a test.")));

        var rendered = PullRequestBody.render(input);

        assertThat(rendered.draft()).isTrue();
        assertThat(rendered.draftReasons()).containsExactly(
                "1 test fails that passed before the upgrade.",
                "A review guard requires a draft; see Review guards.");
        assertSnapshot("new-failures", rendered.body());
    }

    @Test
    void unbuiltRunSaysWhatWasNotVerified() throws IOException {
        var input = new PullRequestBody.Input(null, "4.1.2", null, List.of(), null, List.of(), Duration.ofSeconds(42),
                "0.1.0", "rewrite-maven-plugin 6.46.1, rewrite-spring 6.37.1");

        var rendered = PullRequestBody.render(input);

        assertThat(rendered.title()).isEqualTo("Upgrade Spring Boot to 4.1.2");
        assertThat(rendered.draftReasons()).containsExactly("The upgraded project was not built.");
        assertSnapshot("not-built", rendered.body());
    }

    @Test
    void repositoryTextCannotBreakTablesOrMentionUsers() {
        var input = input(null, List.of(step(BOOT_4_0, "abc1234", List.of(change("src/a|b`c.txt", "ADD", 1, 0)))), null,
                List.of(new GuardFinding("secret", Severity.BLOCK, "x.yml", "Looks like a key | <script> @octocat\nnext")));

        String body = PullRequestBody.render(input).body();

        assertThat(body).contains("``src/a\\|b`c.txt``");
        assertThat(body).contains("Looks like a key \\| &lt;script&gt; &#64;octocat next");
        assertThat(body).doesNotContain("@octocat", "<script>");
    }

    @Test
    void longListsAreCappedAndTheBodyFitsGitHub() {
        List<StoredChange> files = IntStream.range(0, 5_000)
                .mapToObj(i -> change("src/main/java/com/example/generated/VeryLongGeneratedClassName" + i + ".java", "MODIFY", 1, 1))
                .toList();
        List<GuardFinding> findings = IntStream.range(0, 500)
                .mapToObj(i -> new GuardFinding("test-changed", Severity.INFO, "T" + i + ".java", "Changes a test."))
                .toList();

        String body = PullRequestBody.render(input(null, List.of(step(BOOT_4_0, "abc1234", files)), null, findings)).body();

        assertThat(body.length()).isLessThanOrEqualTo(PullRequestBody.MAX_LENGTH);
        assertThat(body).contains("…and 4950 files more", "…and 400 findings more");
    }

    @Test
    void formatsDurations() {
        assertThat(PullRequestBody.duration(Duration.ofSeconds(9))).isEqualTo("9s");
        assertThat(PullRequestBody.duration(Duration.ofSeconds(754))).isEqualTo("12m 34s");
        assertThat(PullRequestBody.duration(Duration.ofMinutes(125))).isEqualTo("2h 5m");
    }

    private static PullRequestBody.Input input(@Nullable ScanReport scan, List<StoredStep> steps,
                                               @Nullable BaselineComparison comparison, List<GuardFinding> findings) {
        return new PullRequestBody.Input("3.5.16", "4.1.2", scan, steps, comparison, findings, Duration.ofSeconds(754),
                "0.1.0", "rewrite-maven-plugin 6.46.1, rewrite-spring 6.37.1");
    }

    private static ScanReport scan() {
        return new ScanReport(true, null, false, "3.5.16", 17, List.of("."), List.of("spring-boot-starter-web"), true,
                ScanReport.Difficulty.MEDIUM,
                List.of(new ScanReport.Risk("jackson-dates", "Jackson 3 writes dates as ISO strings",
                        "Clients that parse timestamps may break.", List.of("src/main/java/com/example/Order.java"))),
                List.of("Tests that use Testcontainers do not run in the sandbox."));
    }

    private static StoredStep step(String recipe, String sha, List<StoredChange> files) {
        int insertions = files.stream().mapToInt(StoredChange::insertions).sum();
        int deletions = files.stream().mapToInt(StoredChange::deletions).sum();
        return new StoredStep(UUID.randomUUID(), recipe.endsWith("4_0") ? "BOOT_4_0" : "BOOT_4_1", recipe, "EXITED", 0,
                60_000, sha, insertions, deletions, files, AT);
    }

    private static StoredChange change(String path, String type, int insertions, int deletions) {
        return new StoredChange(path, path, type, insertions, deletions);
    }

    private static StoredFailure failure(String fingerprint, FailureType type, String symbol, String message) {
        return new StoredFailure(fingerprint, type, ".", null, null, symbol, message, false);
    }

    private static StoredBuild build(BuildKind kind, int testsRun, List<StoredFailure> failures) {
        int failed = (int) failures.stream().filter(f -> f.type() == FailureType.TEST).count();
        return new StoredBuild(UUID.randomUUID(), kind, 0, "EXITED", failed == 0 ? 0 : 1, 17, testsRun, failed, 0, 90_000,
                false, AT, failures);
    }

    private static void assertSnapshot(String name, String actual) throws IOException {
        Path source = Path.of("src/test/resources/report", name + ".md");
        if (Boolean.getBoolean("snapshots.update")) {
            Files.createDirectories(source.getParent());
            Files.writeString(source, actual, StandardCharsets.UTF_8);
            return;
        }
        try (InputStream in = PullRequestBodyTest.class.getResourceAsStream("/report/" + name + ".md")) {
            assertThat(in).as("snapshot %s; run with -Dsnapshots.update=true to create it", source).isNotNull();
            String expected = new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
            assertThat(actual).as("snapshot %s", source).isEqualTo(expected);
        }
    }
}

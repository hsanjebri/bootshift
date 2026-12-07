package dev.bootshift.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.client.RestTestClient;

import dev.bootshift.TestDatabase;
import dev.bootshift.build.BuildKind;
import dev.bootshift.build.BuildReport;
import dev.bootshift.build.BuildResultStore;
import dev.bootshift.build.Failure;
import dev.bootshift.build.FailureType;
import dev.bootshift.build.Fingerprints;
import dev.bootshift.git.WorkingCopy;
import dev.bootshift.guard.GuardFinding;
import dev.bootshift.guard.GuardStore;
import dev.bootshift.recipe.RecipeEngine;
import dev.bootshift.recipe.RecipeStore;
import dev.bootshift.run.Run;
import dev.bootshift.sandbox.Sandbox.Outcome;
import dev.bootshift.scan.ProjectScanner;
import dev.bootshift.scan.ScanStore;
import dev.bootshift.workspace.Workspaces;
import tools.jackson.databind.JsonNode;

@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "bootshift.runs.worker-enabled=false")
@AutoConfigureRestTestClient
@Import(TestDatabase.class)
@ActiveProfiles("test")
@DirtiesContext
class RunReportApiTest {

    @Autowired
    private RestTestClient client;

    @Autowired
    private BuildResultStore builds;

    @Autowired
    private ScanStore scans;

    @Autowired
    private RecipeStore recipes;

    @Autowired
    private Workspaces workspaces;

    @Autowired
    private GuardStore guards;

    @Test
    void reportsScanRecipeStepsAndComparison() throws Exception {
        Run run = newRun();
        scans.save(run.id(), ProjectScanner.scan(Path.of("..", "fixtures", "simple-web")));
        recipes.save(run.id(), new RecipeEngine.Result(RecipeEngine.Step.BOOT_4_0, Outcome.EXITED, 0, Duration.ofSeconds(60),
                Path.of("/logs/r.log"), false), Optional.of(new WorkingCopy.Commit("abc1234",
                List.of(new WorkingCopy.FileChange("pom.xml", "pom.xml", "MODIFY", 1, 1)))));
        UUID baseline = builds.save(run.id(), 0, build(BuildKind.BASELINE));
        Failure added = new Failure(FailureType.TEST, ".", "a.BTest", null, "works", "boom",
                Fingerprints.of(FailureType.TEST, ".", "a.BTest", "works", "boom"));
        UUID after = builds.save(run.id(), 0, build(BuildKind.RECIPE, added));
        builds.markNew(after, baseline);
        guards.replace(run.id(), List.of(
                new GuardFinding("dependency-added", GuardFinding.Severity.INFO, "pom.xml", "Adds a:b"),
                new GuardFinding("test-disabled", GuardFinding.Severity.DRAFT, "src/test/java/ATest.java", "Adds @Disabled or @Ignore")));
        Path diff = workspaces.file(run.id(), Workspaces.RECIPE_DIFF);
        Files.createDirectories(diff.getParent());
        Files.writeString(diff, "diff --git a/pom.xml b/pom.xml\n");

        JsonNode report = client.get().uri("/api/v1/runs/{id}/report", run.id()).exchange()
                .expectStatus().isOk().expectBody(JsonNode.class).returnResult().getResponseBody();

        assertThat(report).isNotNull();
        assertThat(report.get("scan").get("bootVersion").asString()).isEqualTo("3.5.16");
        assertThat(report.get("recipeSteps").get(0).get("commitSha").asString()).isEqualTo("abc1234");
        assertThat(report.get("recipeSteps").get(0).has("logPath")).as("server paths are not exposed").isFalse();
        assertThat(report.get("comparison").get("verdict").asString()).isEqualTo("NEW_FAILURES");
        assertThat(report.get("comparison").get("newFailures").get(0).get("isNew").asBoolean()).isTrue();
        assertThat(report.get("diffAvailable").asBoolean()).isTrue();
        assertThat(report.get("guardFindings")).hasSize(2);
        assertThat(report.get("guardFindings").get(0).get("severity").asString()).as("most severe first").isEqualTo("DRAFT");
        assertThat(report.get("guardFindings").get(0).get("rule").asString()).isEqualTo("test-disabled");

        String body = client.get().uri("/api/v1/runs/{id}/diff", run.id()).exchange()
                .expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();
        assertThat(body).startsWith("diff --git");
    }

    @Test
    void anEarlyRunHasAnEmptyReportAndNoDiff() {
        Run run = newRun();

        JsonNode report = client.get().uri("/api/v1/runs/{id}/report", run.id()).exchange()
                .expectStatus().isOk().expectBody(JsonNode.class).returnResult().getResponseBody();

        assertThat(report).isNotNull();
        assertThat(report.get("scan").isNull()).isTrue();
        assertThat(report.get("recipeSteps")).isEmpty();
        assertThat(report.get("guardFindings")).isEmpty();
        assertThat(report.get("diffAvailable").asBoolean()).isFalse();
        client.get().uri("/api/v1/runs/{id}/diff", run.id()).exchange().expectStatus().isNotFound();
    }

    @Test
    void unknownRunIs404() {
        client.get().uri("/api/v1/runs/{id}/report", UUID.randomUUID()).exchange().expectStatus().isNotFound();
    }

    private Run newRun() {
        Run run = client.post().uri("/api/v1/runs").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("repository", "hsanjebri/report")).exchange()
                .expectStatus().isAccepted().expectBody(Run.class).returnResult().getResponseBody();
        assertThat(run).isNotNull();
        return run;
    }

    private static BuildReport build(BuildKind kind, Failure... failures) {
        return new BuildReport(kind, 17, Outcome.EXITED, failures.length == 0 ? 0 : 1, Duration.ofSeconds(30), 5,
                failures.length, 0, List.of(failures), Path.of("/logs/b.log"), false);
    }
}

package dev.bootshift.recipe;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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
import dev.bootshift.git.WorkingCopy;
import dev.bootshift.run.Run;
import dev.bootshift.sandbox.Sandbox;
import dev.bootshift.scan.ProjectScanner;
import dev.bootshift.scan.ScanReport;
import dev.bootshift.scan.ScanStore;

/** V4 schema: scan results, recipe steps and their changed files survive a round trip. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "bootshift.runs.worker-enabled=false")
@AutoConfigureRestTestClient
@Import(TestDatabase.class)
@ActiveProfiles("test")
@DirtiesContext
class RecipeStoreTest {

    @Autowired
    private RestTestClient client;

    @Autowired
    private RecipeStore recipes;

    @Autowired
    private ScanStore scans;

    @Test
    void storesStepsWithTheFilesTheirCommitChanged() {
        Run run = newRun("hsanjebri/recipes");
        var ok = new RecipeEngine.Result(RecipeEngine.Step.BOOT_4_0, Sandbox.Outcome.EXITED, 0, Duration.ofSeconds(80),
                Path.of("/logs/recipe.log"), false);
        var commit = new WorkingCopy.Commit("abc1234def", List.of(
                new WorkingCopy.FileChange("pom.xml", "pom.xml", "MODIFY", 3, 2),
                new WorkingCopy.FileChange("src/New.java", "src/New.java", "ADD", 10, 0)));
        recipes.save(run.id(), ok, Optional.of(commit));
        var unchanged = new RecipeEngine.Result(RecipeEngine.Step.BOOT_4_1, Sandbox.Outcome.EXITED, 0, Duration.ofSeconds(20),
                Path.of("/logs/recipe2.log"), false);
        recipes.save(run.id(), unchanged, Optional.empty());

        List<RecipeStore.StoredStep> steps = recipes.list(run.id());

        assertThat(steps).extracting(RecipeStore.StoredStep::step).containsExactly("BOOT_4_0", "BOOT_4_1");
        RecipeStore.StoredStep first = steps.getFirst();
        assertThat(first.commitSha()).isEqualTo("abc1234def");
        assertThat(first.insertions()).isEqualTo(13);
        assertThat(first.deletions()).isEqualTo(2);
        assertThat(first.files()).extracting(RecipeStore.StoredChange::path).containsExactly("pom.xml", "src/New.java");
        assertThat(steps.get(1).commitSha()).isNull();
        assertThat(steps.get(1).files()).isEmpty();
    }

    @Test
    void storesTheScan() {
        Run run = newRun("hsanjebri/scans");
        ScanReport scan = ProjectScanner.scan(Path.of("..", "fixtures", "simple-web"));

        scans.save(run.id(), scan);

        assertThat(scans.find(run.id())).contains(scan);
    }

    private Run newRun(String repository) {
        Run run = client.post().uri("/api/v1/runs").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("repository", repository)).exchange()
                .expectStatus().isAccepted().expectBody(Run.class).returnResult().getResponseBody();
        assertThat(run).isNotNull();
        return run;
    }
}

package dev.bootshift.pipeline;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.stream.Stream;

import com.github.dockerjava.api.DockerClient;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.util.unit.DataSize;

import dev.bootshift.build.BaselineComparison;
import dev.bootshift.build.BuildKind;
import dev.bootshift.build.BuildReport;
import dev.bootshift.build.BuildResultStore.StoredBuild;
import dev.bootshift.build.BuildResultStore.StoredFailure;
import dev.bootshift.build.FailureType;
import dev.bootshift.build.MavenBuild;
import dev.bootshift.git.GitClone;
import dev.bootshift.git.WorkingCopy;
import dev.bootshift.recipe.RecipeEngine;
import dev.bootshift.recipe.RecipeProperties;
import dev.bootshift.sandbox.DockerSandbox;
import dev.bootshift.sandbox.SandboxProperties;
import dev.bootshift.sandbox.SandboxTestSupport;
import dev.bootshift.scan.ProjectScanner;
import dev.bootshift.scan.ScanReport;

/**
 * Phase 3's "done when": the {@code simple-web} fixture goes from clone through baseline, scan,
 * both recipe steps and verify to a correct comparison, with no AI. Real Maven and OpenRewrite in
 * the sandbox, through the dependency proxy; slow:
 *
 * <pre>
 * docker compose -f deploy/compose.dev.yaml up -d reposilite
 * docker build -t bootshift-sandbox:dev sandbox
 * BOOTSHIFT_E2E=true ./mvnw test -Dtest=RecipeEndToEndTest
 * </pre>
 *
 * Phase 0 found that the recipes leave exactly one failure in this fixture: Jackson 3 rejects a
 * request body without a primitive field (docs/phase-0.md).
 */
@Tag("e2e")
@EnabledIfEnvironmentVariable(named = "BOOTSHIFT_E2E", matches = "true")
class RecipeEndToEndTest {

    static final String IMAGE = "bootshift-sandbox:dev";
    static final UUID RUN = UUID.randomUUID();

    static DockerClient docker;
    static DockerSandbox sandbox;
    static MavenBuild maven;
    static RecipeEngine recipes;

    @TempDir
    static Path tmp;

    @BeforeAll
    static void setUp() {
        docker = SandboxTestSupport.dockerOrSkip(IMAGE);
        SandboxProperties properties = new SandboxProperties(IMAGE, "bootshift-sandbox", "http://reposilite:8080/releases",
                DataSize.ofGigabytes(3), 2, 512, DataSize.ofMegabytes(768), Duration.ofMinutes(30), DataSize.ofMegabytes(50), null);
        sandbox = new DockerSandbox(docker, properties);
        maven = new MavenBuild(sandbox, properties);
        recipes = new RecipeEngine(sandbox, new RecipeProperties("6.46.1", "6.37.1", Duration.ofMinutes(30)));
    }

    @AfterAll
    static void tearDown() throws IOException {
        if (sandbox != null) {
            sandbox.release(RUN);
        }
        if (docker != null) {
            docker.close();
        }
    }

    @Test
    void upgradesSimpleWebAndFindsTheOneBehaviorChange() throws Exception {
        Path origin = fixtureRepository(tmp.resolve("origin"));
        Path repo = tmp.resolve("work");
        String base = new GitClone(Duration.ofMinutes(1)).clone(origin.toUri(), null, null, repo).sourceSha();

        BuildReport baseline = maven.verify(RUN, BuildKind.BASELINE, repo, 17, tmp.resolve("logs/baseline.log"), l -> { }, () -> false);
        assertThat(baseline.compiles()).isTrue();
        assertThat(baseline.testsFailed()).isZero();

        ScanReport scan = ProjectScanner.scan(repo);
        assertThat(scan.eligible()).isTrue();
        assertThat(scan.reviewByHand()).extracting(ScanReport.Risk::id).contains("jackson3-null-for-primitives");

        for (RecipeEngine.Step step : RecipeEngine.Step.values()) {
            RecipeEngine.Result result = recipes.apply(RUN, step, repo, 17, tmp.resolve("logs/" + step + ".log"), l -> { },
                    () -> false);
            assertThat(result.succeeded()).as(step + " (log: " + result.logFile() + ")").isTrue();
            WorkingCopy.commitAll(repo, step.commitMessage());
        }
        assertThat(Files.readString(repo.resolve("pom.xml"))).contains("<version>4.1.2</version>");
        assertThat(repo.resolve(".bootshift")).doesNotExist();
        String diff = WorkingCopy.diff(repo, base, "HEAD", 5_000_000);
        assertThat(diff).contains("-        <version>3.5.16</version>", "+        <version>4.1.2</version>")
                .doesNotContain("target/");

        BuildReport after = maven.verify(RUN, BuildKind.RECIPE, repo, 17, tmp.resolve("logs/verify.log"), l -> { }, () -> false);
        BaselineComparison comparison = BaselineComparison.compare(stored(baseline), stored(after));

        assertThat(comparison.verdict()).isEqualTo(BaselineComparison.Verdict.NEW_FAILURES);
        assertThat(comparison.after().testsRun()).isEqualTo(baseline.testsRun());
        assertThat(comparison.newFailures()).singleElement().satisfies(f -> assertThat(f.type()).isEqualTo(FailureType.TEST));
    }

    private static StoredBuild stored(BuildReport report) {
        return new StoredBuild(UUID.randomUUID(), report.kind(), 0, report.outcome().name(), report.exitCode(), report.jdk(),
                report.testsRun(), report.testsFailed(), report.testsSkipped(), report.duration().toMillis(), false, Instant.now(),
                report.failures().stream().map(f -> new StoredFailure(f.fingerprint(), f.type(), f.module(), f.file(), f.line(),
                        f.symbol(), f.message(), false)).toList());
    }

    private static Path fixtureRepository(Path target) throws Exception {
        Path source = Path.of("../fixtures/simple-web").toAbsolutePath().normalize();
        try (Stream<Path> files = Files.walk(source)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                Path dest = target.resolve(source.relativize(file).toString());
                if (Files.isDirectory(file)) {
                    Files.createDirectories(dest);
                } else if (!file.toString().contains("target")) {
                    Files.copy(file, dest);
                }
            }
        }
        try (Git git = Git.init().setDirectory(target.toFile()).setInitialBranch("main").call()) {
            git.getRepository().getConfig().setBoolean("core", null, "autocrlf", false);
            git.getRepository().getConfig().save();
            git.add().addFilepattern(".").call();
            git.commit().setMessage("fixture").setAuthor("t", "t@example.com").setSign(false).call();
        }
        return target;
    }
}

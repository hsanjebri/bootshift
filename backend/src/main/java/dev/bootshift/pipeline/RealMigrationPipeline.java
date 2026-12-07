package dev.bootshift.pipeline;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Optional;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import dev.bootshift.build.BaselineComparison;
import dev.bootshift.build.BuildKind;
import dev.bootshift.build.BuildReport;
import dev.bootshift.build.BuildResultStore;
import dev.bootshift.build.FailureType;
import dev.bootshift.build.JavaVersions;
import dev.bootshift.build.MavenBuild;
import dev.bootshift.git.GitClone;
import dev.bootshift.git.GitPush;
import dev.bootshift.git.WorkingCopy;
import dev.bootshift.guard.GuardFinding;
import dev.bootshift.guard.GuardStore;
import dev.bootshift.guard.ReviewGuards;
import dev.bootshift.github.GitHubApp;
import dev.bootshift.recipe.RecipeEngine;
import dev.bootshift.recipe.RecipeProperties;
import dev.bootshift.recipe.RecipeStore;
import dev.bootshift.report.PullRequestBody;
import dev.bootshift.repo.AllowlistPolicy;
import dev.bootshift.repo.RepositoryName;
import dev.bootshift.repo.RepositoryService;
import dev.bootshift.run.MigrationPipeline;
import dev.bootshift.run.RunContext;
import dev.bootshift.run.RunEvent;
import dev.bootshift.run.RunState;
import dev.bootshift.sandbox.Sandbox;
import dev.bootshift.scan.ProjectScanner;
import dev.bootshift.scan.ScanReport;
import dev.bootshift.scan.ScanStore;
import dev.bootshift.sandbox.Sandbox.Outcome;
import dev.bootshift.workspace.Workspaces;

/**
 * The migration pipeline for real: clone, baseline, scan, recipes, verify, review guards, then push
 * the Bootshift branch and open a pull request (README section 6). Repair is still simulated and
 * says so in every log line, until Phase 4. Bootshift never merges the pull request.
 */
@Component
@ConditionalOnProperty(name = "bootshift.pipeline.mode", havingValue = "real", matchIfMissing = true)
class RealMigrationPipeline implements MigrationPipeline {

    static final String SIMULATED = "[simulated] ";
    /** The Spring Boot version {@code recipe/bootshift-boot-4-1.yml} pins. */
    static final String TARGET_VERSION = "4.1.2";
    static final int MAX_DIFF_BYTES = 5 * 1024 * 1024;

    private final GitClone git;
    private final GitHubApp github;
    private final MavenBuild maven;
    private final BuildResultStore builds;
    private final Sandbox sandbox;
    private final Workspaces workspaces;
    private final RecipeEngine recipes;
    private final RecipeStore recipeSteps;
    private final RecipeProperties recipeProperties;
    private final ScanStore scans;
    private final GuardStore guards;
    private final GitPush push;
    private final RepositoryService repositories;
    private final AllowlistPolicy allowlist;
    private final Clock clock;
    private final Duration simulatedStepDelay;

    RealMigrationPipeline(GitClone git, GitHubApp github, MavenBuild maven, BuildResultStore builds, Sandbox sandbox,
                          Workspaces workspaces, RecipeEngine recipes, RecipeStore recipeSteps, RecipeProperties recipeProperties,
                          ScanStore scans, GuardStore guards, GitPush push, RepositoryService repositories,
                          AllowlistPolicy allowlist, dev.bootshift.run.RunProperties runProperties) {
        this.git = git;
        this.github = github;
        this.maven = maven;
        this.builds = builds;
        this.sandbox = sandbox;
        this.workspaces = workspaces;
        this.recipes = recipes;
        this.recipeSteps = recipeSteps;
        this.recipeProperties = recipeProperties;
        this.scans = scans;
        this.guards = guards;
        this.push = push;
        this.repositories = repositories;
        this.allowlist = allowlist;
        this.clock = Clock.systemUTC();
        this.simulatedStepDelay = runProperties.pipeline().fakeStepDelay();
    }

    @Override
    public void execute(RunContext run) throws InterruptedException {
        UUID id = run.runId();
        Instant started = clock.instant();
        try {
            Path repository = workspaces.repository(id);
            GitClone.Cloned cloned = clone(run, repository);
            run.advance(RunState.BASELINE);
            Baseline baseline = baseline(run, repository);
            if (baseline == null) {
                return;
            }
            run.advance(RunState.SCANNING);
            if (!scan(run, repository)) {
                return;
            }
            run.advance(RunState.RECIPE);
            if (!applyRecipes(run, repository, baseline.jdk(), cloned.sourceSha())) {
                return;
            }
            run.advance(RunState.VERIFY);
            BaselineComparison comparison = verify(run, repository, baseline);
            List<GuardFinding> findings = guard(run, repository, cloned.sourceSha());
            finish(run, repository, cloned, comparison, findings, started);
        } finally {
            workspaces.delete(id);
            sandbox.release(id);
        }
    }

    /** The stored baseline build and the JDK it ran with. */
    record Baseline(UUID buildId, int jdk) {
    }

    private GitClone.Cloned clone(RunContext run, Path repository) {
        RepositoryName name = RepositoryName.parse(run.repository());
        String token = null;
        if (github.configured()) {
            run.log("Requesting a read-only token for " + name + " (expires within an hour)");
            token = github.cloneToken(name.owner(), name.name());
        } else {
            run.log("No GitHub App configured; cloning " + name + " as a public repository");
        }
        URI remote = URI.create("https://github.com/" + name.owner() + "/" + name.name() + ".git");
        GitClone.Cloned cloned = git.clone(remote, run.branch(), token, repository);
        run.recordDetails(cloned.sourceSha(), null);
        run.log("Cloned " + cloned.baseBranch() + " at " + cloned.sourceSha().substring(0, 7)
                + " and created " + GitClone.WORK_BRANCH + "; no credentials left in the working copy");
        return cloned;
    }

    /** Returns null if the run stopped because the baseline does not build. */
    private @Nullable Baseline baseline(RunContext run, Path repository) throws InterruptedException {
        JavaVersions.Selection java;
        try {
            java = JavaVersions.select(repository);
        } catch (JavaVersions.UnsupportedJava e) {
            run.stop(RunState.NOT_ELIGIBLE, e.getMessage());
            return null;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        run.recordDetails(null, java.jdk());
        run.log(java.declared().isPresent()
                ? "Project targets Java " + java.declared().getAsInt() + "; building with JDK " + java.jdk()
                : "No Java version declared; building with JDK " + java.jdk());
        run.log("Baseline: mvn verify on the untouched project, in the sandbox");

        BuildReport report = maven.verify(run.runId(), BuildKind.BASELINE, repository, java.jdk(),
                workspaces.log(run.runId(), "baseline"), run::log, run::isCancelRequested);
        if (report.outcome() == Outcome.CANCELLED) {
            run.checkCancelled();
        }
        UUID buildId = builds.save(run.runId(), 0, report);
        run.event(RunEvent.BUILD_FINISHED, summary(buildId, report));
        run.log(describe(report));

        String reason = ineligibility(report);
        if (reason != null) {
            run.stop(RunState.NOT_ELIGIBLE, reason);
            return null;
        }
        return new Baseline(buildId, java.jdk());
    }

    /** Returns false if the run stopped because the project is not eligible. */
    private boolean scan(RunContext run, Path repository) {
        ScanReport scan = ProjectScanner.scan(repository);
        scans.save(run.runId(), scan);
        run.event(RunEvent.SCAN_FINISHED, scanSummary(scan));
        if (!scan.eligible()) {
            run.stop(RunState.NOT_ELIGIBLE, scan.reason());
            return false;
        }
        run.recordVersions(scan.bootVersion(), TARGET_VERSION, recipeProperties.describe());
        run.log("Scan: Spring Boot " + scan.bootVersion() + (scan.experimental() ? " (experimental: below 3.5)" : "")
                + ", " + scan.modules().size() + " module(s), " + scan.starters().size() + " starter(s), difficulty "
                + scan.difficulty().name().toLowerCase()
                + (scan.reviewByHand().isEmpty() ? "" : ". " + scan.reviewByHand().size() + " change(s) to review by hand")
                + (scan.dockerTests() ? ". Docker-based tests cannot pass in the sandbox" : ""));
        return true;
    }

    /** Returns false if a recipe step failed and the run stopped. */
    private boolean applyRecipes(RunContext run, Path repository, int jdk, String sourceSha) throws InterruptedException {
        for (RecipeEngine.Step step : RecipeEngine.Step.values()) {
            run.log("Recipe: " + step.recipe() + " (" + recipeProperties.describe() + ")");
            RecipeEngine.Result result = recipes.apply(run.runId(), step, repository, jdk,
                    workspaces.log(run.runId(), "recipe-" + step.name().toLowerCase()), run::log, run::isCancelRequested);
            if (result.outcome() == Outcome.CANCELLED) {
                run.checkCancelled();
            }
            Optional<WorkingCopy.Commit> commit = result.succeeded()
                    ? WorkingCopy.commitAll(repository, step.commitMessage())
                    : Optional.empty();
            recipeSteps.save(run.runId(), result, commit);
            run.event(RunEvent.RECIPE_STEP_FINISHED, stepSummary(result, commit));
            if (!result.succeeded()) {
                run.stop(RunState.FAILED, step.recipe() + " failed"
                        + (result.outcome() == Outcome.TIMED_OUT ? " (timed out)" : " with exit code " + result.exitCode())
                        + "; see its log");
                return false;
            }
            run.log(commit.map(c -> "Committed " + c.files().size() + " changed file(s) (+" + c.insertions() + " -"
                    + c.deletions() + ") as " + c.sha().substring(0, 7)).orElse("The recipe changed nothing"));
        }
        saveDiff(run, repository, sourceSha);
        return true;
    }

    private void saveDiff(RunContext run, Path repository, String sourceSha) {
        Path file = workspaces.file(run.runId(), Workspaces.RECIPE_DIFF);
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, WorkingCopy.diff(repository, sourceSha, "HEAD", MAX_DIFF_BYTES));
        } catch (IOException e) {
            throw new UncheckedIOException("Could not save the recipe diff", e);
        }
    }

    private BaselineComparison verify(RunContext run, Path repository, Baseline baseline) throws InterruptedException {
        run.log("Verify: mvn verify on the upgraded project, in the sandbox");
        BuildReport report = maven.verify(run.runId(), BuildKind.RECIPE, repository, baseline.jdk(),
                workspaces.log(run.runId(), "verify-recipe"), run::log, run::isCancelRequested);
        if (report.outcome() == Outcome.CANCELLED) {
            run.checkCancelled();
        }
        UUID buildId = builds.save(run.runId(), 0, report);
        builds.markNew(buildId, baseline.buildId());
        run.event(RunEvent.BUILD_FINISHED, summary(buildId, report));
        BaselineComparison comparison = BaselineComparison.compare(
                builds.find(run.runId(), baseline.buildId()).orElseThrow(),
                builds.find(run.runId(), buildId).orElseThrow());
        run.event(RunEvent.COMPARISON_FINISHED, comparisonSummary(comparison));
        run.log(comparison.describe());
        return comparison;
    }

    /** README section 6: a baseline that does not compile stops the run. Failing tests are allowed. */
    static @Nullable String ineligibility(BuildReport report) {
        return switch (report.outcome()) {
            case TIMED_OUT -> "The baseline build did not finish within " + report.duration().toMinutes() + " minutes";
            case CANCELLED -> "The baseline build was cancelled";
            case EXITED -> {
                if (report.count(FailureType.DEPENDENCY) > 0) {
                    yield "The baseline cannot resolve its dependencies through the proxy";
                }
                if (report.count(FailureType.COMPILE) > 0) {
                    yield "The baseline does not compile (" + report.count(FailureType.COMPILE) + " compiler errors)";
                }
                yield null;
            }
        };
    }

    static String describe(BuildReport report) {
        String tests = report.testsRun() + " tests run, " + report.testsFailed() + " failing, " + report.testsSkipped() + " skipped";
        long other = report.count(FailureType.OTHER);
        return "Baseline finished in " + report.duration().toSeconds() + "s: " + tests
                + (report.testsFailed() > 0 ? ". Existing failures are recorded and will not count against the upgrade" : "")
                + (other > 0 ? ". " + other + " other build problem(s) recorded" : "");
    }

    static Map<String, Object> summary(UUID buildId, BuildReport report) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("buildId", buildId.toString());
        payload.put("kind", report.kind().name());
        payload.put("outcome", report.outcome().name());
        payload.put("exitCode", report.exitCode());
        payload.put("jdk", report.jdk());
        payload.put("testsRun", report.testsRun());
        payload.put("testsFailed", report.testsFailed());
        payload.put("testsSkipped", report.testsSkipped());
        payload.put("durationMs", report.duration().toMillis());
        payload.put("compileErrors", report.count(FailureType.COMPILE));
        payload.put("failures", report.failures().size());
        payload.put("logTruncated", report.logTruncated());
        return payload;
    }

    /** Runs the review guards on everything the run changed and stores what they found. */
    private List<GuardFinding> guard(RunContext run, Path repository, String sourceSha) {
        List<GuardFinding> findings = ReviewGuards.inspect(
                WorkingCopy.contents(repository, sourceSha, "HEAD", ReviewGuards.MAX_FILE_BYTES));
        guards.replace(run.runId(), findings);
        run.event(RunEvent.GUARDS_FINISHED, guardSummary(findings));
        run.log(describeGuards(findings));
        return findings;
    }

    static Map<String, Object> guardSummary(List<GuardFinding> findings) {
        Map<String, Object> payload = new LinkedHashMap<>();
        for (GuardFinding.Severity severity : GuardFinding.Severity.values()) {
            payload.put(severity.name().toLowerCase(java.util.Locale.ROOT), findings.stream().filter(f -> f.severity() == severity).count());
        }
        return payload;
    }

    static String describeGuards(List<GuardFinding> findings) {
        if (findings.isEmpty()) {
            return "Guards: nothing to report in the final diff";
        }
        Map<String, Object> counts = guardSummary(findings);
        return "Guards: " + counts.get("block") + " refused, " + counts.get("draft") + " draft-only, " + counts.get("review")
                + " to review, " + counts.get("info") + " listed"
                + findings.stream().filter(f -> f.severity() == GuardFinding.Severity.BLOCK).findFirst()
                        .map(f -> ". First refusal: " + f.detail() + " (" + f.path() + ")").orElse("");
    }

    static Map<String, Object> scanSummary(ScanReport scan) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("eligible", scan.eligible());
        payload.put("reason", scan.reason());
        payload.put("bootVersion", scan.bootVersion());
        payload.put("modules", scan.modules().size());
        payload.put("difficulty", scan.difficulty().name());
        payload.put("reviewByHand", scan.reviewByHand().size());
        return payload;
    }

    static Map<String, Object> stepSummary(RecipeEngine.Result result, Optional<WorkingCopy.Commit> commit) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("step", result.step().name());
        payload.put("recipe", result.step().recipe());
        payload.put("outcome", result.outcome().name());
        payload.put("exitCode", result.exitCode());
        payload.put("durationMs", result.duration().toMillis());
        payload.put("commitSha", commit.map(WorkingCopy.Commit::sha).orElse(null));
        payload.put("files", commit.map(c -> c.files().size()).orElse(0));
        payload.put("insertions", commit.map(WorkingCopy.Commit::insertions).orElse(0));
        payload.put("deletions", commit.map(WorkingCopy.Commit::deletions).orElse(0));
        return payload;
    }

    static Map<String, Object> comparisonSummary(BaselineComparison comparison) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("verdict", comparison.verdict().name());
        payload.put("newFailures", comparison.newFailures().size());
        payload.put("fixed", comparison.fixed().size());
        payload.put("stillFailing", comparison.stillFailing().size());
        return payload;
    }

    /**
     * Review, then push the branch and open the pull request (README section 6, stages 7 and 8).
     * A draft when the build is not green or a guard asks for one; nothing is pushed when a guard
     * refuses the diff, GitHub is not connected, or the repository left the allowlist.
     */
    private void finish(RunContext run, Path repository, GitClone.Cloned cloned, BaselineComparison comparison,
                        List<GuardFinding> findings, Instant started) throws InterruptedException {
        if (comparison.passes()) {
            run.advance(RunState.REVIEW);
        } else {
            run.advance(RunState.REPAIR);
            step(run, "The repair agent arrives with Phase 4; the recipe result stays as it is");
        }
        if (ReviewGuards.worst(findings) == GuardFinding.Severity.BLOCK) {
            run.stop(RunState.DRAFT, "A review guard refused part of the diff; nothing was pushed");
            return;
        }
        RepositoryName name = RepositoryName.parse(run.repository());
        if (!github.configured()) {
            run.stop(RunState.DRAFT, "GitHub is not connected; the upgrade was not pushed");
            return;
        }
        // README section 13: check the allowlist again right before writing to the repository.
        if (allowlist.enforced() && !repositories.isAllowed(name)) {
            run.stop(RunState.DRAFT, name + " is no longer on the allowlist; nothing was pushed");
            return;
        }
        if (WorkingCopy.head(repository).equals(cloned.sourceSha())) {
            run.stop(RunState.DRAFT, "The recipes changed nothing; there is nothing to push");
            return;
        }
        PullRequestBody.Rendered pr = PullRequestBody.render(new PullRequestBody.Input(
                scans.find(run.runId()).map(ScanReport::bootVersion).orElse(null), TARGET_VERSION,
                scans.find(run.runId()).orElse(null), recipeSteps.list(run.runId()), comparison, findings,
                Duration.between(started, clock.instant()), bootshiftVersion(), recipeProperties.describe()));
        run.checkCancelled();

        run.log("Requesting a token that can push to " + name + " and open pull requests (expires within an hour)");
        String token = github.writeToken(name.owner(), name.name());
        URI remote = URI.create("https://github.com/" + name.owner() + "/" + name.name() + ".git");
        String sha = push.push(repository, remote, token);
        run.log("Pushed " + GitClone.WORK_BRANCH + " at " + sha.substring(0, 7) + " (never force-pushed)");
        GitHubApp.OpenedPullRequest opened = github.openPullRequest(token, new GitHubApp.PullRequestRequest(
                name.owner(), name.name(), GitClone.WORK_BRANCH, cloned.baseBranch(), pr.title(), pr.body(), pr.draft()));
        run.recordPullRequest(opened.url());
        run.event(RunEvent.PULL_REQUEST_OPENED, pullRequestSummary(opened, pr));
        run.log((opened.updated() ? "Updated the open pull request " : pr.draft() ? "Opened a draft pull request " : "Opened pull request ")
                + opened.url() + ". Bootshift never merges it");
        if (pr.draft()) {
            run.stop(RunState.DRAFT, String.join(" ", pr.draftReasons()));
        } else {
            run.advance(RunState.PR_OPENED);
        }
    }

    static Map<String, Object> pullRequestSummary(GitHubApp.OpenedPullRequest opened, PullRequestBody.Rendered pr) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("url", opened.url());
        payload.put("number", opened.number());
        payload.put("draft", pr.draft());
        payload.put("updated", opened.updated());
        return payload;
    }

    private static String bootshiftVersion() {
        String version = RealMigrationPipeline.class.getPackage().getImplementationVersion();
        return version == null ? "dev" : version;
    }

    private void step(RunContext run, String message) throws InterruptedException {
        run.log(SIMULATED + message);
        if (!simulatedStepDelay.isZero()) {
            Thread.sleep(simulatedStepDelay);
        }
    }
}

package dev.bootshift.web;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;

import org.jspecify.annotations.Nullable;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import dev.bootshift.build.BuildResultStore;
import dev.bootshift.guard.GuardStore;
import dev.bootshift.recipe.RecipeStore;
import dev.bootshift.repo.RepositoryName;
import dev.bootshift.run.Run;
import dev.bootshift.run.RunService;
import dev.bootshift.run.StartRun;
import dev.bootshift.scan.ScanStore;
import dev.bootshift.workspace.Workspaces;

@RestController
@RequestMapping("/api/{version}/runs")
class RunController {

    static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    static final String IDEMPOTENT_REPLAYED = "Idempotent-Replayed";
    private static final int MAX_KEY_LENGTH = 200;

    private final RunService runs;
    private final BuildResultStore builds;
    private final ScanStore scans;
    private final RecipeStore recipes;
    private final Workspaces workspaces;
    private final GuardStore guards;

    RunController(RunService runs, BuildResultStore builds, ScanStore scans, RecipeStore recipes, Workspaces workspaces,
                  GuardStore guards) {
        this.guards = guards;
        this.runs = runs;
        this.builds = builds;
        this.scans = scans;
        this.recipes = recipes;
        this.workspaces = workspaces;
    }

    @PostMapping(version = ApiVersionConfig.V1)
    ResponseEntity<Run> start(@Valid @RequestBody StartRunRequest request,
                              @RequestHeader(name = IDEMPOTENCY_KEY, required = false) @Nullable String idempotencyKey) {
        if (idempotencyKey != null && (idempotencyKey.isBlank() || idempotencyKey.length() > MAX_KEY_LENGTH)) {
            throw new InvalidRequest(IDEMPOTENCY_KEY + " must be 1-" + MAX_KEY_LENGTH + " characters");
        }
        var started = runs.start(new StartRun(RepositoryName.parse(request.repository()), request.branch()), idempotencyKey);
        Run run = started.run();
        return ResponseEntity.accepted()
                .location(URI.create("/api/v1/runs/" + run.id()))
                .header(IDEMPOTENT_REPLAYED, String.valueOf(!started.created()))
                .body(run);
    }

    @GetMapping(version = ApiVersionConfig.V1)
    List<Run> list(@RequestParam(defaultValue = "50") int limit) {
        return runs.list(limit);
    }

    @GetMapping(path = "/{id}", version = ApiVersionConfig.V1)
    Run get(@PathVariable UUID id) {
        return runs.get(id);
    }

    /** The run's sandbox builds, oldest first, with their failures. */
    @GetMapping(path = "/{id}/builds", version = ApiVersionConfig.V1)
    List<BuildResultStore.StoredBuild> builds(@PathVariable UUID id) {
        runs.get(id);
        return builds.list(id);
    }

    /** The scan, the recipe steps and the latest build compared with the baseline. */
    @GetMapping(path = "/{id}/report", version = ApiVersionConfig.V1)
    RunReport report(@PathVariable UUID id) {
        runs.get(id);
        return RunReport.of(scans.find(id).orElse(null), recipes.list(id), builds.list(id), guards.list(id),
                Files.isRegularFile(workspaces.file(id, Workspaces.RECIPE_DIFF)));
    }

    /** The unified diff of every recipe commit against the source commit; 404 before the recipes ran. */
    @GetMapping(path = "/{id}/diff", version = ApiVersionConfig.V1, produces = MediaType.TEXT_PLAIN_VALUE)
    ResponseEntity<Resource> diff(@PathVariable UUID id) {
        runs.get(id);
        Path file = workspaces.file(id, Workspaces.RECIPE_DIFF);
        if (!Files.isRegularFile(file)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .contentType(new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8))
                .body(new FileSystemResource(file));
    }

    @PostMapping(path = "/{id}/cancel", version = ApiVersionConfig.V1)
    ResponseEntity<Run> cancel(@PathVariable UUID id) {
        return ResponseEntity.accepted().body(runs.cancel(id));
    }

    static final class InvalidRequest extends RuntimeException {
        InvalidRequest(String message) {
            super(message);
        }
    }
}

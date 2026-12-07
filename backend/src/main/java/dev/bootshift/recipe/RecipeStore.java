package dev.bootshift.recipe;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import dev.bootshift.git.WorkingCopy;
import dev.bootshift.sandbox.Sandbox;

/** JDBC access to {@code recipe_step} and the {@code change} rows of recipe commits. */
@Repository
public class RecipeStore {

    static final String SOURCE = "RECIPE";

    private final JdbcClient jdbc;

    RecipeStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** A stored step as the API shows it. The server-side log path is not included. */
    public record StoredStep(UUID id, String step, String recipe, String outcome, @Nullable Integer exitCode,
                             long durationMs, @Nullable String commitSha, int insertions, int deletions,
                             List<StoredChange> files, Instant createdAt) {
    }

    public record StoredChange(String path, String oldPath, String changeType, int insertions, int deletions) {
    }

    @Transactional
    public UUID save(UUID runId, RecipeEngine.Result result, Optional<WorkingCopy.Commit> commit) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO recipe_step (id, run_id, step, recipe, outcome, exit_code, duration_ms, commit_sha, log_path)
                VALUES (:id, :runId, :step, :recipe, :outcome, :exitCode, :duration, :sha, :log)
                """)
                .param("id", id)
                .param("runId", runId)
                .param("step", result.step().name())
                .param("recipe", result.step().recipe())
                .param("outcome", result.outcome().name())
                .param("exitCode", result.outcome() == Sandbox.Outcome.EXITED ? result.exitCode() : null)
                .param("duration", result.duration().toMillis())
                .param("sha", commit.map(WorkingCopy.Commit::sha).orElse(null))
                .param("log", result.logFile().toString())
                .update();
        commit.ifPresent(c -> c.files().forEach(file -> jdbc.sql("""
                INSERT INTO change (id, run_id, source, commit_sha, path, old_path, change_type, insertions, deletions)
                VALUES (:id, :runId, :source, :sha, :path, :oldPath, :type, :insertions, :deletions)
                """)
                .param("id", UUID.randomUUID())
                .param("runId", runId)
                .param("source", SOURCE)
                .param("sha", c.sha())
                .param("path", file.path())
                .param("oldPath", file.oldPath())
                .param("type", file.change())
                .param("insertions", file.insertions())
                .param("deletions", file.deletions())
                .update()));
        return id;
    }

    /** Every recipe step of a run, oldest first, with the files its commit changed. */
    public List<StoredStep> list(UUID runId) {
        Map<String, List<StoredChange>> changes = new LinkedHashMap<>();
        jdbc.sql("SELECT * FROM change WHERE run_id = :runId AND source = :source ORDER BY path")
                .param("runId", runId)
                .param("source", SOURCE)
                .query((rs, n) -> {
                    changes.computeIfAbsent(rs.getString("commit_sha"), k -> new ArrayList<>()).add(new StoredChange(
                            rs.getString("path"), rs.getString("old_path"), rs.getString("change_type"),
                            rs.getInt("insertions"), rs.getInt("deletions")));
                    return null;
                })
                .list();
        return jdbc.sql("SELECT * FROM recipe_step WHERE run_id = :runId ORDER BY created_at, id")
                .param("runId", runId)
                .query((rs, n) -> {
                    String sha = rs.getString("commit_sha");
                    List<StoredChange> files = sha == null ? List.of() : List.copyOf(changes.getOrDefault(sha, List.of()));
                    return new StoredStep(
                            rs.getObject("id", UUID.class),
                            rs.getString("step"),
                            rs.getString("recipe"),
                            rs.getString("outcome"),
                            rs.getObject("exit_code", Integer.class),
                            rs.getLong("duration_ms"),
                            sha,
                            files.stream().mapToInt(StoredChange::insertions).sum(),
                            files.stream().mapToInt(StoredChange::deletions).sum(),
                            files,
                            rs.getTimestamp("created_at").toInstant());
                })
                .list();
    }
}

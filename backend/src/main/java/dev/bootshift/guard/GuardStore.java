package dev.bootshift.guard;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** JDBC access to {@code guard_finding}. A run's findings are replaced as a whole. */
@Repository
public class GuardStore {

    private final JdbcClient jdbc;

    GuardStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public void replace(UUID runId, List<GuardFinding> findings) {
        jdbc.sql("DELETE FROM guard_finding WHERE run_id = :runId").param("runId", runId).update();
        for (GuardFinding finding : findings) {
            jdbc.sql("""
                    INSERT INTO guard_finding (id, run_id, rule, severity, path, detail)
                    VALUES (:id, :runId, :rule, :severity, :path, :detail)
                    """)
                    .param("id", UUID.randomUUID())
                    .param("runId", runId)
                    .param("rule", finding.rule())
                    .param("severity", finding.severity().name())
                    .param("path", finding.path())
                    .param("detail", finding.detail())
                    .update();
        }
    }

    /** Most severe first, then by path. */
    public List<GuardFinding> list(UUID runId) {
        return jdbc.sql("SELECT rule, severity, path, detail FROM guard_finding WHERE run_id = :runId")
                .param("runId", runId)
                .query((rs, n) -> new GuardFinding(rs.getString("rule"), GuardFinding.Severity.valueOf(rs.getString("severity")),
                        rs.getString("path"), rs.getString("detail")))
                .list()
                .stream()
                .sorted(java.util.Comparator.comparing(GuardFinding::severity).thenComparing(GuardFinding::path)
                        .thenComparing(GuardFinding::rule))
                .toList();
    }
}

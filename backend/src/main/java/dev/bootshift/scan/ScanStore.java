package dev.bootshift.scan;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** JDBC access to {@code scan_result}: one scan per run. */
@Repository
public class ScanStore {

    private static final TypeReference<List<String>> STRINGS = new TypeReference<>() { };
    private static final TypeReference<List<ScanReport.Risk>> RISKS = new TypeReference<>() { };

    private final JdbcClient jdbc;
    private final JsonMapper json;

    ScanStore(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public void save(UUID runId, ScanReport scan) {
        jdbc.sql("""
                INSERT INTO scan_result (run_id, eligible, reason, experimental, boot_version, java_version, modules, starters,
                                         docker_tests, difficulty, review_by_hand, not_verified)
                VALUES (:runId, :eligible, :reason, :experimental, :boot, :java, CAST(:modules AS jsonb), CAST(:starters AS jsonb),
                        :docker, :difficulty, CAST(:risks AS jsonb), CAST(:notVerified AS jsonb))
                ON CONFLICT (run_id) DO NOTHING
                """)
                .param("runId", runId)
                .param("eligible", scan.eligible())
                .param("reason", scan.reason())
                .param("experimental", scan.experimental())
                .param("boot", scan.bootVersion())
                .param("java", scan.javaVersion())
                .param("modules", json.writeValueAsString(scan.modules()))
                .param("starters", json.writeValueAsString(scan.starters()))
                .param("docker", scan.dockerTests())
                .param("difficulty", scan.difficulty().name())
                .param("risks", json.writeValueAsString(scan.reviewByHand()))
                .param("notVerified", json.writeValueAsString(scan.notVerified()))
                .update();
    }

    public Optional<ScanReport> find(UUID runId) {
        return jdbc.sql("SELECT * FROM scan_result WHERE run_id = :runId")
                .param("runId", runId)
                .query(this::map)
                .optional();
    }

    private ScanReport map(ResultSet rs, int row) throws SQLException {
        return new ScanReport(
                rs.getBoolean("eligible"),
                rs.getString("reason"),
                rs.getBoolean("experimental"),
                rs.getString("boot_version"),
                rs.getObject("java_version", Integer.class),
                json.readValue(rs.getString("modules"), STRINGS),
                json.readValue(rs.getString("starters"), STRINGS),
                rs.getBoolean("docker_tests"),
                ScanReport.Difficulty.valueOf(rs.getString("difficulty")),
                json.readValue(rs.getString("review_by_hand"), RISKS),
                json.readValue(rs.getString("not_verified"), STRINGS));
    }
}

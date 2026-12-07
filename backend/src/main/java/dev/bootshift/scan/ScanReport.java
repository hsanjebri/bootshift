package dev.bootshift.scan;

import java.util.List;

import org.jspecify.annotations.Nullable;

/**
 * What the scanner found in a working copy (README section 6, stage 3).
 *
 * @param eligible     false stops the run as {@code NOT_ELIGIBLE} with {@code reason}
 * @param experimental Spring Boot 3.0 to 3.4: allowed, but outside the supported 3.5 path
 * @param bootVersion  the Spring Boot version the root {@code pom.xml} declares
 * @param javaVersion  the Java version the root {@code pom.xml} declares, if any
 * @param modules      module directories relative to the root; {@code "."} is the root itself
 * @param starters     Spring Boot starters used by any module, sorted
 * @param dockerTests  some tests use Testcontainers or Docker Compose
 * @param reviewByHand behavior changes the build cannot detect, found in this project's code
 * @param notVerified  what the sandbox cannot check
 */
public record ScanReport(
        boolean eligible,
        @Nullable String reason,
        boolean experimental,
        @Nullable String bootVersion,
        @Nullable Integer javaVersion,
        List<String> modules,
        List<String> starters,
        boolean dockerTests,
        Difficulty difficulty,
        List<Risk> reviewByHand,
        List<String> notVerified) {

    public ScanReport {
        modules = List.copyOf(modules);
        starters = List.copyOf(starters);
        reviewByHand = List.copyOf(reviewByHand);
        notVerified = List.copyOf(notVerified);
    }

    public enum Difficulty { EASY, MEDIUM, HARD }

    /**
     * A change to check by hand.
     *
     * @param id       stable name, matching the playbook where one exists
     * @param evidence up to a few files that made the scanner flag it
     */
    public record Risk(String id, String title, String detail, List<String> evidence) {

        public Risk {
            evidence = List.copyOf(evidence);
        }
    }

    static ScanReport ineligible(String reason, @Nullable String bootVersion, @Nullable Integer javaVersion) {
        return new ScanReport(false, reason, false, bootVersion, javaVersion, List.of(), List.of(), false,
                Difficulty.EASY, List.of(), List.of());
    }
}

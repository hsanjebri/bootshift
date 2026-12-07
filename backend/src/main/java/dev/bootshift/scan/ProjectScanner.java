package dev.bootshift.scan;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.MalformedInputException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

import dev.bootshift.build.JavaVersions;
import dev.bootshift.scan.ScanReport.Difficulty;
import dev.bootshift.scan.ScanReport.Risk;

/**
 * Reads a working copy without building it: Spring Boot and Java versions, modules, starters,
 * Docker-based tests and code that hints at behavior changes (README section 6, stage 3).
 *
 * <p>Only files are read; nothing runs. Links are never followed, and the walk stops at fixed
 * limits so a huge repository cannot exhaust the server.
 */
public final class ProjectScanner {

    static final int MAX_MODULES = 200;
    static final int MAX_SOURCE_FILES = 5_000;
    static final long MAX_SOURCE_BYTES = 512L * 1024;
    static final int MAX_EVIDENCE = 3;

    private static final String BOOT_GROUP = "org.springframework.boot";
    private static final Pattern VERSION = Pattern.compile("^(\\d+)\\.(\\d+)(?:\\.\\d+)?.*");
    private static final Set<String> SKIPPED_DIRS = Set.of(".git", "target", "node_modules", "build", ".mvn", ".idea");
    private static final Set<String> WEB_STARTERS = Set.of(
            "spring-boot-starter-web", "spring-boot-starter-webflux", "spring-boot-starter-json", "spring-boot-starter-jersey");

    /** Source patterns of changes the recipes leave behind (playbook ids), used for the difficulty estimate. */
    private static final Map<String, Pattern> HARD_SIGNALS = Map.of(
            "antpathrequestmatcher-removed", Pattern.compile("\\bAntPathRequestMatcher\\b"),
            "mvcrequestmatcher-removed", Pattern.compile("\\bMvcRequestMatcher\\b"),
            "webclient-builder-bean-missing", Pattern.compile("\\bWebClient\\.Builder\\b"),
            "jackson2-customizer", Pattern.compile("\\bJackson2ObjectMapperBuilderCustomizer\\b"),
            "mockbean-removed", Pattern.compile("@(MockBean|SpyBean)\\b"));

    private static final Pattern JAVA_TIME = Pattern.compile("^import\\s+java\\.time\\.", Pattern.MULTILINE);
    private static final Pattern REQUEST_BODY = Pattern.compile("@RequestBody\\b");
    private static final Pattern VALIDATION = Pattern.compile("^import\\s+jakarta\\.validation\\.", Pattern.MULTILINE);

    private ProjectScanner() {
    }

    public static ScanReport scan(Path repository) {
        try {
            return scanChecked(repository);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not scan " + repository, e);
        }
    }

    private static ScanReport scanChecked(Path repository) throws IOException {
        Path rootPom = repository.resolve("pom.xml");
        if (!Files.isRegularFile(rootPom, LinkOption.NOFOLLOW_LINKS)) {
            boolean gradle = Files.exists(repository.resolve("build.gradle")) || Files.exists(repository.resolve("build.gradle.kts"));
            return ScanReport.ineligible(gradle
                    ? "This is a Gradle project; Bootshift supports Maven only (README section 2)"
                    : "There is no pom.xml at the repository root", null, null);
        }
        Pom root;
        try {
            root = Pom.read(rootPom);
        } catch (Pom.Unreadable e) {
            return ScanReport.ineligible("Could not read pom.xml: " + e.getMessage(), null, null);
        }

        Integer java;
        try {
            OptionalInt declared = JavaVersions.select(repository).declared();
            java = declared.isPresent() ? declared.getAsInt() : null;
        } catch (JavaVersions.UnsupportedJava e) {
            return ScanReport.ineligible(e.getMessage(), bootVersion(root), null);
        }

        String boot = bootVersion(root);
        String reason = versionProblem(boot, java);
        if (reason != null) {
            return ScanReport.ineligible(reason, boot, java);
        }

        Map<String, Pom> modules = modules(repository, root);
        if (hasKotlin(repository, modules.keySet())) {
            return ScanReport.ineligible("The project contains Kotlin sources; Bootshift supports Java only (README section 2)",
                    boot, java);
        }

        Set<String> starters = new TreeSet<>();
        boolean dockerTests = false;
        for (Pom pom : modules.values()) {
            for (Pom.Coordinates dependency : pom.dependencies()) {
                if (BOOT_GROUP.equals(dependency.groupId()) && dependency.artifactId().startsWith("spring-boot-starter")) {
                    starters.add(dependency.artifactId());
                }
                dockerTests |= "org.testcontainers".equals(dependency.groupId())
                        || dependency.is(BOOT_GROUP, "spring-boot-testcontainers")
                        || dependency.is(BOOT_GROUP, "spring-boot-docker-compose");
            }
        }

        Sources sources = Sources.read(repository, modules.keySet());
        List<Risk> risks = risks(starters, sources);
        List<String> notVerified = new ArrayList<>();
        if (dockerTests) {
            notVerified.add("Tests that use Testcontainers or Docker Compose: the sandbox has no Docker, so they cannot pass there");
        }
        if (sources.truncated()) {
            notVerified.add("Only the first " + MAX_SOURCE_FILES + " source files were checked for behavior changes");
        }

        int score = (modules.size() > 1 ? 1 : 0) + (modules.size() > 5 ? 1 : 0) + (dockerTests ? 1 : 0)
                + risks.size() + sources.hardSignals().size();
        Difficulty difficulty = score <= 1 ? Difficulty.EASY : score <= 4 ? Difficulty.MEDIUM : Difficulty.HARD;

        boolean experimental = !boot.startsWith("3.5.");
        return new ScanReport(true, null, experimental, boot, java, List.copyOf(modules.keySet()), List.copyOf(starters),
                dockerTests, difficulty, risks, notVerified);
    }

    /** The parent, a {@code spring-boot-dependencies} import, or a {@code spring-boot.version} property. */
    static @Nullable String bootVersion(Pom pom) {
        Pom.Coordinates parent = pom.parent();
        if (parent != null && parent.is(BOOT_GROUP, "spring-boot-starter-parent")) {
            return pom.resolve(parent.version());
        }
        for (Pom.Coordinates managed : pom.managed()) {
            if (managed.is(BOOT_GROUP, "spring-boot-dependencies")) {
                return pom.resolve(managed.version());
            }
        }
        return pom.resolve(pom.properties().get("spring-boot.version"));
    }

    /** README section 2: Spring Boot 3.5 to 4.1, Java 17 or later; Boot 3.0 to 3.4 run as experimental. */
    static @Nullable String versionProblem(@Nullable String boot, @Nullable Integer java) {
        if (boot == null) {
            return "Could not find the Spring Boot version: the root pom.xml has no spring-boot-starter-parent, "
                    + "spring-boot-dependencies import or spring-boot.version property";
        }
        Matcher version = VERSION.matcher(boot);
        if (!version.matches()) {
            return "Could not read the Spring Boot version '" + boot + "'";
        }
        int major = Integer.parseInt(version.group(1));
        if (major >= 4) {
            return "The project is already on Spring Boot " + boot;
        }
        if (major < 3) {
            return "Spring Boot " + boot + " is not supported; upgrade to 3.5 first";
        }
        if (java != null && java < 17) {
            return "The project targets Java " + java + "; Spring Boot 4 needs Java 17 or later";
        }
        return null;
    }

    /** The root and every module listed in {@code <modules>}, recursively, by path relative to the root. */
    static Map<String, Pom> modules(Path repository, Pom root) throws IOException {
        Map<String, Pom> modules = new LinkedHashMap<>();
        modules.put(".", root);
        Deque<Map.Entry<Path, Pom>> queue = new ArrayDeque<>();
        queue.add(Map.entry(repository, root));
        Path base = repository.toAbsolutePath().normalize();
        while (!queue.isEmpty() && modules.size() < MAX_MODULES) {
            Map.Entry<Path, Pom> next = queue.poll();
            for (String module : next.getValue().modules()) {
                Path dir = next.getKey().resolve(module).toAbsolutePath().normalize();
                String key = base.relativize(dir).toString().replace('\\', '/');
                if (!dir.startsWith(base) || key.isEmpty() || modules.containsKey(key)) {
                    continue;
                }
                try {
                    Pom pom = Pom.read(dir.resolve("pom.xml"));
                    modules.put(key, pom);
                    queue.add(Map.entry(dir, pom));
                } catch (Pom.Unreadable e) {
                    // A module without a readable pom shows up as a build failure; the scan skips it.
                }
                if (modules.size() >= MAX_MODULES) {
                    break;
                }
            }
        }
        return modules;
    }

    private static boolean hasKotlin(Path repository, Iterable<String> modules) {
        for (String module : modules) {
            Path dir = repository.resolve(module);
            if (Files.isDirectory(dir.resolve("src/main/kotlin"), LinkOption.NOFOLLOW_LINKS)) {
                return true;
            }
        }
        return false;
    }

    private static List<Risk> risks(Set<String> starters, Sources sources) {
        List<Risk> risks = new ArrayList<>();
        boolean web = starters.stream().anyMatch(WEB_STARTERS::contains);
        if (web && !sources.javaTime().isEmpty()) {
            risks.add(new Risk("jackson3-dates", "Dates in JSON change format",
                    "Jackson 3 writes java.time values as ISO-8601 strings by default, not numeric timestamps. "
                            + "Clients that parse the old format break even though every test passes.",
                    sources.javaTime()));
        }
        if (web && !sources.requestBodies().isEmpty()) {
            risks.add(new Risk("jackson3-null-for-primitives", "Missing primitive fields now get a 400",
                    "Jackson 3 enables FAIL_ON_NULL_FOR_PRIMITIVES, so a request body that leaves out an int, long or "
                            + "boolean field is rejected. To keep the old behavior, set "
                            + "spring.jackson.deserialization.fail-on-null-for-primitives=false.",
                    sources.requestBodies()));
        }
        if (starters.contains("spring-boot-starter-validation") || !sources.validation().isEmpty()) {
            risks.add(new Risk("spring7-validation", "When validation runs may change",
                    "Spring Framework 7 changes when bean validation is activated. Check that constraints still "
                            + "reject bad input on every endpoint and method that relies on them.",
                    sources.validation()));
        }
        return risks;
    }

    /** What the scanner looks for in {@code src/main/java} and {@code src/test/java}. */
    record Sources(List<String> javaTime, List<String> requestBodies, List<String> validation, Set<String> hardSignals,
                   boolean truncated) {

        static Sources read(Path repository, Iterable<String> modules) throws IOException {
            Collector collector = new Collector(repository);
            for (String module : modules) {
                for (String set : List.of("src/main/java", "src/test/java")) {
                    Path dir = repository.resolve(module).resolve(set);
                    if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) && !collector.full()) {
                        Files.walkFileTree(dir, collector);
                    }
                }
            }
            return new Sources(collector.javaTime, collector.requestBodies, collector.validation, collector.hardSignals,
                    collector.full());
        }
    }

    private static final class Collector extends SimpleFileVisitor<Path> {
        private final Path repository;
        private final List<String> javaTime = new ArrayList<>();
        private final List<String> requestBodies = new ArrayList<>();
        private final List<String> validation = new ArrayList<>();
        private final Set<String> hardSignals = new TreeSet<>();
        private int files;

        Collector(Path repository) {
            this.repository = repository;
        }

        boolean full() {
            return files >= MAX_SOURCE_FILES;
        }

        @Override
        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
            return SKIPPED_DIRS.contains(dir.getFileName().toString()) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
            if (full()) {
                return FileVisitResult.TERMINATE;
            }
            if (!attrs.isRegularFile() || !file.toString().endsWith(".java") || attrs.size() > MAX_SOURCE_BYTES) {
                return FileVisitResult.CONTINUE;
            }
            files++;
            String text;
            try {
                text = Files.readString(file, StandardCharsets.UTF_8);
            } catch (MalformedInputException e) {
                return FileVisitResult.CONTINUE;
            }
            String path = repository.relativize(file).toString().replace('\\', '/');
            boolean main = path.contains("src/main/java/");
            if (main && JAVA_TIME.matcher(text).find()) {
                add(javaTime, path);
            }
            if (main && REQUEST_BODY.matcher(text).find()) {
                add(requestBodies, path);
            }
            if (main && VALIDATION.matcher(text).find()) {
                add(validation, path);
            }
            HARD_SIGNALS.forEach((id, pattern) -> {
                if (pattern.matcher(text).find()) {
                    hardSignals.add(id);
                }
            });
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFileFailed(Path file, IOException e) {
            return FileVisitResult.CONTINUE;
        }

        private static void add(List<String> list, String path) {
            if (list.size() < MAX_EVIDENCE) {
                list.add(path);
            }
        }
    }
}

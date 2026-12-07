package dev.bootshift.guard;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

import dev.bootshift.git.WorkingCopy.FileContents;
import dev.bootshift.guard.GuardFinding.Severity;
import dev.bootshift.scan.Pom;

/**
 * Inspects the final diff with plain code, never the model (README section 7, "Guardrails").
 * Each rule compares a file before and after, so it flags only what the run added.
 */
public final class ReviewGuards {

    /** Largest file the guards read; larger or binary files get a REVIEW finding instead. */
    public static final int MAX_FILE_BYTES = 1024 * 1024;

    private static final Pattern PROTECTED = Pattern.compile(
            "^(\\.github/.*|\\.git/.*|mvnw|mvnw\\.cmd|\\.mvn/wrapper/.*)$");
    private static final Pattern TEST_SOURCE = Pattern.compile("(^|.*/)src/test/.*\\.(java|kt|groovy)$");
    private static final Pattern TEST_ANNOTATION = Pattern.compile(
            "@(Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\\b");
    private static final Pattern DISABLED = Pattern.compile("@(Disabled\\w*|Ignore)\\b");
    private static final Pattern ASSERTION = Pattern.compile(
            "\\b(assert\\w*|verify|expect\\w*|then)\\s*\\(");
    private static final Pattern SKIP_TESTS = Pattern.compile(
            "skipTests|maven\\.test\\.skip|skipITs|<skip>\\s*true\\s*</skip>|maven\\.test\\.failure\\.ignore|testFailureIgnore");
    private static final Pattern REPOSITORIES = Pattern.compile("<(repositories|pluginRepositories)\\b");
    private static final Pattern XML_COMMENT = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
    /** Plugins that run arbitrary programs or scripts during the build. */
    private static final Set<String> EXEC_PLUGINS = Set.of(
            "exec-maven-plugin", "maven-antrun-plugin", "gmavenplus-plugin", "groovy-maven-plugin", "frontend-maven-plugin");
    private static final Map<String, Pattern> SECRETS = Map.of(
            "an AWS access key", Pattern.compile("\\bAKIA[0-9A-Z]{16}\\b"),
            "a GitHub token", Pattern.compile("\\b(gh[pousr]_[A-Za-z0-9]{36,}|github_pat_[A-Za-z0-9_]{50,})"),
            "a private key", Pattern.compile("-----BEGIN (RSA |EC |DSA |OPENSSH |ENCRYPTED )?PRIVATE KEY-----"),
            "a Slack token", Pattern.compile("\\bxox[abprs]-[A-Za-z0-9-]{10,}"),
            "a Google API key", Pattern.compile("\\bAIza[0-9A-Za-z_-]{35}\\b"),
            "an API secret key", Pattern.compile("\\bsk-(proj-|ant-)?[A-Za-z0-9_-]{32,}"));

    private ReviewGuards() {
    }

    /** Findings for every changed file, most severe first. */
    public static List<GuardFinding> inspect(List<FileContents> files) {
        List<GuardFinding> findings = new ArrayList<>();
        for (FileContents file : files) {
            inspect(file, findings);
        }
        findings.sort(Comparator.comparing(GuardFinding::severity).thenComparing(GuardFinding::path).thenComparing(GuardFinding::rule));
        return List.copyOf(findings);
    }

    /** The most severe finding's severity, or null when there are none. */
    public static @Nullable Severity worst(List<GuardFinding> findings) {
        return findings.stream().map(GuardFinding::severity).min(Comparator.naturalOrder()).orElse(null);
    }

    private static void inspect(FileContents file, List<GuardFinding> out) {
        String path = file.path();
        if (PROTECTED.matcher(path).matches() || PROTECTED.matcher(file.oldPath()).matches()) {
            out.add(new GuardFinding("protected-path", Severity.BLOCK, path,
                    "Changes a protected file (CI workflows, git metadata or the Maven wrapper)"));
        }
        if (file.symlink()) {
            out.add(new GuardFinding("symlink", Severity.BLOCK, path, "Adds or changes a symbolic link"));
        }
        if (file.skipped()) {
            out.add(new GuardFinding("unreadable", Severity.REVIEW, path,
                    "Binary or larger than " + MAX_FILE_BYTES / 1024 + " KB, so the guards could not read it"));
            return;
        }
        String before = file.before() == null ? "" : file.before();
        String after = file.after() == null ? "" : file.after();
        secrets(path, before, after, out);
        if (TEST_SOURCE.matcher(path).matches()) {
            tests(file, before, after, out);
        }
        if (path.equals("pom.xml") || path.endsWith("/pom.xml")) {
            pom(path, before, after, out);
        } else if (path.endsWith(".mvn/maven.config") && added(SKIP_TESTS, before, after)) {
            out.add(new GuardFinding("tests-skipped", Severity.DRAFT, path, "Turns off tests in the Maven configuration"));
        }
    }

    private static void tests(FileContents file, String before, String after, List<GuardFinding> out) {
        String path = file.path();
        if (file.change().equals("DELETE")) {
            out.add(new GuardFinding("test-deleted", Severity.DRAFT, path, "Deletes a test class"));
            return;
        }
        int removed = count(TEST_ANNOTATION, before) - count(TEST_ANNOTATION, after);
        if (removed > 0) {
            out.add(new GuardFinding("test-method-removed", Severity.DRAFT, path, "Removes " + removed + " test method(s)"));
        }
        if (added(DISABLED, before, after)) {
            out.add(new GuardFinding("test-disabled", Severity.DRAFT, path, "Adds @Disabled or @Ignore"));
        }
        int weaker = count(ASSERTION, before) - count(ASSERTION, after);
        if (weaker > 0 && removed <= 0) {
            out.add(new GuardFinding("assertions-weakened", Severity.REVIEW, path, "Removes " + weaker + " assertion(s)"));
        }
        if (!file.change().equals("ADD")) {
            out.add(new GuardFinding("test-changed", Severity.INFO, path, "Changes a test"));
        }
    }

    private static void pom(String path, String before, String after, List<GuardFinding> out) {
        String oldXml = XML_COMMENT.matcher(before).replaceAll("");
        String newXml = XML_COMMENT.matcher(after).replaceAll("");
        if (added(REPOSITORIES, oldXml, newXml)) {
            out.add(new GuardFinding("repositories-added", Severity.BLOCK, path,
                    "Adds <repositories> or <pluginRepositories>"));
        }
        if (added(SKIP_TESTS, oldXml, newXml)) {
            out.add(new GuardFinding("tests-skipped", Severity.DRAFT, path, "Skips tests or ignores their failures"));
        }
        Pom oldPom = parse(before);
        Pom newPom = parse(after);
        if (newPom == null) {
            out.add(new GuardFinding("pom-unreadable", Severity.REVIEW, path, "The changed POM could not be read"));
            return;
        }
        Set<String> oldPlugins = keys(oldPom == null ? List.of() : oldPom.plugins());
        for (Pom.Coordinates plugin : newPom.plugins()) {
            if (EXEC_PLUGINS.contains(plugin.artifactId()) && !oldPlugins.contains(key(plugin))) {
                out.add(new GuardFinding("exec-plugin-added", Severity.BLOCK, path,
                        "Adds " + plugin.artifactId() + ", which runs programs during the build"));
            }
        }
        Set<String> oldDependencies = keys(oldPom == null ? List.of() : oldPom.dependencies());
        for (Pom.Coordinates dependency : newPom.dependencies()) {
            if (!oldDependencies.contains(key(dependency))) {
                out.add(new GuardFinding("dependency-added", Severity.INFO, path, "Adds " + key(dependency)
                        + (dependency.scope() == null ? "" : " (" + dependency.scope() + ")")));
            }
        }
    }

    private static void secrets(String path, String before, String after, List<GuardFinding> out) {
        SECRETS.forEach((kind, pattern) -> {
            if (added(pattern, before, after)) {
                out.add(new GuardFinding("secret", Severity.BLOCK, path, "Adds what looks like " + kind));
            }
        });
    }

    private static @Nullable Pom parse(String xml) {
        if (xml.isEmpty()) {
            return null;
        }
        try {
            return Pom.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        } catch (Pom.Unreadable e) {
            return null;
        }
    }

    private static Set<String> keys(List<Pom.Coordinates> coordinates) {
        Set<String> keys = new HashSet<>();
        coordinates.forEach(c -> keys.add(key(c)));
        return keys;
    }

    private static String key(Pom.Coordinates c) {
        return c.groupId() + ":" + c.artifactId();
    }

    private static boolean added(Pattern pattern, String before, String after) {
        return count(pattern, after) > count(pattern, before);
    }

    private static int count(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        int n = 0;
        while (matcher.find()) {
            n++;
        }
        return n;
    }
}

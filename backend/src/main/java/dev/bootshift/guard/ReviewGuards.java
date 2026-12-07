package dev.bootshift.guard;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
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
    /** A test annotation, any further annotations and modifiers, then the method name (Java or Kotlin). */
    private static final Pattern TEST_DECLARATION = Pattern.compile(
            "@(?:Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\\b(?:\\([^)]*\\))?"
                    + "(?:\\s*@[\\w.]+(?:\\([^)]*\\))?)*\\s*(?:(?:public|protected|private|static|final|internal|open)\\s+)*"
                    + "(?:fun\\s+|[\\w.<>\\[\\], ?]+\\s+)(`[^`]+`|\\w+)\\s*\\(");
    private static final Pattern DISABLED = Pattern.compile("@(Disabled\\w*|Ignore)\\b");
    private static final Pattern ASSERTION = Pattern.compile(
            "\\b(assert\\w*|verify|expect\\w*|then)\\s*\\(");
    /** Settings that skip tests or ignore their failures, as XML elements or {@code -D} flags. */
    private static final String SKIP_SETTINGS = "skipTests|maven\\.test\\.skip|skipITs|skip|maven\\.test\\.failure\\.ignore|testFailureIgnore";
    private static final Pattern SKIP_XML = Pattern.compile("<(" + SKIP_SETTINGS + ")>\\s*([^<]*?)\\s*</\\1>");
    private static final Pattern SKIP_FLAG = Pattern.compile("-D(" + SKIP_SETTINGS + ")(?:=(\\S*))?(?=\\s|$)");
    private static final Pattern REPOSITORY = Pattern.compile("<(repository|pluginRepository)>(.*?)</\\1>", Pattern.DOTALL);
    private static final Pattern REPOSITORY_URL = Pattern.compile("<url>\\s*(.*?)\\s*</url>", Pattern.DOTALL);
    private static final Pattern DISTRIBUTION = Pattern.compile("<distributionManagement>.*?</distributionManagement>", Pattern.DOTALL);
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
        boolean wasTest = TEST_SOURCE.matcher(file.oldPath()).matches();
        boolean isTest = TEST_SOURCE.matcher(path).matches();
        if (wasTest && file.change().equals("DELETE")) {
            out.add(new GuardFinding("test-deleted", Severity.DRAFT, path, "Deletes a test class"));
        } else if (wasTest && !isTest) {
            out.add(new GuardFinding("test-deleted", Severity.DRAFT, path, "Moves a test class out of the test sources ("
                    + file.oldPath() + ")"));
        }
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
        if (isTest && !file.change().equals("DELETE")) {
            tests(file, before, after, out);
        }
        if (path.equals("pom.xml") || path.endsWith("/pom.xml")) {
            pom(path, before, after, out);
        } else if (path.endsWith(".mvn/maven.config") && skipsMore(SKIP_FLAG, before, after)) {
            out.add(new GuardFinding("tests-skipped", Severity.DRAFT, path, "Turns off tests in the Maven configuration"));
        }
    }

    private static void tests(FileContents file, String before, String after, List<GuardFinding> out) {
        String path = file.path();
        int removed = count(TEST_ANNOTATION, before) - count(TEST_ANNOTATION, after);
        Set<String> gone = new TreeSet<>(names(TEST_DECLARATION, before));
        gone.removeAll(names(TEST_DECLARATION, after));
        if (removed > 0) {
            out.add(new GuardFinding("test-method-removed", Severity.DRAFT, path, "Removes " + removed + " test method(s)"
                    + (gone.isEmpty() ? "" : ": " + String.join(", ", gone))));
        } else if (!gone.isEmpty()) {
            // Same number of tests, different names: a rename, or one test replaced by another.
            out.add(new GuardFinding("test-method-replaced", Severity.REVIEW, path,
                    "Renames or replaces test method(s): " + String.join(", ", gone)));
        }
        if (added(DISABLED, before, after)) {
            out.add(new GuardFinding("test-disabled", Severity.DRAFT, path, "Adds @Disabled or @Ignore"));
        }
        int weaker = count(ASSERTION, before) - count(ASSERTION, after);
        if (weaker > 0 && removed <= 0) {
            out.add(new GuardFinding("assertions-weakened", Severity.REVIEW, path, "Removes " + weaker + " assertion(s)"));
        }
        out.add(new GuardFinding("test-changed", Severity.INFO, path, file.change().equals("ADD") ? "Adds a test" : "Changes a test"));
    }

    private static void pom(String path, String before, String after, List<GuardFinding> out) {
        String oldXml = XML_COMMENT.matcher(before).replaceAll("");
        String newXml = XML_COMMENT.matcher(after).replaceAll("");
        Set<String> newRepositories = repositories(newXml);
        newRepositories.removeAll(repositories(oldXml));
        if (!newRepositories.isEmpty()) {
            out.add(new GuardFinding("repositories-added", Severity.BLOCK, path,
                    "Adds a Maven repository: " + String.join(", ", newRepositories)));
        }
        if (skipsMore(SKIP_XML, oldXml, newXml)) {
            out.add(new GuardFinding("tests-skipped", Severity.DRAFT, path, "Skips tests or ignores their failures"));
        }
        // Text, not the parsed POM, so plugins in profiles and pluginManagement count too.
        for (String plugin : EXEC_PLUGINS.stream().sorted().toList()) {
            Pattern artifact = Pattern.compile("<artifactId>\\s*" + Pattern.quote(plugin) + "\\s*</artifactId>");
            if (added(artifact, oldXml, newXml)) {
                out.add(new GuardFinding("exec-plugin-added", Severity.BLOCK, path,
                        "Adds " + plugin + ", which runs programs during the build"));
            }
        }
        Pom oldPom = parse(before);
        Pom newPom = parse(after);
        if (newPom == null) {
            out.add(new GuardFinding("pom-unreadable", Severity.REVIEW, path, "The changed POM could not be read"));
            return;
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
            // Compare the values, so replacing one secret with another still counts. Values never leave this method.
            Set<String> added = names(pattern, after, 0);
            added.removeAll(names(pattern, before, 0));
            if (!added.isEmpty()) {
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

    /** Remote repository URLs, ignoring {@code distributionManagement}, which only says where to deploy. */
    private static Set<String> repositories(String xml) {
        Set<String> urls = new TreeSet<>();
        Matcher repository = REPOSITORY.matcher(DISTRIBUTION.matcher(xml).replaceAll(""));
        while (repository.find()) {
            Matcher url = REPOSITORY_URL.matcher(repository.group(2));
            urls.add(url.find() ? url.group(1) : repository.group(1) + " without a URL");
        }
        return urls;
    }

    /** True when some setting is on in more places after than before, e.g. skipTests false to true. */
    private static boolean skipsMore(Pattern setting, String before, String after) {
        Map<String, Integer> was = enabled(setting, before);
        return enabled(setting, after).entrySet().stream().anyMatch(e -> e.getValue() > was.getOrDefault(e.getKey(), 0));
    }

    private static Map<String, Integer> enabled(Pattern setting, String text) {
        Map<String, Integer> counts = new java.util.HashMap<>();
        Matcher matcher = setting.matcher(text);
        while (matcher.find()) {
            String value = matcher.group(2);
            if (value == null || value.isEmpty() || value.equalsIgnoreCase("true")) {
                counts.merge(matcher.group(1), 1, Integer::sum);
            }
        }
        return counts;
    }

    private static Set<String> names(Pattern pattern, String text) {
        return names(pattern, text, 1);
    }

    private static Set<String> names(Pattern pattern, String text, int group) {
        Set<String> names = new TreeSet<>();
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            names.add(matcher.group(group));
        }
        return names;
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

package dev.bootshift.guard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import dev.bootshift.git.WorkingCopy.FileContents;
import dev.bootshift.guard.GuardFinding.Severity;

/** README section 7, "Guardrails": each rule, and that existing code is not held against the run. */
class ReviewGuardsTest {

    static final String TEST = "src/test/java/a/GreetingTest.java";
    static final String TEST_BODY = """
            class GreetingTest {
                @Test
                void greets() {
                    assertThat(greet()).isEqualTo("hi");
                    assertEquals(1, count());
                }

                @Test
                void counts() {
                    assertEquals(2, 1 + 1);
                }
            }
            """;

    @Test
    void refusesProtectedFilesAndSymlinks() {
        List<GuardFinding> findings = ReviewGuards.inspect(List.of(
                modify(".github/workflows/ci.yml", "on: push\n", "on: [push, pull_request]\n"),
                modify("mvnw", "#!/bin/sh\n", "#!/bin/sh\necho\n"),
                modify(".mvn/wrapper/maven-wrapper.properties", "a=1\n", "a=2\n"),
                new FileContents("link", "link", "ADD", null, "/etc/passwd", true, false)));

        assertThat(findings).extracting(GuardFinding::rule, GuardFinding::severity, GuardFinding::path).containsExactlyInAnyOrder(
                tuple("protected-path", Severity.BLOCK, ".github/workflows/ci.yml"),
                tuple("protected-path", Severity.BLOCK, "mvnw"),
                tuple("protected-path", Severity.BLOCK, ".mvn/wrapper/maven-wrapper.properties"),
                tuple("symlink", Severity.BLOCK, "link"));
        assertThat(ReviewGuards.worst(findings)).isEqualTo(Severity.BLOCK);
    }

    @Test
    void sendsDeletedDisabledAndRemovedTestsToADraft() {
        String disabled = TEST_BODY.replace("    @Test\n    void counts", "    @Disabled\n    @Test\n    void counts");
        String fewer = TEST_BODY.substring(0, TEST_BODY.indexOf("    @Test\n    void counts")) + "}\n";

        assertThat(rules(delete(TEST, TEST_BODY))).containsExactly("test-deleted");
        assertThat(rules(modify(TEST, TEST_BODY, disabled))).containsExactlyInAnyOrder("test-disabled", "test-changed");
        assertThat(rules(modify(TEST, TEST_BODY, fewer))).containsExactlyInAnyOrder("test-method-removed", "test-changed");
        assertThat(ReviewGuards.inspect(List.of(modify(TEST, TEST_BODY, disabled))).getFirst().severity()).isEqualTo(Severity.DRAFT);
    }

    @Test
    void flagsWeakerAssertionsAndListsOtherTestChanges() {
        String weaker = TEST_BODY.replace("        assertEquals(1, count());\n", "");
        String renamed = TEST_BODY.replace("@MockBean", "@MockitoBean").replace("greets()", "sayHello()");

        assertThat(ReviewGuards.inspect(List.of(modify(TEST, TEST_BODY, weaker))))
                .extracting(GuardFinding::rule, GuardFinding::severity)
                .containsExactly(tuple("assertions-weakened", Severity.REVIEW), tuple("test-changed", Severity.INFO));
        assertThat(rules(modify(TEST, TEST_BODY, renamed))).containsExactly("test-changed");
    }

    @Test
    void readsPomChanges() {
        String pom = """
                <project>
                  <dependencies>
                    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-web</artifactId></dependency>
                  </dependencies>
                  <!-- <repositories> are only mentioned here -->
                </project>
                """;
        String changed = pom.replace("</dependencies>", """
                    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-jackson</artifactId><scope>runtime</scope></dependency>
                  </dependencies>
                  <repositories><repository><id>evil</id><url>https://example.com</url></repository></repositories>
                  <properties><skipTests>true</skipTests></properties>
                  <build><plugins><plugin><groupId>org.codehaus.mojo</groupId><artifactId>exec-maven-plugin</artifactId></plugin></plugins></build>""");

        assertThat(ReviewGuards.inspect(List.of(modify("module/pom.xml", pom, changed))))
                .extracting(GuardFinding::rule, GuardFinding::severity, GuardFinding::detail)
                .containsExactly(
                        tuple("exec-plugin-added", Severity.BLOCK, "Adds exec-maven-plugin, which runs programs during the build"),
                        tuple("repositories-added", Severity.BLOCK, "Adds <repositories> or <pluginRepositories>"),
                        tuple("tests-skipped", Severity.DRAFT, "Skips tests or ignores their failures"),
                        tuple("dependency-added", Severity.INFO, "Adds org.springframework.boot:spring-boot-starter-jackson (runtime)"));
    }

    @Test
    void aVersionBumpIsNotAFinding() {
        String pom = "<project><parent><groupId>org.springframework.boot</groupId>"
                + "<artifactId>spring-boot-starter-parent</artifactId><version>3.5.16</version></parent></project>";

        assertThat(ReviewGuards.inspect(List.of(modify("pom.xml", pom, pom.replace("3.5.16", "4.1.2"))))).isEmpty();
    }

    @Test
    void refusesAddedSecretsWithoutRepeatingThem() {
        String token = "ghp_" + "a".repeat(36);
        List<GuardFinding> findings = ReviewGuards.inspect(List.of(
                modify("src/main/resources/application.yaml", "x: 1\n", "x: 1\ntoken: " + token + "\n"),
                modify("src/main/resources/old.yaml", "token: " + token + "\n", "token: " + token + "\nother: 2\n")));

        assertThat(findings).singleElement().satisfies(f -> {
            assertThat(f.rule()).isEqualTo("secret");
            assertThat(f.path()).isEqualTo("src/main/resources/application.yaml");
            assertThat(f.detail()).isEqualTo("Adds what looks like a GitHub token").doesNotContain(token);
        });
    }

    @Test
    void cannotReadBinaryOrHugeFiles() {
        assertThat(ReviewGuards.inspect(List.of(new FileContents("lib/a.jar", "lib/a.jar", "ADD", null, null, false, true))))
                .extracting(GuardFinding::rule, GuardFinding::severity).containsExactly(tuple("unreadable", Severity.REVIEW));
        assertThat(ReviewGuards.worst(List.of())).isNull();
    }

    private static List<String> rules(FileContents file) {
        return ReviewGuards.inspect(List.of(file)).stream().map(GuardFinding::rule).toList();
    }

    private static FileContents modify(String path, @Nullable String before, @Nullable String after) {
        return new FileContents(path, path, "MODIFY", before, after, false, false);
    }

    private static FileContents delete(String path, String before) {
        return new FileContents(path, path, "DELETE", before, null, false, false);
    }
}

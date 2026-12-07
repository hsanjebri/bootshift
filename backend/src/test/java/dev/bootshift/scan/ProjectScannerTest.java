package dev.bootshift.scan;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The scan stage on the Phase 0 fixtures and on small made-up projects. */
class ProjectScannerTest {

    private static final Path FIXTURES = Path.of("..", "fixtures");

    @TempDir
    Path repo;

    @Test
    void readsTheSimpleWebFixture() {
        ScanReport scan = ProjectScanner.scan(FIXTURES.resolve("simple-web"));

        assertThat(scan.eligible()).isTrue();
        assertThat(scan.experimental()).isFalse();
        assertThat(scan.bootVersion()).isEqualTo("3.5.16");
        assertThat(scan.javaVersion()).isEqualTo(17);
        assertThat(scan.modules()).containsExactly(".");
        assertThat(scan.starters()).containsExactly("spring-boot-starter-actuator", "spring-boot-starter-test",
                "spring-boot-starter-validation", "spring-boot-starter-web");
        assertThat(scan.dockerTests()).isFalse();
        assertThat(scan.reviewByHand()).extracting(ScanReport.Risk::id)
                .containsExactly("jackson3-null-for-primitives", "spring7-validation");
        assertThat(scan.reviewByHand().getFirst().evidence())
                .containsExactly("src/main/java/dev/bootshift/fixture/simpleweb/TodoController.java");
    }

    @Test
    void ratesTheSecurityFixtureHarderBecauseOfRemovedMatchers() {
        ScanReport simple = ProjectScanner.scan(FIXTURES.resolve("simple-web"));
        ScanReport security = ProjectScanner.scan(FIXTURES.resolve("security-chain"));

        assertThat(security.eligible()).isTrue();
        assertThat(security.difficulty()).isNotEqualTo(ScanReport.Difficulty.EASY);
        assertThat(security.difficulty()).isGreaterThanOrEqualTo(simple.difficulty());
    }

    @Test
    void findsTheBootVersionInABomImportWithAProperty() throws IOException {
        pom(repo, """
                <properties><boot.version>3.5.7</boot.version><maven.compiler.release>21</maven.compiler.release></properties>
                <dependencyManagement><dependencies><dependency>
                  <groupId>org.springframework.boot</groupId><artifactId>spring-boot-dependencies</artifactId>
                  <version>${boot.version}</version><type>pom</type><scope>import</scope>
                </dependency></dependencies></dependencyManagement>
                """);

        ScanReport scan = ProjectScanner.scan(repo);

        assertThat(scan.eligible()).isTrue();
        assertThat(scan.bootVersion()).isEqualTo("3.5.7");
        assertThat(scan.javaVersion()).isEqualTo(21);
    }

    @Test
    void walksModulesAndSpotsDockerTests() throws IOException {
        pom(repo, parent("3.5.16") + "<packaging>pom</packaging><modules><module>api</module><module>core</module>"
                + "<module>../escape</module></modules>");
        pom(repo.resolve("api"), """
                <dependencies>
                  <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-web</artifactId></dependency>
                  <dependency><groupId>org.testcontainers</groupId><artifactId>postgresql</artifactId><scope>test</scope></dependency>
                </dependencies>""");
        pom(repo.resolve("core"), "<modules><module>inner</module></modules>");
        pom(repo.resolve("core/inner"), "");

        ScanReport scan = ProjectScanner.scan(repo);

        assertThat(scan.modules()).containsExactly(".", "api", "core", "core/inner");
        assertThat(scan.starters()).containsExactly("spring-boot-starter-web");
        assertThat(scan.dockerTests()).isTrue();
        assertThat(scan.notVerified()).singleElement().asString().contains("Testcontainers");
    }

    @Test
    void flagsDateFormatChangesOnlyForWebProjectsUsingJavaTime() throws IOException {
        pom(repo, parent("3.5.16") + """
                <dependencies><dependency><groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-starter-web</artifactId></dependency></dependencies>""");
        Path source = repo.resolve("src/main/java/demo/Event.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "package demo;\nimport java.time.Instant;\nrecord Event(Instant at) {}\n");

        assertThat(ProjectScanner.scan(repo).reviewByHand()).extracting(ScanReport.Risk::id).containsExactly("jackson3-dates");
    }

    @Test
    void marksBoot34AsExperimental() throws IOException {
        pom(repo, parent("3.4.2"));

        ScanReport scan = ProjectScanner.scan(repo);

        assertThat(scan.eligible()).isTrue();
        assertThat(scan.experimental()).isTrue();
    }

    @Test
    void refusesWhatVersion1DoesNotSupport() throws IOException {
        assertThat(reason(parent("4.0.1"))).contains("already on Spring Boot 4.0.1");
        assertThat(reason(parent("2.7.18"))).contains("not supported");
        assertThat(reason(parent("3.5.16") + "<properties><java.version>11</java.version></properties>"))
                .contains("Java 11");
        assertThat(reason("<parent><groupId>com.acme</groupId><artifactId>acme-parent</artifactId><version>9</version></parent>"))
                .contains("Could not find the Spring Boot version");
        assertThat(reason("<oops")).contains("Could not read pom.xml");
    }

    @Test
    void refusesGradleAndKotlin() throws IOException {
        Files.writeString(repo.resolve("build.gradle"), "plugins { id 'java' }");
        assertThat(ProjectScanner.scan(repo).reason()).contains("Gradle");

        Files.delete(repo.resolve("build.gradle"));
        pom(repo, parent("3.5.16"));
        Files.createDirectories(repo.resolve("src/main/kotlin"));
        assertThat(ProjectScanner.scan(repo).reason()).contains("Kotlin");
    }

    @Test
    void refusesAPomWithADoctype() throws IOException {
        Files.writeString(repo.resolve("pom.xml"), """
                <?xml version="1.0"?>
                <!DOCTYPE project [<!ENTITY x SYSTEM "file:///etc/passwd">]>
                <project><parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId>
                <version>&x;</version></parent></project>""");

        ScanReport scan = ProjectScanner.scan(repo);

        assertThat(scan.eligible()).isFalse();
        assertThat(scan.bootVersion()).isNull();
    }

    private String reason(String body) throws IOException {
        pom(repo, body);
        ScanReport scan = ProjectScanner.scan(repo);
        assertThat(scan.eligible()).isFalse();
        return scan.reason();
    }

    private static String parent(String version) {
        return "<parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId>"
                + "<version>" + version + "</version></parent>";
    }

    private static void pom(Path dir, String body) throws IOException {
        Files.createDirectories(dir);
        String xml = body.startsWith("<oops") ? body
                : "<?xml version=\"1.0\"?>\n<project><modelVersion>4.0.0</modelVersion>" + body + "</project>\n";
        Files.writeString(dir.resolve("pom.xml"), xml);
    }
}

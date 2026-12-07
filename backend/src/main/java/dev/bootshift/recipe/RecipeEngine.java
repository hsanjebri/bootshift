package dev.bootshift.recipe;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import dev.bootshift.sandbox.Sandbox;

/**
 * Runs the OpenRewrite steps of README section 6 in the sandbox, one Maven invocation each.
 *
 * <p>{@code runNoFork} parses sources without compiling them, so the second step still works when
 * the first one leaves code that does not compile. Recipes are resolved from Maven Central through
 * the sandbox proxy at run time; Bootshift bundles none (README section 3).
 */
public class RecipeEngine {

    /** Where Bootshift's own recipe list goes in the working copy; never committed. */
    static final String CONFIG_DIR = ".bootshift";
    static final String CONFIG_FILE = "rewrite.yml";
    static final String CONFIG_RESOURCE = "/recipe/bootshift-boot-4-1.yml";

    private static final Pattern PROGRESS = Pattern.compile(
            "^\\[(WARNING|ERROR)] .+|^\\[INFO] (Running recipe|Changes have been made|BUILD|Using active recipe).*"
                    + "|^\\[bootshift] .+");

    public enum Step {
        /** rewrite-spring's umbrella recipe; resolves the latest 4.0 patch at run time (docs/phase-0.md). */
        BOOT_4_0("org.openrewrite.java.spring.boot4.UpgradeSpringBoot_4_0", false),
        /** Bootshift's {@code recipe/bootshift-boot-4-1.yml}: 4.1 properties and pinned 4.1.2 versions. */
        BOOT_4_1("dev.bootshift.UpgradeSpringBoot_4_1", true);

        private final String recipe;
        private final boolean ownConfig;

        Step(String recipe, boolean ownConfig) {
            this.recipe = recipe;
            this.ownConfig = ownConfig;
        }

        public String recipe() {
            return recipe;
        }

        /** The recipe step's commit message. */
        public String commitMessage() {
            return "recipe: " + recipe.substring(recipe.lastIndexOf('.') + 1) + "\n\nApplied by Bootshift with OpenRewrite ("
                    + recipe + ").";
        }
    }

    public record Result(Step step, Sandbox.Outcome outcome, int exitCode, Duration duration, Path logFile,
                         boolean logTruncated) {

        public boolean succeeded() {
            return outcome == Sandbox.Outcome.EXITED && exitCode == 0;
        }
    }

    private final Sandbox sandbox;
    private final RecipeProperties properties;

    public RecipeEngine(Sandbox sandbox, RecipeProperties properties) {
        this.sandbox = sandbox;
        this.properties = properties;
    }

    public Result apply(UUID runId, Step step, Path repository, int jdk, Path logFile, Consumer<String> progress,
                        BooleanSupplier cancelled) throws InterruptedException {
        Path configDir = repository.resolve(CONFIG_DIR);
        try {
            if (step.ownConfig) {
                writeConfig(configDir);
            }
            Sandbox.Command command = new Sandbox.Command(runId, "recipe-" + step.name().toLowerCase().replace('_', '-'),
                    repository, jdk, command(step), properties.timeout(), logFile);
            Sandbox.Result result = sandbox.run(command, line -> {
                if (PROGRESS.matcher(line).matches()) {
                    progress.accept(line);
                }
            }, cancelled);
            return new Result(step, result.outcome(), result.exitCode(), result.duration(), result.logFile(),
                    result.logTruncated());
        } finally {
            deleteConfig(configDir);
        }
    }

    List<String> command(Step step) {
        List<String> argv = new ArrayList<>(List.of(
                "mvn", "-B", "-ntp",
                "org.openrewrite.maven:rewrite-maven-plugin:" + properties.rewritePluginVersion() + ":runNoFork",
                "-Drewrite.recipeArtifactCoordinates=org.openrewrite.recipe:rewrite-spring:" + properties.rewriteSpringVersion(),
                "-Drewrite.activeRecipes=" + step.recipe(),
                "-Drewrite.exportDatatables=true"));
        if (step.ownConfig) {
            // An absolute path, so every module of a multi-module build reads the same file.
            argv.add("-Drewrite.configLocation=/workspace/" + CONFIG_DIR + "/" + CONFIG_FILE);
        }
        return List.copyOf(argv);
    }

    private static void writeConfig(Path configDir) {
        try (InputStream in = RecipeEngine.class.getResourceAsStream(CONFIG_RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("Missing " + CONFIG_RESOURCE + " on the classpath");
            }
            Files.createDirectories(configDir);
            Files.copy(in, configDir.resolve(CONFIG_FILE), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write the recipe list to " + configDir, e);
        }
    }

    private static void deleteConfig(Path configDir) {
        try {
            Files.deleteIfExists(configDir.resolve(CONFIG_FILE));
            Files.deleteIfExists(configDir);
        } catch (IOException e) {
            // Never committed (WorkingCopy skips .bootshift/), and the workspace is deleted with the run.
        }
    }
}

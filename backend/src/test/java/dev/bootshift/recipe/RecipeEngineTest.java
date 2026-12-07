package dev.bootshift.recipe;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.bootshift.sandbox.Sandbox;

/** The recipe commands and the recipe list's lifetime, against a recording sandbox. */
class RecipeEngineTest {

    @TempDir
    Path repo;

    final List<Sandbox.Command> commands = new ArrayList<>();
    final List<Boolean> configPresentDuringRun = new ArrayList<>();
    final RecipeProperties properties = new RecipeProperties("6.46.1", "6.37.1", Duration.ofMinutes(30));

    final Sandbox sandbox = new Sandbox() {
        @Override
        public Result run(Command command, Consumer<String> lines, BooleanSupplier cancelled) {
            commands.add(command);
            configPresentDuringRun.add(Files.exists(command.workspace().resolve(".bootshift/rewrite.yml")));
            lines.accept("[INFO] Using active recipe(s) [x]");
            lines.accept("[INFO] Downloading something noisy");
            lines.accept("[WARNING] Changes have been made to pom.xml by:");
            return new Result(Outcome.EXITED, 0, Duration.ofSeconds(3), command.logFile(), false);
        }

        @Override
        public void release(UUID runId) {
        }
    };

    @Test
    void runsTheUmbrellaRecipeWithPinnedVersions() throws Exception {
        List<String> progress = new ArrayList<>();
        RecipeEngine.Result result = new RecipeEngine(sandbox, properties).apply(UUID.randomUUID(), RecipeEngine.Step.BOOT_4_0,
                repo, 17, repo.resolveSibling("logs/recipe.log"), progress::add, () -> false);

        assertThat(result.succeeded()).isTrue();
        assertThat(commands).singleElement().satisfies(c -> {
            assertThat(c.argv()).containsExactly("mvn", "-B", "-ntp",
                    "org.openrewrite.maven:rewrite-maven-plugin:6.46.1:runNoFork",
                    "-Drewrite.recipeArtifactCoordinates=org.openrewrite.recipe:rewrite-spring:6.37.1",
                    "-Drewrite.activeRecipes=org.openrewrite.java.spring.boot4.UpgradeSpringBoot_4_0",
                    "-Drewrite.exportDatatables=true");
            assertThat(c.jdk()).isEqualTo(17);
            assertThat(c.timeout()).isEqualTo(Duration.ofMinutes(30));
            assertThat(c.name()).isEqualTo("recipe-boot-4-0");
        });
        assertThat(configPresentDuringRun).containsExactly(false);
        assertThat(progress).containsExactly("[INFO] Using active recipe(s) [x]", "[WARNING] Changes have been made to pom.xml by:");
    }

    @Test
    void givesTheOwnRecipeListOnlyForTheRunAndThenRemovesIt() throws Exception {
        new RecipeEngine(sandbox, properties).apply(UUID.randomUUID(), RecipeEngine.Step.BOOT_4_1, repo, 21,
                repo.resolveSibling("logs/recipe.log"), l -> { }, () -> false);

        assertThat(commands.getFirst().argv()).contains("-Drewrite.activeRecipes=dev.bootshift.UpgradeSpringBoot_4_1",
                "-Drewrite.configLocation=/workspace/.bootshift/rewrite.yml");
        assertThat(configPresentDuringRun).containsExactly(true);
        assertThat(repo.resolve(".bootshift")).doesNotExist();
    }

    @Test
    void shipsTheSameRecipeListAsTheRepository() throws Exception {
        try (var in = RecipeEngine.class.getResourceAsStream(RecipeEngine.CONFIG_RESOURCE)) {
            assertThat(in).isNotNull();
            assertThat(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8))
                    .isEqualTo(Files.readString(Path.of("..", "recipe", "bootshift-boot-4-1.yml")))
                    .contains("name: dev.bootshift.UpgradeSpringBoot_4_1", "newVersion: 4.1.2");
        }
    }

    @Test
    void reportsAFailedStep() throws Exception {
        Sandbox failing = new Sandbox() {
            @Override
            public Result run(Command command, Consumer<String> lines, BooleanSupplier cancelled) {
                return new Result(Outcome.EXITED, 1, Duration.ofSeconds(1), command.logFile(), false);
            }

            @Override
            public void release(UUID runId) {
            }
        };

        RecipeEngine.Result result = new RecipeEngine(failing, properties).apply(UUID.randomUUID(), RecipeEngine.Step.BOOT_4_1,
                repo, 17, repo.resolveSibling("x.log"), l -> { }, () -> false);

        assertThat(result.succeeded()).isFalse();
        assertThat(repo.resolve(".bootshift")).doesNotExist();
    }

    @Test
    void commitMessagesNameTheRecipe() {
        assertThat(RecipeEngine.Step.BOOT_4_0.commitMessage()).startsWith("recipe: UpgradeSpringBoot_4_0\n\n");
        assertThat(RecipeEngine.Step.BOOT_4_1.commitMessage()).contains("dev.bootshift.UpgradeSpringBoot_4_1");
    }
}

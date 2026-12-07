package dev.bootshift.git;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Recipe commits and diffs in a working copy cloned by {@link GitClone}. */
class WorkingCopyTest {

    @TempDir
    Path tmp;

    Path repo;
    String base;

    @BeforeEach
    void cloneOrigin() throws Exception {
        Path origin = tmp.resolve("origin");
        try (Git git = Git.init().setDirectory(origin.toFile()).setInitialBranch("main").call()) {
            Files.writeString(origin.resolve("pom.xml"), "<project>\n  <version>3.5.16</version>\n</project>\n");
            Files.writeString(origin.resolve("old.txt"), "gone soon\n");
            Files.writeString(origin.resolve(".gitignore"), "ignored.log\n");
            git.add().addFilepattern(".").call();
            git.commit().setMessage("init").setAuthor("t", "t@example.com").setSign(false).call();
        }
        repo = tmp.resolve("work");
        base = new GitClone(java.time.Duration.ofMinutes(1)).clone(origin.toUri(), null, null, repo).sourceSha();
    }

    @Test
    void commitsChangesAsBootshiftWithStats() throws Exception {
        Files.writeString(repo.resolve("pom.xml"), "<project>\n  <version>4.1.2</version>\n</project>\n");
        Files.delete(repo.resolve("old.txt"));
        Files.writeString(repo.resolve("New.java"), "class New {}\n");

        WorkingCopy.Commit commit = WorkingCopy.commitAll(repo, "recipe: UpgradeSpringBoot_4_0").orElseThrow();

        assertThat(commit.files()).extracting(WorkingCopy.FileChange::path, WorkingCopy.FileChange::change)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple("pom.xml", "MODIFY"),
                        org.assertj.core.groups.Tuple.tuple("old.txt", "DELETE"),
                        org.assertj.core.groups.Tuple.tuple("New.java", "ADD"));
        assertThat(commit.insertions()).isEqualTo(2);
        assertThat(commit.deletions()).isEqualTo(2);
        try (Git git = Git.open(repo.toFile())) {
            RevCommit head = git.log().setMaxCount(1).call().iterator().next();
            assertThat(head.getAuthorIdent().getName()).isEqualTo("Bootshift");
            assertThat(head.getFullMessage()).isEqualTo("recipe: UpgradeSpringBoot_4_0");
            assertThat(git.getRepository().getBranch()).isEqualTo(GitClone.WORK_BRANCH);
            assertThat(git.getRepository().getConfig().getBoolean("core", "autocrlf", true)).isFalse();
        }
    }

    @Test
    void headFollowsNewCommits() throws Exception {
        String before = WorkingCopy.head(repo);
        Files.writeString(repo.resolve("pom.xml"), "<project><!-- changed --></project>\n");

        String after = WorkingCopy.commitAll(repo, "change").orElseThrow().sha();

        assertThat(WorkingCopy.head(repo)).isEqualTo(after).isNotEqualTo(before);
    }

    @Test
    void neverCommitsBuildOutputOrBootshiftFiles() throws Exception {
        Files.createDirectories(repo.resolve("target/rewrite"));
        Files.writeString(repo.resolve("target/rewrite/data.csv"), "x");
        Files.createDirectories(repo.resolve("module/target"));
        Files.writeString(repo.resolve("module/target/A.class"), "x");
        Files.createDirectories(repo.resolve(".bootshift"));
        Files.writeString(repo.resolve(".bootshift/rewrite.yml"), "x");
        Files.writeString(repo.resolve("ignored.log"), "x");

        assertThat(WorkingCopy.commitAll(repo, "nothing")).isEmpty();
    }

    @Test
    void doesNotRunTheRepositorysHooks() throws Exception {
        Path hook = repo.resolve(".git/hooks/pre-commit");
        Files.createDirectories(hook.getParent());
        Files.writeString(hook, "#!/bin/sh\ntouch \"$(dirname \"$0\")/../../hook-ran\"\nexit 1\n");
        hook.toFile().setExecutable(true);
        Files.writeString(repo.resolve("pom.xml"), "<project/>\n");

        assertThat(WorkingCopy.commitAll(repo, "recipe")).isPresent();
        assertThat(repo.resolve("hook-ran")).doesNotExist();
    }

    @Test
    void readsChangedFilesBeforeAndAfter() throws Exception {
        Files.writeString(repo.resolve("pom.xml"), "<project>\n  <version>4.1.2</version>\n</project>\n");
        Files.delete(repo.resolve("old.txt"));
        Files.write(repo.resolve("blob.bin"), new byte[] {0, 1, 2, 0});
        String head = WorkingCopy.commitAll(repo, "recipe").orElseThrow().sha();

        List<WorkingCopy.FileContents> files = WorkingCopy.contents(repo, base, head, 1024);

        assertThat(files).extracting(WorkingCopy.FileContents::path).containsExactlyInAnyOrder("pom.xml", "old.txt", "blob.bin");
        WorkingCopy.FileContents pom = files.stream().filter(f -> f.path().equals("pom.xml")).findFirst().orElseThrow();
        assertThat(pom.before()).contains("3.5.16");
        assertThat(pom.after()).contains("4.1.2");
        WorkingCopy.FileContents old = files.stream().filter(f -> f.path().equals("old.txt")).findFirst().orElseThrow();
        assertThat(old.change()).isEqualTo("DELETE");
        assertThat(old.after()).isNull();
        assertThat(files.stream().filter(f -> f.path().equals("blob.bin")).findFirst().orElseThrow().skipped()).isTrue();
    }

    @Test
    void diffsTwoCommitsAndCutsLongOutput() {
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() ->
                Files.writeString(repo.resolve("pom.xml"), "<project>\n  <version>4.1.2</version>\n</project>\n"));
        String head = WorkingCopy.commitAll(repo, "recipe").orElseThrow().sha();

        String diff = WorkingCopy.diff(repo, base, head, 1_000_000);
        assertThat(diff).contains("diff --git a/pom.xml b/pom.xml", "-  <version>3.5.16</version>", "+  <version>4.1.2</version>");

        assertThat(WorkingCopy.diff(repo, base, head, 20)).hasSizeLessThan(80).endsWith("Diff truncated after 20 bytes\n");
    }
}

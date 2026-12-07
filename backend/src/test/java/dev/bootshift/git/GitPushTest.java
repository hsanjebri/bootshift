package dev.bootshift.git;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitPushTest {

    @TempDir
    Path tmp;

    Path origin;
    Path work;
    final GitPush push = new GitPush(Duration.ofSeconds(30));

    @BeforeEach
    void cloneAndCommit() throws Exception {
        origin = tmp.resolve("origin");
        try (Git git = Git.init().setDirectory(origin.toFile()).setInitialBranch("main").call()) {
            Files.writeString(origin.resolve("pom.xml"), "<project/>");
            git.add().addFilepattern("pom.xml").call();
            git.commit().setMessage("init").setAuthor("t", "t@example.com").setSign(false).call();
            Files.writeString(origin.resolve("README.md"), "second");
            git.add().addFilepattern("README.md").call();
            git.commit().setMessage("second").setAuthor("t", "t@example.com").setSign(false).call();
        }
        work = tmp.resolve("work");
        // A shallow clone, like a real run.
        new GitClone(Duration.ofSeconds(30)).clone(origin.toUri(), null, null, work);
        Files.writeString(work.resolve("pom.xml"), "<project><!-- upgraded --></project>");
        try (Git git = Git.open(work.toFile())) {
            git.add().addFilepattern("pom.xml").call();
            git.commit().setMessage("upgrade").setAuthor("b", "b@example.com").setSign(false).call();
        }
    }

    @Test
    void pushesTheBootshiftBranchFromAShallowClone() throws Exception {
        String sha = push.push(work, origin.toUri(), null);

        try (Git git = Git.open(origin.toFile())) {
            assertThat(git.getRepository().resolve("refs/heads/" + GitClone.WORK_BRANCH)).isEqualTo(ObjectId.fromString(sha));
        }
    }

    @Test
    void pushingTheSameCommitAgainIsFine() {
        String first = push.push(work, origin.toUri(), null);

        assertThat(push.push(work, origin.toUri(), null)).isEqualTo(first);
    }

    @Test
    void neverOverwritesOtherCommitsOnTheRemoteBranch() throws Exception {
        try (Git git = Git.open(origin.toFile())) {
            git.checkout().setCreateBranch(true).setName(GitClone.WORK_BRANCH).call();
            Files.writeString(origin.resolve("fix.txt"), "a person's fix");
            git.add().addFilepattern("fix.txt").call();
            git.commit().setMessage("fix").setAuthor("p", "p@example.com").setSign(false).call();
            git.checkout().setName("main").call();
        }

        assertThatThrownBy(() -> push.push(work, origin.toUri(), null))
                .isInstanceOf(GitPush.PushFailed.class)
                .hasMessageContaining("never overwrites");
    }

    @Test
    void refusesAnyOtherBranch() throws Exception {
        try (Git git = Git.open(work.toFile())) {
            git.checkout().setCreateBranch(true).setName("main-copy").call();
        }

        assertThatThrownBy(() -> push.push(work, origin.toUri(), null))
                .isInstanceOf(GitPush.PushFailed.class)
                .hasMessageContaining("only " + GitClone.WORK_BRANCH);
    }

    @Test
    void refusesCredentialsInTheUrlAndPlainHttp() {
        assertThatThrownBy(() -> push.push(work, URI.create("https://x:ghs_token@github.com/o/r.git"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> push.push(work, URI.create("http://github.com/o/r.git"), null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void neverWritesTheTokenToTheWorkingCopy() throws Exception {
        push.push(work, origin.toUri(), "ghs_secretToken123");

        assertThat(Files.readString(work.resolve(".git/config"))).doesNotContain("ghs_secretToken123");
    }
}

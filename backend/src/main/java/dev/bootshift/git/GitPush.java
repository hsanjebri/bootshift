package dev.bootshift.git;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.PushCommand;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.jspecify.annotations.Nullable;

/**
 * Pushes the Bootshift branch, and only that branch (README section 13: a Bootshift-only branch
 * prefix, branch protection untouched).
 *
 * <p>The push is never forced. If the branch already exists on the remote with other commits, for
 * example fixes a person pushed to an earlier Bootshift pull request, the push is rejected and
 * nothing is overwritten. The token goes to JGit as a credentials provider, never in the URL or
 * the repository config, and is redacted from error messages.
 */
public class GitPush {

    private static final String REF = "refs/heads/" + GitClone.WORK_BRANCH;

    private final Duration timeout;

    public GitPush(Duration timeout) {
        this.timeout = timeout;
    }

    /**
     * @param remote an {@code https} URL (or {@code file} in tests) without credentials
     * @param token  a short-lived token with write access to this one repository, or null in tests
     * @return the pushed commit
     */
    public String push(Path workingCopy, URI remote, @Nullable String token) {
        if (!"https".equals(remote.getScheme()) && !"file".equals(remote.getScheme())) {
            throw new IllegalArgumentException("Only https remotes are supported: " + remote);
        }
        if (remote.getUserInfo() != null) {
            throw new IllegalArgumentException("Credentials must not be part of the remote URL");
        }
        try (Git git = Git.open(workingCopy.toFile())) {
            String branch = git.getRepository().getBranch();
            if (!GitClone.WORK_BRANCH.equals(branch)) {
                throw new PushFailed("Refusing to push " + branch + "; only " + GitClone.WORK_BRANCH + " is pushed");
            }
            ObjectId head = git.getRepository().resolve(REF);
            if (head == null) {
                throw new PushFailed(GitClone.WORK_BRANCH + " has no commits");
            }
            PushCommand command = git.push()
                    .setRemote(remote.toString())
                    .setRefSpecs(new RefSpec(REF + ":" + REF))
                    .setForce(false)
                    .setTimeout((int) timeout.toSeconds());
            if (token != null) {
                command.setCredentialsProvider(new UsernamePasswordCredentialsProvider("x-access-token", token));
            }
            for (PushResult result : command.call()) {
                for (RemoteRefUpdate update : result.getRemoteUpdates()) {
                    switch (update.getStatus()) {
                        case OK, UP_TO_DATE -> { }
                        case REJECTED_NONFASTFORWARD, REJECTED_REMOTE_CHANGED -> throw new PushFailed(GitClone.WORK_BRANCH
                                + " already exists on the remote with other commits. Bootshift never overwrites a branch;"
                                + " merge or close the earlier pull request and delete the branch, then run again");
                        default -> throw new PushFailed(GitClone.redact(update.getStatus() + (update.getMessage() == null
                                ? "" : ": " + update.getMessage()), token));
                    }
                }
            }
            return head.name();
        } catch (GitAPIException | IOException e) {
            throw new PushFailed(GitClone.redact(e.getMessage(), token), e);
        }
    }

    public static final class PushFailed extends RuntimeException {
        public PushFailed(String message) {
            super("Push failed: " + message);
        }

        public PushFailed(String message, Throwable cause) {
            super("Push failed: " + message, cause);
        }
    }
}

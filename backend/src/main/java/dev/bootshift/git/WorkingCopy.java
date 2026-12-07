package dev.bootshift.git;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.diff.Edit;
import org.eclipse.jgit.diff.RawText;
import org.eclipse.jgit.diff.RawTextComparator;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.AbstractTreeIterator;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.eclipse.jgit.util.io.NullOutputStream;
import org.jspecify.annotations.Nullable;

/**
 * Commits and diffs in a run's working copy. Commits never run the repository's own hooks and are
 * never signed: the working copy is untrusted code.
 */
public final class WorkingCopy {

    /** Author and committer of every Bootshift commit. */
    public static final PersonIdent BOOTSHIFT = new PersonIdent("Bootshift", "bootshift@users.noreply.github.com");

    /** Build output and Bootshift's own scratch files; never committed. */
    private static final Pattern NEVER_COMMITTED = Pattern.compile("(^|.*/)target/.*|^\\.bootshift/.*");

    private WorkingCopy() {
    }

    /** One changed file. {@code oldPath} differs from {@code path} for renames. */
    public record FileChange(String path, String oldPath, String change, int insertions, int deletions) {
    }

    public record Commit(String sha, List<FileChange> files) {

        public int insertions() {
            return files.stream().mapToInt(FileChange::insertions).sum();
        }

        public int deletions() {
            return files.stream().mapToInt(FileChange::deletions).sum();
        }
    }

    /**
     * Stages every change except build output and commits it.
     *
     * @return the commit, or empty if nothing changed
     */
    public static Optional<Commit> commitAll(Path repository, String message) {
        return commitAll(repository, message, path -> true);
    }

    static Optional<Commit> commitAll(Path repository, String message, Predicate<String> include) {
        try (Git git = Git.open(repository.toFile())) {
            Status status = git.status().call();
            Set<String> changed = new TreeSet<>();
            changed.addAll(status.getModified());
            changed.addAll(status.getUntracked());
            changed.addAll(status.getChanged());
            changed.addAll(status.getAdded());
            Set<String> removed = new TreeSet<>(status.getMissing());
            changed.removeIf(p -> NEVER_COMMITTED.matcher(p).matches() || !include.test(p));
            removed.removeIf(p -> NEVER_COMMITTED.matcher(p).matches() || !include.test(p));
            if (changed.isEmpty() && removed.isEmpty()) {
                return Optional.empty();
            }
            for (String path : changed) {
                git.add().addFilepattern(path).call();
            }
            for (String path : removed) {
                git.rm().addFilepattern(path).call();
            }
            RevCommit commit = git.commit()
                    .setMessage(message)
                    .setAuthor(BOOTSHIFT)
                    .setCommitter(BOOTSHIFT)
                    .setNoVerify(true)
                    .setSign(false)
                    .call();
            try (RevWalk walk = new RevWalk(git.getRepository())) {
                RevCommit parsed = walk.parseCommit(commit);
                RevCommit parent = parsed.getParentCount() > 0 ? walk.parseCommit(parsed.getParent(0)) : null;
                return Optional.of(new Commit(commit.name(), changes(git.getRepository(), parent, parsed)));
            }
        } catch (IOException | GitAPIException e) {
            throw new GitFailed("Could not commit in " + repository + ": " + e.getMessage(), e);
        }
    }

    /** The commit {@code HEAD} points to. */
    public static String head(Path repository) {
        try (Git git = Git.open(repository.toFile())) {
            var head = git.getRepository().resolve("HEAD");
            if (head == null) {
                throw new GitFailed("No commit at HEAD in " + repository);
            }
            return head.name();
        } catch (IOException e) {
            throw new GitFailed("Could not read HEAD in " + repository + ": " + e.getMessage(), e);
        }
    }

    /**
     * The unified diff between two commits, cut at {@code maxBytes}.
     *
     * @return the diff text, ending with a note if it was cut
     */
    public static String diff(Path repository, String from, String to, int maxBytes) {
        try (Git git = Git.open(repository.toFile());
             ByteArrayOutputStream out = new ByteArrayOutputStream();
             DiffFormatter formatter = new DiffFormatter(out)) {
            Repository repo = git.getRepository();
            formatter.setRepository(repo);
            formatter.setDiffComparator(RawTextComparator.DEFAULT);
            formatter.setDetectRenames(true);
            formatter.format(tree(repo, from), tree(repo, to));
            formatter.flush();
            byte[] bytes = out.toByteArray();
            if (bytes.length <= maxBytes) {
                return new String(bytes, StandardCharsets.UTF_8);
            }
            return new String(bytes, 0, maxBytes, StandardCharsets.UTF_8)
                    + "\n[bootshift] Diff truncated after " + maxBytes + " bytes\n";
        } catch (IOException e) {
            throw new GitFailed("Could not diff " + from + ".." + to + ": " + e.getMessage(), e);
        }
    }

    /**
     * A changed file with its text before and after, for the review guards. {@code before} is null
     * for an added file, {@code after} for a deleted one. Binary files and files over the size limit
     * have null text and {@code skipped} set.
     */
    public record FileContents(String path, String oldPath, String change, @Nullable String before, @Nullable String after,
                               boolean symlink, boolean skipped) {
    }

    /** Every file changed between two commits, with its contents up to {@code maxFileBytes} each. */
    public static List<FileContents> contents(Path repository, String from, String to, int maxFileBytes) {
        try (Git git = Git.open(repository.toFile());
             DiffFormatter formatter = new DiffFormatter(NullOutputStream.INSTANCE)) {
            Repository repo = git.getRepository();
            formatter.setRepository(repo);
            formatter.setDetectRenames(true);
            List<FileContents> files = new ArrayList<>();
            try (ObjectReader reader = repo.newObjectReader()) {
                for (DiffEntry entry : formatter.scan(tree(repo, from), tree(repo, to))) {
                    DiffEntry.ChangeType type = entry.getChangeType();
                    String path = type == DiffEntry.ChangeType.DELETE ? entry.getOldPath() : entry.getNewPath();
                    String oldPath = type == DiffEntry.ChangeType.ADD ? path : entry.getOldPath();
                    boolean symlink = entry.getNewMode() == FileMode.SYMLINK || entry.getOldMode() == FileMode.SYMLINK;
                    Text before = type == DiffEntry.ChangeType.ADD ? Text.NONE : text(reader, entry.getOldId().toObjectId(), maxFileBytes);
                    Text after = type == DiffEntry.ChangeType.DELETE ? Text.NONE : text(reader, entry.getNewId().toObjectId(), maxFileBytes);
                    files.add(new FileContents(path, oldPath, type.name(), before.value(), after.value(), symlink,
                            before.skipped() || after.skipped()));
                }
            }
            return files;
        } catch (IOException e) {
            throw new GitFailed("Could not read the changes " + from + ".." + to + ": " + e.getMessage(), e);
        }
    }

    private record Text(@Nullable String value, boolean skipped) {
        static final Text NONE = new Text(null, false);
    }

    private static Text text(ObjectReader reader, ObjectId id, int maxBytes) throws IOException {
        ObjectLoader loader = reader.open(id);
        if (loader.getSize() > maxBytes) {
            return new Text(null, true);
        }
        byte[] bytes = loader.getBytes();
        if (RawText.isBinary(bytes)) {
            return new Text(null, true);
        }
        return new Text(new String(bytes, StandardCharsets.UTF_8), false);
    }

    private static List<FileChange> changes(Repository repo, RevCommit parent, RevCommit commit) throws IOException {
        try (DiffFormatter formatter = new DiffFormatter(NullOutputStream.INSTANCE)) {
            formatter.setRepository(repo);
            formatter.setDiffComparator(RawTextComparator.DEFAULT);
            formatter.setDetectRenames(true);
            List<FileChange> files = new ArrayList<>();
            for (DiffEntry entry : formatter.scan(parent == null ? null : parent.getTree(), commit.getTree())) {
                int insertions = 0;
                int deletions = 0;
                for (Edit edit : formatter.toFileHeader(entry).toEditList()) {
                    insertions += edit.getLengthB();
                    deletions += edit.getLengthA();
                }
                String path = entry.getChangeType() == DiffEntry.ChangeType.DELETE ? entry.getOldPath() : entry.getNewPath();
                String oldPath = entry.getChangeType() == DiffEntry.ChangeType.ADD ? path : entry.getOldPath();
                files.add(new FileChange(path, oldPath, entry.getChangeType().name(), insertions, deletions));
            }
            return files;
        }
    }

    private static AbstractTreeIterator tree(Repository repo, String revision) throws IOException {
        ObjectId id = repo.resolve(revision + "^{commit}");
        if (id == null) {
            throw new IOException("Unknown revision " + revision);
        }
        try (RevWalk walk = new RevWalk(repo)) {
            CanonicalTreeParser parser = new CanonicalTreeParser();
            parser.reset(repo.newObjectReader(), walk.parseCommit(id).getTree());
            return parser;
        }
    }

    public static final class GitFailed extends RuntimeException {
        public GitFailed(String message) {
            super(message);
        }

        public GitFailed(String message, Throwable cause) {
            super(message, cause);
        }
    }
}

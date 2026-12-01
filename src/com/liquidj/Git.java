package com.liquidj;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs the git command-line tool for the Source Control navigator and reads what it prints.
 * Every method blocks until git finishes or times out, so callers run them off the JavaFX thread.
 * Only the project folder is looked at, because a project can sit inside a bigger repository.
 */
final class Git {

    enum Kind {
        MODIFIED("M"), ADDED("A"), DELETED("D"), RENAMED("R"), UNTRACKED("U"), CONFLICT("C");

        final String letter;

        Kind(String letter) {
            this.letter = letter;
        }
    }

    /**
     * One file in Staged (staged is true) or Changes. A partly staged file is in both.
     * path is relative to the project folder with / separators; renamedFrom is relative to the repository root.
     */
    record Change(Kind kind, String path, String renamedFrom, boolean staged) {}

    /** time is in seconds since 1970; age is git's own wording, like "2 days ago". */
    record Commit(String id, String shortId, String subject, String author, String age, long time) {}

    /** A file a commit changed. Paths are relative to the project folder; oldPath is set for a rename. */
    record CommitFile(Kind kind, String path, String oldPath) {}

    record CommitDetails(String body, List<CommitFile> files) {}

    record History(List<Commit> commits, boolean more) {}

    /** One local branch; current is true for HEAD's branch. */
    record Branch(String name, boolean current) {}

    sealed interface Reading permits Repository, NotInstalled, NotARepository, Failed {}

    /** branch is null when HEAD is detached, and detachedAt is then the short commit id. upstream is null without one. */
    record Repository(String branch, String detachedAt, String upstream, int ahead, int behind,
                      List<Change> changes, History history) implements Reading {}

    record NotInstalled() implements Reading {}

    record NotARepository() implements Reading {}

    record Failed(String message) implements Reading {}

    enum LineKind { SAME, ADDED, REMOVED }

    /** A line of a comparison. oldNumber is 0 for an added line, newNumber is 0 for a removed one. */
    record DiffLine(LineKind kind, int oldNumber, int newNumber, String text) {}

    /** What a comparison shows: the whole file with its changes marked, or why it can't. */
    sealed interface Comparison permits TextComparison, BinaryFile, TooLarge {}

    /** Every line of the file, old and new; empty when only the name or file mode changed. */
    record TextComparison(List<DiffLine> lines) implements Comparison {}

    record BinaryFile() implements Comparison {}

    record TooLarge() implements Comparison {}

    static class GitException extends Exception {
        GitException(String message) {
            super(message);
        }
    }

    static final class NotInstalledException extends GitException {
        NotInstalledException() {
            super("Git is not installed, or it is not on the PATH.");
        }
    }

    /** truncated: git printed more than the caller's limit; out then holds only the start. */
    private record Output(int exitCode, String out, String err, boolean truncated) {
        /** git's own words: stderr, or stdout when stderr is empty (some hooks print there). */
        String message() {
            String text = err.isBlank() ? out.strip() : err.strip();
            return text.isEmpty() ? "git exited with code " + exitCode + "." : text;
        }
    }

    static final int HISTORY_PAGE = 50;
    // Comparisons above this are not shown: the view would be slow and nobody reads that much.
    static final int MAX_COMPARISON_BYTES = 4 * 1024 * 1024;

    private static final Duration READ_TIMEOUT = Duration.ofSeconds(20);
    // Commit hooks may run a build or tests.
    private static final Duration WRITE_TIMEOUT = Duration.ofMinutes(2);
    // A hook can leave a child process holding git's output pipe open after git itself exits.
    private static final long PIPE_GRACE_SECONDS = 5;
    // The project folder, minus out/: the IDE's compiled classes are not part of the project
    // (see JavaRunner.isProjectFile), so they are neither listed nor committed.
    private static final List<String> PROJECT_PATHS = List.of("--", ".", ":(exclude)out");
    private static final String BRANCH_HEADER = "## ";
    private static final String UNBORN = "No commits yet on ";
    private static final String DETACHED = "HEAD (no branch)";
    // Every diff line costs at least two bytes, so this much context always covers the whole file
    // for any output under the size limit: comparisons never have gaps.
    private static final String FULL_CONTEXT = "-U" + (MAX_COMPARISON_BYTES / 2 + 1);
    private static final List<String> DIFF_OPTIONS = List.of(
            "--no-color", "--no-ext-diff", "--no-textconv", "-M", FULL_CONTEXT);
    private static final Pattern HUNK = Pattern.compile("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@");
    // How git itself tells text from binary: a NUL byte near the start.
    private static final int BINARY_SNIFF_BYTES = 8000;

    private Git() {
    }

    /** Status, branch and the newest historyLength commits (more when the user loaded more). */
    static Reading read(Path project, int historyLength) {
        try {
            Output where = run(project, READ_TIMEOUT, null, List.of("rev-parse", "--show-prefix"));
            if (where.exitCode() != 0) {
                // git words "not a git repository" in the user's language, so look for .git instead of parsing it.
                return insideRepository(project) ? new Failed(where.message()) : new NotARepository();
            }
            String prefix = firstLine(where.out());

            List<String> statusArgs = new ArrayList<>(List.of(
                    "status", "--porcelain=v1", "-z", "--branch", "--untracked-files=all"));
            statusArgs.addAll(PROJECT_PATHS);
            Output status = check(run(project, READ_TIMEOUT, null, statusArgs));
            String[] entries = status.out().split("\0", -1);
            String header = entries[0];
            if (!header.startsWith(BRANCH_HEADER)) {
                return new Failed("Unexpected output from git status: " + header);
            }
            List<Change> changes = parseChanges(entries, prefix);
            String branchLine = header.substring(BRANCH_HEADER.length());

            if (branchLine.equals(DETACHED)) {
                String id = firstLine(check(run(project, READ_TIMEOUT, null,
                        List.of("rev-parse", "--short", "HEAD"))).out());
                return new Repository(null, id, null, 0, 0, changes, history(project, 0, historyLength));
            }
            boolean unborn = branchLine.startsWith(UNBORN);
            if (unborn) {
                branchLine = branchLine.substring(UNBORN.length());
            }
            return branch(branchLine, changes,
                    unborn ? new History(List.of(), false) : history(project, 0, historyLength));
        } catch (NotInstalledException e) {
            return new NotInstalled();
        } catch (GitException e) {
            return new Failed(e.getMessage());
        } catch (RuntimeException e) {
            return new Failed("Could not read git's output: " + e);
        }
    }

    /** Creates a repository in the folder. */
    static void init(Path folder) throws GitException {
        check(run(folder, WRITE_TIMEOUT, null, List.of("init")));
    }

    /** Local branches, most recently committed first. Empty before the first commit. */
    static List<Branch> branches(Path project) throws GitException {
        Output listed = check(run(project, READ_TIMEOUT, null, List.of(
                "for-each-ref", "--sort=-committerdate", "--format=%(HEAD)%00%(refname:short)", "refs/heads")));
        List<Branch> result = new ArrayList<>();
        for (String line : listed.out().split("\n")) {
            int sep = line.indexOf('\0');
            if (sep < 0) {
                continue;
            }
            boolean current = line.substring(0, sep).trim().equals("*");
            String name = line.substring(sep + 1).strip();
            if (!name.isEmpty()) {
                result.add(new Branch(name, current));
            }
        }
        return List.copyOf(result);
    }

    /** Switches HEAD to an existing local branch; Git refuses if local changes would be overwritten. */
    static void switchBranch(Path project, String name) throws GitException {
        check(run(project, WRITE_TIMEOUT, null, List.of("switch", "--", name)));
    }

    /** Creates and switches to a new local branch after validating the branch name with Git. */
    static void createBranch(Path project, String name) throws GitException {
        Output valid = run(project, READ_TIMEOUT, null, List.of("check-ref-format", "--branch", name));
        if (valid.exitCode() != 0) {
            throw new GitException("'" + name + "' is not a valid Git branch name.");
        }
        check(run(project, WRITE_TIMEOUT, null, List.of("switch", "-c", name)));
    }

    /**
     * Commits what is staged in the project folder, or, with all, stages every change in it first.
     * Returns the new commit's short id.
     */
    static String commit(Path project, String message, boolean all) throws GitException {
        String prefix = prefix(project);
        List<String> commit = new ArrayList<>(List.of("commit", "--file=-"));
        if (all) {
            List<String> add = new ArrayList<>(List.of("add", "-A"));
            add.addAll(PROJECT_PATHS);
            check(run(project, WRITE_TIMEOUT, null, add));
            // Inside a bigger repository, paths keep the commit to this folder even if other files are staged.
            // At the repository root a plain commit is the same thing, and it can also conclude a merge,
            // which git refuses to do as a commit limited to paths.
            if (!prefix.isEmpty()) {
                commit.addAll(PROJECT_PATHS);
            } else {
                refuseHiddenStaged(project, prefix);
            }
        } else {
            // A commit limited to paths would take those files as they are on disk, not as staged,
            // so a staged-only commit can't be limited.
            refuseHiddenStaged(project, prefix);
        }
        check(run(project, WRITE_TIMEOUT, message, commit));
        return firstLine(check(run(project, READ_TIMEOUT, null, List.of("rev-parse", "--short", "HEAD"))).out());
    }

    /** Whether git knows who is committing. A new PC has no name or email set, and git refuses to commit. */
    static boolean hasIdentity(Path project) throws GitException {
        // git var applies the same check as commit: config, GIT_AUTHOR_* variables, or a usable guess.
        for (String ident : List.of("GIT_AUTHOR_IDENT", "GIT_COMMITTER_IDENT")) {
            if (run(project, READ_TIMEOUT, null, List.of("var", ident)).exitCode() != 0) {
                return false;
            }
        }
        return true;
    }

    /** Saves the name and email for every repository on this PC (git config --global), as git suggests. */
    static void setIdentity(Path project, String name, String email) throws GitException {
        check(run(project, WRITE_TIMEOUT, null, List.of("config", "--global", "user.name", name)));
        check(run(project, WRITE_TIMEOUT, null, List.of("config", "--global", "user.email", email)));
    }

    static void stage(Path project, Change change) throws GitException {
        check(run(project, WRITE_TIMEOUT, null, List.of("add", "-A", "--", literal(change.path()))));
    }

    static void stageAll(Path project) throws GitException {
        List<String> add = new ArrayList<>(List.of("add", "-A"));
        add.addAll(PROJECT_PATHS);
        check(run(project, WRITE_TIMEOUT, null, add));
    }

    /** Unstages everything in the project folder (minus out/); staged files outside it stay staged. */
    static void unstageAll(Path project) throws GitException {
        List<String> reset = new ArrayList<>(List.of("reset", "-q"));
        reset.addAll(PROJECT_PATHS);
        check(run(project, WRITE_TIMEOUT, null, reset));
    }

    /** Takes the changes out of the next commit; the file on disk keeps them. Works before the first commit too. */
    static void unstage(Path project, Change change) throws GitException {
        List<String> reset = new ArrayList<>(List.of("reset", "-q", "--", literal(change.path())));
        // A rename is a delete of the old path plus an add; both halves are unstaged.
        if (change.renamedFrom() != null) {
            reset.add(":(top,literal)" + change.renamedFrom());
        }
        check(run(project, WRITE_TIMEOUT, null, reset));
    }

    /** Removes the file from the repository but keeps it on disk; the next commit records the removal. */
    static void stopTracking(Path project, Change change) throws GitException {
        // -f: a staged version that differs from both the commit and the disk would otherwise block it.
        // The file on disk is never touched with --cached.
        check(run(project, WRITE_TIMEOUT, null,
                List.of("rm", "--cached", "-r", "-f", "-q", "--", literal(change.path()))));
    }

    /** Puts the file back as it is staged (or as last committed when nothing is staged). Changes on disk are lost. */
    static void discard(Path project, Change change) throws GitException {
        check(run(project, WRITE_TIMEOUT, null, List.of("restore", "--worktree", "--", literal(change.path()))));
    }

    /** Newest first, skipping the first skip commits that touch the project folder. */
    static History history(Path project, int skip, int count) throws GitException {
        List<String> args = new ArrayList<>(List.of("log", "--skip=" + skip,
                "-n", String.valueOf(count + 1), "-z", "--no-show-signature",
                "--format=%H%x1f%h%x1f%s%x1f%an%x1f%ar%x1f%at"));
        args.addAll(PROJECT_PATHS);
        Output log = check(run(project, READ_TIMEOUT, null, args));
        List<Commit> commits = new ArrayList<>();
        for (String record : log.out().split("\0")) {
            String[] fields = record.split("\u001f", -1);
            if (fields.length == 6) {
                commits.add(new Commit(fields[0].strip(), fields[1], fields[2], fields[3], fields[4],
                        Long.parseLong(fields[5].strip())));
            }
        }
        boolean more = commits.size() > count;
        return new History(List.copyOf(more ? commits.subList(0, count) : commits), more);
    }

    /** The message body (without the subject line) and the files in the project folder that the commit changed. */
    static CommitDetails details(Path project, String id) throws GitException {
        String body = check(run(project, READ_TIMEOUT, null,
                List.of("show", "-s", "--no-show-signature", "--format=%b", id))).out().strip();
        // A merge is shown against its first parent: what the merge brought into the branch.
        Output names = check(run(project, READ_TIMEOUT, null, List.of("show", "--relative", "--format=",
                "--no-show-signature", "--name-status", "-z", "-M", "--diff-merges=first-parent", id)));
        List<CommitFile> files = new ArrayList<>();
        String[] fields = names.out().split("\0");
        for (int i = 0; i + 1 < fields.length; i++) {
            String code = fields[i].strip();
            if (code.isEmpty()) {
                continue;
            }
            char letter = code.charAt(0);
            if (letter == 'R' || letter == 'C') {
                String from = fields[++i];
                if (i + 1 >= fields.length) {
                    break;
                }
                String to = fields[++i];
                files.add(letter == 'R' ? new CommitFile(Kind.RENAMED, to, from) : new CommitFile(Kind.ADDED, to, null));
            } else {
                files.add(new CommitFile(letter == 'A' ? Kind.ADDED : letter == 'D' ? Kind.DELETED : Kind.MODIFIED,
                        fields[++i], null));
            }
        }
        return new CommitDetails(body, files);
    }

    /** The file as the commit left it, compared with the commit before (an empty file for the first commit). */
    static Comparison compare(Path project, String id, CommitFile file) throws GitException {
        List<String> args = new ArrayList<>(List.of("show", "--relative", "--format=", "--no-show-signature",
                "--diff-merges=first-parent"));
        args.addAll(DIFF_OPTIONS);
        args.addAll(List.of(id, "--", literal(file.path())));
        if (file.oldPath() != null) {
            args.add(literal(file.oldPath()));
        }
        Comparison comparison = comparison(check(runCapped(project, args)));
        // Only the name or file mode changed: show the file as the commit left it.
        if (isEmpty(comparison) && file.kind() != Kind.DELETED) {
            return unchanged(project, id + ":./" + file.path());
        }
        return comparison;
    }

    /** Staged: what the next commit adds to the last one. Changes: what is on disk but not staged yet. */
    static Comparison compare(Path project, Change change) throws GitException {
        if (change.kind() == Kind.UNTRACKED) {
            return textFile(project.resolve(change.path()), LineKind.ADDED);
        }
        List<String> args = new ArrayList<>(List.of("diff"));
        if (change.staged()) {
            args.add("--cached");
        }
        args.addAll(DIFF_OPTIONS);
        args.addAll(List.of("--", literal(change.path())));
        if (change.renamedFrom() != null) {
            args.add(":(top,literal)" + change.renamedFrom());
        }
        Comparison comparison = comparison(check(runCapped(project, args)));
        if (isEmpty(comparison) && change.kind() != Kind.DELETED) {
            // Staged: the version in the index. Changes: the file on disk.
            return change.staged() ? unchanged(project, ":./" + change.path())
                    : textFile(project.resolve(change.path()), LineKind.SAME);
        }
        return comparison;
    }

    private static boolean isEmpty(Comparison comparison) {
        return comparison instanceof TextComparison text && text.lines().isEmpty();
    }

    /** A stored version of a file, like "HEAD:./src/Main.java", with every line unchanged. */
    private static Comparison unchanged(Path project, String object) throws GitException {
        Output blob = check(runCapped(project, List.of("cat-file", "blob", object)));
        return blob.truncated() ? new TooLarge() : text(blob.out().getBytes(StandardCharsets.UTF_8), LineKind.SAME);
    }

    /** A file on disk with every line of one kind: ADDED for a file git has never seen. */
    private static Comparison textFile(Path file, LineKind kind) throws GitException {
        byte[] bytes;
        try {
            if (Files.size(file) > MAX_COMPARISON_BYTES) {
                return new TooLarge();
            }
            bytes = Files.readAllBytes(file);
        } catch (IOException e) {
            throw new GitException("Could not read " + file.getFileName() + ": " + e.getMessage());
        }
        return text(bytes, kind);
    }

    private static Comparison text(byte[] bytes, LineKind kind) {
        for (int i = 0; i < Math.min(bytes.length, BINARY_SNIFF_BYTES); i++) {
            if (bytes[i] == 0) {
                return new BinaryFile();
            }
        }
        String text = new String(bytes, StandardCharsets.UTF_8).replace("\r\n", "\n");
        if (text.endsWith("\n")) {
            text = text.substring(0, text.length() - 1);
        }
        List<DiffLine> lines = new ArrayList<>();
        if (!text.isEmpty() || bytes.length > 0) {
            String[] split = text.split("\n", -1);
            for (int i = 0; i < split.length; i++) {
                lines.add(new DiffLine(kind, kind == LineKind.ADDED ? 0 : i + 1, i + 1, split[i]));
            }
        }
        return new TextComparison(lines);
    }

    /**
     * Reads a unified diff with full context. Hunk headers give the line counts, so lines are taken by
     * count, not by their first character alone (diff.suppressBlankEmpty prints blank context lines empty).
     */
    private static Comparison comparison(Output diff) {
        if (diff.truncated()) {
            return new TooLarge();
        }
        List<DiffLine> lines = new ArrayList<>();
        int oldNumber = 0;
        int newNumber = 0;
        int oldLeft = 0;
        int newLeft = 0;
        for (String raw : diff.out().split("\n", -1)) {
            // Lines of a file with Windows line endings keep their \r in the diff.
            String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
            if (oldLeft > 0 || newLeft > 0) {
                char sign = line.isEmpty() ? ' ' : line.charAt(0);
                String text = line.isEmpty() ? "" : line.substring(1);
                if (sign == ' ' && oldLeft > 0 && newLeft > 0) {
                    lines.add(new DiffLine(LineKind.SAME, oldNumber++, newNumber++, text));
                    oldLeft--;
                    newLeft--;
                } else if (sign == '-' && oldLeft > 0) {
                    lines.add(new DiffLine(LineKind.REMOVED, oldNumber++, 0, text));
                    oldLeft--;
                } else if (sign == '+' && newLeft > 0) {
                    lines.add(new DiffLine(LineKind.ADDED, 0, newNumber++, text));
                    newLeft--;
                }
                // "\ No newline at end of file" sits between lines and is skipped.
                continue;
            }
            Matcher hunk = HUNK.matcher(line);
            if (hunk.find()) {
                oldNumber = Integer.parseInt(hunk.group(1));
                oldLeft = hunk.group(2) == null ? 1 : Integer.parseInt(hunk.group(2));
                newNumber = Integer.parseInt(hunk.group(3));
                newLeft = hunk.group(4) == null ? 1 : Integer.parseInt(hunk.group(4));
                // An empty side starts "at" line 0; its first line is 1.
                oldNumber = Math.max(oldNumber, 1);
                newNumber = Math.max(newNumber, 1);
            } else if (line.startsWith("Binary files ") || line.startsWith("GIT binary patch")) {
                return new BinaryFile();
            }
        }
        return new TextComparison(lines);
    }

    /** Porcelain v1 with -z: "XY path", and for a rename or copy a second field with the old path. */
    private static List<Change> parseChanges(String[] entries, String prefix) {
        List<Change> changes = new ArrayList<>();
        for (int i = 1; i < entries.length && !entries[i].isEmpty(); i++) {
            String entry = entries[i];
            char x = entry.charAt(0);
            char y = entry.charAt(1);
            String path = entry.substring(3);
            String renamedFrom = null;
            if (x == 'R' || x == 'C' || y == 'R' || y == 'C') {
                renamedFrom = entries[++i];
            }
            if (!path.startsWith(prefix)) {
                continue;
            }
            // An untracked folder that holds its own repository is listed with a trailing slash.
            String relative = path.substring(prefix.length());
            if (relative.endsWith("/")) {
                relative = relative.substring(0, relative.length() - 1);
            }
            if (x == '?') {
                changes.add(new Change(Kind.UNTRACKED, relative, null, false));
            } else if (x == 'U' || y == 'U' || (x == 'A' && y == 'A') || (x == 'D' && y == 'D')) {
                // Staging a conflicted file is how it is marked resolved, so it sits in Changes.
                changes.add(new Change(Kind.CONFLICT, relative, null, false));
            } else {
                if (x != ' ') {
                    Kind kind = kindOf(x);
                    changes.add(new Change(kind, relative, kind == Kind.RENAMED ? renamedFrom : null, true));
                }
                if (y != ' ') {
                    Kind kind = kindOf(y);
                    changes.add(new Change(kind, relative, kind == Kind.RENAMED && x == ' ' ? renamedFrom : null, false));
                }
            }
        }
        return changes;
    }

    /** One status column: M, T (file type changed), A, D, R, or C (a copy, which adds a file). */
    private static Kind kindOf(char column) {
        return switch (column) {
            case 'A', 'C' -> Kind.ADDED;
            case 'D' -> Kind.DELETED;
            case 'R' -> Kind.RENAMED;
            default -> Kind.MODIFIED;
        };
    }

    /** "main", "main...origin/main", then optionally " [ahead 1, behind 2]" or " [gone]". Branch names can't hold spaces. */
    private static Repository branch(String line, List<Change> changes, History history) {
        int ahead = 0;
        int behind = 0;
        int bracket = line.indexOf(" [");
        if (bracket >= 0 && line.endsWith("]")) {
            for (String part : line.substring(bracket + 2, line.length() - 1).split(", ")) {
                if (part.startsWith("ahead ")) {
                    ahead = Integer.parseInt(part.substring("ahead ".length()));
                } else if (part.startsWith("behind ")) {
                    behind = Integer.parseInt(part.substring("behind ".length()));
                }
            }
            line = line.substring(0, bracket);
        }
        int dots = line.indexOf("...");
        String name = dots >= 0 ? line.substring(0, dots) : line;
        String upstream = dots >= 0 ? line.substring(dots + 3) : null;
        return new Repository(name, null, upstream, ahead, behind, changes, history);
    }

    /**
     * A commit not limited to paths takes everything staged, so it is refused when that includes files
     * the pane does not show: outside the project folder, or in out/.
     */
    private static void refuseHiddenStaged(Path project, String prefix) throws GitException {
        Output staged = check(run(project, READ_TIMEOUT, null, List.of("diff", "--cached", "--name-only", "-z")));
        for (String path : staged.out().split("\0")) {
            if (!path.isEmpty() && (!path.startsWith(prefix) || path.startsWith(prefix + "out/"))) {
                throw new GitException("Files outside this project folder are staged too, for example "
                        + path + ". Unstage or commit them with another Git tool first, "
                        + "so they don't end up in this commit.");
            }
        }
    }

    private static String prefix(Path project) throws GitException {
        return firstLine(check(run(project, READ_TIMEOUT, null, List.of("rev-parse", "--show-prefix"))).out());
    }

    /** A path relative to the project, taken as written: no wildcards, so names with * or [ ] work. */
    private static String literal(String path) {
        return ":(literal)" + path;
    }

    private static boolean insideRepository(Path folder) {
        for (Path dir = folder.toAbsolutePath(); dir != null; dir = dir.getParent()) {
            if (Files.exists(dir.resolve(".git"))) {
                return true;
            }
        }
        return false;
    }

    private static Output check(Output output) throws GitException {
        if (output.exitCode() != 0) {
            throw new GitException(output.message());
        }
        return output;
    }

    private static String firstLine(String text) {
        int end = text.indexOf('\n');
        return (end < 0 ? text : text.substring(0, end)).replace("\r", "");
    }

    private static Output run(Path dir, Duration timeout, String input, List<String> args) throws GitException {
        return run(dir, timeout, input, args, Integer.MAX_VALUE);
    }

    private static Output runCapped(Path dir, List<String> args) throws GitException {
        return run(dir, READ_TIMEOUT, null, args, MAX_COMPARISON_BYTES);
    }

    /**
     * Runs git in dir. input, when not null, is written to git's standard input; otherwise standard
     * input is closed at once, and GIT_TERMINAL_PROMPT=0 stops git from asking for anything.
     * --no-optional-locks keeps status from writing the index, so it never blocks another git process.
     * Standard output past limit bytes is read and dropped, so git still finishes normally.
     */
    private static Output run(Path dir, Duration timeout, String input, List<String> args, int limit)
            throws GitException {
        if (!Files.isDirectory(dir)) {
            throw new GitException("Folder not found: " + dir);
        }
        List<String> command = new ArrayList<>(List.of(Bundled.git(), "--no-optional-locks", "-c", "core.quotepath=off"));
        command.addAll(args);
        ProcessBuilder builder = new ProcessBuilder(command).directory(dir.toFile());
        builder.environment().put("GIT_TERMINAL_PROMPT", "0");
        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            throw new NotInstalledException();
        }
        Future<Captured> out = drain(process.getInputStream(), limit);
        Future<Captured> err = drain(process.getErrorStream(), Integer.MAX_VALUE);
        try (OutputStream stdin = process.getOutputStream()) {
            if (input != null) {
                stdin.write(input.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            // git exited before reading its input; its exit code and message say why.
        }
        try {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                kill(process);
                throw new GitException("git " + args.get(0) + " did not finish within "
                        + timeout.toSeconds() + " seconds and was stopped.");
            }
            Captured stdout = captured(out, process);
            return new Output(process.exitValue(), stdout.text(), captured(err, process).text(), stdout.truncated());
        } catch (InterruptedException e) {
            kill(process);
            Thread.currentThread().interrupt();
            throw new GitException("git " + args.get(0) + " was interrupted.");
        }
    }

    private record Captured(String text, boolean truncated) {}

    private static Future<Captured> drain(InputStream stream, int limit) {
        FutureTask<Captured> task = new FutureTask<>(() -> {
            try (stream) {
                byte[] kept = stream.readNBytes(limit);
                boolean truncated = stream.transferTo(OutputStream.nullOutputStream()) > 0;
                return new Captured(new String(kept, StandardCharsets.UTF_8), truncated);
            }
        });
        Thread.ofVirtual().name("liquidj-git-pipe").start(task);
        return task;
    }

    private static Captured captured(Future<Captured> pipe, Process process) throws GitException, InterruptedException {
        try {
            return pipe.get(PIPE_GRACE_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            kill(process);
            throw new GitException("git finished, but a process it started kept running. It was stopped.");
        } catch (ExecutionException e) {
            throw new GitException("Could not read git's output: " + e.getCause().getMessage());
        }
    }

    /** Hooks run as children of git; on Windows killing git alone would leave them running. */
    private static void kill(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }
}

package com.liquidj;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Compiles a project with javac and runs one class with java, both as child processes.
 * Listener methods are called on background threads; the caller moves results to its UI thread.
 */
final class JavaRunner {

    /** Lines the IDE writes about the build or the run, everything javac prints, and the program's own streams. */
    enum Channel { BUILD_INFO, COMPILER, RUN_INFO, OUT, ERR }

    enum Status { COMPILED, RAN, COMPILE_FAILED, STOPPED, FAILED_TO_START }

    /** line is 1-based; column is 1-based, or 0 when javac did not point at one. */
    record Diagnostic(Path file, int line, int column, boolean error, String message) {}

    record Result(Status status, int exitCode, long compileMillis, List<Diagnostic> diagnostics, String message) {}

    interface Listener {
        void output(Channel channel, String text);

        void finished(Result result);
    }

    // javac prints "src\Main.java:5: error: ';' expected" followed by the source line and a caret line.
    private static final Pattern DIAGNOSTIC =
            Pattern.compile("^(.+\\.java):(\\d+): (error|warning): (.+)$", Pattern.MULTILINE);
    private static final Pattern PACKAGE = Pattern.compile("^\\s*package\\s+([\\w.]+)\\s*;", Pattern.MULTILINE);
    private static final Pattern MAIN_METHOD = Pattern.compile("\\bstatic\\s+void\\s+main\\s*\\(");

    private final AtomicBoolean busy = new AtomicBoolean(false);
    private volatile boolean stopRequested;
    private volatile Process process;
    private volatile Writer programInput;

    boolean isBusy() {
        return busy.get();
    }

    /** Starts a build. With a null mainClass it only compiles. */
    void start(Path projectDir, String mainClass, Listener listener) {
        if (!busy.compareAndSet(false, true)) {
            throw new IllegalStateException("A build is already running");
        }
        stopRequested = false;
        Thread worker = new Thread(() -> {
            Result result = build(projectDir, mainClass, listener);
            busy.set(false);
            listener.finished(result);
        }, "liquidj-build");
        worker.setDaemon(true);
        worker.start();
    }

    void stop() {
        stopRequested = true;
        Process running = process;
        if (running != null) {
            running.destroyForcibly();
        }
    }

    /** Sends one line to the running program's standard input. Returns false when no program is reading. */
    boolean sendInput(String line) {
        Writer input = programInput;
        if (input == null) {
            return false;
        }
        try {
            input.write(line);
            input.write(System.lineSeparator());
            input.flush();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Dot-files and out/ (the IDE's compiled classes) are not part of the project: Files does not show
     * them and the build does not compile them. Everything else is, so what you see is what gets built.
     */
    static boolean isProjectFile(Path path) {
        Path name = path.getFileName();
        if (name == null) {
            return true;
        }
        return !name.toString().startsWith(".") && !(name.toString().equals("out") && Files.isDirectory(path));
    }

    /** Where New Java File puts files and where package names start: src/ when the project has one. */
    static Path sourceRoot(Path projectDir) {
        Path src = projectDir.resolve("src");
        return Files.isDirectory(src) ? src : projectDir;
    }

    /** The fully qualified class to run for this file, if the file declares a main method. */
    static Optional<String> mainClassOf(Path file) {
        String fileName = file.getFileName().toString();
        if (!fileName.endsWith(".java")) {
            return Optional.empty();
        }
        String code;
        try {
            code = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return Optional.empty();
        }
        String bare = JavaSyntax.maskCommentsAndLiterals(code);
        if (!MAIN_METHOD.matcher(bare).find()) {
            return Optional.empty();
        }
        String simpleName = fileName.substring(0, fileName.length() - ".java".length());
        Matcher pkg = PACKAGE.matcher(bare);
        return Optional.of(pkg.find() ? pkg.group(1) + "." + simpleName : simpleName);
    }

    static List<String> mainClasses(Path projectDir) {
        try {
            return javaFiles(projectDir).stream()
                    .map(JavaRunner::mainClassOf)
                    .flatMap(Optional::stream)
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private Result build(Path projectDir, String mainClass, Listener listener) {
        Path outDir = projectDir.resolve("out");
        long compileMillis = 0;
        try {
            List<Path> sources = javaFiles(projectDir);
            if (sources.isEmpty()) {
                return failedToStart("No .java files found in " + projectDir + ".");
            }
            Files.createDirectories(outDir);

            List<String> javac = new ArrayList<>(List.of(tool("javac"), "-encoding", "UTF-8",
                    "-J-Dstdout.encoding=UTF-8", "-J-Dstderr.encoding=UTF-8", "-d", "out"));
            sources.forEach(source -> javac.add(projectDir.relativize(source).toString()));
            listener.output(Channel.BUILD_INFO, "javac -d out (" + plural(sources.size(), "file") + ")\n");

            long started = System.nanoTime();
            StringBuilder compilerText = new StringBuilder();
            int javacExit = runProcess(javac, projectDir, listener, compilerText, false);
            compileMillis = (System.nanoTime() - started) / 1_000_000;
            if (stopRequested) {
                return stopped(compileMillis);
            }

            List<Diagnostic> diagnostics = parseDiagnostics(compilerText.toString(), projectDir);
            if (javacExit != 0) {
                return new Result(Status.COMPILE_FAILED, javacExit, compileMillis, diagnostics, null);
            }
            if (mainClass == null) {
                return new Result(Status.COMPILED, 0, compileMillis, diagnostics, null);
            }

            listener.output(Channel.RUN_INFO, "java -cp out " + mainClass + "\n");
            List<String> java = List.of(tool("java"), "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                    "-cp", "out", mainClass);
            int exitCode = runProcess(java, projectDir, listener, null, true);
            if (stopRequested) {
                return stopped(compileMillis);
            }
            return new Result(Status.RAN, exitCode, compileMillis, diagnostics, null);
        } catch (IOException e) {
            return failedToStart(e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return stopped(compileMillis);
        }
    }

    private int runProcess(List<String> command, Path workingDir, Listener listener,
                           StringBuilder capture, boolean program) throws IOException, InterruptedException {
        Process started;
        try {
            started = new ProcessBuilder(command).directory(workingDir.toFile()).start();
        } catch (IOException e) {
            throw new IOException("Could not start " + Path.of(command.get(0)).getFileName()
                    + ". Liquid-J needs a JDK (21 or newer) that includes javac and java.", e);
        }
        process = started;
        if (stopRequested) {
            // stop() ran between the stopRequested check and process creation.
            started.destroyForcibly();
        }
        if (program) {
            programInput = new OutputStreamWriter(started.getOutputStream(), StandardCharsets.UTF_8);
        }
        Thread out = pump(started.getInputStream(), program ? Channel.OUT : Channel.COMPILER, listener, capture);
        Thread err = pump(started.getErrorStream(), program ? Channel.ERR : Channel.COMPILER, listener, capture);
        try {
            int exitCode = started.waitFor();
            out.join();
            err.join();
            return exitCode;
        } catch (InterruptedException e) {
            started.destroyForcibly();
            throw e;
        } finally {
            programInput = null;
            process = null;
        }
    }

    /** Reads a stream in chunks, not lines, so prompts printed without a newline still show up. */
    private static Thread pump(InputStream stream, Channel channel, Listener listener, StringBuilder capture) {
        Thread reader = new Thread(() -> {
            char[] buffer = new char[4096];
            try (Reader in = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
                int count;
                while ((count = in.read(buffer)) != -1) {
                    String text = new String(buffer, 0, count);
                    if (capture != null) {
                        synchronized (capture) {
                            capture.append(text);
                        }
                    }
                    listener.output(channel, text);
                }
            } catch (IOException e) {
                // The pipe closes when the process is killed; there is nothing left to read.
            }
        }, "liquidj-" + channel.name().toLowerCase());
        reader.setDaemon(true);
        reader.start();
        return reader;
    }

    /** Every .java file that Files shows, in or outside src/. Hidden folders and out/ are not entered. */
    private static List<Path> javaFiles(Path projectDir) throws IOException {
        List<Path> found = new ArrayList<>();
        Files.walkFileTree(projectDir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) {
                return dir.equals(projectDir) || isProjectFile(dir) ? FileVisitResult.CONTINUE : FileVisitResult.SKIP_SUBTREE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (attributes.isRegularFile() && isProjectFile(file) && file.getFileName().toString().endsWith(".java")) {
                    found.add(file);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException e) {
                // A folder that cannot be read is left out of the build, as it is left out of Files.
                return FileVisitResult.CONTINUE;
            }
        });
        Collections.sort(found);
        return found;
    }

    private static List<Diagnostic> parseDiagnostics(String compilerText, Path projectDir) {
        List<Diagnostic> diagnostics = new ArrayList<>();
        Matcher match = DIAGNOSTIC.matcher(compilerText);
        while (match.find()) {
            diagnostics.add(new Diagnostic(
                    projectDir.resolve(match.group(1).trim()).normalize(),
                    Integer.parseInt(match.group(2)),
                    caretColumn(compilerText, match.end()),
                    match.group(3).equals("error"),
                    match.group(4).trim()));
        }
        return diagnostics;
    }

    /**
     * javac prints the source line and then a line with "^" under the error. It copies the source's
     * tabs into that line, so the caret's index is the column in the source line. 0 when there is none.
     */
    private static int caretColumn(String compilerText, int headerEnd) {
        List<String> next = compilerText.substring(headerEnd).lines().skip(1).limit(2).toList();
        if (next.size() < 2) {
            return 0;
        }
        String caretLine = next.get(1);
        int caret = caretLine.indexOf('^');
        return caret >= 0 && caretLine.substring(0, caret).isBlank() ? caret + 1 : 0;
    }

    /** Prefers the javac/java next to the JVM running the IDE, then falls back to PATH. */
    private static String tool(String name) {
        String executable = System.getProperty("os.name").startsWith("Windows") ? name + ".exe" : name;
        Path bundled = Path.of(System.getProperty("java.home"), "bin", executable);
        return Files.isExecutable(bundled) ? bundled.toString() : name;
    }

    private static Result failedToStart(String message) {
        return new Result(Status.FAILED_TO_START, -1, 0, List.of(), message);
    }

    private static Result stopped(long compileMillis) {
        return new Result(Status.STOPPED, -1, compileMillis, List.of(), null);
    }

    static String plural(long count, String noun) {
        return count + " " + noun + (count == 1 ? "" : "s");
    }
}

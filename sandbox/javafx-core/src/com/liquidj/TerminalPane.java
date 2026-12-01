package com.liquidj;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import javafx.application.Platform;
import javafx.scene.Node;

import org.fxmisc.flowless.VirtualizedScrollPane;

/**
 * A shell in the project folder: cmd.exe on Windows, the login shell elsewhere. It runs over plain
 * pipes, not a terminal emulator, so commands, javac/java and programs that read input work, while
 * full-screen programs and Tab completion do not. The IDE's JDK comes first on PATH, so javac and
 * java here are the same ones Run uses. Commands are typed in place after the prompt.
 */
final class TerminalPane {

    private static final boolean WINDOWS = System.getProperty("os.name", "").startsWith("Windows");
    private static final int MAX_CHARS = 200_000;
    private static final int MAX_HISTORY = 100;
    // cmd's prompt: a path ending in ">" with nothing after it, alone on the last line.
    private static final Pattern CMD_PROMPT = Pattern.compile("(?:^|\\n)(?:[A-Za-z]:|\\\\\\\\)[^\\n>]*>$");
    // Colour and cursor codes some programs print; there is no emulator to obey them.
    private static final Pattern ESCAPES = Pattern.compile("\\u001B\\[[0-9;?]*[ -/]*[@-~]|\\u001B\\][^\\u0007]*\\u0007");

    private record Chunk(String text, boolean error, int generation) {}

    private final TranscriptArea output = new TranscriptArea("terminal-input", new TranscriptArea.Handler() {
        @Override
        public boolean submit(String line) {
            send(line);
            return true;
        }

        @Override
        public String history(int step) {
            return recall(step);
        }

        @Override
        public void interrupt() {
            TerminalPane.this.interrupt();
        }
    });
    private final Node root;
    private final List<Chunk> pending = new ArrayList<>();
    private final List<String> history = new ArrayList<>();
    private int historyIndex;
    // The end of the output, enough to see whether cmd is showing its prompt.
    private final StringBuilder tail = new StringBuilder();
    private Path folder;
    private Process shell;
    private Writer shellInput;
    // Bumped whenever the shell is replaced, so output still arriving from the old one is dropped.
    private int generation;

    TerminalPane() {
        output.setId("terminal-output");
        output.getStyleClass().add("terminal-output");
        output.setStyle("-fx-font-family: '" + EditorTabs.CODE_FONT_FAMILY + "';");
        // Typing after a closed shell starts a new one, so input is always on.
        output.setInputEnabled(true);

        root = new VirtualizedScrollPane<>(output);
        root.getStyleClass().addAll("terminal", "transcript");
    }

    Node node() {
        return root;
    }

    String text() {
        return output.getText();
    }

    /** Starts the shell the first time the terminal is shown, and puts the caret after the prompt. */
    void show() {
        if (!isAlive()) {
            start();
        }
        focusInput();
    }

    /** Later, not now: during a tab switch the terminal is not visible yet, and a hidden node ignores focus. */
    void focusInput() {
        Platform.runLater(output::focusInput);
    }

    /** A running shell moves to the new folder (a new shell starts there); otherwise it starts there later. */
    void setFolder(Path newFolder) {
        if (newFolder == null || newFolder.equals(folder)) {
            return;
        }
        folder = newFolder;
        if (isAlive()) {
            restart();
        }
    }

    /**
     * Ends whatever the shell is running (like Ctrl+C), and keeps the shell. cmd's own console host
     * (conhost.exe) is spared: without it every later console program, java included, exits at once
     * and prints nothing.
     */
    void interrupt() {
        Process running = shell;
        if (running == null) {
            return;
        }
        running.children().filter(child -> !isConsoleHost(child)).forEach(child -> {
            child.descendants().forEach(ProcessHandle::destroyForcibly);
            child.destroyForcibly();
        });
    }

    private static boolean isConsoleHost(ProcessHandle process) {
        return WINDOWS && process.info().command()
                .map(command -> Path.of(command).getFileName().toString().equalsIgnoreCase("conhost.exe"))
                .orElse(false);
    }

    void restart() {
        dispose();
        output.clearOutput();
        tail.setLength(0);
        start();
    }

    /** Clears the text; the prompt and a half-typed command stay, so it is clear the shell is still there. */
    void clear() {
        output.clearOutput();
        String shown = tail.toString();
        int lastLine = shown.lastIndexOf('\n') + 1;
        if (atPrompt()) {
            output.appendOutput(shown.substring(lastLine), "terminal-out");
        }
    }

    /** Ends the shell and everything it started. Called on exit and before a restart. */
    void dispose() {
        generation++;
        Process old = shell;
        shell = null;
        shellInput = null;
        if (old != null) {
            old.descendants().forEach(ProcessHandle::destroyForcibly);
            old.destroyForcibly();
        }
    }

    private boolean isAlive() {
        return shell != null && shell.isAlive();
    }

    private void start() {
        int thisShell = ++generation;
        Path workingDir = folder != null ? folder : Path.of(System.getProperty("user.home"));
        ProcessBuilder builder = new ProcessBuilder(command()).directory(workingDir.toFile());
        Map<String, String> env = builder.environment();
        String jdkBin = Path.of(System.getProperty("java.home"), "bin").toString();
        // A packaged IDE's own Git comes before any installed one, like its JDK.
        Path bundledGit = Bundled.gitHome();
        String path = jdkBin + java.io.File.pathSeparator
                + (bundledGit == null ? "" : bundledGit.resolve("cmd") + java.io.File.pathSeparator)
                + env.getOrDefault("PATH", "");
        // Git for Windows ships ls, cat, grep and friends. They go last, so Windows' own find and sort still win.
        Path unixTools = WINDOWS ? gitUnixTools(path) : null;
        env.put("PATH", unixTools == null ? path : path + java.io.File.pathSeparator + unixTools);
        try {
            shell = builder.start();
        } catch (IOException e) {
            shell = null;
            output.appendOutput("Could not start " + command().get(0) + ": " + e.getMessage() + "\n", "terminal-err");
            return;
        }
        shellInput = new OutputStreamWriter(shell.getOutputStream(), StandardCharsets.UTF_8);
        pump(shell.getInputStream(), false, thisShell);
        pump(shell.getErrorStream(), true, thisShell);
        shell.onExit().thenRun(() -> Platform.runLater(() -> {
            if (thisShell == generation) {
                output.appendOutput("\nThe terminal closed. Press Enter to start a new one.\n", "terminal-note");
                tail.setLength(0);
            }
        }));
    }

    /** Git's usr\bin, found from the git.exe on PATH (in Git\cmd or Git\mingw64\bin), or null. */
    private static Path gitUnixTools(String path) {
        for (String entry : path.split(java.io.File.pathSeparator)) {
            try {
                Path dir = Path.of(entry.trim());
                if (!java.nio.file.Files.isRegularFile(dir.resolve("git.exe"))) {
                    continue;
                }
                for (Path up = dir.getParent(); up != null && up.getNameCount() >= dir.getNameCount() - 2; up = up.getParent()) {
                    Path tools = up.resolve("usr").resolve("bin");
                    if (java.nio.file.Files.isRegularFile(tools.resolve("ls.exe"))) {
                        return tools;
                    }
                }
            } catch (java.nio.file.InvalidPathException ignored) {
                // A malformed PATH entry is skipped, as Windows itself does.
            }
        }
        return null;
    }

    private static List<String> command() {
        if (WINDOWS) {
            // /D skips AutoRun scripts; code page 65001 makes cmd read and write UTF-8 on the pipes.
            return List.of("cmd.exe", "/D", "/K", "chcp 65001>nul");
        }
        String login = System.getenv("SHELL");
        return List.of(login != null && !login.isBlank() ? login : "/bin/sh", "-i");
    }

    private void send(String line) {
        boolean fresh = !isAlive();
        if (fresh) {
            output.clearOutput();
            tail.setLength(0);
            start();
            if (line.isBlank()) {
                return;
            }
        }
        if (!line.isBlank() && (history.isEmpty() || !history.get(history.size() - 1).equals(line))) {
            history.add(line);
            if (history.size() > MAX_HISTORY) {
                history.remove(0);
            }
        }
        historyIndex = history.size();
        // cmd's word for clear is cls; Git's clear.exe prints codes this terminal cannot obey.
        if (WINDOWS && atPrompt() && line.trim().equalsIgnoreCase("clear")) {
            line = "cls";
        }
        // The typed line has already left the area. cmd echoes a command it reads at its prompt (a new
        // shell is at its prompt), which puts it back; input for a running program is not echoed, so
        // the terminal keeps it.
        if (!(WINDOWS && (fresh || atPrompt()))) {
            output.appendOutput(line + "\n", "terminal-input");
        }
        tail.setLength(0);
        try {
            shellInput.write(line);
            shellInput.write(WINDOWS ? "\r\n" : "\n");
            shellInput.flush();
        } catch (IOException e) {
            output.appendOutput("Could not send the command: " + e.getMessage() + "\n", "terminal-err");
        }
    }

    private boolean atPrompt() {
        return CMD_PROMPT.matcher(tail).find();
    }

    /** The earlier command {@code step} away from the one shown, or "" past the newest; null with no history. */
    private String recall(int step) {
        if (history.isEmpty()) {
            return null;
        }
        historyIndex = Math.max(0, Math.min(history.size(), historyIndex + step));
        return historyIndex == history.size() ? "" : history.get(historyIndex);
    }

    private void pump(InputStream stream, boolean error, int thisShell) {
        Thread reader = new Thread(() -> {
            char[] buffer = new char[4096];
            try (Reader in = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
                int count;
                while ((count = in.read(buffer)) != -1) {
                    queue(new Chunk(new String(buffer, 0, count), error, thisShell));
                }
            } catch (IOException e) {
                // The pipe closes when the shell ends; nothing is left to read.
            }
        }, "liquidj-terminal-" + (error ? "err" : "out"));
        reader.setDaemon(true);
        reader.start();
    }

    /** Batches output into one UI update per frame, as the console does. */
    private void queue(Chunk chunk) {
        boolean scheduleFlush;
        synchronized (pending) {
            scheduleFlush = pending.isEmpty();
            pending.add(chunk);
        }
        if (scheduleFlush) {
            Platform.runLater(this::flush);
        }
    }

    private void flush() {
        List<Chunk> chunks;
        synchronized (pending) {
            chunks = new ArrayList<>(pending);
            pending.clear();
        }
        for (Chunk chunk : chunks) {
            if (chunk.generation() != generation) {
                continue;
            }
            String text = ESCAPES.matcher(chunk.text()).replaceAll("").replace("\r\n", "\n").replace("\r", "");
            int formFeed = text.lastIndexOf('\f');
            if (formFeed >= 0) {
                // cls prints a form feed: clear the screen and keep what came after it.
                output.clearOutput();
                text = text.substring(formFeed + 1);
            }
            if (text.isEmpty()) {
                continue;
            }
            output.appendOutput(text, chunk.error() ? "terminal-err" : "terminal-out");
            tail.append(text);
            if (tail.length() > 1024) {
                tail.delete(0, tail.length() - 1024);
            }
        }
        output.trimOutput(MAX_CHARS);
    }
}

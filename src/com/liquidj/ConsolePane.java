package com.liquidj;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.control.Toggle;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;

import org.fxmisc.flowless.VirtualizedScrollPane;
import org.fxmisc.richtext.model.StyleSpansBuilder;

/**
 * Build and program output, coloured by stream. While a program runs, input for it is typed right
 * after its output (after "Name: ", say) and stays in the transcript once sent. The footer picks which
 * output shows (all, the program's, or the build's) and filters it by text.
 */
final class ConsolePane {

    /** Which output the console shows. ALL shows every kind. */
    enum View { ALL, PROGRAM, BUILD }

    /**
     * Style class and the views each kind of output appears in, besides ALL. PROGRAM is only what the
     * program printed and what was typed into it; the IDE's own lines ("java -cp out Main",
     * "Process finished", "Stopped") appear in All Output only.
     */
    enum Kind {
        BUILD_INFO("console-info", View.BUILD),
        COMPILER("console-err", View.BUILD),
        FAILURE("console-err", View.BUILD),
        OUT("console-out", View.PROGRAM),
        ERR("console-err", View.PROGRAM),
        INPUT("console-input", View.PROGRAM),
        RUN_INFO("console-info"),
        NOTE("console-info");

        final String styleClass;
        private final EnumSet<View> views;

        Kind(String styleClass, View... views) {
            this.styleClass = styleClass;
            this.views = EnumSet.of(View.ALL, views);
        }

        boolean shownIn(View view) {
            return views.contains(view);
        }
    }

    private record Chunk(String text, Kind kind) {}

    // A program stuck in a print loop would otherwise grow the console until the UI freezes.
    private static final int MAX_CHARS = 200_000;

    private final TranscriptArea output;
    private final ToggleGroup viewToggles = new ToggleGroup();
    private final TextField filter = new TextField();
    private final Label summary = new Label();
    private final VBox root;
    private final List<Chunk> pending = new ArrayList<>();
    // Everything received since the last clear, so a new view or filter can redraw it.
    private final Deque<Chunk> history = new ArrayDeque<>();
    private int historyChars;
    // While a text filter is set, output is shown a whole line at a time; this holds the unfinished line.
    private final List<Chunk> partialLine = new ArrayList<>();
    private View view = View.ALL;
    private String query = "";

    ConsolePane(Predicate<String> onInput) {
        output = new TranscriptArea(Kind.INPUT.styleClass, new TranscriptArea.Handler() {
            @Override
            public boolean submit(String line) {
                if (!onInput.test(line)) {
                    return false;
                }
                // Through the queue, so program output that came before the Enter stays above the answer.
                synchronized (pending) {
                    pending.add(new Chunk(line + "\n", Kind.INPUT));
                }
                flush();
                return true;
            }

            @Override
            public void beforeInput() {
                revealInput();
            }
        });
        output.setId("console-output");
        output.setStyle("-fx-font-family: '" + EditorTabs.CODE_FONT_FAMILY + "';");

        VirtualizedScrollPane<TranscriptArea> scroller = new VirtualizedScrollPane<>(output);
        scroller.getStyleClass().add("transcript");
        root = new VBox(scroller, footer());
        root.getStyleClass().add("console");
        VBox.setVgrow(scroller, Priority.ALWAYS);
    }

    Node node() {
        return root;
    }

    String text() {
        return output.getText();
    }

    /** Safe to call from any thread. Chunks are batched into one UI update per frame. */
    void append(String text, Kind kind) {
        // One character per line break, as the text area stores them, so a redraw's styles line up.
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        boolean scheduleFlush;
        synchronized (pending) {
            scheduleFlush = pending.isEmpty();
            pending.add(new Chunk(normalized, kind));
        }
        if (scheduleFlush) {
            Platform.runLater(this::flush);
        }
    }

    void clear() {
        synchronized (pending) {
            pending.clear();
        }
        history.clear();
        historyChars = 0;
        partialLine.clear();
        output.clearOutput();
        summary.setText("");
    }

    /** On while a program runs. Turning it off drops a line typed but not sent. */
    void setInputEnabled(boolean enabled) {
        output.setInputEnabled(enabled);
    }

    /** Puts the caret after the program's output, so the next keys go to the running program. */
    void focusInput() {
        output.focusInput();
    }

    /** Short result of the last build or run, shown in the footer, such as "Build 0.4 s · Exit 0". */
    void setSummary(String text) {
        summary.setText(text);
    }

    private Node footer() {
        HBox segments = new HBox(
                viewButton("All Output", View.ALL, viewToggles),
                viewButton("Executable", View.PROGRAM, viewToggles),
                viewButton("Build Log", View.BUILD, viewToggles));
        segments.getStyleClass().add("segmented");
        segments.setMaxHeight(Region.USE_PREF_SIZE);
        viewToggles.selectToggle(viewToggles.getToggles().get(0));
        // One view is always selected; clicking the selected one again keeps it.
        viewToggles.selectedToggleProperty().addListener((obs, old, now) -> {
            if (now == null) {
                viewToggles.selectToggle(old);
                return;
            }
            view = (View) now.getUserData();
            redraw();
        });

        summary.getStyleClass().add("console-summary");

        filter.setId("console-filter");
        filter.setPromptText("Filter");
        filter.getStyleClass().add("filter-field");
        filter.setPrefWidth(200);
        filter.textProperty().addListener((obs, old, text) -> {
            query = text.strip().toLowerCase(Locale.ROOT);
            redraw();
        });

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox footer = new HBox(12, segments, summary, spacer, Icons.filterBox(filter));
        footer.getStyleClass().add("console-footer");
        footer.setAlignment(Pos.CENTER_LEFT);
        return footer;
    }

    private static ToggleButton viewButton(String text, View view, ToggleGroup group) {
        ToggleButton button = new ToggleButton(text);
        button.setUserData(view);
        button.setToggleGroup(group);
        button.getStyleClass().add("segment");
        button.setFocusTraversable(false);
        return button;
    }

    private void flush() {
        List<Chunk> chunks;
        synchronized (pending) {
            chunks = new ArrayList<>(pending);
            pending.clear();
        }
        if (chunks.isEmpty()) {
            return;
        }
        for (Chunk chunk : chunks) {
            remember(chunk);
            show(chunk, output::appendOutput);
        }
        output.trimOutput(MAX_CHARS);
    }

    /**
     * Typed input goes to the program, so the program's side has to be showing: Build Log switches to
     * Program, and a text filter is cleared (it would hide the line being typed).
     */
    private void revealInput() {
        if (view == View.BUILD) {
            for (Toggle toggle : viewToggles.getToggles()) {
                if (toggle.getUserData() == View.PROGRAM) {
                    viewToggles.selectToggle(toggle);
                }
            }
        }
        if (!query.isEmpty()) {
            filter.clear();
        }
    }

    private void remember(Chunk chunk) {
        history.addLast(chunk);
        historyChars += chunk.text().length();
        while (historyChars > MAX_CHARS && history.size() > 1) {
            historyChars -= history.removeFirst().text().length();
        }
    }

    /** Rebuilds the visible text from history in one change, not one append per chunk. */
    private void redraw() {
        partialLine.clear();
        StringBuilder text = new StringBuilder();
        StyleSpansBuilder<Collection<String>> styles = new StyleSpansBuilder<>();
        for (Chunk chunk : history) {
            show(chunk, (piece, style) -> {
                text.append(piece);
                styles.add(List.of(style), piece.length());
            });
        }
        if (text.length() == 0) {
            output.clearOutput();
        } else {
            output.replaceOutput(text.toString(), styles.create());
        }
    }

    /** Passes the parts of the chunk that the current view and filter let through to the sink. */
    private void show(Chunk chunk, BiConsumer<String, String> sink) {
        if (!chunk.kind().shownIn(view)) {
            return;
        }
        if (query.isEmpty()) {
            sink.accept(chunk.text(), chunk.kind().styleClass);
            return;
        }
        String text = chunk.text();
        int start = 0;
        while (start < text.length()) {
            int newline = text.indexOf('\n', start);
            int end = newline < 0 ? text.length() : newline + 1;
            partialLine.add(new Chunk(text.substring(start, end), chunk.kind()));
            if (newline >= 0) {
                finishLine(sink);
            }
            start = end;
        }
    }

    private void finishLine(BiConsumer<String, String> sink) {
        StringBuilder line = new StringBuilder();
        partialLine.forEach(part -> line.append(part.text()));
        if (line.toString().toLowerCase(Locale.ROOT).contains(query)) {
            partialLine.forEach(part -> sink.accept(part.text(), part.kind().styleClass));
        }
        partialLine.clear();
    }
}

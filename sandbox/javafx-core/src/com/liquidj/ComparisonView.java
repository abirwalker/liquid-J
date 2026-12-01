package com.liquidj;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;

import org.fxmisc.flowless.VirtualizedScrollPane;
import org.fxmisc.richtext.CodeArea;
import org.fxmisc.richtext.model.ReadOnlyStyledDocumentBuilder;
import org.fxmisc.richtext.model.SegmentOps;
import org.fxmisc.richtext.model.StyleSpans;

/**
 * A read-only comparison for the editor area: the whole file, removed lines red, added lines green, with
 * the old and new line numbers. "File" hides the removed lines, leaving the file as it is in the newer version.
 */
final class ComparisonView {

    // Lines above the first change kept in view when the comparison opens.
    private static final int LEAD_LINES = 3;

    private final CodeArea area = new CodeArea();
    private final List<Git.DiffLine> lines;
    // Java colours for each line, taken from its own version of the file; null for other files.
    private final List<StyleSpans<Collection<String>>> colours;
    private final int numberDigits;
    private final VBox root;
    // Indexes into lines of the lines on screen, in order.
    private List<Integer> shown = List.of();
    private boolean fileOnly;

    /**
     * file gives the icon and decides Java colouring; detail says which versions are compared.
     * openFile is null when there is no file on disk to open.
     */
    ComparisonView(Path file, String title, String detail, Git.Comparison comparison, Runnable openFile) {
        lines = comparison instanceof Git.TextComparison text ? text.lines() : List.of();
        boolean java = file.getFileName().toString().endsWith(".java");
        colours = java && !lines.isEmpty() ? colours(lines) : null;
        int highest = lines.stream().mapToInt(line -> Math.max(line.oldNumber(), line.newNumber())).max().orElse(0);
        numberDigits = Math.max(3, String.valueOf(highest).length());

        Label name = new Label(title, Icons.forFile(file));
        name.getStyleClass().add("comparison-title");
        name.setMinWidth(0);
        HBox top = new HBox(10, name);
        top.setAlignment(Pos.CENTER_LEFT);
        long added = lines.stream().filter(line -> line.kind() == Git.LineKind.ADDED).count();
        long removed = lines.stream().filter(line -> line.kind() == Git.LineKind.REMOVED).count();
        if (added + removed > 0) {
            Label plus = new Label("+" + added);
            plus.getStyleClass().addAll("comparison-count", "added");
            Label minus = new Label("−" + removed);
            minus.getStyleClass().addAll("comparison-count", "removed");
            HBox counts = new HBox(6, plus, minus);
            counts.setMinWidth(Region.USE_PREF_SIZE);
            Tooltip.install(counts, new Tooltip(added + " lines added, " + removed + " removed"));
            top.getChildren().add(counts);
        }
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        top.getChildren().add(spacer);
        // A deleted file has no newer version to show on its own.
        if (lines.stream().anyMatch(line -> line.kind() != Git.LineKind.REMOVED) && added + removed > 0) {
            top.getChildren().add(modeSwitch());
        }
        if (openFile != null) {
            Button open = new Button("Open File");
            open.setId("comparison-open");
            open.getStyleClass().add("comparison-button");
            open.setTooltip(new Tooltip("Open the file on disk for editing"));
            open.setMinWidth(Region.USE_PREF_SIZE);
            open.setOnAction(event -> openFile.run());
            top.getChildren().add(open);
        }
        Label where = new Label(detail);
        where.getStyleClass().add("comparison-detail");
        where.setWrapText(true);
        where.setMinHeight(Region.USE_PREF_SIZE);
        VBox header = new VBox(3, top, where);
        header.getStyleClass().add("comparison-header");

        Node body = lines.isEmpty() ? message(comparison) : code();
        VBox.setVgrow(body, Priority.ALWAYS);
        root = new VBox(header, body);
        root.getStyleClass().add("comparison");
    }

    Node node() {
        return root;
    }

    private Node modeSwitch() {
        ToggleGroup group = new ToggleGroup();
        ToggleButton changes = segment("Changes", "Every line, with removed and added lines marked", group);
        ToggleButton whole = segment("File", "Only the file as it is in the newer version", group);
        whole.setId("comparison-file-mode");
        group.selectToggle(changes);
        group.selectedToggleProperty().addListener((obs, old, now) -> {
            if (now == null) {
                group.selectToggle(old);
                return;
            }
            fileOnly = now == whole;
            render();
        });
        HBox box = new HBox(changes, whole);
        box.getStyleClass().add("segmented");
        box.setMinWidth(Region.USE_PREF_SIZE);
        box.setMaxHeight(Region.USE_PREF_SIZE);
        return box;
    }

    private static ToggleButton segment(String text, String tip, ToggleGroup group) {
        ToggleButton button = new ToggleButton(text);
        button.getStyleClass().add("segment");
        button.setTooltip(new Tooltip(tip));
        button.setToggleGroup(group);
        return button;
    }

    private Node code() {
        area.setEditable(false);
        area.getStyleClass().add("comparison-code");
        area.setStyle("-fx-font-family: '" + EditorTabs.CODE_FONT_FAMILY + "';");
        area.setParagraphGraphicFactory(this::gutter);
        render();
        int firstChange = 0;
        while (firstChange < lines.size() && lines.get(firstChange).kind() == Git.LineKind.SAME) {
            firstChange++;
        }
        int top = Math.max(0, firstChange - LEAD_LINES);
        // After the first layout; before it the area has no height to scroll in.
        Platform.runLater(() -> area.showParagraphAtTop(Math.min(top, area.getParagraphs().size() - 1)));
        return new VirtualizedScrollPane<>(area);
    }

    /** Fills the area with the lines for the current mode, keeping the line at the top of the view in place. */
    private void render() {
        int atTop = shown.isEmpty() || area.getVisibleParagraphs().isEmpty()
                ? -1 : shown.get(Math.min(area.firstVisibleParToAllParIndex(), shown.size() - 1));
        List<Integer> next = new ArrayList<>();
        ReadOnlyStyledDocumentBuilder<Collection<String>, String, Collection<String>> document =
                new ReadOnlyStyledDocumentBuilder<>(SegmentOps.styledTextOps(), List.of());
        for (int i = 0; i < lines.size(); i++) {
            Git.DiffLine line = lines.get(i);
            if (fileOnly && line.kind() == Git.LineKind.REMOVED) {
                continue;
            }
            next.add(i);
            Collection<String> lineStyle = switch (line.kind()) {
                case ADDED -> fileOnly ? List.of() : List.of("diff-added");
                case REMOVED -> List.of("diff-removed");
                case SAME -> List.of();
            };
            if (colours == null || line.text().isEmpty()) {
                document.addParagraph(line.text(), List.of(), lineStyle);
            } else {
                document.addParagraph(line.text(), colours.get(i), lineStyle);
            }
        }
        shown = next;
        area.replace(0, area.getLength(), document.build());
        area.getUndoManager().forgetHistory();
        area.moveTo(0);
        if (atTop >= 0) {
            // If that line was a removed one that is now hidden, the next line takes its place.
            int index = Collections.binarySearch(shown, atTop);
            area.showParagraphAtTop(Math.min(index >= 0 ? index : -index - 1, shown.size() - 1));
        }
    }

    /** Old and new line numbers and a + or - sign; only the number in File mode. */
    private Node gutter(int paragraph) {
        HBox gutter = new HBox();
        gutter.getStyleClass().add("diff-gutter");
        if (paragraph >= shown.size()) {
            return gutter;
        }
        Git.DiffLine line = lines.get(shown.get(paragraph));
        if (fileOnly) {
            gutter.getChildren().add(number(line.newNumber()));
        } else {
            Label sign = new Label(switch (line.kind()) {
                case ADDED -> "+";
                case REMOVED -> "−";
                case SAME -> "";
            });
            sign.getStyleClass().add("diff-sign");
            gutter.getChildren().addAll(number(line.oldNumber()), number(line.newNumber()), sign);
            gutter.getStyleClass().add(line.kind().name().toLowerCase());
        }
        return gutter;
    }

    private Label number(int value) {
        Label number = new Label(value == 0 ? "" : String.valueOf(value));
        number.getStyleClass().add("diff-number");
        number.setStyle("-fx-font-family: '" + EditorTabs.CODE_FONT_FAMILY + "';");
        number.setAlignment(Pos.CENTER_RIGHT);
        // Same width on every line, so the code doesn't shift sideways.
        double width = EditorTabs.CODE_FONT.getSize() * 0.62 * numberDigits + 14;
        number.setMinWidth(width);
        number.setPrefWidth(width);
        return number;
    }

    private static Node message(Git.Comparison comparison) {
        String reason = switch (comparison) {
            case Git.BinaryFile binary -> "This is not a text file, so there is nothing to show line by line.";
            case Git.TooLarge large -> "This comparison is over "
                    + Git.MAX_COMPARISON_BYTES / (1024 * 1024) + " MB, too large to show here.";
            case Git.TextComparison text -> "The file is empty.";
        };
        Label label = new Label(reason);
        label.getStyleClass().add("empty-state");
        label.setWrapText(true);
        StackPane box = new StackPane(label);
        box.getStyleClass().add("comparison-message");
        StackPane.setAlignment(label, Pos.TOP_LEFT);
        return box;
    }

    /**
     * Colours each version of the file as a whole, then gives every line the colours from its own version,
     * so a comment opened on a removed line doesn't colour the added lines after it.
     */
    private static List<StyleSpans<Collection<String>>> colours(List<Git.DiffLine> lines) {
        StringBuilder oldText = new StringBuilder();
        StringBuilder newText = new StringBuilder();
        int[] starts = new int[lines.size()];
        for (int i = 0; i < lines.size(); i++) {
            Git.DiffLine line = lines.get(i);
            boolean fromNew = line.kind() != Git.LineKind.REMOVED;
            StringBuilder side = fromNew ? newText : oldText;
            starts[i] = side.length();
            side.append(line.text()).append('\n');
            if (line.kind() == Git.LineKind.SAME) {
                oldText.append(line.text()).append('\n');
            }
        }
        StyleSpans<Collection<String>> oldSpans = JavaSyntax.highlight(oldText.toString());
        StyleSpans<Collection<String>> newSpans = JavaSyntax.highlight(newText.toString());
        List<StyleSpans<Collection<String>>> perLine = new ArrayList<>(lines.size());
        for (int i = 0; i < lines.size(); i++) {
            Git.DiffLine line = lines.get(i);
            StyleSpans<Collection<String>> side = line.kind() == Git.LineKind.REMOVED ? oldSpans : newSpans;
            perLine.add(line.text().isEmpty() ? null : side.subView(starts[i], starts[i] + line.text().length()));
        }
        return perLine;
    }
}

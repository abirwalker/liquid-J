package com.liquidj;

import java.io.IOException;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.beans.binding.BooleanBinding;
import javafx.beans.binding.DoubleBinding;
import javafx.beans.binding.StringBinding;
import javafx.beans.property.DoubleProperty;
import javafx.beans.property.ReadOnlyBooleanProperty;
import javafx.beans.property.ReadOnlyBooleanWrapper;
import javafx.beans.property.ReadOnlyStringProperty;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.beans.property.SimpleDoubleProperty;
import javafx.css.PseudoClass;
import javafx.geometry.Bounds;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.Side;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.CustomMenuItem;
import javafx.scene.control.IndexRange;
import javafx.scene.control.Label;
import javafx.scene.control.MenuItem;
import javafx.scene.control.SeparatorMenuItem;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.ScrollEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Polyline;
import javafx.scene.shape.Rectangle;
import javafx.scene.text.Font;
import org.fxmisc.flowless.VirtualizedScrollPane;
import org.fxmisc.richtext.CodeArea;
import org.fxmisc.richtext.model.PlainTextChange;
import org.fxmisc.richtext.model.TwoDimensional;

/**
 * One tab per open file: loading, editing, syntax colours, unsaved-change tracking and saving.
 * Plus at most one read-only tab (showReadOnly) for things that are not files, like a comparison.
 */
final class EditorTabs {

    // Geist Mono is bundled (Theme.loadFonts); the rest are fallbacks if it failed to load.
    static final String CODE_FONT_FAMILY = firstInstalled(
        "Geist Mono",
        "Cascadia Mono",
        "Consolas",
        "Menlo",
        "DejaVu Sans Mono",
        "Monospaced"
    );
    static final double DEFAULT_FONT_SIZE = 13.5;
    static final double MIN_FONT_SIZE = 9.0;
    static final double MAX_FONT_SIZE = 27.0;
    private static final double ZOOM_STEP = 1.5;
    static final Font CODE_FONT = Font.font(CODE_FONT_FAMILY, DEFAULT_FONT_SIZE);

    private static final PseudoClass CURRENT_LINE = PseudoClass.getPseudoClass(
        "current"
    );

    private static final String INDENT = "    ";
    // The editor gets slow on huge files; student sources are far below this.
    private static final long MAX_FILE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_VISITS = 100;

    private final DoubleProperty fontSize = new SimpleDoubleProperty(DEFAULT_FONT_SIZE);
    private final StringBinding areaStyle = Bindings.createStringBinding(
        () -> String.format(Locale.ROOT, "-fx-font-family: '%s'; -fx-font-size: %.1fpx;", CODE_FONT_FAMILY, fontSize.get()),
        fontSize
    );
    private final StringBinding gutterStyle = Bindings.createStringBinding(
        () -> String.format(Locale.ROOT, "-fx-font-family: '%s'; -fx-font-size: %.1fpx;", CODE_FONT_FAMILY, Math.max(8.5, fontSize.get() - 1.0)),
        fontSize
    );
    private final DoubleBinding gutterWidth = Bindings.createDoubleBinding(
        () -> Math.max(8.5, fontSize.get() - 1.0) * 0.62 * 4 + 28,
        fontSize
    );

    private final TabPane pane = new TabPane();
    private final StackPane root;
    private final ReadOnlyStringWrapper caret = new ReadOnlyStringWrapper("");
    private final ReadOnlyStringWrapper lineEnding = new ReadOnlyStringWrapper(
        ""
    );
    private final Theme theme;
    private final VBox goToBar;
    private final FindBar findBar;
    private final TextField goToInput = new TextField();
    private final Label goToRange = new Label();
    private final Label goToError = new Label();
    private Path projectRoot;
    // Files in the order they were shown, for Back and Forward. Closed tabs stay, so Back can reopen them.
    private final List<Path> visits = new ArrayList<>();
    private int visitIndex = -1;
    private boolean navigating;
    private final ReadOnlyBooleanWrapper canGoBack = new ReadOnlyBooleanWrapper(
        false
    );
    private final ReadOnlyBooleanWrapper canGoForward =
        new ReadOnlyBooleanWrapper(false);
    // Errors and warnings from the last build, for tabs open now and tabs opened later.
    private List<JavaRunner.Diagnostic> diagnostics = List.of();
    private Runnable onReformatAction;

    void setOnReformatAction(Runnable action) {
        this.onReformatAction = action;
    }

    EditorTabs(Theme theme) {
        this.theme = theme;
        findBar = new FindBar(new FindBar.Host() {
            @Override
            public CodeArea area() {
                return activeTab().map(tab -> tab.area).orElse(null);
            }

            @Override
            public void showMatches(List<IndexRange> matches, int current) {
                activeTab().ifPresent(tab -> tab.showFindMatches(matches, current));
            }
        });
        pane.setId("editor-tabs");
        pane.setTabClosingPolicy(TabPane.TabClosingPolicy.ALL_TABS);
        pane.visibleProperty().bind(Bindings.isNotEmpty(pane.getTabs()));
        pane.getSelectionModel()
            .selectedItemProperty()
            .addListener((obs, old, tab) -> {
                hideGoToLine(false);
                if (old instanceof FileTab oldTab) {
                    oldTab.showFindMatches(List.of(), -1);
                }
                findBar.retarget();
                updateStatus();
                if (tab instanceof FileTab fileTab) {
                    recordVisit(fileTab.path);
                }
                updateNavigation();
            });

        goToBar = buildGoToBar();
        Node empty = emptyState();
        empty.visibleProperty().bind(pane.visibleProperty().not());
        root = new StackPane(empty, pane, goToBar, findBar.node());
        StackPane.setAlignment(goToBar, Pos.TOP_CENTER);
        StackPane.setMargin(goToBar, new Insets(46, 16, 0, 16));
        StackPane.setAlignment(findBar.node(), Pos.TOP_RIGHT);
        StackPane.setMargin(findBar.node(), new Insets(46, 16, 0, 16));
        root.getStyleClass().add("editor-area");
        fontSize.addListener((obs, old, now) -> {
            for (FileTab tab : fileTabs()) {
                Platform.runLater(tab::redrawAfterZoom);
            }
        });
    }

    DoubleProperty fontSizeProperty() {
        return fontSize;
    }

    void setFontSize(double size) {
        fontSize.set(clampFontSize(size));
    }

    void zoomIn() {
        setFontSize(fontSize.get() + ZOOM_STEP);
    }

    void zoomOut() {
        setFontSize(fontSize.get() - ZOOM_STEP);
    }

    void resetZoom() {
        fontSize.set(DEFAULT_FONT_SIZE);
    }

    private static double clampFontSize(double size) {
        if (Double.isNaN(size) || Double.isInfinite(size)) {
            return DEFAULT_FONT_SIZE;
        }
        double snapped = Math.rint(size * 2.0) / 2.0;
        return Math.max(MIN_FONT_SIZE, Math.min(MAX_FONT_SIZE, snapped));
    }

    Node node() {
        return root;
    }

    /** Used to show paths in the jump bar relative to the project. */
    void setProjectRoot(Path projectRoot) {
        this.projectRoot = projectRoot;
    }

    /** "Ln 3, Col 9" for the active tab, empty when no file is open. */
    ReadOnlyStringProperty caretProperty() {
        return caret.getReadOnlyProperty();
    }

    /** "LF" or "CRLF" for the active tab. */
    ReadOnlyStringProperty lineEndingProperty() {
        return lineEnding.getReadOnlyProperty();
    }

    BooleanBinding noFileOpen() {
        return Bindings.isEmpty(pane.getTabs());
    }

    Optional<Path> activeFile() {
        return activeTab().map(tab -> tab.path);
    }

    ReadOnlyBooleanProperty canGoBackProperty() {
        return canGoBack.getReadOnlyProperty();
    }

    ReadOnlyBooleanProperty canGoForwardProperty() {
        return canGoForward.getReadOnlyProperty();
    }

    void goBack() {
        go(-1);
    }

    void goForward() {
        go(1);
    }

    void open(Path file) {
        openTab(file).ifPresent(tab -> tab.area.requestFocus());
    }

    /** Marks the last build's errors and warnings in the code: squiggle, line tint and the message. */
    void setDiagnostics(List<JavaRunner.Diagnostic> latest) {
        diagnostics = List.copyOf(latest);
        for (FileTab tab : fileTabs()) {
            tab.showDiagnostics(diagnostics);
        }
    }

    /** Opens the file and selects the given 1-based line. */
    void goTo(Path file, int line) {
        openTab(file).ifPresent(tab -> {
            CodeArea area = tab.area;
            int paragraph = Math.max(
                0,
                Math.min(line - 1, area.getParagraphs().size() - 1)
            );
            int start = area.getAbsolutePosition(paragraph, 0);
            area.selectRange(start, start + area.getParagraphLength(paragraph));
            area.requestFollowCaret();
            area.requestFocus();
        });
    }

    /**
     * Opens the file with the caret at the 1-based line and column and the line in the middle of
     * the view. Column 0 means javac did not point at one: the caret goes to the line's first word.
     */
    void showProblem(Path file, int line, int column) {
        openTab(file).ifPresent(tab -> {
            CodeArea area = tab.area;
            int paragraph = Math.max(0, Math.min(line - 1, area.getParagraphs().size() - 1));
            String text = area.getParagraph(paragraph).getText();
            int indent = 0;
            while (indent < text.length() && Character.isWhitespace(text.charAt(indent))) {
                indent++;
            }
            area.moveTo(paragraph, column > 0 ? Math.min(column - 1, text.length()) : indent);
            area.showParagraphAtCenter(paragraph);
            area.requestFocus();
        });
    }

    /** Find (Ctrl+F) or, with replace, Find and Replace (Ctrl+H) in the active file. */
    void find(boolean replace) {
        hideGoToLine(false);
        findBar.open(replace);
    }

    void findNext() {
        hideGoToLine(false);
        findBar.next();
    }

    void findPrevious() {
        hideGoToLine(false);
        findBar.previous();
    }

    /** Comments out the selected lines (or the caret's line), or uncomments them. */
    void toggleComment() {
        activeTab().ifPresent(tab -> {
            int[] lines = tab.selectedLines();
            tab.applyLineEdits(CodeActions.toggleComment(tab.area.getText(), lines[0], lines[1]),
                    tab.area.getSelection().getLength() > 0 ? lines : null);
        });
    }

    /** Re-indents and formats the selected lines, or the whole file when nothing is selected. Returns changed lines, or -1 if no tab is open. */
    int reformat() {
        Optional<FileTab> active = activeTab();
        if (active.isEmpty()) {
            return -1;
        }
        FileTab tab = active.get();
        boolean selection = tab.area.getSelection().getLength() > 0;
        int[] lines = selection ? tab.selectedLines() : new int[] {0, tab.area.getParagraphs().size() - 1};
        List<CodeActions.LineEdit> edits = CodeActions.reformat(tab.area.getText(), lines[0], lines[1], tab.java);
        tab.applyLineEdits(edits, selection ? lines : null);
        tab.area.requestFocus();
        return edits.size();
    }

    /** Opens the Go to Line prompt over the active editable tab. */
    void goToLine() {
        Optional<FileTab> active = activeTab();
        if (active.isEmpty()) {
            return;
        }
        findBar.close(false);
        int lines = active.get().area.getParagraphs().size();
        goToRange.setText("Line 1\u2013" + lines);
        clearGoToError();
        goToBar.setVisible(true);
        goToBar.setManaged(true);
        goToInput.requestFocus();
        goToInput.selectAll();
        Platform.runLater(() -> {
            goToInput.requestFocus();
            goToInput.selectAll();
        });
    }

    boolean saveActive() {
        return activeTab().map(this::save).orElse(true);
    }

    /** Saves every changed tab. Returns false if any file could not be written. */
    boolean saveAll() {
        boolean allSaved = true;
        for (FileTab tab : fileTabs()) {
            if (tab.isDirty() && !save(tab)) {
                allSaved = false;
            }
        }
        return allSaved;
    }

    void closeActive() {
        Tab selected = pane.getSelectionModel().getSelectedItem();
        if (
            selected != null &&
            (!(selected instanceof FileTab tab) || confirmClose(tab))
        ) {
            pane.getTabs().remove(selected);
        }
    }

    /**
     * Shows content that is not a file, read-only, in the one read-only tab; it replaces what that tab
     * showed before. It has no unsaved state and is not a Back/Forward stop.
     */
    void showReadOnly(String title, String tooltip, Node icon, Node content) {
        ReadOnlyTab tab = null;
        for (Tab open : pane.getTabs()) {
            if (open instanceof ReadOnlyTab readOnly) {
                tab = readOnly;
            }
        }
        if (tab == null) {
            tab = new ReadOnlyTab();
            pane.getTabs().add(tab);
        }
        tab.setText(title);
        tab.setGraphic(icon);
        tab.getTooltip().setText(tooltip);
        tab.setContent(content);
        pane.getSelectionModel().select(tab);
    }

    /** After the file was changed on disk by something else: its tab shows the file as it is now. */
    void reload(Path file) {
        Path path = file.toAbsolutePath().normalize();
        for (FileTab tab : fileTabs()) {
            if (!tab.path.equals(path)) {
                continue;
            }
            String text;
            try {
                text = Files.readString(path, StandardCharsets.UTF_8).replace(
                    "\r\n",
                    "\n"
                );
            } catch (IOException e) {
                // Gone or unreadable now: the tab keeps its text, and saving writes it back.
                return;
            }
            tab.savedText = text;
            tab.area.replaceText(text);
            tab.area.getUndoManager().forgetHistory();
            tab.updateTitle();
        }
    }

    /** After a branch switch: refreshes every clean open tab whose file on disk changed. */
    void reloadCleanFiles() {
        for (FileTab tab : fileTabs()) {
            if (tab.isDirty() || !Files.isRegularFile(tab.path)) {
                continue;
            }
            String text;
            try {
                text = Files.readString(tab.path, StandardCharsets.UTF_8).replace("\r\n", "\n");
            } catch (IOException e) {
                continue;
            }
            if (text.equals(tab.savedText)) {
                continue;
            }
            tab.savedText = text;
            tab.area.replaceText(text);
            tab.area.getUndoManager().forgetHistory();
            tab.updateTitle();
        }
    }

    /** After a rename on disk: tabs for the file, or for files inside the folder, follow it. Edits are kept. */
    void moved(Path from, Path to) {
        for (FileTab tab : fileTabs()) {
            if (tab.path.startsWith(from)) {
                tab.relocate(to.resolve(from.relativize(tab.path)));
            }
        }
        visits.replaceAll(path ->
            path.startsWith(from) ? to.resolve(from.relativize(path)) : path
        );
        updateStatus();
    }

    boolean hasUnsavedUnder(Path target) {
        return fileTabs()
            .stream()
            .anyMatch(tab -> tab.path.startsWith(target) && tab.isDirty());
    }

    /** After a delete: closes tabs for the file, or for files inside the folder, without asking. */
    void closeUnder(Path target) {
        pane.getTabs().removeIf(
            tab ->
                tab instanceof FileTab fileTab &&
                fileTab.path.startsWith(target)
        );
        for (int i = visits.size() - 1; i >= 0; i--) {
            if (visits.get(i).startsWith(target)) {
                visits.remove(i);
                if (i <= visitIndex) {
                    visitIndex--;
                }
            }
        }
        updateNavigation();
    }

    /** Asks about every unsaved tab, then closes them all. Returns false if the user cancelled. */
    boolean closeAll() {
        hideGoToLine(false);
        for (FileTab tab : fileTabs()) {
            if (!confirmClose(tab)) {
                return false;
            }
        }
        pane.getTabs().clear();
        visits.clear();
        visitIndex = -1;
        updateNavigation();
        return true;
    }

    private VBox buildGoToBar() {
        Label title = new Label("Go to Line");
        title.getStyleClass().add("goto-title");
        goToRange.setId("goto-line-range");
        goToRange.getStyleClass().add("goto-range");
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox header = new HBox(8, title, spacer, goToRange);
        header.setAlignment(Pos.CENTER_LEFT);

        goToInput.setId("goto-line-input");
        goToInput.setPromptText("42 or 42:7");
        goToInput.getStyleClass().add("goto-field");
        HBox.setHgrow(goToInput, Priority.ALWAYS);
        goToInput.setOnAction(event -> submitGoToLine());
        goToInput
            .textProperty()
            .addListener((obs, old, now) -> clearGoToError());

        Button go = new Button("Go");
        go.setId("goto-line-go");
        go.getStyleClass().add("goto-go");
        go.setOnAction(event -> submitGoToLine());

        Button cancel = new Button("Cancel");
        cancel.setId("goto-line-cancel");
        cancel.getStyleClass().add("goto-cancel");
        cancel.setOnAction(event -> hideGoToLine(true));

        HBox row = new HBox(6, goToInput, go, cancel);
        row.setAlignment(Pos.CENTER_LEFT);

        goToError.setId("goto-line-error");
        goToError.getStyleClass().add("goto-error");
        goToError.setWrapText(true);
        goToError.setVisible(false);
        goToError.setManaged(false);

        VBox bar = new VBox(6, header, row, goToError);
        bar.setId("goto-line-bar");
        bar.getStyleClass().add("goto-bar");
        bar.setMaxWidth(340);
        bar.setMaxHeight(Region.USE_PREF_SIZE);
        bar.setPickOnBounds(false);
        bar.setVisible(false);
        bar.setManaged(false);
        bar.addEventFilter(KeyEvent.KEY_PRESSED, event -> {
            if (event.getCode() == KeyCode.ESCAPE) {
                hideGoToLine(true);
                event.consume();
            }
        });
        return bar;
    }

    private void submitGoToLine() {
        Optional<FileTab> active = activeTab();
        if (active.isEmpty()) {
            hideGoToLine(false);
            return;
        }
        CodeArea area = active.get().area;
        int lineCount = area.getParagraphs().size();
        String raw =
            goToInput.getText() == null ? "" : goToInput.getText().trim();
        if (raw.isEmpty()) {
            showGoToError(
                "Enter a line number between 1 and " + lineCount + "."
            );
            return;
        }
        String[] parts = raw.split(":", -1);
        if (
            parts.length > 2 ||
            parts[0].isEmpty() ||
            (parts.length == 2 && parts[1].isEmpty())
        ) {
            showGoToError("Use line or line:column, such as 42 or 42:7.");
            return;
        }
        int line;
        try {
            line = Integer.parseInt(parts[0].trim());
        } catch (NumberFormatException e) {
            showGoToError(
                "Line must be a number between 1 and " + lineCount + "."
            );
            return;
        }
        if (line < 1 || line > lineCount) {
            showGoToError("Line must be between 1 and " + lineCount + ".");
            return;
        }
        int col = 1;
        if (parts.length == 2) {
            try {
                col = Integer.parseInt(parts[1].trim());
            } catch (NumberFormatException e) {
                showGoToError("Column must be a positive number.");
                return;
            }
            if (col < 1) {
                showGoToError("Column must be at least 1.");
                return;
            }
        }
        int paragraph = line - 1;
        int targetCol = Math.min(col - 1, area.getParagraphLength(paragraph));
        hideGoToLine(false);
        area.moveTo(paragraph, targetCol);
        area.requestFollowCaret();
        area.requestFocus();
        area.showParagraphAtCenter(paragraph);
        Platform.runLater(() -> {
            area.layout();
            area.showParagraphAtCenter(paragraph);
        });
    }

    private void showGoToError(String message) {
        goToError.setText(message);
        goToError.setVisible(true);
        goToError.setManaged(true);
        goToInput.requestFocus();
        goToInput.selectAll();
    }

    private void clearGoToError() {
        goToError.setText("");
        goToError.setVisible(false);
        goToError.setManaged(false);
    }

    private void hideGoToLine(boolean focusEditor) {
        if (!goToBar.isVisible()) {
            return;
        }
        goToBar.setVisible(false);
        goToBar.setManaged(false);
        clearGoToError();
        if (focusEditor) {
            activeTab().ifPresent(tab -> tab.area.requestFocus());
        }
    }

    private void recordVisit(Path path) {
        if (
            navigating ||
            (visitIndex >= 0 && visits.get(visitIndex).equals(path))
        ) {
            return;
        }
        visits.subList(visitIndex + 1, visits.size()).clear();
        visits.add(path);
        if (visits.size() > MAX_VISITS) {
            visits.remove(0);
        }
        visitIndex = visits.size() - 1;
        updateNavigation();
    }

    /**
     * Moves through the visits; files that were deleted or can no longer be opened are dropped on the way.
     * From the read-only tab, Back first returns to the file shown before it.
     */
    private void go(int step) {
        int target =
            onReadOnlyTab() && step < 0 ? visitIndex : visitIndex + step;
        while (target >= 0 && target < visits.size()) {
            Path path = visits.get(target);
            Optional<FileTab> tab = Files.isRegularFile(path)
                ? openVisited(path)
                : Optional.empty();
            if (tab.isPresent()) {
                visitIndex = target;
                tab.get().area.requestFocus();
                break;
            }
            visits.remove(target);
            if (target < visitIndex) {
                visitIndex--;
            }
            if (step < 0) {
                target--;
            }
        }
        updateNavigation();
    }

    private Optional<FileTab> openVisited(Path path) {
        navigating = true;
        try {
            return openTab(path);
        } finally {
            navigating = false;
        }
    }

    private void updateNavigation() {
        canGoBack.set(visitIndex > 0 || (onReadOnlyTab() && visitIndex >= 0));
        canGoForward.set(visitIndex < visits.size() - 1);
    }

    private boolean onReadOnlyTab() {
        return pane.getSelectionModel().getSelectedItem() instanceof
            ReadOnlyTab;
    }

    private Node emptyState() {
        Label title = new Label("No file open");
        title.getStyleClass().add("empty-title");
        VBox hints = new VBox(
            6,
            hint("Open a file", "Double-click it in Files"),
            hint("New Java File", "Ctrl+N"),
            hint("Run", "F5")
        );
        hints.setAlignment(Pos.CENTER);
        VBox box = new VBox(14, title, hints);
        box.setAlignment(Pos.CENTER);
        box.getStyleClass().add("empty-state");
        return box;
    }

    private static Node hint(String action, String keys) {
        Label name = new Label(action);
        name.getStyleClass().add("hint-action");
        Label shortcut = new Label(keys);
        shortcut.getStyleClass().add("hint-keys");
        HBox row = new HBox(10, name, shortcut);
        row.setAlignment(Pos.CENTER);
        return row;
    }

    private Optional<FileTab> openTab(Path file) {
        Path path = file.toAbsolutePath().normalize();
        for (FileTab tab : fileTabs()) {
            if (tab.path.equals(path)) {
                pane.getSelectionModel().select(tab);
                return Optional.of(tab);
            }
        }
        String name = path.getFileName().toString();
        String text;
        try {
            if (Files.size(path) > MAX_FILE_BYTES) {
                showError(
                    "Can't open " + name,
                    "The file is larger than 2 MB."
                );
                return Optional.empty();
            }
            text = Files.readString(path, StandardCharsets.UTF_8);
        } catch (MalformedInputException e) {
            showError("Can't open " + name, "The file is not UTF-8 text.");
            return Optional.empty();
        } catch (IOException e) {
            showError("Can't open " + name, e.getMessage());
            return Optional.empty();
        }
        FileTab tab = new FileTab(path, text);
        tab.showDiagnostics(diagnostics);
        pane.getTabs().add(tab);
        pane.getSelectionModel().select(tab);
        return Optional.of(tab);
    }

    private boolean save(FileTab tab) {
        String text = tab.area.getText();
        String onDisk = tab.windowsLineEndings
            ? text.replace("\n", "\r\n")
            : text;
        try {
            Files.writeString(tab.path, onDisk, StandardCharsets.UTF_8);
        } catch (IOException e) {
            showError(
                "Could not save " + tab.path.getFileName(),
                e.getMessage()
            );
            return false;
        }
        tab.savedText = text;
        tab.updateTitle();
        return true;
    }

    private boolean confirmClose(FileTab tab) {
        if (!tab.isDirty()) {
            return true;
        }
        pane.getSelectionModel().select(tab);
        ButtonType saveButton = new ButtonType(
            "Save",
            ButtonBar.ButtonData.YES
        );
        ButtonType discardButton = new ButtonType(
            "Don't Save",
            ButtonBar.ButtonData.NO
        );
        Alert alert = new Alert(
            Alert.AlertType.CONFIRMATION,
            "Your changes will be lost if you don't save them.",
            saveButton,
            discardButton,
            ButtonType.CANCEL
        );
        alert.setHeaderText("Save changes to " + tab.path.getFileName() + "?");
        ownAlert(alert);
        ButtonType choice = alert.showAndWait().orElse(ButtonType.CANCEL);
        if (choice == saveButton) {
            return save(tab);
        }
        return choice == discardButton;
    }

    private void updateStatus() {
        Optional<FileTab> active = activeTab();
        if (active.isEmpty()) {
            caret.set("");
            lineEnding.set("");
            return;
        }
        CodeArea area = active.get().area;
        caret.set(
            "Ln " +
                (area.getCurrentParagraph() + 1) +
                ", Col " +
                (area.getCaretColumn() + 1)
        );
        lineEnding.set(active.get().windowsLineEndings ? "CRLF" : "LF");
    }

    private Optional<FileTab> activeTab() {
        return pane.getSelectionModel().getSelectedItem() instanceof FileTab tab
            ? Optional.of(tab)
            : Optional.empty();
    }

    private List<FileTab> fileTabs() {
        List<FileTab> tabs = new ArrayList<>();
        for (Tab tab : pane.getTabs()) {
            if (tab instanceof FileTab fileTab) {
                tabs.add(fileTab);
            }
        }
        return tabs;
    }

    private void showError(String header, String detail) {
        Alert alert = new Alert(Alert.AlertType.ERROR, detail);
        alert.setHeaderText(header);
        ownAlert(alert);
        alert.showAndWait();
    }

    private void ownAlert(Alert alert) {
        theme.style(alert);
        Scene scene = pane.getScene();
        if (scene != null) {
            alert.initOwner(scene.getWindow());
        }
    }

    private static String firstInstalled(String... families) {
        List<String> installed = Font.getFamilies();
        return Stream.of(families)
            .filter(installed::contains)
            .findFirst()
            .orElse("Monospaced");
    }

    /** One error or warning in an open file. The paragraph moves as lines are added or removed above it. */
    private static final class Marker {

        int paragraph;
        final int column;
        final boolean error;
        final String message;

        Marker(JavaRunner.Diagnostic diagnostic) {
            paragraph = diagnostic.line() - 1;
            column = diagnostic.column() - 1;
            error = diagnostic.error();
            message = diagnostic.message();
        }
    }

    private static final class ReadOnlyTab extends Tab {

        ReadOnlyTab() {
            getStyleClass().add("read-only-tab");
            setTooltip(new Tooltip());
        }
    }

    /**
     * Finds the bracket next to the caret and its match by scanning outward from the caret's line,
     * skipping strings, char literals and comments. Line starting states are cached per edit so
     * caret moves never re-scan the whole file.
     */
    private static final class BracketMatcher {

        private static final byte NORMAL = 0;
        private static final byte BLOCK_COMMENT = 1;
        private static final byte TEXT_BLOCK = 2;

        record Match(int caretBracket, int otherBracket) {
            boolean unmatched() {
                return otherBracket < 0;
            }
        }

        private final boolean java;
        private int[] lineStarts = new int[0];
        private byte[] lineStates = new byte[0];
        private int lineCount;
        private boolean dirty = true;

        BracketMatcher(boolean java) {
            this.java = java;
        }

        void invalidate() {
            dirty = true;
        }

        Match find(String text, int caretPos) {
            if (text.isEmpty()) {
                return null;
            }
            if (java && dirty) {
                rebuildLineStates(text);
            }
            int pos = pickBracket(text, caretPos);
            if (pos < 0) {
                return null;
            }
            char ch = text.charAt(pos);
            int other = isOpenBracket(ch)
                ? scanForward(text, pos)
                : scanBackward(text, pos);
            return new Match(pos, other);
        }

        private int pickBracket(String text, int caretPos) {
            if (
                caretPos < text.length() &&
                isBracket(text.charAt(caretPos)) &&
                (!java || isCodeAt(text, caretPos))
            ) {
                return caretPos;
            }
            if (
                caretPos > 0 &&
                isBracket(text.charAt(caretPos - 1)) &&
                (!java || isCodeAt(text, caretPos - 1))
            ) {
                return caretPos - 1;
            }
            return -1;
        }

        private void rebuildLineStates(String text) {
            int n = text.length();
            int cap = Math.max(16, n / 32);
            int[] starts = new int[cap];
            byte[] states = new byte[cap];
            int count = 0;
            starts[count] = 0;
            states[count] = NORMAL;
            count++;

            byte state = NORMAL;
            boolean lineComment = false;
            boolean inString = false;
            boolean inChar = false;

            for (int i = 0; i < n; i++) {
                char c = text.charAt(i);
                if (c == '\n') {
                    lineComment = false;
                    inString = false;
                    inChar = false;
                    if (count == starts.length) {
                        starts = Arrays.copyOf(starts, starts.length * 2);
                        states = Arrays.copyOf(states, states.length * 2);
                    }
                    starts[count] = i + 1;
                    states[count] = state;
                    count++;
                    continue;
                }
                if (lineComment) {
                    continue;
                }
                if (state == BLOCK_COMMENT) {
                    if (c == '*' && i + 1 < n && text.charAt(i + 1) == '/') {
                        state = NORMAL;
                        i++;
                    }
                } else if (state == TEXT_BLOCK) {
                    if (c == '\\' && i + 1 < n && text.charAt(i + 1) != '\n') {
                        i++;
                    } else if (
                        c == '"' &&
                        i + 2 < n &&
                        text.charAt(i + 1) == '"' &&
                        text.charAt(i + 2) == '"'
                    ) {
                        state = NORMAL;
                        i += 2;
                    }
                } else if (inString) {
                    if (c == '\\' && i + 1 < n && text.charAt(i + 1) != '\n') {
                        i++;
                    } else if (c == '"') {
                        inString = false;
                    }
                } else if (inChar) {
                    if (c == '\\' && i + 1 < n && text.charAt(i + 1) != '\n') {
                        i++;
                    } else if (c == '\'') {
                        inChar = false;
                    }
                } else if (c == '/' && i + 1 < n) {
                    char next = text.charAt(i + 1);
                    if (next == '/') {
                        lineComment = true;
                        i++;
                    } else if (next == '*') {
                        state = BLOCK_COMMENT;
                        i++;
                    }
                } else if (c == '"') {
                    if (
                        i + 2 < n &&
                        text.charAt(i + 1) == '"' &&
                        text.charAt(i + 2) == '"'
                    ) {
                        state = TEXT_BLOCK;
                        i += 2;
                    } else {
                        inString = true;
                    }
                } else if (c == '\'') {
                    inChar = true;
                }
            }
            lineStarts = starts;
            lineStates = states;
            lineCount = count;
            dirty = false;
        }

        private int lineIndexOf(int pos) {
            int idx = Arrays.binarySearch(lineStarts, 0, lineCount, pos);
            return idx >= 0 ? idx : -idx - 2;
        }

        private boolean isCodeAt(String text, int target) {
            int line = lineIndexOf(target);
            byte state = lineStates[line];
            boolean inString = false;
            boolean inChar = false;
            int start = lineStarts[line];

            for (int i = start; i <= target; i++) {
                char c = text.charAt(i);
                if (state == BLOCK_COMMENT) {
                    if (
                        c == '*' &&
                        i + 1 < text.length() &&
                        text.charAt(i + 1) == '/'
                    ) {
                        state = NORMAL;
                        i++;
                    }
                } else if (state == TEXT_BLOCK) {
                    if (
                        c == '\\' &&
                        i + 1 < text.length() &&
                        text.charAt(i + 1) != '\n'
                    ) {
                        i++;
                    } else if (
                        c == '"' &&
                        i + 2 < text.length() &&
                        text.charAt(i + 1) == '"' &&
                        text.charAt(i + 2) == '"'
                    ) {
                        state = NORMAL;
                        i += 2;
                    }
                } else if (inString) {
                    if (
                        c == '\\' &&
                        i + 1 < text.length() &&
                        text.charAt(i + 1) != '\n'
                    ) {
                        i++;
                    } else if (c == '"') {
                        inString = false;
                    }
                } else if (inChar) {
                    if (
                        c == '\\' &&
                        i + 1 < text.length() &&
                        text.charAt(i + 1) != '\n'
                    ) {
                        i++;
                    } else if (c == '\'') {
                        inChar = false;
                    }
                } else {
                    if (i == target) {
                        return true;
                    }
                    if (c == '/' && i + 1 < text.length()) {
                        char next = text.charAt(i + 1);
                        if (next == '/') {
                            return false;
                        }
                        if (next == '*') {
                            state = BLOCK_COMMENT;
                            i++;
                        }
                    } else if (c == '"') {
                        if (
                            i + 2 < text.length() &&
                            text.charAt(i + 1) == '"' &&
                            text.charAt(i + 2) == '"'
                        ) {
                            state = TEXT_BLOCK;
                            i += 2;
                        } else {
                            inString = true;
                        }
                    } else if (c == '\'') {
                        inChar = true;
                    }
                }
            }
            return false;
        }

        private int scanForward(String text, int openPos) {
            char[] stack = new char[64];
            int depth = 0;
            stack[depth++] = text.charAt(openPos);

            byte state = NORMAL;
            boolean lineComment = false;
            boolean inString = false;
            boolean inChar = false;
            int n = text.length();

            for (int i = openPos + 1; i < n; i++) {
                char c = text.charAt(i);
                if (c == '\n') {
                    lineComment = false;
                    inString = false;
                    inChar = false;
                    continue;
                }
                if (!java) {
                    if (isOpenBracket(c)) {
                        if (depth == stack.length) {
                            stack = Arrays.copyOf(stack, stack.length * 2);
                        }
                        stack[depth++] = c;
                    } else if (isCloseBracket(c)) {
                        if (depth == 0 || !matches(stack[depth - 1], c)) {
                            return -1;
                        }
                        depth--;
                        if (depth == 0) {
                            return i;
                        }
                    }
                    continue;
                }
                if (lineComment) {
                    continue;
                }
                if (state == BLOCK_COMMENT) {
                    if (c == '*' && i + 1 < n && text.charAt(i + 1) == '/') {
                        state = NORMAL;
                        i++;
                    }
                } else if (state == TEXT_BLOCK) {
                    if (c == '\\' && i + 1 < n && text.charAt(i + 1) != '\n') {
                        i++;
                    } else if (
                        c == '"' &&
                        i + 2 < n &&
                        text.charAt(i + 1) == '"' &&
                        text.charAt(i + 2) == '"'
                    ) {
                        state = NORMAL;
                        i += 2;
                    }
                } else if (inString) {
                    if (c == '\\' && i + 1 < n && text.charAt(i + 1) != '\n') {
                        i++;
                    } else if (c == '"') {
                        inString = false;
                    }
                } else if (inChar) {
                    if (c == '\\' && i + 1 < n && text.charAt(i + 1) != '\n') {
                        i++;
                    } else if (c == '\'') {
                        inChar = false;
                    }
                } else if (c == '/' && i + 1 < n) {
                    char next = text.charAt(i + 1);
                    if (next == '/') {
                        lineComment = true;
                        i++;
                    } else if (next == '*') {
                        state = BLOCK_COMMENT;
                        i++;
                    }
                } else if (c == '"') {
                    if (
                        i + 2 < n &&
                        text.charAt(i + 1) == '"' &&
                        text.charAt(i + 2) == '"'
                    ) {
                        state = TEXT_BLOCK;
                        i += 2;
                    } else {
                        inString = true;
                    }
                } else if (c == '\'') {
                    inChar = true;
                } else if (isOpenBracket(c)) {
                    if (depth == stack.length) {
                        stack = Arrays.copyOf(stack, stack.length * 2);
                    }
                    stack[depth++] = c;
                } else if (isCloseBracket(c)) {
                    if (depth == 0 || !matches(stack[depth - 1], c)) {
                        return -1;
                    }
                    depth--;
                    if (depth == 0) {
                        return i;
                    }
                }
            }
            return -1;
        }

        private int scanBackward(String text, int closePos) {
            char[] stack = new char[64];
            int depth = 0;
            stack[depth++] = text.charAt(closePos);

            if (!java) {
                for (int i = closePos - 1; i >= 0; i--) {
                    char c = text.charAt(i);
                    if (isCloseBracket(c)) {
                        if (depth == stack.length) {
                            stack = Arrays.copyOf(stack, stack.length * 2);
                        }
                        stack[depth++] = c;
                    } else if (isOpenBracket(c)) {
                        if (depth == 0 || !matches(c, stack[depth - 1])) {
                            return -1;
                        }
                        depth--;
                        if (depth == 0) {
                            return i;
                        }
                    }
                }
                return -1;
            }

            int startLine = lineIndexOf(closePos);
            int[] lineBrackets = new int[32];
            for (int line = startLine; line >= 0; line--) {
                int from = lineStarts[line];
                int to =
                    line == startLine ? closePos : lineStarts[line + 1] - 1;
                byte state = lineStates[line];
                boolean inString = false;
                boolean inChar = false;
                int count = 0;

                for (int i = from; i < to; i++) {
                    char c = text.charAt(i);
                    if (state == BLOCK_COMMENT) {
                        if (
                            c == '*' && i + 1 < to && text.charAt(i + 1) == '/'
                        ) {
                            state = NORMAL;
                            i++;
                        }
                    } else if (state == TEXT_BLOCK) {
                        if (c == '\\' && i + 1 < to) {
                            i++;
                        } else if (
                            c == '"' &&
                            i + 2 < to &&
                            text.charAt(i + 1) == '"' &&
                            text.charAt(i + 2) == '"'
                        ) {
                            state = NORMAL;
                            i += 2;
                        }
                    } else if (inString) {
                        if (c == '\\' && i + 1 < to) {
                            i++;
                        } else if (c == '"') {
                            inString = false;
                        }
                    } else if (inChar) {
                        if (c == '\\' && i + 1 < to) {
                            i++;
                        } else if (c == '\'') {
                            inChar = false;
                        }
                    } else if (c == '/' && i + 1 < to) {
                        char next = text.charAt(i + 1);
                        if (next == '/') {
                            break;
                        }
                        if (next == '*') {
                            state = BLOCK_COMMENT;
                            i++;
                        }
                    } else if (c == '"') {
                        if (
                            i + 2 < to &&
                            text.charAt(i + 1) == '"' &&
                            text.charAt(i + 2) == '"'
                        ) {
                            state = TEXT_BLOCK;
                            i += 2;
                        } else {
                            inString = true;
                        }
                    } else if (c == '\'') {
                        inChar = true;
                    } else if (isBracket(c)) {
                        if (count == lineBrackets.length) {
                            lineBrackets = Arrays.copyOf(
                                lineBrackets,
                                lineBrackets.length * 2
                            );
                        }
                        lineBrackets[count++] = i;
                    }
                }

                for (int k = count - 1; k >= 0; k--) {
                    int pos = lineBrackets[k];
                    char c = text.charAt(pos);
                    if (isCloseBracket(c)) {
                        if (depth == stack.length) {
                            stack = Arrays.copyOf(stack, stack.length * 2);
                        }
                        stack[depth++] = c;
                    } else {
                        if (depth == 0 || !matches(c, stack[depth - 1])) {
                            return -1;
                        }
                        depth--;
                        if (depth == 0) {
                            return pos;
                        }
                    }
                }
            }
            return -1;
        }

        private static boolean isBracket(char c) {
            return isOpenBracket(c) || isCloseBracket(c);
        }

        private static boolean isOpenBracket(char c) {
            return c == '(' || c == '[' || c == '{';
        }

        private static boolean isCloseBracket(char c) {
            return c == ')' || c == ']' || c == '}';
        }

        private static boolean matches(char open, char close) {
            return (
                (open == '(' && close == ')') ||
                (open == '[' && close == ']') ||
                (open == '{' && close == '}')
            );
        }
    }

    private final class FileTab extends Tab {

        Path path;
        private final List<Marker> markers = new ArrayList<>();
        // Drawn over the code, never taking clicks: bracket highlights, squiggles, line tints and message pills.
        private final Pane markLayer = new Pane();
        final CodeArea area = new CodeArea();
        // The editor works with \n only; files that used \r\n are written back with \r\n.
        final boolean windowsLineEndings;
        final boolean java;
        final HBox jumpBar = new HBox();
        private final BracketMatcher bracketMatcher;
        private BracketMatcher.Match bracketMatch;
        private List<IndexRange> findMatches = List.of();
        private int findCurrent = -1;
        private boolean drawingMarks;
        private boolean redrawPending;
        private ContextMenu symbolMenu;
        String savedText;

        FileTab(Path path, String diskText) {
            this.path = path;
            this.windowsLineEndings = diskText.contains("\r\n");
            this.java = path.getFileName().toString().endsWith(".java");
            this.bracketMatcher = new BracketMatcher(this.java);
            this.savedText = diskText.replace("\r\n", "\n");

            area.styleProperty().bind(areaStyle);
            area.setParagraphGraphicFactory(this::lineNumber);
            area.setLineHighlighterOn(true);
            area.replaceText(savedText);
            area.getUndoManager().forgetHistory();
            area.moveTo(0);
            if (java) {
                area.setStyleSpans(0, JavaSyntax.highlight(savedText));
                // Recolour after typing pauses, not on every key.
                area.multiPlainChanges()
                    .successionEnds(Duration.ofMillis(60))
                    .subscribe(changes ->
                        area.setStyleSpans(
                            0,
                            JavaSyntax.highlight(area.getText())
                        )
                    );
            }
            area.textProperty().addListener((obs, old, now) -> updateTitle());
            area.caretPositionProperty().addListener((obs, old, now) -> {
                updateJumpBar();
                if (isSelected()) {
                    updateStatus();
                }
                updateBracketMatch();
            });
            area.selectionProperty().addListener((obs, old, now) ->
                updateBracketMatch()
            );
            // Before the editing keys, so Enter and Tab pick a suggestion while the list is open.
            if (java) {
                new CompletionPopup(area, () -> this.path, () -> projectRoot);
            }
            area.addEventFilter(KeyEvent.KEY_PRESSED, this::handleEditingKey);
            area.addEventFilter(KeyEvent.KEY_TYPED, this::handleTypedKey);
            area.setContextMenu(buildEditorMenu());

            VirtualizedScrollPane<CodeArea> scroller =
                new VirtualizedScrollPane<>(area);
            scroller.addEventFilter(ScrollEvent.SCROLL, event -> {
                if (event.isShortcutDown() && event.getDeltaY() != 0) {
                    if (event.getDeltaY() > 0) {
                        zoomIn();
                    } else {
                        zoomOut();
                    }
                    event.consume();
                }
            });
            markLayer.setMouseTransparent(true);
            markLayer.getStyleClass().add("mark-layer");
            Rectangle markClip = new Rectangle();
            markClip.widthProperty().bind(markLayer.widthProperty());
            markClip.heightProperty().bind(markLayer.heightProperty());
            markLayer.setClip(markClip);
            StackPane codeView = new StackPane(scroller, markLayer);
            // Scrolling, resizing and typing all move the text, so the marks are redrawn from it.
            area.viewportDirtyEvents().subscribe(event -> drawMarks());
            area.plainTextChanges().subscribe(change -> {
                bracketMatcher.invalidate();
                shiftMarkers(change);
                updateBracketMatch();
            });
            jumpBar.getStyleClass().add("jump-bar");
            jumpBar.setAlignment(Pos.CENTER_LEFT);
            VBox content = new VBox(jumpBar, codeView);
            VBox.setVgrow(codeView, Priority.ALWAYS);
            setContent(content);
            setGraphic(Icons.forFile(path));
            setTooltip(new Tooltip(path.toString()));
            setOnCloseRequest(event -> {
                if (!confirmClose(this)) {
                    event.consume();
                }
            });
            updateTitle();
            updateJumpBar();
            updateBracketMatch();
        }

        boolean isDirty() {
            return !area.getText().equals(savedText);
        }

        void showDiagnostics(List<JavaRunner.Diagnostic> all) {
            markers.clear();
            for (JavaRunner.Diagnostic diagnostic : all) {
                if (diagnostic.file().equals(path)) {
                    markers.add(new Marker(diagnostic));
                }
            }
            // After layout, so the text has positions to measure.
            Platform.runLater(this::drawMarks);
        }

        private void updateBracketMatch() {
            bracketMatch =
                area.getSelection().getLength() == 0
                    ? bracketMatcher.find(
                          area.getText(),
                          area.getCaretPosition()
                      )
                    : null;
            drawMarks();
            Platform.runLater(this::drawMarks);
        }

        /** Edits above a mark move it; an edit on its line removes it (the student is fixing it). */
        private void shiftMarkers(PlainTextChange change) {
            if (markers.isEmpty()) {
                return;
            }
            int first = area
                .offsetToPosition(
                    change.getPosition(),
                    TwoDimensional.Bias.Forward
                )
                .getMajor();
            int removed = (int) change
                .getRemoved()
                .chars()
                .filter(ch -> ch == '\n')
                .count();
            int inserted = (int) change
                .getInserted()
                .chars()
                .filter(ch -> ch == '\n')
                .count();
            markers.removeIf(
                marker ->
                    marker.paragraph >= first &&
                    marker.paragraph <= first + removed
            );
            for (Marker marker : markers) {
                if (marker.paragraph > first) {
                    marker.paragraph += inserted - removed;
                }
            }
            drawMarks();
        }

        void showFindMatches(List<IndexRange> matches, int current) {
            findMatches = matches;
            findCurrent = current;
            drawMarks();
        }

        /** Lines first..last covered by the selection; a selection ending at a line's start leaves that line out. */
        int[] selectedLines() {
            IndexRange selection = area.getSelection();
            int first = area.offsetToPosition(selection.getStart(), TwoDimensional.Bias.Forward).getMajor();
            TwoDimensional.Position end = area.offsetToPosition(selection.getEnd(), TwoDimensional.Bias.Forward);
            int last = end.getMajor();
            if (selection.getLength() > 0 && end.getMinor() == 0 && last > first) {
                last--;
            }
            return new int[] {first, last};
        }

        /**
         * Replaces whole lines in one undo step. With lines given, those lines are selected afterwards;
         * otherwise the caret stays on its line, moved along with its indent.
         */
        void applyLineEdits(List<CodeActions.LineEdit> edits, int[] lines) {
            if (edits.isEmpty()) {
                return;
            }
            int caretLine = area.getCurrentParagraph();
            int caretColumn = area.getCaretColumn();
            int lengthBefore = area.getParagraphLength(caretLine);
            var change = area.createMultiChange(edits.size());
            // Last line first, so the offsets of earlier lines stay right.
            for (int i = edits.size() - 1; i >= 0; i--) {
                CodeActions.LineEdit edit = edits.get(i);
                int start = area.getAbsolutePosition(edit.line(), 0);
                change.replaceText(start, start + area.getParagraphLength(edit.line()), edit.text());
            }
            change.commit();
            if (lines != null) {
                area.selectRange(area.getAbsolutePosition(lines[0], 0),
                        area.getAbsolutePosition(lines[1], area.getParagraphLength(lines[1])));
            } else {
                int lengthAfter = area.getParagraphLength(caretLine);
                area.moveTo(caretLine, Math.max(0, Math.min(lengthAfter, caretColumn + lengthAfter - lengthBefore)));
            }
            area.requestFollowCaret();
        }

        private void drawMarks() {
            if (drawingMarks) {
                redrawPending = true;
                return;
            }
            drawingMarks = true;
            try {
                do {
                    redrawPending = false;
                    markLayer.getChildren().clear();
                    if (area.getScene() == null) {
                        continue;
                    }
                    drawFindMatches();
                    if (!markers.isEmpty()) {
                        Map<Integer, List<Marker>> byLine =
                            new LinkedHashMap<>();
                        for (Marker marker : markers) {
                            if (
                                marker.paragraph >= 0 &&
                                marker.paragraph < area.getParagraphs().size()
                            ) {
                                byLine
                                    .computeIfAbsent(marker.paragraph, line ->
                                        new ArrayList<>()
                                    )
                                    .add(marker);
                            }
                        }
                        for (Map.Entry<
                            Integer,
                            List<Marker>
                        > entry : byLine.entrySet()) {
                            drawLine(entry.getKey(), entry.getValue());
                        }
                    }
                    if (bracketMatch != null) {
                        drawBracket(
                            bracketMatch.caretBracket(),
                            bracketMatch.unmatched()
                        );
                        if (bracketMatch.otherBracket() >= 0) {
                            drawBracket(bracketMatch.otherBracket(), false);
                        }
                    }
                } while (redrawPending);
            } finally {
                drawingMarks = false;
            }
        }

        /** A box around each find match on screen; the current one stands out. */
        private void drawFindMatches() {
            if (findMatches.isEmpty() || area.getParagraphs().isEmpty()) {
                return;
            }
            int from = area.getAbsolutePosition(area.firstVisibleParToAllParIndex(), 0);
            int lastLine = area.lastVisibleParToAllParIndex();
            int to = area.getAbsolutePosition(lastLine, area.getParagraphLength(lastLine));
            for (int i = 0; i < findMatches.size(); i++) {
                IndexRange match = findMatches.get(i);
                if (match.getEnd() < from || match.getStart() > to) {
                    continue;
                }
                boolean current = i == findCurrent;
                area.getCharacterBoundsOnScreen(match.getStart(), match.getEnd())
                    .map(markLayer::screenToLocal)
                    .ifPresent(bounds -> {
                        Rectangle box = new Rectangle(bounds.getMinX() - 1, bounds.getMinY(),
                                bounds.getWidth() + 2, bounds.getHeight());
                        box.setArcWidth(4);
                        box.setArcHeight(4);
                        box.getStyleClass().add(current ? "find-current" : "find-match");
                        markLayer.getChildren().add(box);
                    });
            }
        }

        private void drawBracket(int pos, boolean unmatched) {
            if (pos < 0 || pos >= area.getLength()) {
                return;
            }
            area.getCharacterBoundsOnScreen(pos, pos + 1)
                .map(markLayer::screenToLocal)
                .ifPresent(bounds -> {
                    Rectangle box = new Rectangle(
                        bounds.getMinX() - 1,
                        bounds.getMinY(),
                        Math.max(bounds.getWidth() + 2, 6),
                        bounds.getHeight()
                    );
                    box.setArcWidth(4);
                    box.setArcHeight(4);
                    box.getStyleClass().add(
                        unmatched ? "bracket-unmatched" : "bracket-match"
                    );
                    markLayer.getChildren().add(box);
                });
        }

        /** Tint, a squiggle under each problem, and the first message (with a count of the rest) after the code. */
        private void drawLine(int paragraph, List<Marker> lineMarkers) {
            Optional<Bounds> lineOnScreen = area.getParagraphBoundsOnScreen(
                paragraph
            );
            if (lineOnScreen.isEmpty()) {
                return; // scrolled out of view
            }
            Bounds line = markLayer.screenToLocal(lineOnScreen.get());
            boolean error = lineMarkers
                .stream()
                .anyMatch(marker -> marker.error);
            String kind = error ? "error" : "warning";
            Rectangle tint = new Rectangle(
                0,
                line.getMinY(),
                markLayer.getWidth(),
                line.getHeight()
            );
            tint.getStyleClass().addAll("mark-line", kind);
            markLayer.getChildren().add(tint);

            String text = area.getParagraph(paragraph).getText();
            int lineStart = area.getAbsolutePosition(paragraph, 0);
            for (Marker marker : lineMarkers) {
                int[] range = squiggleRange(text, marker.column);
                if (range[1] > range[0]) {
                    area.getCharacterBoundsOnScreen(
                        lineStart + range[0],
                        lineStart + range[1]
                    )
                        .map(markLayer::screenToLocal)
                        .ifPresent(chars ->
                            markLayer
                                .getChildren()
                                .add(squiggle(chars, marker.error))
                        );
                }
            }

            double codeEnd = text.isEmpty()
                ? line.getMinX()
                : area
                      .getCharacterBoundsOnScreen(
                          lineStart + text.length() - 1,
                          lineStart + text.length()
                      )
                      .map(markLayer::screenToLocal)
                      .map(Bounds::getMaxX)
                      .orElse(line.getMinX());
            Marker shown = lineMarkers
                .stream()
                .filter(marker -> marker.error == error)
                .findFirst()
                .orElseThrow();
            String more =
                lineMarkers.size() > 1
                    ? "   +" + (lineMarkers.size() - 1) + " more"
                    : "";
            Label pill = new Label(
                shown.message + more,
                error ? Icons.error() : Icons.warning()
            );
            pill.getStyleClass().addAll("inline-diagnostic", kind);
            markLayer.getChildren().add(pill);
            pill.applyCss();
            pill.autosize();
            pill.relocate(
                codeEnd + 24,
                line.getMinY() + (line.getHeight() - pill.getHeight()) / 2
            );
        }

        /**
         * The characters to underline: the word at the column, one character for punctuation, the last
         * character when javac points past the end ("';' expected"), or the whole line without a column.
         */
        private static int[] squiggleRange(String text, int column) {
            if (column < 0 || column > text.length()) {
                int start = text.length() - text.stripLeading().length();
                return new int[] { start, text.stripTrailing().length() };
            }
            if (column == text.length()) {
                return new int[] { Math.max(0, column - 1), column };
            }
            int end = column;
            while (
                end < text.length() &&
                Character.isJavaIdentifierPart(text.charAt(end))
            ) {
                end++;
            }
            return new int[] { column, Math.max(end, column + 1) };
        }

        private static Polyline squiggle(Bounds chars, boolean error) {
            double y = chars.getMaxY() - 1;
            double left = chars.getMinX();
            double right = Math.max(chars.getMaxX(), left + 6);
            Polyline wave = new Polyline(left, y);
            boolean up = true;
            for (double x = left + 2; x <= right + 0.01; x += 2) {
                wave.getPoints().addAll(x, up ? y - 2 : y);
                up = !up;
            }
            wave.getStyleClass().addAll(
                "squiggle",
                error ? "error" : "warning"
            );
            return wave;
        }

        /** Same text and undo history, new name. Colouring stays as it was opened (Java or plain). */
        void relocate(Path newPath) {
            path = newPath;
            setGraphic(Icons.forFile(newPath));
            getTooltip().setText(newPath.toString());
            updateTitle();
            updateJumpBar();
        }

        void redrawAfterZoom() {
            area.layout();
            drawMarks();
        }

        /** Right-aligned line number; the caret's line is brighter. */
        private Node lineNumber(int paragraph) {
            Label number = new Label(String.valueOf(paragraph + 1));
            number.getStyleClass().add("lineno");
            number.setAlignment(Pos.CENTER_RIGHT);
            number.styleProperty().bind(gutterStyle);
            // Room for four digits, so the code does not shift sideways as the file grows.
            number.setMinWidth(Region.USE_PREF_SIZE);
            number.prefWidthProperty().bind(gutterWidth);
            BooleanBinding current = Bindings.createBooleanBinding(
                () -> area.getCurrentParagraph() == paragraph,
                area.currentParagraphProperty()
            );
            number.pseudoClassStateChanged(CURRENT_LINE, current.get());
            current.addListener((obs, old, now) ->
                number.pseudoClassStateChanged(CURRENT_LINE, now)
            );
            // The label must own the binding: the area only holds bindings weakly.
            number.getProperties().put(CURRENT_LINE, current);
            return number;
        }

        void updateTitle() {
            setText(path.getFileName() + (isDirty() ? "  ●" : ""));
        }

        private ContextMenu buildEditorMenu() {
            MenuItem format = new MenuItem("Reformat Code");
            format.setOnAction(event -> {
                if (onReformatAction != null) {
                    onReformatAction.run();
                } else {
                    reformat();
                }
            });
            MenuItem comment = new MenuItem("Toggle Comment");
            comment.setOnAction(event -> toggleComment());
            MenuItem cut = new MenuItem("Cut");
            cut.setOnAction(event -> area.cut());
            MenuItem copy = new MenuItem("Copy");
            copy.setOnAction(event -> area.copy());
            MenuItem paste = new MenuItem("Paste");
            paste.setOnAction(event -> area.paste());
            MenuItem selectAll = new MenuItem("Select All");
            selectAll.setOnAction(event -> area.selectAll());
            ContextMenu menu = new ContextMenu(
                format,
                comment,
                new SeparatorMenuItem(),
                cut,
                copy,
                paste,
                new SeparatorMenuItem(),
                selectAll
            );
            return menu;
        }

        /** project > src > Main.java > Main > main(), following the caret; clicking opens the symbol picker. */
        void updateJumpBar() {
            List<Node> crumbs = new ArrayList<>();
            Path shown =
                projectRoot != null && path.startsWith(projectRoot)
                    ? projectRoot
                          .getFileName()
                          .resolve(projectRoot.relativize(path))
                    : path.getFileName();
            List<JavaSyntax.Symbol> enclosing = java
                ? JavaSyntax.symbolsAt(area.getText(), area.getCaretPosition())
                : List.of();
            for (int i = 0; i < shown.getNameCount(); i++) {
                boolean last = i == shown.getNameCount() - 1;
                String name = shown.getName(i).toString();
                if (last && java) {
                    crumbs.add(
                        symbolCrumb(
                            name,
                            Icons.forFile(path),
                            enclosing.isEmpty(),
                            null
                        )
                    );
                } else {
                    crumbs.add(crumb(name, last ? Icons.forFile(path) : null));
                }
            }
            if (java) {
                for (int i = 0; i < enclosing.size(); i++) {
                    JavaSyntax.Symbol symbol = enclosing.get(i);
                    boolean method =
                        symbol.kind() == JavaSyntax.SymbolKind.METHOD;
                    Label kind = new Label(method ? "M" : "C");
                    kind.getStyleClass().addAll(
                        "symbol-badge",
                        method ? "method" : "class"
                    );
                    boolean lastSymbol = i == enclosing.size() - 1;
                    crumbs.add(
                        symbolCrumb(
                            method ? symbol.name() + "()" : symbol.name(),
                            kind,
                            lastSymbol,
                            symbol
                        )
                    );
                }
            }
            List<Node> withSeparators = new ArrayList<>();
            for (Node crumb : crumbs) {
                if (!withSeparators.isEmpty()) {
                    Label separator = new Label("›");
                    separator.getStyleClass().add("jump-separator");
                    withSeparators.add(separator);
                }
                withSeparators.add(crumb);
            }
            jumpBar.getChildren().setAll(withSeparators);
        }

        private Node crumb(String text, Node graphic) {
            Label label = new Label(text, graphic);
            label.getStyleClass().add("jump-crumb");
            return label;
        }

        private Button symbolCrumb(
            String text,
            Node graphic,
            boolean active,
            JavaSyntax.Symbol activeSymbol
        ) {
            Button button = new Button(text, graphic);
            button.getStyleClass().add("jump-crumb-button");
            if (active) {
                button.getStyleClass().add("active");
            }
            button.setFocusTraversable(false);
            button.setOnAction(event -> showSymbolMenu(button, activeSymbol));
            return button;
        }

        private void showSymbolMenu(
            Button anchor,
            JavaSyntax.Symbol currentSymbol
        ) {
            if (symbolMenu != null && symbolMenu.isShowing()) {
                symbolMenu.hide();
                return;
            }
            ContextMenu menu = new ContextMenu();
            menu.getStyleClass().add("jump-symbol-menu");
            List<JavaSyntax.SymbolLocation> symbols = JavaSyntax.allSymbols(
                area.getText()
            );
            if (symbols.isEmpty()) {
                MenuItem empty = new MenuItem("No classes or methods");
                empty.setDisable(true);
                menu.getItems().add(empty);
            } else {
                for (JavaSyntax.SymbolLocation sym : symbols) {
                    boolean isMethod = sym.kind() == JavaSyntax.SymbolKind.METHOD;
                    Label title = new Label(
                        (isMethod ? "Method " : "Class ") +
                            (isMethod ? sym.name() + "()" : sym.name())
                    );
                    title.getStyleClass().add("jump-menu-name");
                    Region spacer = new Region();
                    HBox.setHgrow(spacer, Priority.ALWAYS);
                    Label line = new Label("Ln " + sym.line());
                    line.getStyleClass().add("jump-menu-line");
                    HBox row = new HBox(24, title, spacer, line);
                    row.setAlignment(Pos.CENTER_LEFT);
                    row.getStyleClass().add("jump-menu-row");
                    if (
                        currentSymbol != null &&
                        currentSymbol.kind() == sym.kind() &&
                        currentSymbol.name().equals(sym.name())
                    ) {
                        row.getStyleClass().add("current");
                    }
                    CustomMenuItem item = new CustomMenuItem(row, true);
                    item.getStyleClass().add("jump-menu-item");
                    item.setOnAction(e -> jumpToLine(sym.line()));
                    menu.getItems().add(item);
                }
            }
            symbolMenu = menu;
            menu.show(anchor, Side.BOTTOM, 0, 4);
        }

        private void jumpToLine(int line) {
            int paragraph = Math.max(
                0,
                Math.min(line - 1, area.getParagraphs().size() - 1)
            );
            String text = area.getParagraph(paragraph).getText();
            int firstNonSpace = text.length() - text.stripLeading().length();
            area.moveTo(paragraph, firstNonSpace);
            area.showParagraphAtCenter(paragraph);
            area.requestFollowCaret();
            area.requestFocus();
        }

        private void handleEditingKey(KeyEvent event) {
            // Code completion, which sees keys first, may have used this one (Enter or Tab on a suggestion).
            if (event.isConsumed()) {
                return;
            }
            if (
                event.isControlDown() || event.isAltDown() || event.isMetaDown()
            ) {
                return;
            }
            if (event.getCode() == KeyCode.ENTER) {
                insertNewline();
                event.consume();
            } else if (event.getCode() == KeyCode.TAB) {
                if (event.isShiftDown()) {
                    outdentSelectedLines();
                } else if (area.getSelectedText().contains("\n")) {
                    indentSelectedLines();
                } else {
                    area.replaceSelection(INDENT);
                }
                event.consume();
            } else if (
                event.getCode() == KeyCode.BACK_SPACE &&
                !event.isShiftDown() &&
                area.getSelection().getLength() == 0
            ) {
                int pos = area.getCaretPosition();
                String text = area.getText();
                if (
                    pos > 0 &&
                    pos < text.length() &&
                    isMatchingPair(text.charAt(pos - 1), text.charAt(pos))
                ) {
                    area.deleteText(pos - 1, pos + 1);
                    event.consume();
                }
            }
        }

        /** Keeps the indentation of the current line, one level deeper after "{", and splits "{}". */
        private void insertNewline() {
            String text = area.getText();
            int position = area.getSelection().getStart();
            int lineStart = text.lastIndexOf('\n', position - 1) + 1;
            String before = text.substring(lineStart, position);
            String indent = before.substring(
                0,
                before.length() - before.stripLeading().length()
            );
            boolean opensBlock = before.stripTrailing().endsWith("{");
            int selectionEnd = area.getSelection().getEnd();
            boolean closesNext =
                selectionEnd < text.length() &&
                text.charAt(selectionEnd) == '}';

            if (opensBlock && closesNext) {
                area.replaceSelection("\n" + indent + INDENT + "\n" + indent);
                area.moveTo(position + 1 + indent.length() + INDENT.length());
            } else {
                area.replaceSelection(
                    "\n" + indent + (opensBlock ? INDENT : "")
                );
            }
            area.requestFollowCaret();
        }

        /** Auto-pairs, wraps selections, steps over closers, and keeps "}" outdenting on blank lines. */
        private void handleTypedKey(KeyEvent event) {
            if (event.isConsumed()) {
                return;
            }
            // Ctrl+Alt is AltGr on Windows, which types [, ], {, } on many keyboard layouts.
            boolean shortcut =
                (event.isControlDown() ||
                    event.isAltDown() ||
                    event.isMetaDown()) &&
                !(event.isControlDown() && event.isAltDown());
            String typed = event.getCharacter();
            if (
                shortcut ||
                typed.length() != 1 ||
                Character.isISOControl(typed.charAt(0))
            ) {
                return;
            }
            char ch = typed.charAt(0);
            IndexRange selection = area.getSelection();
            if (selection.getLength() > 0) {
                if (isOpeningPair(ch)) {
                    int start = selection.getStart();
                    int end = selection.getEnd();
                    area.replaceSelection(
                        ch + area.getSelectedText() + closingFor(ch)
                    );
                    area.selectRange(start + 1, end + 1);
                    event.consume();
                }
                return;
            }

            int pos = area.getCaretPosition();
            String text = area.getText();
            if (ch == '}') {
                int lineStart = text.lastIndexOf('\n', pos - 1) + 1;
                String before = text.substring(lineStart, pos);
                if (before.isBlank() && before.endsWith(INDENT)) {
                    area.deleteText(pos - INDENT.length(), pos);
                    pos -= INDENT.length();
                    text = area.getText();
                }
            }

            if (
                isClosingPair(ch) &&
                pos < text.length() &&
                text.charAt(pos) == ch &&
                !(isQuote(ch) && isEscaped(text, pos))
            ) {
                area.moveTo(pos + 1);
                event.consume();
                return;
            }

            if (!isOpeningPair(ch)) {
                return;
            }
            boolean nextOk =
                pos == text.length() ||
                Character.isWhitespace(text.charAt(pos)) ||
                isClosingBracket(text.charAt(pos));
            if (!nextOk) {
                return;
            }
            if (isQuote(ch)) {
                if (
                    pos > 0 &&
                    (Character.isLetterOrDigit(text.charAt(pos - 1)) ||
                        isEscaped(text, pos))
                ) {
                    return;
                }
                if (java && isInsideStringOrComment(text, pos, ch)) {
                    return;
                }
            }
            area.replaceSelection(String.valueOf(ch) + closingFor(ch));
            area.moveTo(pos + 1);
            event.consume();
        }

        private static boolean isInsideStringOrComment(
            String text,
            int pos,
            char quote
        ) {
            String probeX = text.substring(0, pos) + 'x' + text.substring(pos);
            if (JavaSyntax.maskCommentsAndLiterals(probeX).charAt(pos) == ' ') {
                return true;
            }
            // Also catch an unclosed quote earlier on the same line without pairing against quotes after pos.
            String prefixQuote = text.substring(0, pos) + quote;
            return (
                JavaSyntax.maskCommentsAndLiterals(prefixQuote).charAt(pos) ==
                ' '
            );
        }

        private static boolean isEscaped(String text, int pos) {
            int slashes = 0;
            for (int i = pos - 1; i >= 0 && text.charAt(i) == '\\'; i--) {
                slashes++;
            }
            return (slashes & 1) == 1;
        }

        private static boolean isOpeningPair(char ch) {
            return (
                ch == '(' || ch == '[' || ch == '{' || ch == '"' || ch == '\''
            );
        }

        private static boolean isClosingPair(char ch) {
            return (
                ch == ')' || ch == ']' || ch == '}' || ch == '"' || ch == '\''
            );
        }

        private static boolean isClosingBracket(char ch) {
            return ch == ')' || ch == ']' || ch == '}';
        }

        private static boolean isQuote(char ch) {
            return ch == '"' || ch == '\'';
        }

        private static char closingFor(char open) {
            return switch (open) {
                case '(' -> ')';
                case '[' -> ']';
                case '{' -> '}';
                default -> open;
            };
        }

        private static boolean isMatchingPair(char open, char close) {
            return isOpeningPair(open) && closingFor(open) == close;
        }

        private void indentSelectedLines() {
            int first = area
                .offsetToPosition(
                    area.getSelection().getStart(),
                    TwoDimensional.Bias.Forward
                )
                .getMajor();
            int last = area
                .offsetToPosition(
                    area.getSelection().getEnd(),
                    TwoDimensional.Bias.Forward
                )
                .getMajor();
            for (int paragraph = first; paragraph <= last; paragraph++) {
                area.insertText(paragraph, 0, INDENT);
            }
            area.selectRange(
                area.getAbsolutePosition(first, 0),
                area.getAbsolutePosition(last, area.getParagraphLength(last))
            );
        }

        private void outdentSelectedLines() {
            int first = area
                .offsetToPosition(
                    area.getSelection().getStart(),
                    TwoDimensional.Bias.Forward
                )
                .getMajor();
            int last = area
                .offsetToPosition(
                    area.getSelection().getEnd(),
                    TwoDimensional.Bias.Forward
                )
                .getMajor();
            for (int paragraph = first; paragraph <= last; paragraph++) {
                String line = area.getParagraph(paragraph).getText();
                int remove = 0;
                while (
                    remove < INDENT.length() &&
                    remove < line.length() &&
                    line.charAt(remove) == ' '
                ) {
                    remove++;
                }
                if (remove > 0) {
                    area.deleteText(paragraph, 0, paragraph, remove);
                }
            }
        }
    }
}

package com.liquidj;

import java.io.IOException;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import javafx.beans.binding.Bindings;
import javafx.beans.binding.BooleanBinding;
import javafx.beans.property.ReadOnlyBooleanProperty;
import javafx.beans.property.ReadOnlyBooleanWrapper;
import javafx.beans.property.ReadOnlyStringProperty;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.css.PseudoClass;
import javafx.application.Platform;
import javafx.geometry.Bounds;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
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
    static final String CODE_FONT_FAMILY = firstInstalled("Geist Mono", "Cascadia Mono", "Consolas",
            "Menlo", "DejaVu Sans Mono", "Monospaced");
    static final Font CODE_FONT = Font.font(CODE_FONT_FAMILY, 13);

    private static final PseudoClass CURRENT_LINE = PseudoClass.getPseudoClass("current");

    private static final String INDENT = "    ";
    // The editor gets slow on huge files; student sources are far below this.
    private static final long MAX_FILE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_VISITS = 100;

    private final TabPane pane = new TabPane();
    private final StackPane root;
    private final ReadOnlyStringWrapper caret = new ReadOnlyStringWrapper("");
    private final ReadOnlyStringWrapper lineEnding = new ReadOnlyStringWrapper("");
    private final Theme theme;
    private Path projectRoot;
    // Files in the order they were shown, for Back and Forward. Closed tabs stay, so Back can reopen them.
    private final List<Path> visits = new ArrayList<>();
    private int visitIndex = -1;
    private boolean navigating;
    private final ReadOnlyBooleanWrapper canGoBack = new ReadOnlyBooleanWrapper(false);
    private final ReadOnlyBooleanWrapper canGoForward = new ReadOnlyBooleanWrapper(false);
    // Errors and warnings from the last build, for tabs open now and tabs opened later.
    private List<JavaRunner.Diagnostic> diagnostics = List.of();

    EditorTabs(Theme theme) {
        this.theme = theme;
        pane.setId("editor-tabs");
        pane.setTabClosingPolicy(TabPane.TabClosingPolicy.ALL_TABS);
        pane.visibleProperty().bind(Bindings.isNotEmpty(pane.getTabs()));
        pane.getSelectionModel().selectedItemProperty().addListener((obs, old, tab) -> {
            updateStatus();
            if (tab instanceof FileTab fileTab) {
                recordVisit(fileTab.path);
            }
            updateNavigation();
        });

        Node empty = emptyState();
        empty.visibleProperty().bind(pane.visibleProperty().not());
        root = new StackPane(empty, pane);
        root.getStyleClass().add("editor-area");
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
            int paragraph = Math.max(0, Math.min(line - 1, area.getParagraphs().size() - 1));
            int start = area.getAbsolutePosition(paragraph, 0);
            area.selectRange(start, start + area.getParagraphLength(paragraph));
            area.requestFollowCaret();
            area.requestFocus();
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
        if (selected != null && (!(selected instanceof FileTab tab) || confirmClose(tab))) {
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
                text = Files.readString(path, StandardCharsets.UTF_8).replace("\r\n", "\n");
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

    /** After a rename on disk: tabs for the file, or for files inside the folder, follow it. Edits are kept. */
    void moved(Path from, Path to) {
        for (FileTab tab : fileTabs()) {
            if (tab.path.startsWith(from)) {
                tab.relocate(to.resolve(from.relativize(tab.path)));
            }
        }
        visits.replaceAll(path -> path.startsWith(from) ? to.resolve(from.relativize(path)) : path);
        updateStatus();
    }

    boolean hasUnsavedUnder(Path target) {
        return fileTabs().stream().anyMatch(tab -> tab.path.startsWith(target) && tab.isDirty());
    }

    /** After a delete: closes tabs for the file, or for files inside the folder, without asking. */
    void closeUnder(Path target) {
        pane.getTabs().removeIf(tab -> tab instanceof FileTab fileTab && fileTab.path.startsWith(target));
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

    private void recordVisit(Path path) {
        if (navigating || (visitIndex >= 0 && visits.get(visitIndex).equals(path))) {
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
        int target = onReadOnlyTab() && step < 0 ? visitIndex : visitIndex + step;
        while (target >= 0 && target < visits.size()) {
            Path path = visits.get(target);
            Optional<FileTab> tab = Files.isRegularFile(path) ? openVisited(path) : Optional.empty();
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
        return pane.getSelectionModel().getSelectedItem() instanceof ReadOnlyTab;
    }

    private Node emptyState() {
        Label title = new Label("No file open");
        title.getStyleClass().add("empty-title");
        VBox hints = new VBox(6,
                hint("Open a file", "Double-click it in Files"),
                hint("New Java File", "Ctrl+N"),
                hint("Run", "F5"));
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
                showError("Can't open " + name, "The file is larger than 2 MB.");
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
        String onDisk = tab.windowsLineEndings ? text.replace("\n", "\r\n") : text;
        try {
            Files.writeString(tab.path, onDisk, StandardCharsets.UTF_8);
        } catch (IOException e) {
            showError("Could not save " + tab.path.getFileName(), e.getMessage());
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
        ButtonType saveButton = new ButtonType("Save", ButtonBar.ButtonData.YES);
        ButtonType discardButton = new ButtonType("Don't Save", ButtonBar.ButtonData.NO);
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION, "Your changes will be lost if you don't save them.",
                saveButton, discardButton, ButtonType.CANCEL);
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
        caret.set("Ln " + (area.getCurrentParagraph() + 1) + ", Col " + (area.getCaretColumn() + 1));
        lineEnding.set(active.get().windowsLineEndings ? "CRLF" : "LF");
    }

    private Optional<FileTab> activeTab() {
        return pane.getSelectionModel().getSelectedItem() instanceof FileTab tab ? Optional.of(tab) : Optional.empty();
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
        return Stream.of(families).filter(installed::contains).findFirst().orElse("Monospaced");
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

    private final class FileTab extends Tab {
        Path path;
        private final List<Marker> markers = new ArrayList<>();
        // Drawn over the code, never taking clicks: squiggles, line tints and message pills.
        private final Pane markLayer = new Pane();
        final CodeArea area = new CodeArea();
        // The editor works with \n only; files that used \r\n are written back with \r\n.
        final boolean windowsLineEndings;
        final boolean java;
        final HBox jumpBar = new HBox();
        String savedText;

        FileTab(Path path, String diskText) {
            this.path = path;
            this.windowsLineEndings = diskText.contains("\r\n");
            this.java = path.getFileName().toString().endsWith(".java");
            this.savedText = diskText.replace("\r\n", "\n");

            area.setStyle("-fx-font-family: '" + CODE_FONT_FAMILY + "';");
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
                        .subscribe(changes -> area.setStyleSpans(0, JavaSyntax.highlight(area.getText())));
            }
            area.textProperty().addListener((obs, old, now) -> updateTitle());
            area.caretPositionProperty().addListener((obs, old, now) -> {
                updateJumpBar();
                if (isSelected()) {
                    updateStatus();
                }
            });
            area.addEventFilter(KeyEvent.KEY_PRESSED, this::handleEditingKey);
            area.addEventFilter(KeyEvent.KEY_TYPED, this::handleTypedBrace);

            VirtualizedScrollPane<CodeArea> scroller = new VirtualizedScrollPane<>(area);
            markLayer.setMouseTransparent(true);
            markLayer.getStyleClass().add("mark-layer");
            Rectangle markClip = new Rectangle();
            markClip.widthProperty().bind(markLayer.widthProperty());
            markClip.heightProperty().bind(markLayer.heightProperty());
            markLayer.setClip(markClip);
            StackPane codeView = new StackPane(scroller, markLayer);
            // Scrolling, resizing and typing all move the text, so the marks are redrawn from it.
            area.viewportDirtyEvents().subscribe(event -> drawMarks());
            area.plainTextChanges().subscribe(this::shiftMarkers);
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

        /** Edits above a mark move it; an edit on its line removes it (the student is fixing it). */
        private void shiftMarkers(PlainTextChange change) {
            if (markers.isEmpty()) {
                return;
            }
            int first = area.offsetToPosition(change.getPosition(), TwoDimensional.Bias.Forward).getMajor();
            int removed = (int) change.getRemoved().chars().filter(ch -> ch == '\n').count();
            int inserted = (int) change.getInserted().chars().filter(ch -> ch == '\n').count();
            markers.removeIf(marker -> marker.paragraph >= first && marker.paragraph <= first + removed);
            for (Marker marker : markers) {
                if (marker.paragraph > first) {
                    marker.paragraph += inserted - removed;
                }
            }
            drawMarks();
        }

        private void drawMarks() {
            markLayer.getChildren().clear();
            if (markers.isEmpty() || area.getScene() == null) {
                return;
            }
            Map<Integer, List<Marker>> byLine = new LinkedHashMap<>();
            for (Marker marker : markers) {
                if (marker.paragraph >= 0 && marker.paragraph < area.getParagraphs().size()) {
                    byLine.computeIfAbsent(marker.paragraph, line -> new ArrayList<>()).add(marker);
                }
            }
            for (Map.Entry<Integer, List<Marker>> entry : byLine.entrySet()) {
                drawLine(entry.getKey(), entry.getValue());
            }
        }

        /** Tint, a squiggle under each problem, and the first message (with a count of the rest) after the code. */
        private void drawLine(int paragraph, List<Marker> lineMarkers) {
            Optional<Bounds> lineOnScreen = area.getParagraphBoundsOnScreen(paragraph);
            if (lineOnScreen.isEmpty()) {
                return; // scrolled out of view
            }
            Bounds line = markLayer.screenToLocal(lineOnScreen.get());
            boolean error = lineMarkers.stream().anyMatch(marker -> marker.error);
            String kind = error ? "error" : "warning";
            Rectangle tint = new Rectangle(0, line.getMinY(), markLayer.getWidth(), line.getHeight());
            tint.getStyleClass().addAll("mark-line", kind);
            markLayer.getChildren().add(tint);

            String text = area.getParagraph(paragraph).getText();
            int lineStart = area.getAbsolutePosition(paragraph, 0);
            for (Marker marker : lineMarkers) {
                int[] range = squiggleRange(text, marker.column);
                if (range[1] > range[0]) {
                    area.getCharacterBoundsOnScreen(lineStart + range[0], lineStart + range[1])
                            .map(markLayer::screenToLocal)
                            .ifPresent(chars -> markLayer.getChildren().add(squiggle(chars, marker.error)));
                }
            }

            double codeEnd = text.isEmpty()
                    ? line.getMinX()
                    : area.getCharacterBoundsOnScreen(lineStart + text.length() - 1, lineStart + text.length())
                            .map(markLayer::screenToLocal).map(Bounds::getMaxX).orElse(line.getMinX());
            Marker shown = lineMarkers.stream().filter(marker -> marker.error == error).findFirst().orElseThrow();
            String more = lineMarkers.size() > 1 ? "   +" + (lineMarkers.size() - 1) + " more" : "";
            Label pill = new Label(shown.message + more, error ? Icons.error() : Icons.warning());
            pill.getStyleClass().addAll("inline-diagnostic", kind);
            markLayer.getChildren().add(pill);
            pill.applyCss();
            pill.autosize();
            pill.relocate(codeEnd + 24, line.getMinY() + (line.getHeight() - pill.getHeight()) / 2);
        }

        /**
         * The characters to underline: the word at the column, one character for punctuation, the last
         * character when javac points past the end ("';' expected"), or the whole line without a column.
         */
        private static int[] squiggleRange(String text, int column) {
            if (column < 0 || column > text.length()) {
                int start = text.length() - text.stripLeading().length();
                return new int[] {start, text.stripTrailing().length()};
            }
            if (column == text.length()) {
                return new int[] {Math.max(0, column - 1), column};
            }
            int end = column;
            while (end < text.length() && Character.isJavaIdentifierPart(text.charAt(end))) {
                end++;
            }
            return new int[] {column, Math.max(end, column + 1)};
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
            wave.getStyleClass().addAll("squiggle", error ? "error" : "warning");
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

        /** Right-aligned line number; the caret's line is brighter. */
        private Node lineNumber(int paragraph) {
            Label number = new Label(String.valueOf(paragraph + 1));
            number.getStyleClass().add("lineno");
            number.setAlignment(Pos.CENTER_RIGHT);
            number.setStyle("-fx-font-family: '" + CODE_FONT_FAMILY + "';");
            // Room for four digits, so the code does not shift sideways as the file grows.
            number.setMinWidth(Region.USE_PREF_SIZE);
            number.setPrefWidth(CODE_FONT.getSize() * 0.62 * 4 + 28);
            BooleanBinding current = Bindings.createBooleanBinding(
                    () -> area.getCurrentParagraph() == paragraph, area.currentParagraphProperty());
            number.pseudoClassStateChanged(CURRENT_LINE, current.get());
            current.addListener((obs, old, now) -> number.pseudoClassStateChanged(CURRENT_LINE, now));
            // The label must own the binding: the area only holds bindings weakly.
            number.getProperties().put(CURRENT_LINE, current);
            return number;
        }

        void updateTitle() {
            setText(path.getFileName() + (isDirty() ? "  ●" : ""));
        }

        /** project > src > Main.java > Main > main(), following the caret. */
        void updateJumpBar() {
            List<Node> crumbs = new ArrayList<>();
            Path shown = projectRoot != null && path.startsWith(projectRoot)
                    ? projectRoot.getFileName().resolve(projectRoot.relativize(path))
                    : path.getFileName();
            for (int i = 0; i < shown.getNameCount(); i++) {
                boolean last = i == shown.getNameCount() - 1;
                crumbs.add(crumb(shown.getName(i).toString(), last ? Icons.forFile(path) : null));
            }
            if (java) {
                for (JavaSyntax.Symbol symbol : JavaSyntax.symbolsAt(area.getText(), area.getCaretPosition())) {
                    boolean method = symbol.kind() == JavaSyntax.SymbolKind.METHOD;
                    Label kind = new Label(method ? "M" : "C");
                    kind.getStyleClass().addAll("symbol-badge", method ? "method" : "class");
                    crumbs.add(crumb(method ? symbol.name() + "()" : symbol.name(), kind));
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

        private void handleEditingKey(KeyEvent event) {
            if (event.isControlDown() || event.isAltDown() || event.isMetaDown()) {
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
            }
        }

        /** Keeps the indentation of the current line, one level deeper after "{", and splits "{}". */
        private void insertNewline() {
            String text = area.getText();
            int position = area.getSelection().getStart();
            int lineStart = text.lastIndexOf('\n', position - 1) + 1;
            String before = text.substring(lineStart, position);
            String indent = before.substring(0, before.length() - before.stripLeading().length());
            boolean opensBlock = before.stripTrailing().endsWith("{");
            int selectionEnd = area.getSelection().getEnd();
            boolean closesNext = selectionEnd < text.length() && text.charAt(selectionEnd) == '}';

            if (opensBlock && closesNext) {
                area.replaceSelection("\n" + indent + INDENT + "\n" + indent);
                area.moveTo(position + 1 + indent.length() + INDENT.length());
            } else {
                area.replaceSelection("\n" + indent + (opensBlock ? INDENT : ""));
            }
            area.requestFollowCaret();
        }

        /** Typing "}" on a blank line removes one indent level first. */
        private void handleTypedBrace(KeyEvent event) {
            if (!"}".equals(event.getCharacter()) || area.getSelection().getLength() > 0) {
                return;
            }
            int position = area.getCaretPosition();
            String text = area.getText();
            int lineStart = text.lastIndexOf('\n', position - 1) + 1;
            String before = text.substring(lineStart, position);
            if (before.isBlank() && before.endsWith(INDENT)) {
                area.deleteText(position - INDENT.length(), position);
            }
        }

        private void indentSelectedLines() {
            int first = area.offsetToPosition(area.getSelection().getStart(), TwoDimensional.Bias.Forward).getMajor();
            int last = area.offsetToPosition(area.getSelection().getEnd(), TwoDimensional.Bias.Forward).getMajor();
            for (int paragraph = first; paragraph <= last; paragraph++) {
                area.insertText(paragraph, 0, INDENT);
            }
            area.selectRange(area.getAbsolutePosition(first, 0),
                    area.getAbsolutePosition(last, area.getParagraphLength(last)));
        }

        private void outdentSelectedLines() {
            int first = area.offsetToPosition(area.getSelection().getStart(), TwoDimensional.Bias.Forward).getMajor();
            int last = area.offsetToPosition(area.getSelection().getEnd(), TwoDimensional.Bias.Forward).getMajor();
            for (int paragraph = first; paragraph <= last; paragraph++) {
                String line = area.getParagraph(paragraph).getText();
                int remove = 0;
                while (remove < INDENT.length() && remove < line.length() && line.charAt(remove) == ' ') {
                    remove++;
                }
                if (remove > 0) {
                    area.deleteText(paragraph, 0, paragraph, remove);
                }
            }
        }
    }
}

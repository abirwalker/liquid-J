package com.liquidj;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import javafx.application.Platform;
import javafx.geometry.Bounds;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCodeCombination;
import javafx.scene.input.KeyCombination;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.stage.Popup;
import org.fxmisc.richtext.CodeArea;
import org.fxmisc.richtext.model.PlainTextChange;

/**
 * The suggestion list under the caret. It opens by itself after a dot or while a word is typed, and
 * with Ctrl+Space. Up/Down choose, Enter or Tab accept, Esc closes. With the list closed, Tab after a
 * snippet word (sout, fori...) expands it.
 */
final class CompletionPopup {

    private static final int VISIBLE_ROWS = 10;
    private static final double ROW_HEIGHT = 26;
    private static final KeyCombination MANUAL = new KeyCodeCombination(KeyCode.SPACE, KeyCombination.SHORTCUT_DOWN);
    // One javac at a time for every tab; a newer request makes older queued ones skip their work.
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "completion");
        thread.setDaemon(true);
        return thread;
    });

    private final CodeArea area;
    private final Supplier<Path> file;
    private final Supplier<Path> project;
    private final Popup popup = new Popup();
    private final ListView<Completion.Suggestion> list = new ListView<>();
    private final AtomicLong latest = new AtomicLong();
    // Counts edits, so a result computed for older text is dropped.
    private long textVersion;
    private Completion.Result shown;
    // The list closed because nothing matched what was typed, so Backspace brings it back.
    private boolean closedForNoMatch;
    private boolean applying;

    CompletionPopup(CodeArea area, Supplier<Path> file, Supplier<Path> project) {
        this.area = area;
        this.file = file;
        this.project = project;

        list.getStyleClass().add("completion-list");
        list.setFocusTraversable(false);
        list.setFixedCellSize(ROW_HEIGHT);
        // No padding, here and in the stylesheet: the height is exactly its rows, even before the
        // popup's first show has applied the stylesheet. The frame around it holds the spacing.
        list.setPadding(Insets.EMPTY);
        list.setPrefWidth(460);
        list.setCellFactory(view -> new SuggestionCell());
        list.setOnMouseClicked(event -> {
            if (event.getButton() == MouseButton.PRIMARY && list.getSelectionModel().getSelectedItem() != null) {
                accept(list.getSelectionModel().getSelectedItem());
            }
        });
        StackPane box = new StackPane(list);
        box.getStyleClass().add("completion-popup");
        popup.getContent().add(box);
        popup.setAutoHide(true);
        popup.setAutoFix(true);

        area.addEventFilter(KeyEvent.KEY_PRESSED, this::onKey);
        area.plainTextChanges().subscribe(this::onTextChange);
        area.caretPositionProperty().addListener((obs, old, caret) -> {
            if (shown != null && !applying && (caret.intValue() < shown.prefixStart() || !wordUpTo(caret.intValue()))) {
                hide();
            }
        });
        area.focusedProperty().addListener((obs, old, focused) -> {
            if (!focused) {
                hide();
            }
        });
        // Scrolling (also when typing reaches the bottom) moves the word; the list follows it.
        area.estimatedScrollYProperty().addListener((obs, old, now) -> {
            if (popup.isShowing()) {
                Platform.runLater(this::place);
            }
        });
    }

    boolean isShowing() {
        return popup.isShowing();
    }

    private void onKey(KeyEvent event) {
        if (MANUAL.match(event)) {
            request(true);
            event.consume();
            return;
        }
        boolean plain = !event.isControlDown() && !event.isAltDown() && !event.isMetaDown() && !event.isShiftDown();
        if (!popup.isShowing()) {
            if (plain && event.getCode() == KeyCode.TAB && area.getSelection().getLength() == 0) {
                Completion.Suggestion snippet = Completion.snippetAt(area.getText(), area.getCaretPosition());
                if (snippet != null) {
                    apply(snippet, area.getCaretPosition() - snippet.label().length());
                    event.consume();
                }
            }
            return;
        }
        switch (event.getCode()) {
            case UP -> move(-1, event);
            case DOWN -> move(1, event);
            case PAGE_UP -> move(-VISIBLE_ROWS, event);
            case PAGE_DOWN -> move(VISIBLE_ROWS, event);
            case ENTER, TAB -> {
                if (plain && list.getSelectionModel().getSelectedItem() != null) {
                    accept(list.getSelectionModel().getSelectedItem());
                    event.consume();
                }
            }
            case ESCAPE -> {
                hide();
                event.consume();
            }
            case LEFT, RIGHT, HOME, END -> hide();
            default -> { }
        }
    }

    private void move(int step, KeyEvent event) {
        int size = list.getItems().size();
        int index = list.getSelectionModel().getSelectedIndex() + step;
        if (Math.abs(step) == 1) {
            index = Math.floorMod(index, size);
        } else {
            index = Math.max(0, Math.min(size - 1, index));
        }
        list.getSelectionModel().select(index);
        list.scrollTo(Math.max(0, index - VISIBLE_ROWS / 2));
        event.consume();
    }

    /** Typing a letter or a dot asks again; Backspace narrows back; anything else closes the list. */
    private void onTextChange(PlainTextChange change) {
        textVersion++;
        if (applying) {
            return;
        }
        String inserted = change.getInserted();
        boolean typedOne = inserted.length() == 1 && change.getRemoved().isEmpty();
        boolean deletedOne = inserted.isEmpty() && change.getRemoved().length() == 1;
        if (typedOne && (inserted.charAt(0) == '.' || Character.isJavaIdentifierPart(inserted.charAt(0)))) {
            request(false);
        } else if (deletedOne && (popup.isShowing() || closedForNoMatch)) {
            request(false);
        } else {
            hide();
        }
    }

    private void request(boolean explicit) {
        long id = latest.incrementAndGet();
        long version = textVersion;
        String text = area.getText();
        int caret = area.getCaretPosition();
        Path currentFile = file.get();
        Path currentProject = project.get();
        WORKER.execute(() -> {
            if (id != latest.get()) {
                return;
            }
            Completion.Result result = Completion.suggest(currentFile, currentProject, text, caret, explicit);
            Platform.runLater(() -> {
                if (id == latest.get() && version == textVersion && area.getCaretPosition() == caret) {
                    show(result, explicit);
                }
            });
        });
    }

    private void show(Completion.Result result, boolean explicit) {
        List<Completion.Suggestion> items = result.items();
        boolean onlyWhatWasTyped = items.size() == 1 && items.get(0).insert().equals(result.prefix());
        if (items.isEmpty() || (onlyWhatWasTyped && !explicit) || area.getScene() == null) {
            hide();
            closedForNoMatch = items.isEmpty() && (result.afterDot() || !result.prefix().isEmpty());
            return;
        }
        closedForNoMatch = false;
        shown = result;
        list.getItems().setAll(items);
        list.getSelectionModel().select(0);
        list.scrollTo(0);
        list.setPrefHeight(Math.min(items.size(), VISIBLE_ROWS) * ROW_HEIGHT);
        list.setMinHeight(Region.USE_PREF_SIZE);
        place();
    }

    /** Under the typed word, its text lined up with the code: shifted left by the badge and padding. */
    private void place() {
        if (shown == null) {
            return;
        }
        Bounds at = area.getCharacterBoundsOnScreen(shown.prefixStart(), shown.prefixStart() + 1)
                .or(area::getCaretBounds).orElse(null);
        if (at == null) {
            hide();
            return;
        }
        double x = at.getMinX() - 56;
        double y = at.getMaxY() + 2;
        if (popup.isShowing()) {
            popup.setX(x);
            popup.setY(y);
        } else {
            popup.show(area, x, y);
        }
    }

    void hide() {
        shown = null;
        closedForNoMatch = false;
        latest.incrementAndGet();
        popup.hide();
    }

    private void accept(Completion.Suggestion suggestion) {
        if (shown != null) {
            apply(suggestion, shown.prefixStart());
        }
    }

    /** Replaces the typed word with the suggestion, adds its import if needed, and places the caret. */
    private void apply(Completion.Suggestion suggestion, int start) {
        int end = area.getCaretPosition();
        String insert = suggestion.insert();
        int caret = suggestion.caretOffset();
        String after = area.getText().substring(end);
        if (suggestion.kind() == Completion.Kind.METHOD && after.startsWith("(")) {
            // Already followed by its arguments: keep them, step into them.
            insert = insert.substring(0, insert.indexOf('('));
            caret = insert.length() + 1;
        }
        applying = true;
        try {
            area.replaceText(start, end, insert);
            int target = start + caret;
            if (suggestion.importName() != null) {
                int at = Completion.importPosition(area.getText(), suggestion.importName());
                if (at >= 0) {
                    String line = "import " + suggestion.importName() + ";\n" + (at == 0 ? "\n" : "");
                    area.insertText(at, line);
                    if (at <= start) {
                        target += line.length();
                    }
                }
            }
            area.moveTo(target);
        } finally {
            applying = false;
        }
        hide();
        area.requestFollowCaret();
    }

    private boolean wordUpTo(int caret) {
        String text = area.getText();
        for (int i = shown.prefixStart(); i < caret && i < text.length(); i++) {
            if (!Character.isJavaIdentifierPart(text.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static final class SuggestionCell extends ListCell<Completion.Suggestion> {
        private final Label kind = new Label();
        private final Label name = new Label();
        private final Label detail = new Label();
        private final HBox row;

        SuggestionCell() {
            kind.getStyleClass().add("completion-kind");
            kind.setMinWidth(Region.USE_PREF_SIZE);
            name.getStyleClass().add("completion-name");
            name.setStyle("-fx-font-family: '" + EditorTabs.CODE_FONT_FAMILY + "';");
            name.setMinWidth(Region.USE_PREF_SIZE);
            detail.getStyleClass().add("completion-detail");
            detail.setMinWidth(0);
            Region spacer = new Region();
            HBox.setHgrow(spacer, Priority.ALWAYS);
            row = new HBox(8, kind, name, spacer, detail);
            row.setAlignment(Pos.CENTER_LEFT);
            getStyleClass().add("completion-cell");
        }

        @Override
        protected void updateItem(Completion.Suggestion item, boolean empty) {
            super.updateItem(item, empty);
            if (empty || item == null) {
                setGraphic(null);
                return;
            }
            kind.setText(switch (item.kind()) {
                case METHOD -> "M";
                case FIELD -> "F";
                case VARIABLE -> "V";
                case CLASS -> "C";
                case PACKAGE -> "P";
                case KEYWORD -> "K";
                case SNIPPET -> "{}";
            });
            kind.getStyleClass().setAll("completion-kind", item.kind().name().toLowerCase());
            name.setText(item.label());
            detail.setText(item.importName() != null ? item.detail() + "  ·  adds import" : item.detail());
            setGraphic(row);
        }
    }
}

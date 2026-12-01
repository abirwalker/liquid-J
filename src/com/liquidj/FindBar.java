package com.liquidj;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.IndexRange;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import org.fxmisc.richtext.CodeArea;
import org.fxmisc.richtext.MultiChangeBuilder;
import org.reactfx.Subscription;

/**
 * Find (Ctrl+F) and Replace (Ctrl+H) for the open file: every match is boxed in the code, the current
 * one is selected, and the count says where it is ("3 of 12"). Enter finds the next, Shift+Enter the
 * previous, Esc closes. Matches follow the text while it is edited.
 */
final class FindBar {

    /** The editor the bar works on, and how it shows the matches there. */
    interface Host {
        CodeArea area();

        void showMatches(List<IndexRange> matches, int current);
    }

    private final Host host;
    private final VBox root;
    private final TextField query = new TextField();
    private final TextField replacement = new TextField();
    private final Label count = new Label();
    private final ToggleButton matchCase = new ToggleButton("Aa");
    private final ToggleButton wholeWord = new ToggleButton("W");
    private final HBox replaceRow;
    private List<IndexRange> matches = List.of();
    private int current = -1;
    private CodeArea watched;
    private Subscription watching;
    private boolean replacing;

    FindBar(Host host) {
        this.host = host;

        query.setId("find-query");
        query.setPromptText("Find");
        query.getStyleClass().add("goto-field");
        HBox.setHgrow(query, Priority.ALWAYS);
        query.textProperty().addListener((obs, old, now) -> search(anchor(), true));
        count.setId("find-count");
        count.getStyleClass().add("find-count");
        count.setMinWidth(Region.USE_PREF_SIZE);
        for (ToggleButton option : List.of(matchCase, wholeWord)) {
            option.getStyleClass().add("find-option");
            option.setFocusTraversable(false);
            option.selectedProperty().addListener((obs, old, now) -> search(anchor(), true));
        }
        matchCase.setId("find-match-case");
        matchCase.setTooltip(LiquidJ.tip("Match Case\nOnly matches with the same capital letters"));
        wholeWord.setId("find-whole-word");
        wholeWord.setTooltip(LiquidJ.tip("Whole Word\nSkips matches inside longer names"));
        Button previous = iconButton(Icons.back(), "Previous Match (Shift+Enter)", this::previous);
        previous.setId("find-previous");
        previous.setRotate(90);
        Button next = iconButton(Icons.back(), "Next Match (Enter)", this::next);
        next.setId("find-next");
        next.setRotate(-90);
        Button close = iconButton(Icons.windowClose(), "Close (Esc)", () -> close(true));
        close.setId("find-close");
        HBox findRow = new HBox(6, query, count, matchCase, wholeWord, previous, next, close);
        findRow.setAlignment(Pos.CENTER_LEFT);

        replacement.setId("find-replacement");
        replacement.setPromptText("Replace with");
        replacement.getStyleClass().add("goto-field");
        HBox.setHgrow(replacement, Priority.ALWAYS);
        Button replaceOne = textButton("Replace", "Replaces this match and finds the next (Enter)", this::replaceCurrent);
        replaceOne.setId("find-replace");
        Button replaceAll = textButton("All", "Replaces every match (Ctrl+Enter)", this::replaceAll);
        replaceAll.setId("find-replace-all");
        replaceRow = new HBox(6, replacement, replaceOne, replaceAll);
        replaceRow.setAlignment(Pos.CENTER_LEFT);
        replaceRow.managedProperty().bind(replaceRow.visibleProperty());

        root = new VBox(6, findRow, replaceRow);
        root.setId("find-bar");
        root.getStyleClass().addAll("goto-bar", "find-bar");
        root.setMaxWidth(470);
        root.setMaxHeight(Region.USE_PREF_SIZE);
        root.setPickOnBounds(false);
        root.setVisible(false);
        root.managedProperty().bind(root.visibleProperty());

        query.addEventFilter(KeyEvent.KEY_PRESSED, event -> {
            if (event.getCode() == KeyCode.ENTER) {
                if (event.isShiftDown()) {
                    previous();
                } else {
                    next();
                }
                event.consume();
            }
        });
        replacement.addEventFilter(KeyEvent.KEY_PRESSED, event -> {
            if (event.getCode() == KeyCode.ENTER) {
                if (event.isShortcutDown()) {
                    replaceAll();
                } else {
                    replaceCurrent();
                }
                event.consume();
            }
        });
        root.addEventFilter(KeyEvent.KEY_PRESSED, event -> {
            if (event.getCode() == KeyCode.ESCAPE) {
                close(true);
                event.consume();
            }
        });
    }

    Node node() {
        return root;
    }

    boolean isOpen() {
        return root.isVisible();
    }

    /** Opens the bar (with the replace row when replace is true), starting from the selected word. */
    void open(boolean replace) {
        CodeArea area = host.area();
        if (area == null) {
            return;
        }
        root.setVisible(true);
        replaceRow.setVisible(replace);
        String selected = area.getSelectedText();
        if (!selected.isEmpty() && !selected.contains("\n")) {
            query.setText(selected);
        }
        watch(area);
        search(area.getSelection().getStart(), true);
        TextField target = replace && !query.getText().isEmpty() ? replacement : query;
        target.requestFocus();
        target.selectAll();
    }

    void close(boolean focusEditor) {
        if (!root.isVisible()) {
            return;
        }
        root.setVisible(false);
        watch(null);
        matches = List.of();
        current = -1;
        host.showMatches(matches, current);
        CodeArea area = host.area();
        if (focusEditor && area != null) {
            area.requestFocus();
        }
    }

    /** Another file became the active tab: search that one instead. */
    void retarget() {
        if (!root.isVisible()) {
            return;
        }
        CodeArea area = host.area();
        if (area == null) {
            close(false);
            return;
        }
        watch(area);
        search(area.getCaretPosition(), true);
    }

    void next() {
        if (!root.isVisible()) {
            open(false);
        }
        step(1);
    }

    void previous() {
        if (!root.isVisible()) {
            open(false);
        }
        step(-1);
    }

    private void step(int direction) {
        if (matches.isEmpty()) {
            return;
        }
        current = Math.floorMod(current + direction, matches.size());
        select();
    }

    private void watch(CodeArea area) {
        if (watching != null) {
            watching.unsubscribe();
            watching = null;
        }
        watched = area;
        if (area != null) {
            // Typing in the code moves the boxes with it, without taking the caret away.
            watching = area.plainTextChanges().subscribe(change -> {
                if (!replacing) {
                    search(area.getCaretPosition(), false);
                }
            });
        }
    }

    private int anchor() {
        return watched == null ? 0 : watched.getSelection().getStart();
    }

    /** Finds every match; the first at or after from becomes current, and is selected when move is true. */
    private void search(int from, boolean move) {
        if (watched == null) {
            return;
        }
        matches = find(watched.getText(), query.getText(), matchCase.isSelected(), wholeWord.isSelected());
        current = -1;
        for (int i = 0; i < matches.size() && current < 0; i++) {
            if (matches.get(i).getStart() >= from) {
                current = i;
            }
        }
        if (current < 0 && !matches.isEmpty()) {
            current = 0;
        }
        if (move && current >= 0 && root.isVisible()) {
            select();
        } else {
            showCount();
        }
    }

    private void select() {
        IndexRange match = matches.get(current);
        watched.selectRange(match.getStart(), match.getEnd());
        watched.requestFollowCaret();
        showCount();
    }

    private void showCount() {
        boolean nothing = matches.isEmpty() && !query.getText().isEmpty();
        count.setText(query.getText().isEmpty() ? "" : nothing ? "No results" : (current + 1) + " of " + matches.size());
        count.pseudoClassStateChanged(javafx.css.PseudoClass.getPseudoClass("empty"), nothing);
        host.showMatches(matches, current);
    }

    private void replaceCurrent() {
        if (watched == null || current < 0) {
            return;
        }
        IndexRange match = matches.get(current);
        String with = replacement.getText();
        replacing = true;
        try {
            watched.replaceText(match.getStart(), match.getEnd(), with);
        } finally {
            replacing = false;
        }
        search(match.getStart() + with.length(), true);
    }

    private void replaceAll() {
        if (watched == null || matches.isEmpty()) {
            return;
        }
        int replaced = matches.size();
        String with = replacement.getText();
        replacing = true;
        try {
            // One change, so one Undo takes it all back. Last match first, so earlier offsets stay right.
            MultiChangeBuilder<?, ?, ?> change = watched.createMultiChange(replaced);
            for (int i = matches.size() - 1; i >= 0; i--) {
                change.replaceText(matches.get(i).getStart(), matches.get(i).getEnd(), with);
            }
            change.commit();
        } finally {
            replacing = false;
        }
        search(watched.getCaretPosition(), false);
        count.setText("Replaced " + replaced);
    }

    /** Every place the query occurs, without overlaps. */
    static List<IndexRange> find(String text, String query, boolean matchCase, boolean wholeWord) {
        List<IndexRange> found = new ArrayList<>();
        if (query.isEmpty()) {
            return found;
        }
        String haystack = matchCase ? text : text.toLowerCase(Locale.ROOT);
        String needle = matchCase ? query : query.toLowerCase(Locale.ROOT);
        for (int at = haystack.indexOf(needle); at >= 0; at = haystack.indexOf(needle, at)) {
            int end = at + needle.length();
            boolean word = !wholeWord || ((at == 0 || !Character.isJavaIdentifierPart(text.charAt(at - 1)))
                    && (end == text.length() || !Character.isJavaIdentifierPart(text.charAt(end))));
            if (word) {
                found.add(new IndexRange(at, end));
                at = end;
            } else {
                at++;
            }
        }
        return found;
    }

    private static Button iconButton(Node icon, String tooltip, Runnable action) {
        Button button = new Button(null, icon);
        button.getStyleClass().addAll("tool-button", "plain");
        button.setTooltip(LiquidJ.tip(tooltip));
        button.setFocusTraversable(false);
        button.setOnAction(event -> action.run());
        return button;
    }

    private static Button textButton(String text, String tooltip, Runnable action) {
        Button button = new Button(text);
        button.getStyleClass().add("goto-cancel");
        button.setTooltip(LiquidJ.tip(tooltip));
        button.setFocusTraversable(false);
        button.setOnAction(event -> action.run());
        return button;
    }
}

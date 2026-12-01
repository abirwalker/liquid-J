package com.liquidj;

import java.util.Collection;
import java.util.List;
import java.util.function.IntUnaryOperator;

import javafx.scene.control.IndexRange;
import javafx.scene.input.Clipboard;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCodeCombination;
import javafx.scene.input.KeyCombination;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseEvent;

import org.fxmisc.richtext.Caret;
import org.fxmisc.richtext.StyleClassedTextArea;
import org.fxmisc.richtext.model.StyleSpans;
import org.fxmisc.richtext.util.UndoUtils;

/**
 * Output with an input line at its end that is typed in place, as in a terminal: the caret sits right
 * after the last output (a shell prompt, or "Name: " from a program). Everything before the input is
 * protected. Output that arrives while a line is half typed goes in front of it, so the line stays at
 * the end. The console and the terminal both use it; their Handler decides what Enter, Up/Down and
 * Ctrl+C do.
 */
final class TranscriptArea extends StyleClassedTextArea {

    interface Handler {
        /** Enter. The line is already out of the area; returning false puts it back (it could not be sent). */
        boolean submit(String line);

        /** Up (-1) or Down (+1): the line to show instead, or null to leave the input as it is. */
        default String history(int step) {
            return null;
        }

        /** Ctrl+C with nothing selected. */
        default void interrupt() {
        }

        /** Runs before the user changes or sends the input, so the owner can make the input visible first. */
        default void beforeInput() {
        }
    }

    private static final KeyCombination COPY = new KeyCodeCombination(KeyCode.C, KeyCombination.SHORTCUT_DOWN);
    private static final KeyCombination PASTE = new KeyCodeCombination(KeyCode.V, KeyCombination.SHORTCUT_DOWN);
    private static final KeyCombination PASTE_INSERT = new KeyCodeCombination(KeyCode.INSERT, KeyCombination.SHIFT_DOWN);
    private static final KeyCombination CUT = new KeyCodeCombination(KeyCode.X, KeyCombination.SHORTCUT_DOWN);
    private static final KeyCombination CUT_DELETE = new KeyCodeCombination(KeyCode.DELETE, KeyCombination.SHIFT_DOWN);

    private final String inputStyle;
    private final Handler handler;
    // Where the input line starts; the input runs from here to the end of the text. Kept from the
    // area's length, not the strings', because the area stores CR LF as a single line break.
    private int inputStart;
    private boolean inputEnabled;

    TranscriptArea(String inputStyle, Handler handler) {
        this.inputStyle = inputStyle;
        this.handler = handler;
        // The area's own editing knows nothing of the protected output, so it stays off and every change
        // goes through this class. Undo is off too: it would take back output, not typing.
        setEditable(false);
        setUndoManager(UndoUtils.noOpUndoManager());
        setWrapText(true);
        addEventFilter(KeyEvent.KEY_PRESSED, this::keyPressed);
        addEventFilter(KeyEvent.KEY_TYPED, this::keyTyped);
        // A plain click (not a selection) puts the caret back where typing goes, as in a terminal.
        addEventHandler(MouseEvent.MOUSE_CLICKED, event -> {
            if (event.isStillSincePress() && getSelection().getLength() == 0 && getCaretPosition() < inputStart) {
                moveTo(getLength());
            }
        });
        focusedProperty().addListener((obs, old, focused) -> updateCaret());
        updateCaret();
    }

    /** Off: typing does nothing and the caret is hidden. Turning it off drops a half-typed line. */
    void setInputEnabled(boolean enabled) {
        if (enabled == inputEnabled) {
            return;
        }
        inputEnabled = enabled;
        if (!enabled) {
            setInput("");
        }
        updateCaret();
    }

    /** Focuses the area with the caret at the end of the input. */
    void focusInput() {
        requestFocus();
        moveTo(getLength());
        requestFollowCaret();
    }

    /** Adds output in front of the input line. A selection in the older output is kept, so it can be copied. */
    void appendOutput(String text, String style) {
        if (text.isEmpty()) {
            return;
        }
        int at = inputStart;
        int before = getLength();
        keepSelection(() -> {
            insert(at, text, style);
            inputStart += getLength() - before;
        }, pos -> pos >= at ? pos + inputStart - at : pos);
    }

    /** Removes all output and keeps the input line. */
    void clearOutput() {
        replaceOutput("", null);
    }

    /** Replaces all output in one change, styled by {@code styles} (null only when text is empty). */
    void replaceOutput(String text, StyleSpans<Collection<String>> styles) {
        int oldStart = inputStart;
        int inputLength = getLength() - oldStart;
        // A selection in the replaced output is gone with it; the caret goes back to the input.
        keepSelection(() -> {
            replaceText(0, oldStart, text);
            if (!text.isEmpty()) {
                setStyleSpans(0, styles);
            }
            inputStart = getLength() - inputLength;
        }, pos -> pos >= oldStart ? pos - oldStart + inputStart : getLength());
    }

    /** Drops the oldest output beyond {@code maxChars}; the input line is never cut. */
    void trimOutput(int maxChars) {
        int excess = Math.min(getLength() - maxChars, inputStart);
        if (excess <= 0) {
            return;
        }
        keepSelection(() -> {
            deleteText(0, excess);
            inputStart -= excess;
        }, pos -> Math.max(0, pos - excess));
    }

    /** Menu Paste and the paste keys: typed into the input, never into the output. */
    @Override
    public void paste() {
        String text = Clipboard.getSystemClipboard().getString();
        if (!inputEnabled || text == null) {
            return;
        }
        // Line breaks are Enter; other control characters mean nothing in a typed line.
        text = text.replace("\r\n", "\n").replace('\r', '\n').replaceAll("[\\p{Cc}&&[^\\t\\n]]", "");
        if (text.isEmpty()) {
            return;
        }
        handler.beforeInput();
        IndexRange target = editRange();
        String[] lines = text.split("\n", -1);
        if (lines.length == 1) {
            replaceInput(target.getStart(), target.getEnd(), text);
            return;
        }
        // Each full line is sent as if typed and entered; the last, unfinished one stays as the input.
        String after = getText(target.getEnd(), getLength());
        lines[0] = getText(inputStart, target.getStart()) + lines[0];
        for (int i = 0; i < lines.length - 1; i++) {
            if (!send(lines[i])) {
                return;
            }
        }
        String last = lines[lines.length - 1];
        setInput(last + after);
        moveTo(inputStart + last.length());
    }

    /** Menu Cut and the cut keys: copies, and removes the selection only when it is typed input. */
    @Override
    public void cut() {
        copy();
        if (!inputEnabled || getSelection().getLength() == 0 || getSelection().getStart() < inputStart) {
            return;
        }
        handler.beforeInput();
        IndexRange target = editRange();
        replaceInput(target.getStart(), target.getEnd(), "");
    }

    private void keyPressed(KeyEvent event) {
        if (COPY.match(event) || event.getCode() == KeyCode.COPY) {
            if (getSelection().getLength() > 0) {
                copy();
            } else {
                handler.interrupt();
            }
            event.consume();
            return;
        }
        if (!inputEnabled) {
            // Read-only: the area's own keys still move, select and copy.
            return;
        }
        if (PASTE.match(event) || PASTE_INSERT.match(event) || event.getCode() == KeyCode.PASTE) {
            paste();
        } else if (CUT.match(event) || CUT_DELETE.match(event) || event.getCode() == KeyCode.CUT) {
            cut();
        } else if (event.isShortcutDown() || event.isAltDown() || event.isMetaDown()) {
            return;
        } else if (event.getCode() == KeyCode.ENTER) {
            handler.beforeInput();
            send(getText(inputStart, getLength()));
        } else if (event.getCode() == KeyCode.BACK_SPACE || event.getCode() == KeyCode.DELETE) {
            delete(event.getCode() == KeyCode.BACK_SPACE);
        } else if (event.getCode() == KeyCode.UP || event.getCode() == KeyCode.DOWN) {
            String line = handler.history(event.getCode() == KeyCode.UP ? -1 : 1);
            if (line != null) {
                setInput(line);
            }
        } else if (event.getCode() == KeyCode.LEFT || event.getCode() == KeyCode.RIGHT
                || event.getCode() == KeyCode.HOME || event.getCode() == KeyCode.END) {
            moveInInput(event.getCode(), event.isShiftDown());
        } else {
            return;
        }
        event.consume();
    }

    private void keyTyped(KeyEvent event) {
        if (!inputEnabled) {
            return;
        }
        String typed = event.getCharacter();
        // Ctrl+Alt is AltGr on Windows, which types characters such as @ on many layouts.
        boolean shortcut = (event.isControlDown() || event.isAltDown() || event.isMetaDown())
                && !(event.isControlDown() && event.isAltDown());
        if (!shortcut && !typed.isEmpty() && typed.codePoints().noneMatch(Character::isISOControl)) {
            handler.beforeInput();
            IndexRange target = editRange();
            replaceInput(target.getStart(), target.getEnd(), typed);
        }
        event.consume();
    }

    private void delete(boolean backward) {
        handler.beforeInput();
        IndexRange target = editRange();
        if (target.getLength() > 0) {
            replaceInput(target.getStart(), target.getEnd(), "");
            return;
        }
        String input = getText(inputStart, getLength());
        int at = target.getStart() - inputStart;
        if (backward && at > 0) {
            int from = input.offsetByCodePoints(at, -1);
            replaceInput(inputStart + from, target.getStart(), "");
        } else if (!backward && at < input.length()) {
            int to = input.offsetByCodePoints(at, 1);
            replaceInput(target.getStart(), inputStart + to, "");
        }
    }

    /** Left, Right, Home and End stay inside the input; with Shift they select inside it. */
    private void moveInInput(KeyCode key, boolean select) {
        String input = getText(inputStart, getLength());
        int caret = getCaretPosition() >= inputStart ? getCaretPosition() - inputStart : input.length();
        int target = switch (key) {
            case LEFT -> caret > 0 ? input.offsetByCodePoints(caret, -1) : 0;
            case RIGHT -> caret < input.length() ? input.offsetByCodePoints(caret, 1) : caret;
            case HOME -> 0;
            default -> input.length();
        };
        if (select) {
            int anchor = getAnchor() >= inputStart ? getAnchor() : inputStart + caret;
            selectRange(anchor, inputStart + target);
        } else {
            moveTo(inputStart + target);
        }
        requestFollowCaret();
    }

    /** Sends the line through the handler with the input emptied; puts it back if it could not be sent. */
    private boolean send(String line) {
        setInput("");
        if (handler.submit(line)) {
            return true;
        }
        setInput(line);
        return false;
    }

    /**
     * Where typing goes: the selection when it is inside the input, else the caret when it is in the
     * input, else the end. Clicking old output and typing therefore types at the end.
     */
    private IndexRange editRange() {
        IndexRange selection = getSelection();
        if (selection.getStart() >= inputStart) {
            return selection;
        }
        return new IndexRange(getLength(), getLength());
    }

    private void setInput(String text) {
        replaceInput(inputStart, getLength(), text);
    }

    private void replaceInput(int from, int to, String text) {
        if (text.isEmpty()) {
            if (to > from) {
                deleteText(from, to);
            }
        } else {
            replace(from, to, text, List.of(inputStyle));
        }
        moveTo(from + text.length());
        requestFollowCaret();
    }

    /**
     * Runs a change to the output (which also moves inputStart) and puts the caret and selection back
     * where {@code map} says they went. The view follows the caret only when it is in the input, so it
     * does not scroll away from a selection in old output.
     */
    private void keepSelection(Runnable change, IntUnaryOperator map) {
        int anchor = getAnchor();
        int caret = getCaretPosition();
        change.run();
        int newCaret = map.applyAsInt(caret);
        selectRange(map.applyAsInt(anchor), newCaret);
        if (newCaret >= inputStart) {
            requestFollowCaret();
        }
    }

    private void updateCaret() {
        getCaretSelectionBind().setShowCaret(inputEnabled && isFocused()
                ? Caret.CaretVisibility.ON : Caret.CaretVisibility.OFF);
    }
}

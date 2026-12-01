package com.liquidj;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Toggle Comment and Reformat Code, as text in and changed lines out, so the editor can apply them as
 * one undo step and they can be tested without a window.
 */
final class CodeActions {

    /** Line index (0-based) and its new text, without the newline. */
    record LineEdit(int line, String text) {}

    private static final String INDENT = "    ";
    private static final String CONTINUATION = INDENT + INDENT;
    private static final Pattern CASE_LABEL = Pattern.compile("^(case\\b.*|default)\\s*:$");
    private static final List<String> CONTINUES_AFTER = List.of("=", "+", "-", "*", "/", "%", "&&", "||", "?", "->");
    private static final List<String> CONTINUES_BEFORE = List.of(".", "+", "-", "*", "/", "&&", "||", "?", ":");

    private CodeActions() {
    }

    // ---------- Toggle Comment ----------

    /**
     * Comments out lines first..last with "// " at their smallest indent, or, when every non-blank one
     * is already a // comment, takes the markers out again.
     */
    static List<LineEdit> toggleComment(String text, int first, int last) {
        String[] lines = text.split("\n", -1);
        boolean allCommented = true;
        int column = Integer.MAX_VALUE;
        for (int i = first; i <= last; i++) {
            String line = lines[i];
            if (line.isBlank()) {
                continue;
            }
            String stripped = line.stripLeading();
            allCommented &= stripped.startsWith("//");
            column = Math.min(column, line.length() - stripped.length());
        }
        if (column == Integer.MAX_VALUE) {
            return List.of();
        }
        List<LineEdit> edits = new ArrayList<>();
        for (int i = first; i <= last; i++) {
            String line = lines[i];
            if (line.isBlank()) {
                continue;
            }
            if (allCommented) {
                int at = line.indexOf("//");
                int end = at + 2 + (line.startsWith(" ", at + 2) ? 1 : 0);
                edits.add(new LineEdit(i, line.substring(0, at) + line.substring(end)));
            } else {
                edits.add(new LineEdit(i, line.substring(0, column) + "// " + line.substring(column)));
            }
        }
        return edits;
    }

    // ---------- Reformat Code ----------

    /**
     * Re-indents lines first..last by their braces and brackets (4 spaces a level, 8 for a statement that
     * carries on to the next line) and trims trailing spaces. Lines inside a text block are left as they
     * are; the inside of a block comment keeps its " * " alignment. Only lines that change are returned.
     */
    static List<LineEdit> reformat(String text, int first, int last) {
        String[] lines = text.split("\n", -1);
        String masked = JavaSyntax.maskCommentsAndLiterals(text);
        String[] code = masked.split("\n", -1);
        List<int[]> literals = JavaSyntax.commentsAndLiterals(text);

        int braces = 0;
        // For each open "(", the brace depth it was opened at: inside its own brackets a line carries on,
        // inside a block opened within them (a lambda body) it doesn't.
        Deque<Integer> parens = new ArrayDeque<>();
        // Brace depths where an old-style "case x:" is open, whose statements sit one level deeper.
        Deque<Integer> openCases = new ArrayDeque<>();
        String previousCode = "";
        String commentIndent = "";
        int lineStart = 0;
        List<LineEdit> edits = new ArrayList<>();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String bare = code[i].strip();
            int[] inside = enclosing(literals, lineStart);
            String wanted;

            if (inside != null && text.startsWith("/*", inside[0])) {
                String stripped = line.strip();
                wanted = stripped.isEmpty() ? "" : commentIndent + (stripped.startsWith("*") ? " " : "") + stripped;
            } else if (inside != null) {
                // Inside a text block (or a string that runs on): its spaces are part of the value.
                wanted = line.stripTrailing();
            } else {
                // Closers at the start of the line belong to the level they close.
                int level = braces;
                Deque<Integer> parensHere = new ArrayDeque<>(parens);
                for (int c = 0; c < bare.length() && (bare.charAt(c) == '}' || bare.charAt(c) == ')'); c++) {
                    if (bare.charAt(c) == '}') {
                        level = Math.max(0, level - 1);
                    } else if (!parensHere.isEmpty()) {
                        parensHere.pop();
                    }
                }
                final int depth = level;
                openCases.removeIf(caseLevel -> caseLevel > depth);
                boolean label = CASE_LABEL.matcher(bare).matches() || bare.startsWith("case ") || bare.startsWith("default");
                if (label) {
                    openCases.remove(depth);
                }
                String indent = INDENT.repeat(depth) + (openCases.contains(depth) ? INDENT : "");
                boolean inBrackets = !parensHere.isEmpty() && parensHere.peek() == depth;
                boolean carriesOn = !previousCode.isEmpty() && !bare.isEmpty()
                        && (CONTINUES_AFTER.stream().anyMatch(previousCode::endsWith)
                        || CONTINUES_BEFORE.stream().anyMatch(bare::startsWith))
                        && !bare.startsWith("}") && !CASE_LABEL.matcher(previousCode).matches();
                if (inBrackets || carriesOn) {
                    indent += CONTINUATION;
                }
                String stripped = line.strip();
                wanted = stripped.isEmpty() ? "" : indent + stripped;
                if (stripped.startsWith("/*")) {
                    commentIndent = indent;
                }
                if (label && bare.endsWith(":") && !bare.contains("->")) {
                    openCases.push(depth);
                }
            }

            // Count every bracket on the line (comments and strings are masked out).
            for (int c = 0; c < code[i].length(); c++) {
                switch (code[i].charAt(c)) {
                    case '{' -> braces++;
                    case '}' -> {
                        braces = Math.max(0, braces - 1);
                        final int closed = braces;
                        openCases.removeIf(caseLevel -> caseLevel > closed);
                    }
                    case '(' -> parens.push(braces);
                    case ')' -> {
                        if (!parens.isEmpty()) {
                            parens.pop();
                        }
                    }
                    default -> { }
                }
            }
            if (!bare.isEmpty()) {
                previousCode = bare;
            }
            if (i >= first && i <= last && !wanted.equals(line)) {
                edits.add(new LineEdit(i, wanted));
            }
            lineStart += line.length() + 1;
        }
        return edits;
    }

    /** The comment or literal that began before position and is still open there, or null. */
    private static int[] enclosing(List<int[]> ranges, int position) {
        for (int[] range : ranges) {
            if (range[0] >= position) {
                return null;
            }
            if (range[1] > position) {
                return range;
            }
        }
        return null;
    }
}

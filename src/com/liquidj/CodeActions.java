package com.liquidj;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Toggle Comment and Reformat Code, as text in and changed lines out, so the editor can apply them as
 * one undo step and they can be tested without a window.
 */
final class CodeActions {

    /** Line index (0-based) and its new text, without the newline. */
    record LineEdit(int line, String text) {}

    private enum TokenKind {
        WORD, NUMBER, LITERAL, INLINE_COMMENT, LINE_COMMENT, ANNOTATION, OP
    }

    private record Token(TokenKind kind, String text) {}

    private static final String INDENT = "    ";
    private static final String CONTINUATION = INDENT + INDENT;
    private static final Pattern CASE_LABEL = Pattern.compile("^(case\\b.*|default)\\s*:$");
    private static final List<String> CONTINUES_AFTER = List.of("=", "+", "-", "*", "/", "%", "&&", "||", "?", "->");
    private static final List<String> CONTINUES_BEFORE = List.of(".", "+", "-", "*", "/", "&&", "||", "?", ":");
    private static final Set<String> SPACE_BEFORE_PAREN = Set.of(
            "if", "for", "while", "switch", "catch", "synchronized", "return", "throw", "case", "yield", "assert");
    private static final Set<String> UNARY_PREFIX_KEYWORDS = Set.of(
            "return", "throw", "case", "yield", "else", "assert", "instanceof", "new");
    private static final Set<String> TYPE_PARAM_PREFIX = Set.of(
            "public", "private", "protected", "static", "final", "abstract", "default", "synchronized",
            "strictfp", "native", "new", "extends", "implements", "permits");
    private static final Set<String> BINARY_OPS = Set.of(
            "=", "==", "!=", "<=", ">=", "&&", "||", "->",
            "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", "<<=", ">>=", ">>>=",
            "*", "/", "%", "&", "|", "^", "<<");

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
     * carries on to the next line), normalizes Java spacing around operators/keywords/braces/commas,
     * and trims trailing spaces. Lines inside a text block are left as they are; the inside of a block
     * comment keeps its " * " alignment. Only lines that change are returned.
     */
    static List<LineEdit> reformat(String text, int first, int last) {
        return reformat(text, first, last, true);
    }

    static List<LineEdit> reformat(String text, int first, int last, boolean javaSpacing) {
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
                if (stripped.isEmpty()) {
                    wanted = "";
                } else {
                    String formattedBody = javaSpacing && !bare.isEmpty()
                            ? formatCodeLine(line, lineStart, literals)
                            : stripped;
                    wanted = indent + formattedBody;
                }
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

    /** Formats inline Java spacing on a single line while preserving strings, chars, and comments verbatim. */
    private static String formatCodeLine(String line, int lineStart, List<int[]> literals) {
        List<Token> tokens = tokenizeLine(line, lineStart, literals);
        if (tokens.isEmpty()) {
            return "";
        }
        boolean isSwitchLabel = tokens.get(0).kind() == TokenKind.WORD
                && ("case".equals(tokens.get(0).text()) || "default".equals(tokens.get(0).text()));
        boolean hasSemicolon = hasSemicolonInsideBraces(tokens);
        StringBuilder out = new StringBuilder(line.length() + 8);
        int genericDepth = 0;
        boolean inForHeader = false;
        int forParenDepth = 0;
        boolean prevWasUnary = false;
        boolean prevWasGenericOpen = false;
        boolean prevWasGenericClose = false;

        for (int i = 0; i < tokens.size(); i++) {
            Token curr = tokens.get(i);
            Token prev = i > 0 ? tokens.get(i - 1) : null;
            Token next = i + 1 < tokens.size() ? tokens.get(i + 1) : null;

            if (curr.kind() == TokenKind.LINE_COMMENT) {
                if (out.length() > 0) {
                    out.append(' ');
                }
                out.append(curr.text().stripTrailing());
                continue;
            }
            if (curr.kind() == TokenKind.INLINE_COMMENT) {
                if (out.length() > 0 && prev != null && !isOpenBracket(prev)) {
                    out.append(' ');
                }
                out.append(curr.text());
                prevWasUnary = false;
                prevWasGenericOpen = false;
                prevWasGenericClose = false;
                continue;
            }

            if (curr.kind() == TokenKind.WORD && "for".equals(curr.text())) {
                inForHeader = true;
                forParenDepth = 0;
            } else if (inForHeader && curr.kind() == TokenKind.OP) {
                if ("(".equals(curr.text())) {
                    forParenDepth++;
                } else if (")".equals(curr.text())) {
                    forParenDepth--;
                    if (forParenDepth <= 0) {
                        inForHeader = false;
                    }
                }
            }

            // Recombine '>>' / '>>>' shift operators when not inside generics.
            String text = curr.text();
            if (genericDepth == 0 && curr.kind() == TokenKind.OP && ">".equals(text)) {
                int extra = 0;
                while (i + 1 + extra < tokens.size() && extra < 2
                        && tokens.get(i + 1 + extra).kind() == TokenKind.OP
                        && ">".equals(tokens.get(i + 1 + extra).text())) {
                    extra++;
                }
                if (extra > 0) {
                    text = ">".repeat(1 + extra);
                    curr = new Token(TokenKind.OP, text);
                    i += extra;
                    next = i + 1 < tokens.size() ? tokens.get(i + 1) : null;
                }
            }

            // Determine whether '<' or '>' is a generic bracket or a comparison/shift operator.
            boolean genericOpen = false;
            boolean genericClose = false;
            if (curr.kind() == TokenKind.OP && "<".equals(text)) {
                genericOpen = isGenericOpen(prev, next, genericDepth);
                if (genericOpen) {
                    genericDepth++;
                }
            } else if (curr.kind() == TokenKind.OP && ">".equals(text) && genericDepth > 0) {
                genericClose = true;
                genericDepth--;
            }

            boolean currIsUnary = curr.kind() == TokenKind.OP
                    && ("+".equals(text) || "-".equals(text))
                    && (prev == null || !isValueEnd(prev));

            if (prev != null && needsSpaceBetween(prev, curr, genericDepth, genericOpen, genericClose,
                    prevWasUnary, prevWasGenericOpen, prevWasGenericClose,
                    isSwitchLabel, inForHeader, hasSemicolon, i == 1)) {
                out.append(' ');
            }
            out.append(text);
            prevWasUnary = currIsUnary;
            prevWasGenericOpen = genericOpen;
            prevWasGenericClose = genericClose;
        }
        return out.toString();
    }

    private static boolean needsSpaceBetween(
            Token prev, Token curr,
            int genericDepth, boolean genericOpen, boolean genericClose,
            boolean prevWasUnary, boolean prevWasGenericOpen, boolean prevWasGenericClose,
            boolean isSwitchLabel, boolean inForHeader, boolean hasSemicolon, boolean secondToken) {
        if (prev.kind() == TokenKind.INLINE_COMMENT) {
            return !(curr.kind() == TokenKind.OP && (",".equals(curr.text()) || ";".equals(curr.text())
                    || ")".equals(curr.text()) || "]".equals(curr.text())));
        }
        String p = prev.text();
        String c = curr.text();

        // Never space immediately after opening '(' or '[' or unary '!' / '~' or '.' / '::' or generic '<'.
        if (prev.kind() == TokenKind.OP) {
            if ("(".equals(p) || "[".equals(p) || ".".equals(p) || "::".equals(p) || "!".equals(p) || "~".equals(p)) {
                return false;
            }
            if (prevWasGenericOpen) {
                return false;
            }
        }
        // Never space immediately before ')', ']', ',', ';', '.', '::', '...' or generic '>'.
        if (curr.kind() == TokenKind.OP) {
            if (")".equals(c) || "]".equals(c) || ",".equals(c) || ";".equals(c)
                    || ".".equals(c) || "::".equals(c) || "...".equals(c)) {
                return false;
            }
            if (genericClose) {
                return false;
            }
        }

        // Import wildcard: import java.util.*;
        if (prev.kind() == TokenKind.OP && ".".equals(p) && curr.kind() == TokenKind.OP && "*".equals(c)) {
            return false;
        }

        // Opening brace '{'
        if (curr.kind() == TokenKind.OP && "{".equals(c)) {
            return !(prev.kind() == TokenKind.OP && ("(".equals(p) || "[".equals(p) || "{".equals(p)));
        }
        // After '{'
        if (prev.kind() == TokenKind.OP && "{".equals(p)) {
            if (curr.kind() == TokenKind.OP && "}".equals(c)) {
                return false;
            }
            return hasSemicolon;
        }
        // Before '}'
        if (curr.kind() == TokenKind.OP && "}".equals(c)) {
            return hasSemicolon;
        }
        // After '}'
        if (prev.kind() == TokenKind.OP && "}".equals(p)) {
            return true;
        }

        // Generic '<' open
        if (genericOpen) {
            return prev.kind() == TokenKind.WORD && TYPE_PARAM_PREFIX.contains(p);
        }
        // After generic '>'
        if (prevWasGenericClose) {
            if (curr.kind() == TokenKind.OP && ("(".equals(c) || "[".equals(c) || ">".equals(c))) {
                return false;
            }
            return true;
        }

        // Parenthesis '('
        if (curr.kind() == TokenKind.OP && "(".equals(c)) {
            if (prev.kind() == TokenKind.WORD) {
                return SPACE_BEFORE_PAREN.contains(p);
            }
            if (prev.kind() == TokenKind.ANNOTATION) {
                return false;
            }
            if (prev.kind() == TokenKind.OP && (")".equals(p) || "]".equals(p))) {
                return false;
            }
            return prev.kind() == TokenKind.OP;
        }
        // Square bracket '['
        if (curr.kind() == TokenKind.OP && "[".equals(c)) {
            return prev.kind() == TokenKind.OP && !(")".equals(p) || "]".equals(p));
        }

        // Increment/decrement '++', '--'
        if (curr.kind() == TokenKind.OP && ("++".equals(c) || "--".equals(c))) {
            return !isValueEnd(prev);
        }
        if (prev.kind() == TokenKind.OP && ("++".equals(p) || "--".equals(p))) {
            return !(curr.kind() == TokenKind.WORD || (curr.kind() == TokenKind.OP && "(".equals(c)));
        }

        // Unary vs binary '+' and '-'
        if (curr.kind() == TokenKind.OP && ("+".equals(c) || "-".equals(c))) {
            return true;
        }
        if (prev.kind() == TokenKind.OP && ("+".equals(p) || "-".equals(p))) {
            return !prevWasUnary;
        }

        // Wildcard '?' inside generics: List<?> or List<? extends T>
        if (curr.kind() == TokenKind.OP && "?".equals(c)) {
            return !(genericDepth > 0 && prevWasGenericOpen);
        }
        if (prev.kind() == TokenKind.OP && "?".equals(p)) {
            if (genericDepth > 0 && genericClose) {
                return false;
            }
            return true;
        }

        // Colon ':'
        if (curr.kind() == TokenKind.OP && ":".equals(c)) {
            if (isSwitchLabel || (secondToken && prev.kind() == TokenKind.WORD && !inForHeader)) {
                return false;
            }
            return true;
        }
        if (prev.kind() == TokenKind.OP && ":".equals(p)) {
            return true;
        }

        // Unary '!' and '~' before operand
        if (curr.kind() == TokenKind.OP && ("!".equals(c) || "~".equals(c))) {
            return true;
        }

        // Binary operators and comparison '<' / '>' / '>>' / '>>>'
        if (curr.kind() == TokenKind.OP && (BINARY_OPS.contains(c)
                || "<".equals(c) || ">".equals(c) || ">>".equals(c) || ">>>".equals(c))) {
            return true;
        }
        if (prev.kind() == TokenKind.OP && (BINARY_OPS.contains(p)
                || "<".equals(p) || ">".equals(p) || ">>".equals(p) || ">>>".equals(p)
                || ",".equals(p) || ";".equals(p) || "...".equals(p))) {
            return true;
        }

        // Default between adjacent words/numbers/literals/annotations/closing brackets
        return true;
    }

    private static boolean isGenericOpen(Token prev, Token next, int genericDepth) {
        if (next != null && next.kind() == TokenKind.OP && ">".equals(next.text())) {
            return true; // diamond <>
        }
        if (genericDepth > 0) {
            return true;
        }
        if (prev == null) {
            return true;
        }
        if (prev.kind() == TokenKind.WORD) {
            String w = prev.text();
            if (TYPE_PARAM_PREFIX.contains(w)) {
                return true;
            }
            if (!w.isEmpty() && Character.isUpperCase(w.charAt(0))) {
                return true;
            }
        }
        return prev.kind() == TokenKind.OP && (".".equals(prev.text()) || ",".equals(prev.text()));
    }

    private static boolean hasSemicolonInsideBraces(List<Token> tokens) {
        int braceDepth = 0;
        for (Token t : tokens) {
            if (t.kind() == TokenKind.OP) {
                if ("{".equals(t.text())) {
                    braceDepth++;
                } else if ("}".equals(t.text())) {
                    braceDepth = Math.max(0, braceDepth - 1);
                } else if (";".equals(t.text()) && braceDepth > 0) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isOpenBracket(Token token) {
        return token.kind() == TokenKind.OP && ("(".equals(token.text()) || "[".equals(token.text()));
    }

    private static boolean isValueEnd(Token token) {
        if (token.kind() == TokenKind.NUMBER || token.kind() == TokenKind.LITERAL) {
            return true;
        }
        if (token.kind() == TokenKind.WORD) {
            return !UNARY_PREFIX_KEYWORDS.contains(token.text());
        }
        return token.kind() == TokenKind.OP
                && (")".equals(token.text()) || "]".equals(token.text())
                || "++".equals(token.text()) || "--".equals(token.text()));
    }

    private static List<Token> tokenizeLine(String line, int lineStart, List<int[]> literals) {
        List<Token> raw = new ArrayList<>();
        int n = line.length();
        int i = 0;
        while (i < n) {
            char ch = line.charAt(i);
            if (ch == ' ' || ch == '\t') {
                i++;
                continue;
            }
            int abs = lineStart + i;
            int[] lit = literalStartingOrContaining(literals, abs);
            if (lit != null) {
                int endInLine = Math.min(n, lit[1] - lineStart);
                String text = line.substring(i, endInLine);
                if (text.startsWith("//")) {
                    raw.add(new Token(TokenKind.LINE_COMMENT, text));
                } else if (text.startsWith("/*")) {
                    raw.add(new Token(TokenKind.INLINE_COMMENT, text));
                } else {
                    raw.add(new Token(TokenKind.LITERAL, text));
                }
                i = endInLine;
                continue;
            }
            if (ch == '@' && i + 1 < n && Character.isJavaIdentifierStart(line.charAt(i + 1))) {
                int j = i + 2;
                while (j < n && Character.isJavaIdentifierPart(line.charAt(j))) {
                    j++;
                }
                raw.add(new Token(TokenKind.ANNOTATION, line.substring(i, j)));
                i = j;
                continue;
            }
            if (Character.isJavaIdentifierStart(ch)) {
                int j = i + 1;
                while (j < n && Character.isJavaIdentifierPart(line.charAt(j))) {
                    j++;
                }
                raw.add(new Token(TokenKind.WORD, line.substring(i, j)));
                i = j;
                continue;
            }
            if (Character.isDigit(ch)) {
                int j = i + 1;
                while (j < n) {
                    char c = line.charAt(j);
                    if (Character.isLetterOrDigit(c) || c == '_' || c == '.') {
                        if ((c == 'e' || c == 'E' || c == 'p' || c == 'P')
                                && j + 1 < n && (line.charAt(j + 1) == '+' || line.charAt(j + 1) == '-')) {
                            j += 2;
                            continue;
                        }
                        j++;
                    } else {
                        break;
                    }
                }
                raw.add(new Token(TokenKind.NUMBER, line.substring(i, j)));
                i = j;
                continue;
            }
            // Multi-char operators (note: '>' is kept single here so nested generics '>>' split cleanly).
            String op = matchOperator(line, i);
            raw.add(new Token(TokenKind.OP, op));
            i += op.length();
        }
        return raw;
    }

    private static String matchOperator(String line, int i) {
        int rem = line.length() - i;
        if (rem >= 4 && line.startsWith(">>>=", i)) {
            return ">>>=";
        }
        if (rem >= 3) {
            String three = line.substring(i, i + 3);
            if ("...".equals(three) || "<<=".equals(three) || ">>=".equals(three)) {
                return three;
            }
        }
        if (rem >= 2) {
            String two = line.substring(i, i + 2);
            switch (two) {
                case "==", "!=", "<=", ">=", "&&", "||", "++", "--", "->", "::",
                        "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", "<<" -> {
                    return two;
                }
                default -> { }
            }
        }
        return line.substring(i, i + 1);
    }

    private static int[] literalStartingOrContaining(List<int[]> ranges, int position) {
        for (int[] range : ranges) {
            if (range[0] > position) {
                return null;
            }
            if (range[1] > position) {
                return range;
            }
        }
        return null;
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

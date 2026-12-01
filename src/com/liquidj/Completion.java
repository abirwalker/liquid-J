package com.liquidj;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.Scope;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;

/**
 * Code completion and snippets. What comes before the caret is handed to javac (the same compiler Run
 * uses, in-process), which knows the real type of IO, System.out, a variable or the user's own class.
 * Snippets are short words like sout that expand to the code students type most.
 */
final class Completion {

    enum Kind { VARIABLE, FIELD, METHOD, CLASS, PACKAGE, KEYWORD, SNIPPET }

    /**
     * One choice in the list. Accepting it replaces the typed prefix with insert and puts the caret
     * caretOffset characters into it. importName, when set, is a class to add an import line for.
     */
    record Suggestion(Kind kind, String label, String detail, String insert, int caretOffset, String importName) {}

    /** The suggestions for the word that starts at prefixStart and ends at the caret. */
    record Result(int prefixStart, String prefix, boolean afterDot, List<Suggestion> items) {
        static Result none(int caret) {
            return new Result(caret, "", false, List.of());
        }
    }

    private record Snippet(String key, String description, String body, String importName) {}

    private static final String INDENT = "    ";
    // Put where the caret is, so the code javac reads has a name there to find: IO.$lj$() or $lj$().
    private static final String MARK = "$lj$";
    private static final int MAX_ITEMS = 200;
    private static final Pattern PACKAGE = Pattern.compile("^\\s*package\\s+([\\w.]+)\\s*;", Pattern.MULTILINE);
    private static final Pattern IMPORT_LINE = Pattern.compile("^\\s*import\\s+(?:static\\s+)?[\\w.*]+\\s*;[^\\n]*\\n?", Pattern.MULTILINE);
    private static final Pattern QUALIFIER = Pattern.compile("\\b(?:[a-z_$][\\w$]*\\.)+(?=[A-Za-z_$])");

    private static final List<Snippet> SNIPPETS = List.of(
            new Snippet("sout", "System.out.println()", "System.out.println($0);", null),
            new Snippet("souf", "System.out.printf()", "System.out.printf(\"$0%n\");", null),
            new Snippet("serr", "System.err.println()", "System.err.println($0);", null),
            new Snippet("main", "main method", "public static void main(String[] args) {\n\t$0\n}", null),
            new Snippet("psvm", "main method", "public static void main(String[] args) {\n\t$0\n}", null),
            new Snippet("sc", "Scanner reading the keyboard", "Scanner sc = new Scanner(System.in);$0", "java.util.Scanner"),
            new Snippet("fori", "for loop with an index", "for (int i = 0; i < $0; i++) {\n\t\n}", null),
            new Snippet("foreach", "for each item", "for (var item : $0) {\n\t\n}", null),
            new Snippet("if", "if block", "if ($0) {\n\t\n}", null),
            new Snippet("ifelse", "if and else blocks", "if ($0) {\n\t\n} else {\n\t\n}", null),
            new Snippet("while", "while loop", "while ($0) {\n\t\n}", null),
            new Snippet("dowhile", "do-while loop", "do {\n\t\n} while ($0);", null),
            new Snippet("switch", "switch with cases", "switch ($0) {\n\tcase 1 -> {\n\t}\n\tdefault -> {\n\t}\n}", null),
            new Snippet("try", "try and catch", "try {\n\t$0\n} catch (Exception e) {\n\te.printStackTrace();\n}", null),
            new Snippet("ctor", "constructor", "public $class($0) {\n\t\n}", null),
            new Snippet("tostr", "toString method", "@Override\npublic String toString() {\n\treturn $0;\n}", null));

    private static final List<String> KEYWORDS = List.of(
            "abstract", "boolean", "break", "byte", "case", "catch", "char", "class", "continue", "default",
            "do", "double", "else", "enum", "extends", "final", "finally", "float", "for", "if", "implements",
            "import", "instanceof", "int", "interface", "long", "new", "null", "package", "private", "protected",
            "public", "record", "return", "short", "static", "super", "switch", "this", "throw", "throws", "true",
            "false", "try", "var", "void", "while", "yield");

    // Packages whose classes are offered (with an import added) even before the file imports them.
    private static final List<String> COMMON_PACKAGES = List.of("java.util", "java.io");

    private Completion() {
    }

    /** The snippet whose key is the word right before the caret, for Tab, or null. */
    static Suggestion snippetAt(String text, int caret) {
        int start = wordStart(text, caret);
        String word = text.substring(start, caret);
        if (word.isEmpty() || (start > 0 && text.charAt(start - 1) == '.') || insideCommentOrLiteral(text, caret)) {
            return null;
        }
        for (Snippet snippet : SNIPPETS) {
            if (snippet.key().equals(word)) {
                return expand(snippet, text, caret);
            }
        }
        return null;
    }

    /**
     * Suggestions at the caret. explicit is true for Ctrl+Space, which also lists everything when
     * nothing is typed yet. Runs javac, so call it off the FX thread.
     */
    static Result suggest(Path file, Path projectRoot, String text, int caret, boolean explicit) {
        int start = wordStart(text, caret);
        String prefix = text.substring(start, caret);
        boolean afterDot = start > 0 && text.charAt(start - 1) == '.';
        if (insideCommentOrLiteral(text, caret) || (!afterDot && prefix.isEmpty() && !explicit)
                || (afterDot && start > 1 && Character.isDigit(text.charAt(start - 2)))) {
            return Result.none(caret);
        }
        List<Suggestion> found = new ArrayList<>();
        try {
            // The caret as a call, IO.$lj$(), fits statements and expressions. In a class body, where a
            // field's type goes (private Str|), only a declaration parses: $lj$ $lj$;
            List<Suggestion> fromJavac = fromCompiler(file, projectRoot,
                    text.substring(0, start) + MARK + "()" + text.substring(caret), afterDot);
            if (fromJavac == null && !afterDot) {
                fromJavac = fromCompiler(file, projectRoot,
                        text.substring(0, start) + MARK + " " + MARK + ";" + text.substring(caret), false);
            }
            if (fromJavac != null) {
                found.addAll(fromJavac);
            }
        } catch (RuntimeException | IOException e) {
            // javac could not make sense of the file; keywords and snippets still help.
        }
        if (!afterDot) {
            for (String keyword : KEYWORDS) {
                found.add(new Suggestion(Kind.KEYWORD, keyword, "", keyword, keyword.length(), null));
            }
            for (Snippet snippet : SNIPPETS) {
                Suggestion expanded = expand(snippet, text.substring(0, start) + snippet.key() + text.substring(caret),
                        start + snippet.key().length());
                found.add(new Suggestion(Kind.SNIPPET, snippet.key(), snippet.description(),
                        expanded.insert(), expanded.caretOffset(), snippet.importName()));
            }
        }
        return new Result(start, prefix, afterDot, rank(found, prefix));
    }

    // ---------- javac ----------

    /** null when javac's tree has no marker where the caret is, so another form can be tried. */
    private static List<Suggestion> fromCompiler(Path file, Path projectRoot, String source, boolean afterDot)
            throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            return List.of();
        }
        try (StandardJavaFileManager files = compiler.getStandardFileManager(null, Locale.ROOT, StandardCharsets.UTF_8)) {
            // Other project classes are read from their sources when the code mentions them; the IDE's
            // own libraries must not leak in, so the class path is empty.
            files.setLocation(StandardLocation.SOURCE_PATH, sourceRoots(projectRoot).stream().map(Path::toFile).toList());
            files.setLocation(StandardLocation.CLASS_PATH, List.of());
            URI uri = file != null ? file.toUri() : URI.create("string:///Main.java");
            JavaFileObject unit = new SimpleJavaFileObject(uri, JavaFileObject.Kind.SOURCE) {
                @Override
                public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                    return source;
                }
            };
            // Half-typed code has errors; should-stop.ifError=FLOW keeps javac working out types anyway.
            JavacTask task = (JavacTask) compiler.getTask(null, files, diagnostic -> { },
                    List.of("-proc:none", "-Xlint:none", "-XDshould-stop.ifError=FLOW"), null, List.of(unit));
            CompilationUnitTree tree = task.parse().iterator().next();
            task.analyze();
            Trees trees = Trees.instance(task);
            TreePath mark = findMark(tree);
            if (mark == null) {
                return null;
            }
            return afterDot ? members(task, trees, mark) : inScope(task, trees, tree, mark);
        }
    }

    private static TreePath findMark(CompilationUnitTree tree) {
        TreePath[] found = new TreePath[1];
        new TreePathScanner<Void, Void>() {
            @Override
            public Void visitMemberSelect(MemberSelectTree node, Void unused) {
                if (found[0] == null && node.getIdentifier().contentEquals(MARK)) {
                    found[0] = getCurrentPath();
                }
                return super.visitMemberSelect(node, unused);
            }

            @Override
            public Void visitIdentifier(IdentifierTree node, Void unused) {
                if (found[0] == null && node.getName().contentEquals(MARK)) {
                    found[0] = getCurrentPath();
                }
                return null;
            }
        }.scan(tree, null);
        return found[0];
    }

    /** After a dot: static members of a class name, members of a value's type, or a package's classes. */
    private static List<Suggestion> members(JavacTask task, Trees trees, TreePath mark) {
        MemberSelectTree select = (MemberSelectTree) mark.getLeaf();
        TreePath target = new TreePath(mark, select.getExpression());
        Element element = trees.getElement(target);
        TypeMirror type = trees.getTypeMirror(target);
        Scope scope = trees.getScope(mark);
        Elements elements = task.getElements();
        TypeElement object = elements.getTypeElement("java.lang.Object");
        List<Suggestion> found = new ArrayList<>();

        // Before "(" javac reads java.util as a class it can't find, not as the package it is.
        if (type == null || type.getKind() == TypeKind.ERROR) {
            PackageElement named = elements.getPackageElement(select.getExpression().toString());
            if (named != null) {
                element = named;
            }
        }
        if (element instanceof PackageElement pkg) {
            for (Element member : pkg.getEnclosedElements()) {
                if (member instanceof TypeElement type2 && type2.getModifiers().contains(Modifier.PUBLIC)) {
                    found.add(classSuggestion(type2, null));
                }
            }
            return found;
        }
        boolean className = element instanceof TypeElement;
        if (type instanceof ArrayType) {
            found.add(new Suggestion(Kind.FIELD, "length", "int", "length", "length".length(), null));
            type = object.asType();
        }
        if (!(type instanceof DeclaredType declared) || !(declared.asElement() instanceof TypeElement owner)) {
            return found;
        }
        for (Element member : elements.getAllMembers(owner)) {
            boolean isStatic = member.getModifiers().contains(Modifier.STATIC);
            if (className != isStatic && !(className && member.getKind().isClass())) {
                continue;
            }
            if (!trees.isAccessible(scope, member, declared)) {
                continue;
            }
            addMember(found, member, viewedFrom(task, declared, member), object.equals(member.getEnclosingElement()));
        }
        if (className) {
            found.add(new Suggestion(Kind.KEYWORD, "class", "Class", "class", "class".length(), null));
        }
        return found;
    }

    /** No dot: variables and parameters in reach, the class's own members, classes, and keywords. */
    private static List<Suggestion> inScope(JavacTask task, Trees trees, CompilationUnitTree tree, TreePath mark) {
        Scope scope = trees.getScope(mark);
        Elements elements = task.getElements();
        TypeElement object = elements.getTypeElement("java.lang.Object");
        boolean staticContext = scope.getEnclosingMethod() != null
                && scope.getEnclosingMethod().getModifiers().contains(Modifier.STATIC);
        List<Suggestion> found = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        for (Scope level = scope; level != null; level = level.getEnclosingScope()) {
            for (Element local : level.getLocalElements()) {
                if (local instanceof VariableElement variable && local.getKind() != ElementKind.FIELD
                        && !variable.getSimpleName().contentEquals(MARK) && seen.add("v:" + variable.getSimpleName())) {
                    found.add(new Suggestion(Kind.VARIABLE, variable.getSimpleName().toString(), simple(variable.asType()),
                            variable.getSimpleName().toString(), variable.getSimpleName().length(), null));
                }
            }
        }
        for (TypeElement type = scope.getEnclosingClass(); type != null; type = enclosingType(type)) {
            for (Element member : elements.getAllMembers(type)) {
                if (member.getSimpleName().contentEquals(MARK)
                        || (staticContext && !member.getModifiers().contains(Modifier.STATIC) && type == scope.getEnclosingClass())
                        || !trees.isAccessible(scope, member, (DeclaredType) type.asType())) {
                    continue;
                }
                if (seen.add("m:" + member)) {
                    addMember(found, member, viewedFrom(task, (DeclaredType) type.asType(), member),
                            object.equals(member.getEnclosingElement()));
                }
            }
        }

        // Classes: java.lang, the same package, the file's imports, and common packages (import added on use).
        Map<String, TypeElement> types = new LinkedHashMap<>();
        Set<String> imported = new LinkedHashSet<>();
        addPackage(types, elements.getPackageElement("java.lang"));
        if (scope.getEnclosingClass() != null) {
            addPackage(types, elements.getPackageOf(scope.getEnclosingClass()));
        }
        for (ImportTree importTree : tree.getImports()) {
            if (importTree.isStatic()) {
                continue;
            }
            String name = importTree.getQualifiedIdentifier().toString();
            if (name.endsWith(".*")) {
                addPackage(types, elements.getPackageElement(name.substring(0, name.length() - 2)));
            } else {
                TypeElement type = elements.getTypeElement(name);
                if (type != null) {
                    types.put(type.getQualifiedName().toString(), type);
                }
            }
        }
        imported.addAll(types.keySet());
        for (String common : COMMON_PACKAGES) {
            addPackage(types, elements.getPackageElement(common));
        }
        for (TypeElement type : types.values()) {
            String qualified = type.getQualifiedName().toString();
            found.add(classSuggestion(type, imported.contains(qualified) ? null : qualified));
        }
        return found;
    }

    private static TypeElement enclosingType(TypeElement type) {
        Element outer = type.getEnclosingElement();
        return outer instanceof TypeElement outerType && !type.getModifiers().contains(Modifier.STATIC) ? outerType : null;
    }

    private static void addPackage(Map<String, TypeElement> types, PackageElement pkg) {
        if (pkg == null) {
            return;
        }
        for (Element member : pkg.getEnclosedElements()) {
            if (member instanceof TypeElement type && (type.getModifiers().contains(Modifier.PUBLIC)
                    || !pkg.getQualifiedName().toString().startsWith("java"))) {
                types.putIfAbsent(type.getQualifiedName().toString(), type);
            }
        }
    }

    /** The member's type as seen from owner: in a List<String>, get returns String rather than E. */
    private static TypeMirror viewedFrom(JavacTask task, DeclaredType owner, Element member) {
        try {
            return task.getTypes().asMemberOf(owner, member);
        } catch (IllegalArgumentException e) {
            return member.asType();
        }
    }

    /** Object's own methods (equals, hashCode, wait...) are offered last: students rarely want them. */
    private static void addMember(List<Suggestion> found, Element member, TypeMirror type, boolean fromObject) {
        String name = member.getSimpleName().toString();
        switch (member.getKind()) {
            case METHOD -> {
                ExecutableElement method = (ExecutableElement) member;
                List<? extends TypeMirror> parameterTypes = type instanceof ExecutableType executable
                        ? executable.getParameterTypes() : method.getParameters().stream().map(Element::asType).toList();
                TypeMirror returnType = type instanceof ExecutableType executable ? executable.getReturnType() : method.getReturnType();
                String params = parameterTypes.stream().map(Completion::simple)
                        .collect(Collectors.joining(", "));
                if (method.isVarArgs()) {
                    params = params.replaceFirst("\\[]$", "...");
                }
                boolean takesArguments = !method.getParameters().isEmpty();
                String insert = name + "()";
                found.add(new Suggestion(Kind.METHOD, name + "(" + params + ")",
                        (fromObject ? "Object · " : "") + simple(returnType),
                        insert, takesArguments ? insert.length() - 1 : insert.length(), null));
            }
            case FIELD, ENUM_CONSTANT -> found.add(new Suggestion(Kind.FIELD, name, simple(type), name,
                    name.length(), null));
            case CLASS, INTERFACE, ENUM, RECORD, ANNOTATION_TYPE -> found.add(classSuggestion((TypeElement) member, null));
            default -> { }
        }
    }

    private static Suggestion classSuggestion(TypeElement type, String importName) {
        String name = type.getSimpleName().toString();
        Element outer = type.getEnclosingElement();
        String where = outer instanceof PackageElement pkg ? pkg.getQualifiedName().toString() : outer.getSimpleName().toString();
        return new Suggestion(Kind.CLASS, name, where.isEmpty() ? "this project" : where, name, name.length(), importName);
    }

    /** java.lang.String -> String, java.util.List<java.lang.String> -> List<String>. */
    private static String simple(TypeMirror type) {
        if (type.getKind() == TypeKind.ERROR) {
            return "";
        }
        return QUALIFIER.matcher(type.toString()).replaceAll("");
    }

    /** Folders that hold the project's packages: src/ and the project folder, or wherever a package starts. */
    private static List<Path> sourceRoots(Path projectRoot) {
        Set<Path> roots = new LinkedHashSet<>();
        if (projectRoot == null) {
            return List.of();
        }
        List<Path> sources;
        try {
            sources = JavaRunner.javaFiles(projectRoot);
        } catch (IOException e) {
            return List.of();
        }
        for (Path source : sources) {
            Path root = source.getParent();
            try {
                Matcher pkg = PACKAGE.matcher(JavaSyntax.maskCommentsAndLiterals(Files.readString(source)));
                if (pkg.find()) {
                    for (int i = 0; i < pkg.group(1).split("\\.").length && root != null; i++) {
                        root = root.getParent();
                    }
                }
            } catch (IOException | RuntimeException e) {
                // An unreadable file adds no root.
            }
            if (root != null) {
                roots.add(root);
            }
        }
        return new ArrayList<>(roots);
    }

    // ---------- text ----------

    private static int wordStart(String text, int caret) {
        int start = caret;
        while (start > 0 && Character.isJavaIdentifierPart(text.charAt(start - 1))) {
            start--;
        }
        return start;
    }

    private static boolean insideCommentOrLiteral(String text, int caret) {
        String masked = JavaSyntax.maskCommentsAndLiterals(text.substring(0, caret) + "\n");
        // Masking turns a comment or literal into spaces; if the character before the caret was masked,
        // the caret is inside one (an unclosed string or comment runs to the end of the line or file).
        return caret > 0 && masked.charAt(caret - 1) == ' ' && text.charAt(caret - 1) != ' ';
    }

    /** The snippet as it will be typed at the caret: indented like the line, with the class name filled in. */
    private static Suggestion expand(Snippet snippet, String text, int caret) {
        int lineStart = text.lastIndexOf('\n', caret - 1) + 1;
        String line = text.substring(lineStart);
        String indent = line.substring(0, line.length() - line.stripLeading().length());
        String body = snippet.body().replace("\t", INDENT).replace("\n", "\n" + indent);
        if (body.contains("$class")) {
            body = body.replace("$class", enclosingClassName(text, caret));
        }
        int caretOffset = body.indexOf("$0");
        body = body.replace("$0", "");
        return new Suggestion(Kind.SNIPPET, snippet.key(), snippet.description(), body,
                caretOffset < 0 ? body.length() : caretOffset, snippet.importName());
    }

    private static String enclosingClassName(String text, int caret) {
        List<JavaSyntax.Symbol> symbols = JavaSyntax.symbolsAt(text, caret);
        for (int i = symbols.size() - 1; i >= 0; i--) {
            if (symbols.get(i).kind() != JavaSyntax.SymbolKind.METHOD) {
                return symbols.get(i).name();
            }
        }
        return "Main";
    }

    /** Matches by prefix (case ignored), exact-case matches first, then variables, members, classes, keywords. */
    private static List<Suggestion> rank(List<Suggestion> found, String prefix) {
        String lower = prefix.toLowerCase(Locale.ROOT);
        Map<String, Suggestion> unique = new LinkedHashMap<>();
        for (Suggestion suggestion : found) {
            String name = suggestion.kind() == Kind.METHOD ? suggestion.label().substring(0, suggestion.label().indexOf('('))
                    : suggestion.label();
            if (name.toLowerCase(Locale.ROOT).startsWith(lower)) {
                unique.putIfAbsent(suggestion.kind() + ":" + suggestion.label() + ":" + suggestion.detail(), suggestion);
            }
        }
        Comparator<Suggestion> order = Comparator
                .comparing((Suggestion s) -> s.kind() == Kind.SNIPPET && s.label().equals(prefix) ? 0 : 1)
                .thenComparing(s -> s.label().startsWith(prefix) ? 0 : 1)
                .thenComparing(s -> s.detail().startsWith("Object · ") ? 1 : 0)
                .thenComparing(s -> s.importName() != null ? 1 : 0)
                .thenComparing(Suggestion::kind)
                .thenComparing(s -> s.label().toLowerCase(Locale.ROOT));
        return mergeOverloads(unique.values()).stream().sorted(order).limit(MAX_ITEMS).toList();
    }

    /**
     * One row per method name: print(boolean), print(char) ... become print(…) with "9 overloads".
     * The caret goes inside the brackets when any version takes arguments.
     */
    private static List<Suggestion> mergeOverloads(java.util.Collection<Suggestion> items) {
        Map<String, List<Suggestion>> groups = new LinkedHashMap<>();
        for (Suggestion item : items) {
            String key = item.kind() == Kind.METHOD
                    ? "m:" + item.label().substring(0, item.label().indexOf('(')) + ":" + item.detail().startsWith("Object · ")
                    : item.kind() + ":" + item.label() + ":" + item.detail();
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(item);
        }
        List<Suggestion> merged = new ArrayList<>();
        for (List<Suggestion> group : groups.values()) {
            Suggestion first = group.get(0);
            if (group.size() == 1) {
                merged.add(first);
                continue;
            }
            String name = first.label().substring(0, first.label().indexOf('('));
            boolean fromObject = first.detail().startsWith("Object · ");
            Set<String> returns = group.stream().map(s -> s.detail().replace("Object · ", ""))
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            String detail = (fromObject ? "Object · " : "")
                    + (returns.size() == 1 ? returns.iterator().next() + " · " : "") + group.size() + " overloads";
            boolean takesArguments = group.stream().anyMatch(s -> s.caretOffset() < s.insert().length());
            String insert = name + "()";
            merged.add(new Suggestion(Kind.METHOD, name + "(…)", detail, insert,
                    takesArguments ? insert.length() - 1 : insert.length(), null));
        }
        return merged;
    }

    /** Where to add "import name;" so the class can be used, or -1 when it is already imported. */
    static int importPosition(String text, String name) {
        String pkg = name.substring(0, name.lastIndexOf('.'));
        String code = JavaSyntax.maskCommentsAndLiterals(text);
        if (Pattern.compile("^\\s*import\\s+(" + Pattern.quote(name) + "|" + Pattern.quote(pkg) + "\\.\\*)\\s*;",
                Pattern.MULTILINE).matcher(code).find()) {
            return -1;
        }
        Matcher imports = IMPORT_LINE.matcher(code);
        int end = -1;
        while (imports.find()) {
            end = imports.end();
        }
        if (end >= 0) {
            return end;
        }
        Matcher packageLine = PACKAGE.matcher(code);
        if (packageLine.find()) {
            int lineEnd = code.indexOf('\n', packageLine.end());
            return lineEnd < 0 ? code.length() : lineEnd + 1;
        }
        return 0;
    }
}

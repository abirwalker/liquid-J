# Liquid-J

A lightweight Java IDE built with **JavaFX** and **RichTextFX** for **CSE 342 (Advanced Programming Lab)**. Liquid-J pairs an Xcode-inspired dark/light interface with compiler-backed code completion, inline build diagnostics, an interactive console and terminal, and built-in Git source control.

---

## Features

- **Code Editor (`EditorTabs`, `JavaSyntax`, `CodeActions`, `FindBar`)**
  - Java syntax highlighting, line numbers, current-line highlight, and a breadcrumb jump bar with clickable class/method symbols.
  - Auto-closing pairs (`()`, `[]`, `{}`, `""`, `''`), bracket matching (ignoring comments and strings), and smart `Enter` indentation.
  - Find & Replace (`Ctrl+F` / `Ctrl+H`) with Match Case, Whole Word, and single-undo Replace All.
  - Toggle Comment (`Ctrl+/`), Reformat Code (`Ctrl+Alt+L` / `Shift+Alt+F` / context menu), Go to Line (`Ctrl+G`), Back/Forward history (`Alt+Left` / `Alt+Right`), and zoom (`Ctrl+=` / `Ctrl+-` / `Ctrl+0` or `Ctrl` + mouse wheel).
- **IntelliSense & Snippets (`Completion`, `CompletionPopup`)**
  - In-process, type-aware Java completion using `javax.tools.JavaCompiler` (`JavacTask`) and the JDK `Trees` API—supporting dot-completion, local/enclosing scopes, generics, overload collapsing, and automatic imports for `java.util` / `java.io`.
  - 16 Tab-expanded snippets (`sout`, `souf`, `serr`, `main`, `psvm`, `sc`, `fori`, `foreach`, `if`, `ifelse`, `while`, `dowhile`, `switch`, `try`, `ctor`, `tostr`).
- **Build, Run & Inline Diagnostics (`JavaRunner`, `ConsolePane`, `TerminalPane`)**
  - Compiles project `.java` sources into `out/` and runs the detected `main` class (prompting to choose if multiple entry points exist).
  - Parses `javac` errors and warnings into inline wavy squiggles, error pills, the Issues navigator, and automatically jumps to the first error on a failed build.
  - Interactive `Console` (`All Output`, `Program`, `Build Log` views + text filter) for `System.in` input, plus an embedded OS `Terminal` (`cmd.exe` on Windows, `$SHELL` / `/bin/sh` elsewhere).
- **Project Explorer (`ProjectTree`, `FileActions`)**
  - Lazy-loading file tree with live search filtering, `New Java File...` (auto-infers `package` declaration and validates class names), `New Folder...`, `Rename` (`F2`), OS Trash / `Delete`, path copying, and `Show in File Explorer` / `Reveal in Finder`.
- **Source Control (`Git`, `GitPane`, `ComparisonView`)**
  - Stage, unstage, discard changes, stop tracking, commit (with Git author setup prompt if needed), switch/create branches, browse commit history and details, and view side-by-line file comparisons (`Changes` and `File` modes).
- **Custom Window & Themes (`WindowChrome`, `Theme`)**
  - Undecorated window with custom edge/corner resizing and dragging, bundled **Geist** and **Geist Mono** fonts, and a switchable Dark / Light theme (`View → Light Theme`).

---

## Requirements

- **JDK 21 or newer** (must include `javac` for running projects and code completion)
- **Apache Maven** (`mvn`)
- **Git** (optional; required for the Source Control panel)

---

## Running from Source

From the repository root:

```sh
mvn javafx:run
```

---

## Packaging a Portable Windows Build

[`package.ps1`](package.ps1) builds a self-contained Windows x64 bundle (`dist\Liquid-J-windows-x64.zip`) containing `Liquid-J.exe`, a custom `jlink` runtime (Temurin 25 + JavaFX `21.0.2`), and PortableGit:

```powershell
powershell -ExecutionPolicy Bypass -File package.ps1
```

Downloaded archives are cached in `dist\cache` and reused on subsequent runs.

---

## Keyboard Shortcuts

| Action | Shortcut |
| --- | --- |
| New Java File / Open Folder | `Ctrl+N` / `Ctrl+O` |
| Save / Save All / Close Tab | `Ctrl+S` / `Ctrl+Shift+S` / `Ctrl+W` |
| Run / Build / Stop | `F5` / `Ctrl+F9` / `Shift+F5` |
| Code Completion / Expand Snippet | `Ctrl+Space` / `Tab` |
| Find / Replace / Next / Previous | `Ctrl+F` / `Ctrl+H` / `F3` / `Shift+F3` |
| Toggle Comment / Reformat Code | `Ctrl+/` / `Ctrl+Alt+L` (or `Shift+Alt+F`) |
| Go to Line / Back / Forward | `Ctrl+G` / `Alt+Left` / `Alt+Right` |
| Zoom In / Zoom Out / Reset Zoom | `Ctrl+=` / `Ctrl+-` / `Ctrl+0` |
| Files / Source Control / Issues | `Ctrl+1` / `Ctrl+2` / `Ctrl+5` |
| Toggle Sidebar / Console / Terminal | `Ctrl+B` / `Ctrl+J` / `` Ctrl+` `` |

---

## Project Structure

```text
liquid-J/
├── pom.xml                         # Maven build config (Java 21, JavaFX 21.0.2, RichTextFX 0.11.7)
├── package.ps1                     # Windows portable distribution packager (jlink + jpackage + PortableGit)
├── sandbox/
│   └── sample-oop-lab/             # Sample Java OOP workspace for testing the IDE
└── src/com/liquidj/
    ├── LiquidJ.java                # Main Application, layout, menus, shortcuts, state & preferences
    ├── WindowChrome.java           # Undecorated window drag, edge resize, minimize/maximize
    ├── Theme.java                  # Font loading and dark/light CSS switching
    ├── Icons.java                  # Vector SVGPath icons and file badges
    ├── WelcomePane.java            # Landing screen and recent project list
    ├── ProjectTree.java            # Lazy-loading project TreeView and file filter
    ├── FileActions.java            # Context menu and file/folder CRUD operations
    ├── EditorTabs.java             # Tabbed CodeArea editor, markers, squiggles, brackets, auto-pairs
    ├── JavaSyntax.java             # Regex Java highlighter, comment/literal masking, symbol lookup
    ├── CodeActions.java            # Toggle Comment and Reformat Code engine
    ├── FindBar.java                # Find & Replace bar
    ├── Completion.java             # JavacTask AST code completion & Tab snippet expansion
    ├── CompletionPopup.java        # Caret-anchored suggestion popup
    ├── JavaRunner.java             # javac/java process runner and diagnostic parser
    ├── TranscriptArea.java         # Protected-output / live-input text area component
    ├── ConsolePane.java            # Build/program console with channel filters
    ├── TerminalPane.java           # Embedded interactive OS terminal
    ├── Git.java                    # Scoped git CLI wrapper & diff parser
    ├── GitPane.java                # Source Control navigator (Changes, History, Branches)
    ├── ComparisonView.java         # Read-only diff/file comparison viewer
    ├── Bundled.java                # Resolves bundled PortableGit inside packaged builds
    ├── liquidj.css / liquidj-light.css
    └── fonts/                      # Geist & Geist Mono (SIL Open Font License 1.1)
```

---

## Tech Stack & Acknowledgments

- **Java 21** & **JDK Compiler API** (`javax.tools` / `com.sun.source`)
- **JavaFX `21.0.2`** (`javafx-controls`)
- **RichTextFX `0.11.7`** (`org.fxmisc.richtext`)
- **Fonts:** Geist & Geist Mono (SIL Open Font License 1.1)

package com.liquidj;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.prefs.Preferences;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.beans.binding.BooleanBinding;
import javafx.beans.binding.IntegerBinding;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.ObjectProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.collections.FXCollections;
import javafx.collections.ListChangeListener;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Orientation;
import javafx.geometry.Pos;
import javafx.geometry.Rectangle2D;
import javafx.scene.Cursor;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.CheckMenuItem;
import javafx.scene.control.ChoiceDialog;
import javafx.scene.control.ContentDisplay;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.Menu;
import javafx.scene.control.MenuBar;
import javafx.scene.control.MenuItem;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.SeparatorMenuItem;
import javafx.scene.control.SplitPane;
import javafx.scene.control.TextField;
import javafx.scene.control.TextInputControl;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCombination;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Rectangle;
import javafx.stage.DirectoryChooser;
import javafx.stage.Screen;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.util.Duration;

import org.fxmisc.richtext.GenericStyledArea;

/**
 * Window layout and the commands that connect the tree, editor, console and runner.
 * Layout follows Xcode 26: a floating sidebar card (Run and Stop on top, then the navigators) and,
 * beside it, a toolbar (Back and Forward, the project, the build status) over a floating editor card
 * with the tabs, jump bar, code and console. A slim title bar above holds the menus and window
 * buttons, which Windows needs; the window draws it itself, so WindowChrome moves and resizes it.
 */
public final class LiquidJ extends Application {

    private static final String VERSION = "0.4.0";
    private static final String LAST_FOLDER_KEY = "lastFolder";
    private static final String RECENT_FOLDERS_KEY = "recentFolders";
    private static final String LIGHT_THEME_KEY = "lightTheme";
    private static final String FONT_SIZE_KEY = "editorFontSize";
    private static final int MAX_RECENT = 6;
    private static final double SIDEBAR_WIDTH = 250;
    private static final double MIN_SIDEBAR_WIDTH = 190;
    private static final double MAX_SIDEBAR_SHARE = 0.45;
    // Must match -fx-background-radius on .card-plate in liquidj.css.
    private static final double CARD_RADIUS = 16;
    private static final double CONSOLE_DIVIDER = 0.68;

    private final Preferences prefs = Preferences.userNodeForPackage(LiquidJ.class);
    private final JavaRunner runner = new JavaRunner();
    private final BooleanProperty running = new SimpleBooleanProperty(false);
    private final ObjectProperty<Path> project = new SimpleObjectProperty<>();
    private final ObservableList<JavaRunner.Diagnostic> issues = FXCollections.observableArrayList();
    private final IntegerBinding errorCount = countIssues(true);
    private final IntegerBinding warningCount = countIssues(false);
    private final BooleanBinding cannotRun = project.isNull().or(running);
    private final BooleanProperty sidebarShown = new SimpleBooleanProperty(true);
    private final Theme theme = new Theme();

    private final Label status = new Label();
    private final Label statusTime = new Label();
    private final StackPane statusIcon = new StackPane();
    private final Label schemeTarget = new Label();
    private final Label schemeSeparator = new Label("›");
    private final Label schemeJdk = new Label();
    // Dot on the Console pill: running, ok or error, from the last build or run.
    private final Region consoleDot = new Region();
    private final ToggleGroup navigatorTabs = new ToggleGroup();
    private final ToggleButton filesTab = new ToggleButton("Files");
    private final ToggleButton issuesTab = new ToggleButton("Issues");
    private final ToggleButton gitTab = new ToggleButton("Source Control");

    private Stage stage;
    private WindowChrome chrome;
    private EditorTabs editors;
    private GitPane git;
    private ProjectTree tree;
    private FileActions fileActions;
    private ConsolePane console;
    private final TerminalPane terminal = new TerminalPane();
    private final ToggleGroup panelTabs = new ToggleGroup();
    private final ToggleButton consoleTab = new ToggleButton("Console");
    private final ToggleButton terminalTab = new ToggleButton("Terminal");
    private WelcomePane welcome;
    private SplitPane editorSplit;
    private StackPane sidebar;
    private Node consoleArea;
    private double consoleDivider = CONSOLE_DIVIDER;
    private String lastMainClass;
    private boolean runRequested;

    @Override
    public void start(Stage primaryStage) {
        Theme.loadFonts();
        stage = primaryStage;
        stage.initStyle(StageStyle.UNDECORATED);
        chrome = new WindowChrome(stage);
        theme.lightProperty().set(prefs.getBoolean(LIGHT_THEME_KEY, false));
        theme.lightProperty().addListener((obs, old, light) -> prefs.putBoolean(LIGHT_THEME_KEY, light));
        editors = new EditorTabs(theme);
        editors.setOnReformatAction(this::reformatActive);
        editors.setFontSize(prefs.getDouble(FONT_SIZE_KEY, EditorTabs.DEFAULT_FONT_SIZE));
        editors.fontSizeProperty().addListener((obs, old, size) -> prefs.putDouble(FONT_SIZE_KEY, size.doubleValue()));
        tree = new ProjectTree(editors::open);
        // Deleting a new file from Source Control goes through Files' own delete (confirm, Recycle Bin, close tabs).
        git = new GitPane(stage, theme, editors, file -> fileActions.delete(file), tree::refresh,
                text -> setStatus(text, null));
        // Another Git tool may have changed the repository while the window was in the background.
        stage.focusedProperty().addListener((obs, was, focused) -> {
            if (focused) {
                git.refresh();
            }
        });
        // Creating, renaming and deleting files all report here, and all change what Git sees.
        fileActions = new FileActions(stage, theme, editors, tree, text -> {
            setStatus(text, null);
            git.refresh();
        });
        tree.setFileActions(fileActions);
        issues.addListener((ListChangeListener<JavaRunner.Diagnostic>) change -> editors.setDiagnostics(issues));
        console = new ConsolePane(runner::sendInput);
        welcome = new WelcomePane(this::chooseFolder, this::openProject);
        welcome.showRecent(recentFolders());

        sidebar = sidebar();
        sidebar.visibleProperty().bind(sidebarShown);
        sidebar.managedProperty().bind(sidebarShown);
        Region resizer = sidebarResizer();
        resizer.visibleProperty().bind(sidebarShown);
        resizer.managedProperty().bind(sidebarShown);
        StackPane editorCard = card(editorPane(), "editor-card");
        VBox.setVgrow(editorCard, Priority.ALWAYS);
        VBox center = ownShapeOnly(new VBox(toolbar(), editorCard));
        HBox.setHgrow(center, Priority.ALWAYS);
        HBox workspace = ownShapeOnly(new HBox(sidebar, resizer, center));
        workspace.getStyleClass().add("workspace");
        VBox.setVgrow(workspace, Priority.ALWAYS);

        VBox root = new VBox(titleBar(), workspace, statusBar());
        root.getStyleClass().add("window-root");
        // 1280x820, shrunk to fit smaller screens (and high display scaling) so the console input
        // and status bar at the bottom are never below the edge of the screen.
        Rectangle2D screen = Screen.getPrimary().getVisualBounds();
        Scene scene = new Scene(root, Math.min(1280, screen.getWidth() - 40), Math.min(820, screen.getHeight() - 40));
        theme.attach(scene);
        chrome.enableResize(scene);
        // Handle Ctrl++ (Shift+=), numpad +/-/0, and Reformat Code (Ctrl+Alt+L / Shift+Alt+F) reliably on Windows.
        scene.addEventFilter(KeyEvent.KEY_PRESSED, event -> {
            KeyCode code = event.getCode();
            if (code == KeyCode.L && event.isShortcutDown() && event.isAltDown() && !event.isShiftDown()) {
                if (!editors.noFileOpen().get()) {
                    reformatActive();
                    event.consume();
                }
                return;
            }
            if (code == KeyCode.F && event.isShiftDown() && event.isAltDown() && !event.isShortcutDown()) {
                if (!editors.noFileOpen().get()) {
                    reformatActive();
                    event.consume();
                }
                return;
            }
            if (!event.isShortcutDown() || event.isAltDown()) {
                return;
            }
            if (code == KeyCode.ADD || code == KeyCode.PLUS || (code == KeyCode.EQUALS && event.isShiftDown())) {
                editors.zoomIn();
                event.consume();
            } else if (code == KeyCode.SUBTRACT) {
                editors.zoomOut();
                event.consume();
            } else if (code == KeyCode.NUMPAD0) {
                editors.resetZoom();
                event.consume();
            }
        });
        stage.setScene(scene);
        stage.setMinWidth(900);
        stage.setMinHeight(560);
        stage.setOnCloseRequest(event -> {
            if (!editors.closeAll()) {
                event.consume();
                return;
            }
            runner.stop();
            terminal.dispose();
        });
        updateTitle();
        setStatus("Ready", null);
        stage.show();

        initialFolder().ifPresent(this::openProject);
    }

    // ---------- Title bar ----------

    /** Menus on the left, window buttons on the right; the empty space between moves the window. */
    private Node titleBar() {
        MenuBar menus = menuBar();

        Button minimize = captionButton(Icons.windowMinimize(), "Minimize", chrome::minimize);
        Button maximize = captionButton(Icons.windowMaximize(), "Maximize", chrome::toggleMaximize);
        maximize.getStyleClass().add("maximize");
        chrome.maximizedProperty().addListener((obs, old, isMax) -> {
            maximize.setGraphic(isMax ? Icons.windowRestore() : Icons.windowMaximize());
            maximize.getTooltip().setText(isMax ? "Restore" : "Maximize");
        });
        Button close = captionButton(Icons.windowClose(), "Close", this::exit);
        close.getStyleClass().add("close");
        HBox captions = new HBox(minimize, maximize, close);
        captions.getStyleClass().add("caption-buttons");

        BorderPane bar = new BorderPane(null, null, captions, null, menus);
        bar.getStyleClass().add("title-bar");
        BorderPane.setAlignment(menus, Pos.CENTER_LEFT);
        chrome.makeDragArea(bar);
        return bar;
    }

    /** Above the editor: Back and Forward, the project, and the build status in the middle. */
    private Node toolbar() {
        // With the sidebar hidden, its toggle and Run/Stop move here so they stay reachable.
        Button showSidebar = toolButton(Icons.sidebar(), "Show Sidebar (Ctrl+B)", this::toggleSidebar);
        showSidebar.disableProperty().bind(project.isNull());
        HBox sidebarControls = ownShapeOnly(new HBox(6, capsule(showSidebar), runControls()));
        sidebarControls.visibleProperty().bind(sidebarShown.not());
        sidebarControls.managedProperty().bind(sidebarControls.visibleProperty());

        Button back = toolButton(Icons.back(), "Back (Alt+Left)", editors::goBack);
        back.disableProperty().bind(editors.canGoBackProperty().not());
        Button forward = toolButton(Icons.forward(), "Forward (Alt+Right)", editors::goForward);
        forward.disableProperty().bind(editors.canGoForwardProperty().not());

        Label name = new Label(null, Icons.folder());
        name.getStyleClass().add("project-name");
        name.textProperty().bind(Bindings.createStringBinding(
                () -> project.get() == null ? "" : displayName(project.get()), project));
        name.visibleProperty().bind(project.isNotNull());

        HBox left = ownShapeOnly(new HBox(8, sidebarControls, capsule(back, forward), name));
        left.setAlignment(Pos.CENTER_LEFT);

        Label branchLabel = new Label();
        branchLabel.getStyleClass().add("branch-label");
        branchLabel.textProperty().bind(git.branchNameProperty());
        HBox branchContent = new HBox(6, Icons.branch(), branchLabel, Icons.chevronDown());
        branchContent.setAlignment(Pos.CENTER);
        Button branchButton = new Button(null, branchContent);
        branchButton.setId("toolbar-branch");
        branchButton.getStyleClass().addAll("tool-button", "branch-button");
        branchButton.setTooltip(tip("Switch or create Git branch"));
        branchButton.setOnAction(event -> git.openBranchMenu(branchButton, () -> showNavigator(gitTab)));
        HBox branchCapsule = capsule(branchButton);
        branchCapsule.visibleProperty().bind(git.repositoryOpenProperty());
        branchCapsule.managedProperty().bind(branchCapsule.visibleProperty());

        Button toolbarAdd = toolButton(Icons.plus(), "New Java File (Ctrl+N)", this::newJavaFile);
        toolbarAdd.getStyleClass().addAll("round", "toolbar-round");
        ownShapeOnly(toolbarAdd);
        toolbarAdd.disableProperty().bind(project.isNull());

        Button findBtn = toolButton(Icons.search(), "Find in File (Ctrl+F)", () -> editors.find(false));
        findBtn.disableProperty().bind(editors.noFileOpen());
        Button formatBtn = toolButton(Icons.formatCode(), "Reformat Code (Ctrl+Alt+L / Shift+Alt+F)", this::reformatActive);
        formatBtn.disableProperty().bind(editors.noFileOpen());
        Button consoleBtn = toolButton(Icons.console(), "Toggle Console (Ctrl+J)", this::toggleConsole);
        consoleBtn.disableProperty().bind(project.isNull());
        HBox rightTools = capsule(findBtn, formatBtn, consoleBtn);

        HBox right = ownShapeOnly(new HBox(8, branchCapsule, toolbarAdd, rightTools));
        right.setAlignment(Pos.CENTER_RIGHT);

        // Picks on its own (transparent) background, so empty toolbar space still moves the window.
        BorderPane bar = ownShapeOnly(new BorderPane(activityView(), null, right, null, left));
        bar.getStyleClass().add("toolbar");
        BorderPane.setAlignment(left, Pos.CENTER_LEFT);
        BorderPane.setAlignment(right, Pos.CENTER_RIGHT);
        chrome.makeDragArea(bar);
        return bar;
    }

    /** Run and Stop. The sidebar has one pair; the toolbar shows another while the sidebar is hidden. */
    private HBox runControls() {
        Button run = toolButton(Icons.play(), "Run (F5)", this::run);
        run.getStyleClass().add("run");
        run.disableProperty().bind(cannotRun);
        Button stop = toolButton(Icons.stop(), "Stop (Shift+F5)", runner::stop);
        stop.disableProperty().bind(running.not());
        return capsule(run, stop);
    }

    private MenuBar menuBar() {
        Menu file = new Menu("File", null,
                item("New Java File...", "Shortcut+N", this::newJavaFile, project.isNull()),
                item("Open Folder...", "Shortcut+O", this::chooseFolder, null),
                item("Close Folder", null, this::closeProject, project.isNull()),
                new SeparatorMenuItem(),
                item("Save", "Shortcut+S", () -> {
                    editors.saveActive();
                    git.refresh();
                }, editors.noFileOpen()),
                item("Save All", "Shortcut+Shift+S", () -> {
                    editors.saveAll();
                    git.refresh();
                }, editors.noFileOpen()),
                item("Close Tab", "Shortcut+W", editors::closeActive, editors.noFileOpen()),
                new SeparatorMenuItem(),
                item("Exit", null, this::exit, null));
        Menu edit = new Menu("Edit", null,
                item("Undo", "Shortcut+Z", () -> onFocusedText(GenericStyledArea::undo, TextInputControl::undo), null),
                item("Redo", "Shortcut+Y", () -> onFocusedText(GenericStyledArea::redo, TextInputControl::redo), null),
                new SeparatorMenuItem(),
                item("Cut", "Shortcut+X", () -> onFocusedText(GenericStyledArea::cut, TextInputControl::cut), null),
                item("Copy", "Shortcut+C", () -> onFocusedText(GenericStyledArea::copy, TextInputControl::copy), null),
                item("Paste", "Shortcut+V", () -> onFocusedText(GenericStyledArea::paste, TextInputControl::paste), null),
                new SeparatorMenuItem(),
                item("Select All", "Shortcut+A",
                        () -> onFocusedText(GenericStyledArea::selectAll, TextInputControl::selectAll), null),
                new SeparatorMenuItem(),
                item("Find...", "Shortcut+F", () -> editors.find(false), editors.noFileOpen()),
                item("Replace...", "Shortcut+H", () -> editors.find(true), editors.noFileOpen()),
                item("Find Next", "F3", editors::findNext, editors.noFileOpen()),
                item("Find Previous", "Shift+F3", editors::findPrevious, editors.noFileOpen()),
                new SeparatorMenuItem(),
                item("Toggle Comment", "Shortcut+Slash", editors::toggleComment, editors.noFileOpen()),
                item("Reformat Code", "Shortcut+Alt+L", this::reformatActive, editors.noFileOpen()),
                new SeparatorMenuItem(),
                item("Go to Line...", "Shortcut+G", editors::goToLine, editors.noFileOpen()));
        CheckMenuItem lightTheme = new CheckMenuItem("Light Theme");
        lightTheme.selectedProperty().bindBidirectional(theme.lightProperty());
        Menu view = new Menu("View", null,
                item("Files", "Shortcut+1", () -> showNavigator(filesTab), project.isNull()),
                item("Source Control", "Shortcut+2", () -> showNavigator(gitTab), project.isNull()),
                item("Issues", "Shortcut+5", () -> showNavigator(issuesTab), project.isNull()),
                new SeparatorMenuItem(),
                item("Toggle Sidebar", "Shortcut+B", this::toggleSidebar, project.isNull()),
                item("Toggle Console", "Shortcut+J", this::toggleConsole, project.isNull()),
                item("Terminal", "Shortcut+Back Quote", this::showTerminal, project.isNull()),
                new SeparatorMenuItem(),
                item("Back", "Alt+Left", editors::goBack, editors.canGoBackProperty().not()),
                item("Forward", "Alt+Right", editors::goForward, editors.canGoForwardProperty().not()),
                new SeparatorMenuItem(),
                item("Zoom In", "Shortcut+Equals", editors::zoomIn, null),
                item("Zoom Out", "Shortcut+Minus", editors::zoomOut, null),
                item("Reset Zoom", "Shortcut+0", editors::resetZoom, null),
                new SeparatorMenuItem(),
                lightTheme);
        Menu run = new Menu("Run", null,
                item("Run", "F5", this::run, cannotRun),
                item("Build", "Shortcut+F9", () -> startBuild(null, false), cannotRun),
                item("Stop", "Shift+F5", runner::stop, running.not()),
                new SeparatorMenuItem(),
                item("Clear Console", null, console::clear, null));
        Menu help = new Menu("Help", null, item("About Liquid-J", null, this::showAbout, null));
        MenuBar bar = new MenuBar(file, edit, view, run, help);
        bar.setId("menu-bar");
        return bar;
    }

    /** Edit menu commands go to whichever text field or code area has focus. */
    private void onFocusedText(Consumer<GenericStyledArea<?, ?, ?>> onArea, Consumer<TextInputControl> onField) {
        Node focused = stage.getScene().getFocusOwner();
        if (focused instanceof GenericStyledArea<?, ?, ?> area) {
            onArea.accept(area);
        } else if (focused instanceof TextInputControl field) {
            onField.accept(field);
        }
    }

    /** The centre capsule: run target and JDK, then what the last build did and when. */
    private Node activityView() {
        schemeTarget.getStyleClass().add("scheme-target");
        schemeSeparator.getStyleClass().add("scheme-separator");
        schemeJdk.getStyleClass().add("scheme");
        for (Label part : List.of(schemeTarget, schemeSeparator)) {
            part.managedProperty().bind(part.visibleProperty());
        }
        HBox scheme = new HBox(6, schemeTarget, schemeSeparator, schemeJdk);
        scheme.setAlignment(Pos.CENTER_LEFT);
        status.setId("status");
        status.getStyleClass().add("activity-status");
        statusIcon.getStyleClass().add("activity-icon");
        statusTime.getStyleClass().add("activity-time");
        statusTime.visibleProperty().bind(statusTime.textProperty().isNotEmpty());
        statusTime.managedProperty().bind(statusTime.visibleProperty());

        Button errors = issueBadge(Icons.error(), errorCount);
        Button warnings = issueBadge(Icons.warning(), warningCount);
        errors.visibleProperty().bind(errorCount.greaterThan(0));
        errors.managedProperty().bind(errors.visibleProperty());
        warnings.visibleProperty().bind(warningCount.greaterThan(0));
        warnings.managedProperty().bind(warnings.visibleProperty());
        Region divider = new Region();
        divider.getStyleClass().add("activity-divider");

        HBox content = new HBox(8, scheme, divider, statusIcon, status, statusTime, errors, warnings);
        content.setAlignment(Pos.CENTER_LEFT);

        ProgressBar progress = new ProgressBar(ProgressBar.INDETERMINATE_PROGRESS);
        progress.setId("build-progress");
        progress.setMaxWidth(Double.MAX_VALUE);
        progress.visibleProperty().bind(running);
        StackPane.setAlignment(progress, Pos.BOTTOM_CENTER);

        StackPane activity = ownShapeOnly(new StackPane(content, progress));
        activity.getStyleClass().add("activity");
        activity.setMaxWidth(540);
        activity.setMinWidth(260);
        BorderPane.setAlignment(activity, Pos.CENTER);
        return activity;
    }

    // ---------- Sidebar ----------

    /** Run and Stop on top, then the navigator icons, the navigator, and New File with the filter. */
    private StackPane sidebar() {
        for (ToggleButton tab : List.of(filesTab, gitTab, issuesTab)) {
            tab.setToggleGroup(navigatorTabs);
            tab.getStyleClass().add("navigator-tab");
            tab.disableProperty().bind(project.isNull());
            // Icon only; the text stays for screen readers.
            tab.setContentDisplay(ContentDisplay.GRAPHIC_ONLY);
            tab.setMaxWidth(Double.MAX_VALUE);
            HBox.setHgrow(tab, Priority.ALWAYS);
        }
        filesTab.setId("files-tab");
        filesTab.setGraphic(Icons.folderOpen());
        filesTab.setTooltip(tip("Files (Ctrl+1)"));
        gitTab.setId("git-tab");
        gitTab.setTooltip(tip("Source Control (Ctrl+2)"));
        // Changed files are not problems, so their count is grey, not red like the Issues count.
        Label changeCount = new Label();
        changeCount.getStyleClass().addAll("count-badge", "neutral");
        changeCount.textProperty().bind(git.changeCount().asString());
        changeCount.visibleProperty().bind(git.changeCount().greaterThan(0));
        changeCount.managedProperty().bind(changeCount.visibleProperty());
        HBox gitGraphic = new HBox(5, Icons.branch(), changeCount);
        gitGraphic.setAlignment(Pos.CENTER);
        gitTab.setGraphic(gitGraphic);
        issuesTab.setId("issues-tab");
        issuesTab.setTooltip(tip("Issues (Ctrl+5)"));
        Label issueCount = new Label();
        issueCount.getStyleClass().add("count-badge");
        issueCount.textProperty().bind(Bindings.size(issues).asString());
        issueCount.visibleProperty().bind(Bindings.isNotEmpty(issues));
        issueCount.managedProperty().bind(issueCount.visibleProperty());
        HBox issuesGraphic = new HBox(5, Icons.issues(), issueCount);
        issuesGraphic.setAlignment(Pos.CENTER);
        issuesTab.setGraphic(issuesGraphic);
        navigatorTabs.selectToggle(filesTab);
        // A navigator is always showing; clicking the selected tab again keeps it selected.
        navigatorTabs.selectedToggleProperty().addListener((obs, old, now) -> {
            if (now == null) {
                navigatorTabs.selectToggle(old);
            } else if (now == gitTab) {
                git.refresh();
            }
        });

        Button hide = toolButton(Icons.sidebar(), "Hide Sidebar (Ctrl+B)", this::toggleSidebar);
        hide.disableProperty().bind(project.isNull());
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox header = ownShapeOnly(new HBox(6, capsule(hide), spacer, runControls()));
        header.getStyleClass().add("sidebar-header");
        header.setAlignment(Pos.CENTER_LEFT);
        chrome.makeDragArea(header);

        HBox navigators = new HBox(4, filesTab, gitTab, issuesTab);
        navigators.getStyleClass().add("navigator-strip");

        Node files = tree.node();
        files.visibleProperty().bind(navigatorTabs.selectedToggleProperty().isEqualTo(filesTab));
        Node issueList = issueList();
        issueList.visibleProperty().bind(navigatorTabs.selectedToggleProperty().isEqualTo(issuesTab));
        Node sourceControl = git.node();
        sourceControl.visibleProperty().bind(navigatorTabs.selectedToggleProperty().isEqualTo(gitTab));
        StackPane content = new StackPane(files, sourceControl, issueList);
        VBox.setVgrow(content, Priority.ALWAYS);

        TextField filter = new TextField();
        filter.setId("file-filter");
        filter.setPromptText("Filter files");
        filter.getStyleClass().add("filter-field");
        filter.textProperty().addListener((obs, old, text) -> tree.setFilter(text));
        filter.disableProperty().bind(project.isNull());
        project.addListener((obs, old, now) -> filter.clear());
        Button add = toolButton(Icons.plus(), "New Java File (Ctrl+N)", this::newJavaFile);
        add.getStyleClass().add("round");
        ownShapeOnly(add);
        add.disableProperty().bind(project.isNull());
        StackPane filterBox = Icons.filterBox(filter);
        HBox footer = ownShapeOnly(new HBox(8, add, filterBox));
        HBox.setHgrow(filterBox, Priority.ALWAYS);
        // The filter only filters the file tree.
        filterBox.visibleProperty().bind(filesTab.selectedProperty());
        footer.getStyleClass().add("sidebar-footer");
        footer.setAlignment(Pos.CENTER_LEFT);

        VBox box = new VBox(header, navigators, content, footer);
        box.getStyleClass().add("sidebar");
        StackPane card = card(box, "sidebar-card");
        card.setPrefWidth(SIDEBAR_WIDTH);
        card.setMinWidth(MIN_SIDEBAR_WIDTH);
        return card;
    }

    /** The gap between the sidebar and the editor; dragging it changes the sidebar's width. */
    private Region sidebarResizer() {
        Region handle = new Region();
        handle.getStyleClass().add("sidebar-resizer");
        handle.setCursor(Cursor.H_RESIZE);
        handle.setOnMouseDragged(event -> {
            double left = sidebar.localToScene(0, 0).getX();
            double widest = stage.getScene().getWidth() * MAX_SIDEBAR_SHARE;
            sidebar.setPrefWidth(Math.max(MIN_SIDEBAR_WIDTH, Math.min(widest, event.getSceneX() - left)));
        });
        return handle;
    }

    private ListView<JavaRunner.Diagnostic> issueList() {
        ListView<JavaRunner.Diagnostic> list = new ListView<>(issues);
        list.setId("issues");
        Label placeholder = new Label("No issues");
        placeholder.getStyleClass().add("empty-state");
        list.setPlaceholder(placeholder);
        list.setCellFactory(view -> new ListCell<>() {
            @Override
            protected void updateItem(JavaRunner.Diagnostic issue, boolean empty) {
                super.updateItem(issue, empty);
                if (empty || issue == null) {
                    setGraphic(null);
                    return;
                }
                Label message = new Label(issue.message());
                message.getStyleClass().add("issue-message");
                message.setWrapText(true);
                Label where = new Label(issue.file().getFileName() + ":" + issue.line());
                where.getStyleClass().add("issue-location");
                HBox row = new HBox(8, issue.error() ? Icons.error() : Icons.warning(), new VBox(2, message, where));
                setGraphic(row);
            }
        });
        list.setOnMouseClicked(event -> openIssue(list.getSelectionModel().getSelectedItem()));
        list.setOnKeyPressed(event -> {
            if (event.getCode() == KeyCode.ENTER) {
                openIssue(list.getSelectionModel().getSelectedItem());
            }
        });
        return list;
    }

    // ---------- Editor pane ----------

    private Region editorPane() {
        consoleArea = consoleArea();
        editorSplit = new SplitPane(editors.node(), consoleArea);
        editorSplit.setOrientation(Orientation.VERTICAL);
        editorSplit.setDividerPositions(CONSOLE_DIVIDER);
        editorSplit.getStyleClass().add("editor-split");
        editorSplit.visibleProperty().bind(project.isNotNull());

        StackPane welcomeLayer = new StackPane(welcome.node());
        welcomeLayer.getStyleClass().add("welcome-layer");
        welcomeLayer.visibleProperty().bind(project.isNull());
        // A hidden welcome page (a long Recent list) must not set the window's minimum height: it pushed
        // the console footer below the bottom of a laptop-sized window.
        welcomeLayer.managedProperty().bind(welcomeLayer.visibleProperty());
        welcomeLayer.setMinHeight(0);

        StackPane pane = new StackPane(editorSplit, welcomeLayer);
        pane.getStyleClass().add("editor-pane");
        return pane;
    }

    /** The bottom panel: Console (build and program output) and Terminal tabs, each with its own buttons. */
    private Node consoleArea() {
        consoleDot.getStyleClass().add("console-dot");
        consoleTab.setGraphic(consoleDot);
        consoleTab.setId("console-tab");
        terminalTab.setGraphic(Icons.terminal());
        terminalTab.setId("terminal-tab");
        terminalTab.setTooltip(tip("Terminal (Ctrl+`)"));
        for (ToggleButton tab : List.of(consoleTab, terminalTab)) {
            tab.setToggleGroup(panelTabs);
            tab.getStyleClass().add("panel-tab");
        }
        panelTabs.selectToggle(consoleTab);
        // One tab is always selected; the terminal's shell starts the first time it is shown.
        panelTabs.selectedToggleProperty().addListener((obs, old, now) -> {
            if (now == null) {
                panelTabs.selectToggle(old);
            } else if (now == terminalTab) {
                terminal.show();
            }
        });

        Button rerun = toolButton(Icons.rerun(), "Rerun (F5)\nSaves, builds and runs the last program again", this::rerun);
        rerun.disableProperty().bind(cannotRun);
        Button clear = toolButton(Icons.trash(), "Clear Console\nEmpties the output; a running program keeps running", console::clear);
        HBox consoleActions = new HBox(2, rerun, clear);
        Button interrupt = toolButton(Icons.stop(), "Stop (Ctrl+C)\nEnds the command running in the terminal", terminal::interrupt);
        Button clearTerminal = toolButton(Icons.trash(), "Clear Terminal\nEmpties the screen; the shell keeps running", terminal::clear);
        Button newTerminal = toolButton(Icons.rerun(), "New Terminal\nCloses this shell and starts a fresh one in the project folder", terminal::restart);
        HBox terminalActions = new HBox(2, interrupt, clearTerminal, newTerminal);
        consoleActions.visibleProperty().bind(consoleTab.selectedProperty());
        terminalActions.visibleProperty().bind(terminalTab.selectedProperty());
        for (HBox actions : List.of(consoleActions, terminalActions)) {
            actions.managedProperty().bind(actions.visibleProperty());
            actions.setAlignment(Pos.CENTER_RIGHT);
        }
        Button hide = toolButton(Icons.windowClose(), "Hide Panel (Ctrl+J)\nCtrl+J or View > Toggle Console brings it back", this::toggleConsole);
        for (Button button : List.of(rerun, clear, interrupt, clearTerminal, newTerminal, hide)) {
            button.getStyleClass().add("plain");
        }
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox header = new HBox(4, consoleTab, terminalTab, spacer, consoleActions, terminalActions, hide);
        header.getStyleClass().add("console-header");
        header.setAlignment(Pos.CENTER_LEFT);

        Node consoleView = console.node();
        consoleView.visibleProperty().bind(consoleTab.selectedProperty());
        Node terminalView = terminal.node();
        terminalView.visibleProperty().bind(terminalTab.selectedProperty());
        StackPane body = new StackPane(consoleView, terminalView);
        VBox.setVgrow(body, Priority.ALWAYS);
        VBox area = new VBox(header, body);
        area.getStyleClass().add("console-area");
        return area;
    }

    // ---------- Status bar ----------

    private Node statusBar() {
        Button sidebarToggle = toolButton(Icons.sidebar(), "Toggle sidebar (Ctrl+B)", this::toggleSidebar);
        Button consoleToggle = toolButton(Icons.console(), "Toggle console (Ctrl+J)", this::toggleConsole);
        Button errors = issueBadge(Icons.error(), errorCount);
        Button warnings = issueBadge(Icons.warning(), warningCount);
        for (Button button : List.of(sidebarToggle, consoleToggle)) {
            button.getStyleClass().add("plain");
            button.disableProperty().bind(project.isNull());
        }
        errors.visibleProperty().bind(project.isNotNull());
        warnings.visibleProperty().bind(project.isNotNull());

        Label caret = new Label();
        caret.getStyleClass().add("status-mono");
        caret.textProperty().bind(editors.caretProperty());
        Label lineEnding = new Label();
        lineEnding.textProperty().bind(editors.lineEndingProperty());
        Button zoom = new Button();
        zoom.setId("editor-zoom");
        zoom.getStyleClass().addAll("issue-badge", "status-mono");
        zoom.setTooltip(tip("Editor zoom (click or Ctrl+0 to reset)"));
        zoom.textProperty().bind(Bindings.createStringBinding(
                () -> Math.round(editors.fontSizeProperty().get() / EditorTabs.DEFAULT_FONT_SIZE * 100) + "%",
                editors.fontSizeProperty()));
        zoom.visibleProperty().bind(Bindings.createBooleanBinding(
                () -> Math.abs(editors.fontSizeProperty().get() - EditorTabs.DEFAULT_FONT_SIZE) > 0.01,
                editors.fontSizeProperty()));
        zoom.managedProperty().bind(zoom.visibleProperty());
        zoom.setOnAction(event -> editors.resetZoom());
        HBox fileInfo = new HBox(18, caret, zoom, new Label("Spaces: 4"), new Label("UTF-8"), lineEnding, new Label("Java"));
        fileInfo.visibleProperty().bind(editors.noFileOpen().not());
        fileInfo.setAlignment(Pos.CENTER_RIGHT);
        Label jdk = new Label("JDK " + Runtime.version().feature());

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox bar = new HBox(4, sidebarToggle, consoleToggle, errors, warnings, spacer, fileInfo, jdk);
        HBox.setMargin(jdk, new Insets(0, 0, 0, 18));
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.getStyleClass().add("status-bar");
        return bar;
    }

    // ---------- Small builders ----------

    /** Icon and count; clicking shows the Issues navigator. */
    private Button issueBadge(Node icon, IntegerBinding count) {
        Button badge = new Button();
        badge.setGraphic(icon);
        badge.textProperty().bind(count.asString());
        badge.getStyleClass().add("issue-badge");
        badge.setOnAction(event -> showNavigator(issuesTab));
        return badge;
    }

    /**
     * A region picks on its bounds by default, and its bounds grow with the shadows of everything
     * inside it, so a container of shadowed controls would take clicks meant for its neighbours (the
     * bottom of the menu bar, the right edge of the file rows). With this it takes clicks only on its
     * own background; its children still get theirs.
     */
    private static <T extends Region> T ownShapeOnly(T region) {
        region.setPickOnBounds(false);
        return region;
    }

    /**
     * A floating panel with rounded corners and a soft shadow. The shadow is a separate cached layer,
     * so typing and scrolling in the content do not recompute it; the rim is drawn above the content.
     */
    private static StackPane card(Region content, String styleClass) {
        Region plate = new Region();
        plate.getStyleClass().add("card-plate");
        plate.setCache(true);
        // The shadow is decoration; it must not take clicks meant for the menus or the other card.
        plate.setMouseTransparent(true);
        Region rim = new Region();
        rim.getStyleClass().add("card-rim");
        rim.setMouseTransparent(true);
        Rectangle clip = new Rectangle();
        clip.widthProperty().bind(content.widthProperty());
        clip.heightProperty().bind(content.heightProperty());
        clip.setArcWidth(CARD_RADIUS * 2);
        clip.setArcHeight(CARD_RADIUS * 2);
        content.setClip(clip);
        StackPane card = ownShapeOnly(new StackPane(plate, content, rim));
        card.getStyleClass().addAll("card", styleClass);
        return card;
    }

    private static Button captionButton(Node icon, String tooltip, Runnable action) {
        Button button = new Button(null, icon);
        button.getStyleClass().add("caption-button");
        button.setTooltip(tip(tooltip));
        button.setFocusTraversable(false);
        button.setOnAction(event -> action.run());
        return button;
    }

    /** Icon-only buttons say what they do, so their tips come up sooner than JavaFX's default second. */
    static Tooltip tip(String text) {
        Tooltip tooltip = new Tooltip(text);
        tooltip.setShowDelay(Duration.millis(400));
        return tooltip;
    }

    private static HBox capsule(Button... buttons) {
        HBox capsule = ownShapeOnly(new HBox(2, buttons));
        capsule.getStyleClass().add("capsule");
        capsule.setMaxHeight(Region.USE_PREF_SIZE);
        capsule.setAlignment(Pos.CENTER);
        return capsule;
    }

    private static Button toolButton(Node icon, String tooltip, Runnable action) {
        Button button = new Button(null, icon);
        button.getStyleClass().add("tool-button");
        button.setTooltip(tip(tooltip));
        button.setOnAction(event -> action.run());
        return button;
    }

    private static MenuItem item(String text, String accelerator, Runnable action, BooleanBinding disabled) {
        MenuItem item = new MenuItem(text);
        if (accelerator != null) {
            item.setAccelerator(KeyCombination.keyCombination(accelerator));
        }
        if (disabled != null) {
            item.disableProperty().bind(disabled);
        }
        item.setOnAction(event -> action.run());
        return item;
    }

    private IntegerBinding countIssues(boolean errors) {
        return Bindings.createIntegerBinding(
                () -> (int) issues.stream().filter(issue -> issue.error() == errors).count(), issues);
    }

    // ---------- Panels ----------

    private void toggleSidebar() {
        sidebarShown.set(!sidebarShown.get());
    }

    private void toggleConsole() {
        if (editorSplit.getItems().contains(consoleArea)) {
            consoleDivider = editorSplit.getDividerPositions()[0];
            editorSplit.getItems().remove(consoleArea);
        } else {
            showPanel();
        }
    }

    /** Opens the bottom panel on the Console tab, as a build or run does. */
    private void showConsole() {
        showPanel();
        panelTabs.selectToggle(consoleTab);
    }

    private void showTerminal() {
        showPanel();
        panelTabs.selectToggle(terminalTab);
        terminal.show();
    }

    private void showPanel() {
        if (!editorSplit.getItems().contains(consoleArea)) {
            editorSplit.getItems().add(consoleArea);
            editorSplit.setDividerPositions(consoleDivider);
        }
    }

    private void showNavigator(ToggleButton tab) {
        sidebarShown.set(true);
        navigatorTabs.selectToggle(tab);
    }

    // ---------- Projects ----------

    private Optional<Path> initialFolder() {
        List<String> args = getParameters().getRaw();
        String candidate = args.isEmpty() ? prefs.get(LAST_FOLDER_KEY, null) : args.get(0);
        return candidate == null ? Optional.empty() : toFolder(candidate);
    }

    private void chooseFolder() {
        DirectoryChooser chooser = new DirectoryChooser();
        chooser.setTitle("Open Java Project Folder");
        Path parent = project.get() == null ? null : project.get().getParent();
        if (parent != null && Files.isDirectory(parent)) {
            chooser.setInitialDirectory(parent.toFile());
        }
        File chosen = chooser.showDialog(stage);
        if (chosen != null) {
            openProject(chosen.toPath());
        }
    }

    private void openProject(Path folder) {
        if (running.get()) {
            setStatus("Stop the running program before opening another folder.", null);
            return;
        }
        if (!Files.isDirectory(folder)) {
            setStatus("Folder not found: " + folder, "error");
            welcome.showRecent(recentFolders());
            return;
        }
        if (!editors.closeAll()) {
            return;
        }
        Path normalized = folder.toAbsolutePath().normalize();
        project.set(normalized);
        editors.setProjectRoot(normalized);
        tree.show(normalized);
        git.show(normalized);
        terminal.setFolder(normalized);
        navigatorTabs.selectToggle(filesTab);
        issues.clear();
        console.clear();
        lastMainClass = null;
        setConsoleDot(null);
        prefs.put(LAST_FOLDER_KEY, normalized.toString());
        rememberRecent(normalized);
        updateTitle();
        setStatus("Ready", null);
    }

    private void closeProject() {
        if (running.get()) {
            setStatus("Stop the running program before closing the folder.", null);
            return;
        }
        if (!editors.closeAll()) {
            return;
        }
        project.set(null);
        tree.hide();
        git.show(null);
        issues.clear();
        console.clear();
        lastMainClass = null;
        setConsoleDot(null);
        prefs.remove(LAST_FOLDER_KEY);
        welcome.showRecent(recentFolders());
        updateTitle();
        setStatus("Ready", null);
    }

    private List<Path> recentFolders() {
        return prefs.get(RECENT_FOLDERS_KEY, "").lines()
                .map(this::toFolder)
                .flatMap(Optional::stream)
                .distinct()
                .limit(MAX_RECENT)
                .toList();
    }

    private void rememberRecent(Path folder) {
        List<Path> recent = new ArrayList<>(recentFolders());
        recent.remove(folder);
        recent.add(0, folder);
        List<String> kept = new ArrayList<>();
        int length = 0;
        for (Path path : recent.subList(0, Math.min(MAX_RECENT, recent.size()))) {
            length += path.toString().length() + 1;
            if (length > Preferences.MAX_VALUE_LENGTH) {
                break;
            }
            kept.add(path.toString());
        }
        prefs.put(RECENT_FOLDERS_KEY, String.join("\n", kept));
        welcome.showRecent(recentFolders());
    }

    private Optional<Path> toFolder(String text) {
        try {
            Path folder = Path.of(text.strip()).toAbsolutePath().normalize();
            return Files.isDirectory(folder) ? Optional.of(folder) : Optional.empty();
        } catch (InvalidPathException e) {
            return Optional.empty();
        }
    }

    /** Window title (taskbar) and the run target in the activity view. */
    private void updateTitle() {
        Path folder = project.get();
        boolean hasTarget = folder != null && lastMainClass != null;
        schemeTarget.setText(hasTarget ? lastMainClass : null);
        schemeTarget.setGraphic(hasTarget ? Icons.javaFile() : null);
        schemeTarget.setVisible(hasTarget);
        schemeSeparator.setVisible(hasTarget);
        if (folder == null) {
            stage.setTitle("Liquid-J");
            schemeJdk.setText("No project");
            return;
        }
        stage.setTitle(displayName(folder) + " - Liquid-J");
        schemeJdk.setText("Java " + Runtime.version().feature());
    }

    /** The folder's name, or the whole path for a drive root, which has no name. */
    private static String displayName(Path folder) {
        Path name = folder.getFileName();
        return name == null ? folder.toString() : name.toString();
    }

    // ---------- Build and run ----------

    private void openIssue(JavaRunner.Diagnostic issue) {
        if (issue != null) {
            editors.goTo(issue.file(), issue.line());
        }
    }

    private void run() {
        if (cannotRun.get()) {
            return;
        }
        if (!editors.saveAll()) {
            setStatus("Run cancelled: a file could not be saved.", "error");
            return;
        }
        // Run the open file when it has a main method, like most IDEs do.
        Optional<String> fromActiveFile = editors.activeFile().flatMap(JavaRunner::mainClassOf);
        if (fromActiveFile.isPresent()) {
            startBuild(fromActiveFile.get(), true);
            return;
        }
        List<String> mains = JavaRunner.mainClasses(project.get());
        if (mains.size() <= 1) {
            // With no main method we still compile, so the student sees their errors.
            startBuild(mains.isEmpty() ? null : mains.get(0), true);
            return;
        }
        String preselected = mains.contains(lastMainClass) ? lastMainClass : mains.get(0);
        ChoiceDialog<String> dialog = theme.style(new ChoiceDialog<>(preselected, mains));
        dialog.initOwner(stage);
        dialog.setTitle("Run");
        dialog.setHeaderText("Several classes have a main method. Which one should run?");
        dialog.showAndWait().ifPresent(mainClass -> startBuild(mainClass, true));
    }

    private void rerun() {
        if (lastMainClass == null) {
            run();
        } else {
            startBuild(lastMainClass, true);
        }
    }

    /** Saves, compiles and, when mainClass is not null, runs it. runWanted marks a Run with no main class. */
    private void startBuild(String mainClass, boolean runWanted) {
        if (cannotRun.get()) {
            return;
        }
        if (!editors.saveAll()) {
            setStatus("Build cancelled: a file could not be saved.", "error");
            return;
        }
        runRequested = runWanted;
        if (mainClass != null) {
            lastMainClass = mainClass;
        }
        console.clear();
        issues.clear();
        showConsole();
        running.set(true);
        setConsoleDot("running");
        // The input line opens when the program starts (RUN_INFO below), not during the compile.
        console.setInputEnabled(false);
        updateTitle();
        setStatus(mainClass == null ? "Building..." : "Running " + mainClass + "...", null);

        runner.start(project.get(), mainClass, new JavaRunner.Listener() {
            @Override
            public void output(JavaRunner.Channel channel, String text) {
                if (channel == JavaRunner.Channel.RUN_INFO) {
                    // The program is starting: open the input line and put the caret there, as IDEs do on Run.
                    Platform.runLater(() -> {
                        console.setInputEnabled(true);
                        console.focusInput();
                    });
                }
                console.append(text, switch (channel) {
                    case BUILD_INFO -> ConsolePane.Kind.BUILD_INFO;
                    case COMPILER -> ConsolePane.Kind.COMPILER;
                    case RUN_INFO -> ConsolePane.Kind.RUN_INFO;
                    case OUT -> ConsolePane.Kind.OUT;
                    case ERR -> ConsolePane.Kind.ERR;
                });
            }

            @Override
            public void finished(JavaRunner.Result result) {
                Platform.runLater(() -> showResult(result));
            }
        });
    }

    private void showResult(JavaRunner.Result result) {
        running.set(false);
        console.setInputEnabled(false);
        issues.setAll(result.diagnostics());
        String buildTime = String.format("%.1f s", result.compileMillis() / 1000.0);
        switch (result.status()) {
            case COMPILED -> {
                String note = runRequested ? " No class has a main method, so nothing was run." : "";
                console.append("\nBuild succeeded in " + buildTime + "." + note + "\n",
                        ConsolePane.Kind.BUILD_INFO);
                setStatus("Build Succeeded", "ok");
                showFinishTime();
                console.setSummary("Build " + buildTime);
            }
            case RAN -> {
                console.append("\nProcess finished with exit code " + result.exitCode() + ".\n",
                        ConsolePane.Kind.RUN_INFO);
                boolean clean = result.exitCode() == 0;
                setStatus(clean ? "Build Succeeded" : "Exited with code " + result.exitCode(), clean ? "ok" : "error");
                showFinishTime();
                console.setSummary("Build " + buildTime + "  ·  Exit " + result.exitCode());
            }
            case COMPILE_FAILED -> {
                long errors = result.diagnostics().stream().filter(JavaRunner.Diagnostic::error).count();
                setStatus("Build Failed", "error");
                showFinishTime();
                console.setSummary("Build failed  ·  " + JavaRunner.plural(errors, "error"));
                if (!issues.isEmpty()) {
                    showNavigator(issuesTab);
                }
                // Straight to the first error, so the student sees what to fix without hunting for it.
                result.diagnostics().stream().filter(JavaRunner.Diagnostic::error).findFirst()
                        .ifPresent(first -> editors.showProblem(first.file(), first.line(), first.column()));
            }
            case STOPPED -> {
                console.append("\nStopped.\n", ConsolePane.Kind.NOTE);
                setStatus("Stopped", null);
            }
            case FAILED_TO_START -> {
                console.append(result.message() + "\n", ConsolePane.Kind.FAILURE);
                setStatus(result.message(), "error");
            }
        }
        setConsoleDot(switch (result.status()) {
            case COMPILED -> "ok";
            case RAN -> result.exitCode() == 0 ? "ok" : "error";
            case COMPILE_FAILED, FAILED_TO_START -> "error";
            case STOPPED -> null;
        });
        runRequested = false;
        // A build writes out/, which Git leaves out, but a run may have written other files.
        git.refresh();
    }

    /** state is "running", "ok", "error" or null for idle. */
    private void setConsoleDot(String state) {
        consoleDot.getStyleClass().removeAll("running", "ok", "error");
        if (state != null) {
            consoleDot.getStyleClass().add(state);
        }
    }

    /** kind is "ok", "error" or null for neutral; it picks the icon and a style class on the status text. */
    private void setStatus(String text, String kind) {
        status.setText(text);
        statusTime.setText("");
        status.getStyleClass().removeAll("ok", "error");
        statusIcon.getChildren().clear();
        if (kind != null) {
            status.getStyleClass().add(kind);
            statusIcon.getChildren().add(kind.equals("ok") ? Icons.success() : Icons.error());
        }
    }

    /** The time the build ended, after the status, as Xcode shows it. Uses the system's time format. */
    private void showFinishTime() {
        statusTime.setText("· Today at " + LocalTime.now().format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)));
    }

    /** Formats the active editor (or selection) and reports the outcome in the Activity pill. */
    private void reformatActive() {
        int changed = editors.reformat();
        if (changed < 0) {
            return;
        }
        String file = editors.activeFile().map(p -> p.getFileName().toString()).orElse("file");
        if (changed == 0) {
            setStatus("Already formatted", "ok");
        } else {
            setStatus("Formatted " + file, "ok");
        }
    }

    // ---------- Dialogs ----------

    /** Ctrl+N and the + buttons: a new file in the source root (src/ when the project has one). */
    private void newJavaFile() {
        Path folder = project.get();
        if (folder != null) {
            fileActions.newJavaFile(JavaRunner.sourceRoot(folder));
        }
    }

    private void showAbout() {
        Alert about = theme.style(new Alert(Alert.AlertType.INFORMATION,
                "A small Java IDE for CSE 342 (Advanced Programming Lab).\n\n"
                        + "Java " + Runtime.version() + "\nJavaFX " + System.getProperty("javafx.version")
                        + "\n\nFonts: Geist and Geist Mono, SIL Open Font License 1.1."));
        about.initOwner(stage);
        about.setTitle("About Liquid-J");
        about.setHeaderText("Liquid-J " + VERSION);
        about.showAndWait();
    }

    private void exit() {
        if (editors.closeAll()) {
            runner.stop();
            terminal.dispose();
            stage.close();
        }
    }

    public static void main(String[] args) {
        launch(args);
    }
}

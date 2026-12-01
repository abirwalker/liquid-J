package com.liquidj;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.ObjectProperty;
import javafx.beans.property.ReadOnlyBooleanProperty;
import javafx.beans.property.ReadOnlyBooleanWrapper;
import javafx.beans.property.ReadOnlyIntegerProperty;
import javafx.beans.property.ReadOnlyIntegerWrapper;
import javafx.beans.property.ReadOnlyStringProperty;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Orientation;
import javafx.geometry.Pos;
import javafx.geometry.Side;
import javafx.scene.Node;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckMenuItem;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.MenuItem;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.SeparatorMenuItem;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;

/**
 * The Source Control navigator for the project folder. Changes: staged and unstaged files, stage and
 * unstage, discard, and the commit box. History: recent commits; a commit lists its files, and a file
 * opens as a comparison in the editor area.
 * Git runs on one background thread, so commands never overlap and the JavaFX thread never waits;
 * each request is numbered and only the newest answer is shown.
 * Push and pull are left out: they need credentials, which the IDE does not handle.
 */
final class GitPane {

    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT);
    // A long commit message scrolls past this height, so the file list keeps its room.
    private static final double DETAIL_BODY_MAX = 120;

    /** A row of the change list: a section title (Staged or Changes) or a file. */
    private sealed interface Row permits Group, Entry {}

    private record Group(boolean staged, int count) implements Row {}

    private record Entry(Git.Change change) implements Row {}

    private final Stage owner;
    private final Theme theme;
    private final EditorTabs editors;
    private final Consumer<Path> deleteFile;
    private final Runnable filesChanged;
    private final Consumer<String> status;

    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "liquidj-git");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicLong generation = new AtomicLong();
    private final AtomicLong detailRequest = new AtomicLong();
    private final AtomicLong compareRequest = new AtomicLong();
    private final AtomicLong branchRequest = new AtomicLong();
    private final ReadOnlyIntegerWrapper changeCount = new ReadOnlyIntegerWrapper(0);
    private final ReadOnlyStringWrapper branchName = new ReadOnlyStringWrapper("");
    private final ReadOnlyBooleanWrapper repositoryOpen = new ReadOnlyBooleanWrapper(false);
    // A command that changes the repository is running; refreshes still queue behind it on the worker.
    private final BooleanProperty busy = new SimpleBooleanProperty(false);
    private final BooleanProperty nothingStaged = new SimpleBooleanProperty(true);
    private final ObservableList<Row> rows = FXCollections.observableArrayList();
    private List<Git.Change> staged = List.of();
    private final ObservableList<Git.Commit> commits = FXCollections.observableArrayList();
    private final BooleanProperty moreCommits = new SimpleBooleanProperty(false);
    private final ObservableList<Git.CommitFile> commitFiles = FXCollections.observableArrayList();
    // The commit whose files are listed; null shows the history list.
    private final ObjectProperty<Git.Commit> openCommit = new SimpleObjectProperty<>();

    private final Label branchText = new Label();
    private final Button branchButton = new Button();
    private final Label sync = new Label();
    private final ToggleButton changesTab = new ToggleButton("Changes");
    private final ToggleButton historyTab = new ToggleButton("History");
    private final ListView<Row> changeList = new ListView<>(rows);
    private final TextArea message = new TextArea();
    private final Button commit = new Button();
    private final ListView<Git.Commit> historyList = new ListView<>(commits);
    private final Button loadMore = new Button("Load More Commits");
    private final Label detailSubject = new Label();
    private final Label detailBody = new Label();
    private final Label detailMeta = new Label();
    private final Label filesPlaceholder = new Label();
    private final ListView<Git.CommitFile> fileList = new ListView<>(commitFiles);
    private final VBox repositoryView;
    private final Label stateTitle = new Label();
    private final Label stateHint = new Label();
    private final Button stateAction = new Button();
    private final VBox stateView;
    private final StackPane root;
    private ContextMenu menu;

    private Path project;
    // Whether anything has been shown for this project yet; until then a refresh shows the loading state.
    private boolean hasResult;
    // How many commits History asks for; Load More raises it.
    private int historyWanted = Git.HISTORY_PAGE;

    /** deleteFile deletes a file with the IDE's own confirmation; filesChanged refreshes Files after a discard. */
    GitPane(Stage owner, Theme theme, EditorTabs editors, Consumer<Path> deleteFile, Runnable filesChanged,
            Consumer<String> status) {
        this.owner = owner;
        this.theme = theme;
        this.editors = editors;
        this.deleteFile = deleteFile;
        this.filesChanged = filesChanged;
        this.status = status;
        repositoryView = repositoryView();
        stateView = stateView();
        root = new StackPane(repositoryView, stateView);
        root.getStyleClass().add("git-pane");
        root.setId("source-control");
        showState("No folder open", null, null, null);
    }

    Node node() {
        return root;
    }

    /** Number of changed files in the project folder, for the navigator badge. 0 when there is no repository. */
    ReadOnlyIntegerProperty changeCount() {
        return changeCount.getReadOnlyProperty();
    }

    /** Current branch name (or "Detached at <id>"), empty when no Git repository is open. */
    ReadOnlyStringProperty branchNameProperty() {
        return branchName.getReadOnlyProperty();
    }

    /** True while the open project folder is inside a Git repository. */
    ReadOnlyBooleanProperty repositoryOpenProperty() {
        return repositoryOpen.getReadOnlyProperty();
    }

    /** Opens a dropdown under anchor listing local branches plus New Branch. */
    void openBranchMenu(Node anchor, Runnable openSourceControl) {
        Path folder = project;
        if (folder == null || busy.get() || !repositoryOpen.get()) {
            return;
        }
        long current = branchRequest.incrementAndGet();
        worker.execute(() -> {
            List<Git.Branch> listed = null;
            String problem = null;
            try {
                listed = Git.branches(folder);
            } catch (Git.GitException e) {
                problem = e.getMessage();
            }
            List<Git.Branch> branches = listed;
            String failure = problem;
            Platform.runLater(() -> {
                if (branchRequest.get() != current || !folder.equals(project) || anchor.getScene() == null) {
                    return;
                }
                if (failure != null) {
                    showError("Could not list branches", failure);
                    return;
                }
                showBranchMenu(anchor, branches, openSourceControl);
            });
        });
    }

    /** Shows the repository that holds this folder; null when no project is open. */
    void show(Path folder) {
        Path normalized = folder == null ? null : folder.toAbsolutePath().normalize();
        if (!Objects.equals(normalized, project)) {
            project = normalized;
            hasResult = false;
            message.clear();
            historyWanted = Git.HISTORY_PAGE;
            clearRepository();
        }
        refresh();
    }

    /** Reads git status again. Safe to call often: a refresh still waiting to run is skipped for the newer one. */
    void refresh() {
        long current = generation.incrementAndGet();
        Path folder = project;
        if (folder == null) {
            showState("No folder open", null, null, null);
            return;
        }
        if (!hasResult) {
            showState("Reading Git status...", null, null, null);
        }
        int historyLength = historyWanted;
        worker.execute(() -> {
            if (generation.get() != current) {
                return;
            }
            Git.Reading reading = Git.read(folder, historyLength);
            Platform.runLater(() -> {
                if (generation.get() == current) {
                    apply(reading);
                }
            });
        });
    }

    // ---------- Layout ----------

    private VBox repositoryView() {
        branchText.getStyleClass().add("git-branch");
        branchText.setMinWidth(0);
        HBox branchGraphic = new HBox(6, Icons.branch(), branchText, Icons.chevronDown());
        branchGraphic.setAlignment(Pos.CENTER_LEFT);
        branchButton.setId("git-branch-button");
        branchButton.setGraphic(branchGraphic);
        branchButton.getStyleClass().add("git-branch-button");
        branchButton.setMinWidth(0);
        branchButton.disableProperty().bind(busy);
        branchButton.setOnAction(event -> openBranchMenu(branchButton, null));
        sync.getStyleClass().add("git-sync");
        // In a narrow sidebar the branch name shortens, not the counts.
        sync.setMinWidth(Region.USE_PREF_SIZE);
        sync.managedProperty().bind(sync.visibleProperty());
        Button reload = new Button(null, Icons.rerun());
        reload.getStyleClass().addAll("tool-button", "plain");
        reload.setTooltip(new Tooltip("Refresh"));
        reload.setOnAction(event -> refresh());
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox header = new HBox(6, branchButton, spacer, sync, reload);
        header.getStyleClass().add("git-header");
        header.setAlignment(Pos.CENTER_LEFT);

        ToggleGroup pages = new ToggleGroup();
        for (ToggleButton tab : List.of(changesTab, historyTab)) {
            tab.setToggleGroup(pages);
            tab.getStyleClass().add("segment");
            tab.setMaxWidth(Double.MAX_VALUE);
            HBox.setHgrow(tab, Priority.ALWAYS);
        }
        changesTab.setId("git-changes-tab");
        historyTab.setId("git-history-tab");
        pages.selectToggle(changesTab);
        pages.selectedToggleProperty().addListener((obs, old, now) -> {
            if (now == null) {
                pages.selectToggle(old);
            }
        });
        HBox switcher = new HBox(changesTab, historyTab);
        switcher.getStyleClass().add("segmented");
        HBox.setHgrow(switcher, Priority.ALWAYS);
        HBox switchRow = new HBox(switcher);
        switchRow.getStyleClass().add("git-switch-row");

        Node changesPage = changesPage();
        changesPage.visibleProperty().bind(changesTab.selectedProperty());
        Node historyPage = historyPage();
        historyPage.visibleProperty().bind(historyTab.selectedProperty().and(openCommit.isNull()));
        Node detailPage = detailPage();
        detailPage.visibleProperty().bind(historyTab.selectedProperty().and(openCommit.isNotNull()));
        StackPane content = new StackPane(changesPage, historyPage, detailPage);
        VBox.setVgrow(content, Priority.ALWAYS);

        VBox view = new VBox(header, switchRow, content);
        view.getStyleClass().add("git-repository");
        return view;
    }

    private Node changesPage() {
        changeList.setId("git-changes");
        Label placeholder = new Label("No changes");
        placeholder.getStyleClass().add("empty-state");
        changeList.setPlaceholder(placeholder);
        changeList.setCellFactory(view -> new ChangeCell());
        changeList.setOnKeyPressed(event -> {
            if (!(changeList.getSelectionModel().getSelectedItem() instanceof Entry entry)) {
                return;
            }
            if (event.getCode() == KeyCode.ENTER) {
                compare(entry.change());
                event.consume();
            } else if (event.getCode() == KeyCode.SPACE) {
                toggleStaged(entry.change());
                event.consume();
            }
        });
        // Right-click selects the row first (ChangeCell), and the menu key uses the selection.
        changeList.setOnContextMenuRequested(event -> {
            if (changeList.getSelectionModel().getSelectedItem() instanceof Entry entry) {
                showMenu(menuFor(entry.change()), event.getScreenX(), event.getScreenY());
            }
            event.consume();
        });
        VBox.setVgrow(changeList, Priority.ALWAYS);

        message.setId("commit-message");
        message.setPromptText("Commit message");
        message.setWrapText(true);
        message.setPrefRowCount(3);
        // The change list grows to fill the sidebar; without this it squeezes the box to one line.
        message.setMinHeight(Region.USE_PREF_SIZE);
        message.getStyleClass().add("git-message");
        message.addEventFilter(KeyEvent.KEY_PRESSED, event -> {
            if (event.getCode() == KeyCode.ENTER && event.isShortcutDown()) {
                event.consume();
                commit();
            }
        });
        commit.setId("commit-button");
        commit.getStyleClass().add("git-action");
        commit.setOnAction(event -> commit());
        commit.disableProperty().bind(Bindings.createBooleanBinding(
                () -> busy.get() || rows.isEmpty() || message.getText().isBlank(),
                busy, rows, message.textProperty()));
        // With nothing staged, Commit stages everything first, and says so.
        commit.textProperty().bind(Bindings.when(busy).then("Committing...")
                .otherwise(Bindings.when(nothingStaged).then("Commit All").otherwise("Commit")));
        Tooltip commitTip = new Tooltip();
        commitTip.textProperty().bind(Bindings.when(nothingStaged)
                .then("Nothing is staged, so every change is staged and committed (Ctrl+Enter)")
                .otherwise("Commit the staged changes (Ctrl+Enter)"));
        commit.setTooltip(commitTip);
        HBox commitRow = new HBox(commit);
        commitRow.setAlignment(Pos.CENTER_RIGHT);
        VBox commitBox = new VBox(8, message, commitRow);
        commitBox.getStyleClass().add("git-commit-box");
        return new VBox(changeList, commitBox);
    }

    private Node historyPage() {
        historyList.setId("git-history");
        Label placeholder = new Label("No commits yet");
        placeholder.getStyleClass().add("empty-state");
        historyList.setPlaceholder(placeholder);
        historyList.setCellFactory(view -> new ListCell<>() {
            {
                setPrefWidth(0);
                setOnMouseClicked(event -> {
                    if (event.getButton() == MouseButton.PRIMARY && !isEmpty()) {
                        openCommit(getItem());
                    }
                });
            }

            @Override
            protected void updateItem(Git.Commit entry, boolean empty) {
                super.updateItem(entry, empty);
                if (empty || entry == null) {
                    setGraphic(null);
                    setTooltip(null);
                    return;
                }
                setGraphic(commitRow(entry));
                setTooltip(new Tooltip(entry.subject() + "\n" + entry.author() + ", " + date(entry)));
            }
        });
        historyList.setOnKeyPressed(event -> {
            Git.Commit selected = historyList.getSelectionModel().getSelectedItem();
            if (event.getCode() == KeyCode.ENTER && selected != null) {
                openCommit(selected);
                event.consume();
            }
        });
        VBox.setVgrow(historyList, Priority.ALWAYS);
        loadMore.setId("git-load-more");
        loadMore.getStyleClass().add("git-link");
        loadMore.setOnAction(event -> {
            historyWanted = commits.size() + Git.HISTORY_PAGE;
            loadMore.setDisable(true);
            refresh();
        });
        HBox more = new HBox(loadMore);
        more.getStyleClass().add("git-load-more-row");
        more.visibleProperty().bind(moreCommits);
        more.managedProperty().bind(moreCommits);
        return new VBox(historyList, more);
    }

    private Node detailPage() {
        Button back = new Button("History", Icons.back());
        back.setId("git-back");
        back.getStyleClass().add("git-link");
        back.setTooltip(new Tooltip("Back to the list of commits (Esc)"));
        back.setOnAction(event -> closeCommit());
        // Subject, id, author and date always show in full, wrapped to the sidebar's width.
        detailSubject.getStyleClass().add("git-detail-subject");
        detailSubject.setWrapText(true);
        detailSubject.setMinHeight(Region.USE_PREF_SIZE);
        detailMeta.getStyleClass().add("git-detail-meta");
        detailMeta.setWrapText(true);
        detailMeta.setMinHeight(Region.USE_PREF_SIZE);
        VBox about = new VBox(4, detailSubject, detailMeta);
        about.getStyleClass().add("git-detail");

        // Only the message body scrolls when it is long. A plain ScrollPane asks for its content's
        // unwrapped height, which cut off wrapped lines; this one asks for the wrapped height.
        detailBody.getStyleClass().add("git-detail-body");
        detailBody.setWrapText(true);
        ScrollPane bodyScroll = new ScrollPane(detailBody) {
            @Override
            public Orientation getContentBias() {
                return Orientation.HORIZONTAL;
            }

            @Override
            protected double computePrefHeight(double width) {
                double inside = width < 0 ? -1 : Math.max(0, width - snappedLeftInset() - snappedRightInset());
                return snappedTopInset() + detailBody.prefHeight(inside) + snappedBottomInset();
            }
        };
        bodyScroll.getStyleClass().add("git-detail-scroll");
        bodyScroll.setFitToWidth(true);
        bodyScroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        bodyScroll.setMaxHeight(DETAIL_BODY_MAX);
        bodyScroll.setMinHeight(0);
        bodyScroll.visibleProperty().bind(detailBody.textProperty().isEmpty().not());
        bodyScroll.managedProperty().bind(bodyScroll.visibleProperty());

        HBox filesTitle = new HBox(section("Files Changed"));
        filesTitle.getStyleClass().add("git-section");
        fileList.setId("git-commit-files");
        filesPlaceholder.getStyleClass().add("empty-state");
        filesPlaceholder.setWrapText(true);
        fileList.setPlaceholder(filesPlaceholder);
        fileList.setCellFactory(view -> new ListCell<>() {
            {
                setPrefWidth(0);
                setOnMouseClicked(event -> {
                    if (event.getButton() == MouseButton.PRIMARY && !isEmpty()) {
                        compare(openCommit.get(), getItem());
                    }
                });
            }

            @Override
            protected void updateItem(Git.CommitFile file, boolean empty) {
                super.updateItem(file, empty);
                if (empty || file == null) {
                    setGraphic(null);
                    setTooltip(null);
                    return;
                }
                setGraphic(fileRow(file.path(), file.kind()));
                setTooltip(new Tooltip(file.path() + "\n" + switch (file.kind()) {
                    case ADDED -> "Added in this commit";
                    case DELETED -> "Deleted in this commit";
                    case RENAMED -> "Renamed from " + file.oldPath();
                    default -> "Changed in this commit";
                }));
            }
        });
        fileList.setOnKeyPressed(event -> {
            Git.CommitFile selected = fileList.getSelectionModel().getSelectedItem();
            if (event.getCode() == KeyCode.ENTER && selected != null) {
                compare(openCommit.get(), selected);
                event.consume();
            }
        });
        VBox.setVgrow(fileList, Priority.ALWAYS);
        // A list asks for 400 px; with that the page shrinks the message above it. It takes what is left.
        fileList.setPrefHeight(0);

        HBox backRow = new HBox(back);
        backRow.getStyleClass().add("git-back-row");
        VBox page = new VBox(backRow, about, bodyScroll, filesTitle, fileList);
        page.getStyleClass().add("git-detail-page");
        // A filter: the file list would take Esc for itself.
        page.addEventFilter(KeyEvent.KEY_PRESSED, event -> {
            if (event.getCode() == KeyCode.ESCAPE) {
                closeCommit();
                event.consume();
            }
        });
        return page;
    }

    /** A Changes or Staged row: right-click selects it so the menu acts on the row clicked. */
    private final class ChangeCell extends ListCell<Row> {
        ChangeCell() {
            setPrefWidth(0);
            addEventFilter(MouseEvent.MOUSE_PRESSED, event -> {
                if (event.getButton() == MouseButton.SECONDARY && !isEmpty()) {
                    getListView().getSelectionModel().select(getIndex());
                }
            });
            setOnMouseClicked(event -> {
                if (event.getButton() != MouseButton.PRIMARY || !(getItem() instanceof Entry entry)) {
                    return;
                }
                if (event.getClickCount() == 2) {
                    openFile(entry.change());
                } else {
                    compare(entry.change());
                }
            });
        }

        @Override
        protected void updateItem(Row row, boolean empty) {
            super.updateItem(row, empty);
            getStyleClass().remove("git-group-cell");
            if (empty || row == null) {
                setGraphic(null);
                setTooltip(null);
                return;
            }
            switch (row) {
                case Group group -> {
                    getStyleClass().add("git-group-cell");
                    setGraphic(groupRow(group));
                    setTooltip(null);
                }
                case Entry entry -> {
                    setGraphic(changeRow(entry.change(), this));
                    setTooltip(new Tooltip(describe(entry.change())));
                }
            }
        }
    }

    /** "Staged 2   Unstage All" or "Changes 3   Stage All". */
    private Node groupRow(Group group) {
        Label count = new Label(String.valueOf(group.count()));
        count.getStyleClass().add("git-count");
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        Button all = new Button(group.staged() ? "Unstage All" : "Stage All");
        all.getStyleClass().add("git-link");
        all.setFocusTraversable(false);
        all.disableProperty().bind(busy);
        all.setOnAction(event -> {
            if (group.staged()) {
                unstageAll();
            } else {
                stageAll();
            }
        });
        HBox row = new HBox(6, section(group.staged() ? "Staged" : "Changes"), count, spacer, all);
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }

    /** The file row plus a Stage (+) or Unstage (-) button that shows on hover and on the selected row. */
    private Node changeRow(Git.Change change, ListCell<Row> cell) {
        HBox row = fileRow(change.path(), change.kind());
        if (change.kind() == Git.Kind.CONFLICT && !change.staged()) {
            // Staging marks a conflict resolved, which is a decision for the menu, not a stray click.
            return row;
        }
        Button action = new Button(null, change.staged() ? Icons.minus() : Icons.plus());
        action.getStyleClass().add("git-row-action");
        action.setTooltip(new Tooltip(change.staged() ? "Unstage" : "Stage"));
        action.setFocusTraversable(false);
        action.visibleProperty().bind(cell.hoverProperty().or(cell.selectedProperty()));
        action.disableProperty().bind(busy);
        action.setOnAction(event -> toggleStaged(change));
        // The click is the button's, not the row's: it must not open a comparison as well.
        action.addEventHandler(MouseEvent.MOUSE_CLICKED, MouseEvent::consume);
        row.getChildren().add(action);
        return row;
    }

    /** Icon, file name over its folder, and the status letter on the right. */
    private HBox fileRow(String path, Git.Kind kind) {
        int slash = path.lastIndexOf('/');
        Label name = new Label(path.substring(slash + 1));
        name.getStyleClass().add("git-file-name");
        VBox text = new VBox(1, name);
        text.setAlignment(Pos.CENTER_LEFT);
        if (slash > 0) {
            Label folder = new Label(path.substring(0, slash));
            folder.getStyleClass().add("git-file-folder");
            text.getChildren().add(folder);
        }
        text.setMinWidth(0);
        HBox.setHgrow(text, Priority.ALWAYS);
        Label letter = new Label(kind.letter);
        letter.getStyleClass().addAll("git-status", kind.name().toLowerCase());
        letter.setMinWidth(Region.USE_PREF_SIZE);
        HBox row = new HBox(8, text, letter);
        Path file = resolve(path);
        if (file != null) {
            row.getChildren().add(0, Icons.forFile(file));
        }
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }

    private Node commitRow(Git.Commit entry) {
        Label subject = new Label(entry.subject());
        subject.getStyleClass().add("git-commit-subject");
        subject.setMinWidth(0);
        // Author and "id  age" get their own lines: together they don't fit a narrow sidebar.
        Label author = new Label(entry.author());
        author.getStyleClass().add("git-commit-meta");
        author.setMinWidth(0);
        Label id = new Label(entry.shortId());
        id.getStyleClass().add("git-commit-id");
        id.setMinWidth(Region.USE_PREF_SIZE);
        Label age = new Label(entry.age());
        age.getStyleClass().add("git-commit-meta");
        age.setMinWidth(0);
        HBox meta = new HBox(8, id, age);
        meta.setAlignment(Pos.BASELINE_LEFT);
        VBox row = new VBox(2, subject, author, meta);
        row.setMinWidth(0);
        return row;
    }

    private VBox stateView() {
        stateTitle.getStyleClass().add("empty-title");
        stateTitle.setWrapText(true);
        stateHint.getStyleClass().add("empty-state");
        stateHint.setWrapText(true);
        stateHint.managedProperty().bind(stateHint.visibleProperty());
        stateAction.getStyleClass().add("git-action");
        stateAction.managedProperty().bind(stateAction.visibleProperty());
        stateAction.disableProperty().bind(busy);
        VBox view = new VBox(8, stateTitle, stateHint, stateAction);
        view.getStyleClass().add("git-state");
        view.setAlignment(Pos.TOP_LEFT);
        return view;
    }

    private static Label section(String text) {
        Label label = new Label(text);
        label.getStyleClass().add("git-section-title");
        return label;
    }

    // ---------- States ----------

    private void apply(Git.Reading reading) {
        hasResult = true;
        switch (reading) {
            case Git.Repository repository -> showRepository(repository);
            case Git.NotInstalled missing -> {
                clearRepository();
                showState("Git is not installed", "Install Git from git-scm.com, then restart Liquid-J.", null, null);
            }
            case Git.NotARepository none -> {
                clearRepository();
                showState("No Git repository", "This folder is not under version control.",
                        "Initialize Repository", this::confirmInit);
            }
            case Git.Failed failed -> {
                clearRepository();
                showState("Git could not read this folder", failed.message(), "Try Again", this::refresh);
            }
        }
    }

    private void showRepository(Git.Repository repository) {
        repositoryOpen.set(true);
        if (repository.branch() != null) {
            branchName.set(repository.branch());
            branchText.setText(repository.branch());
            branchButton.setTooltip(new Tooltip(repository.upstream() == null
                    ? "Branch " + repository.branch() + " (click to switch or create)"
                    : "Branch " + repository.branch() + ", tracking " + repository.upstream()
                            + " (click to switch or create)"));
        } else {
            String detached = "Detached at " + repository.detachedAt();
            branchName.set(detached);
            branchText.setText(detached);
            branchButton.setTooltip(new Tooltip("HEAD is not on a branch (click to switch or create)"));
        }
        sync.setText(syncText(repository.ahead(), repository.behind()));
        sync.setVisible(!sync.getText().isEmpty());

        staged = repository.changes().stream().filter(Git.Change::staged).toList();
        List<Git.Change> unstaged = repository.changes().stream().filter(change -> !change.staged()).toList();
        List<Row> next = new ArrayList<>();
        if (!staged.isEmpty()) {
            next.add(new Group(true, staged.size()));
            staged.forEach(change -> next.add(new Entry(change)));
        }
        if (!unstaged.isEmpty()) {
            next.add(new Group(false, unstaged.size()));
            unstaged.forEach(change -> next.add(new Entry(change)));
        }
        if (!next.equals(rows)) {
            Row selected = changeList.getSelectionModel().getSelectedItem();
            rows.setAll(next);
            if (selected != null && next.contains(selected)) {
                changeList.getSelectionModel().select(selected);
            }
        }
        nothingStaged.set(staged.isEmpty());
        // A partly staged file is one changed file, listed twice.
        changeCount.set((int) repository.changes().stream().map(Git.Change::path).distinct().count());

        if (!repository.history().commits().equals(commits)) {
            commits.setAll(repository.history().commits());
        }
        moreCommits.set(repository.history().more());
        loadMore.setDisable(false);
        repositoryView.setVisible(true);
        stateView.setVisible(false);
    }

    private void showState(String title, String hint, String action, Runnable onAction) {
        stateTitle.setText(title);
        stateHint.setText(hint);
        stateHint.setVisible(hint != null);
        stateAction.setText(action);
        stateAction.setOnAction(onAction == null ? null : event -> onAction.run());
        stateAction.setVisible(action != null);
        repositoryView.setVisible(false);
        stateView.setVisible(true);
    }

    private void clearRepository() {
        repositoryOpen.set(false);
        branchName.set("");
        rows.clear();
        staged = List.of();
        nothingStaged.set(true);
        changeCount.set(0);
        commits.clear();
        moreCommits.set(false);
        openCommit.set(null);
        commitFiles.clear();
    }

    // ---------- History ----------

    private void openCommit(Git.Commit entry) {
        Path folder = project;
        if (folder == null) {
            return;
        }
        openCommit.set(entry);
        detailSubject.setText(entry.subject());
        detailBody.setText("");
        // Id and author, then the date on its own line, so a narrow sidebar doesn't break the date apart.
        detailMeta.setText(entry.shortId() + "  " + entry.author() + "\n" + date(entry));
        commitFiles.clear();
        filesPlaceholder.setText("Loading...");
        long current = detailRequest.incrementAndGet();
        worker.execute(() -> {
            Git.CommitDetails details = null;
            String problem = null;
            try {
                details = Git.details(folder, entry.id());
            } catch (Git.GitException e) {
                problem = e.getMessage();
            }
            Git.CommitDetails found = details;
            String failure = problem;
            Platform.runLater(() -> {
                if (detailRequest.get() != current || !folder.equals(project) || openCommit.get() != entry) {
                    return;
                }
                if (failure != null) {
                    filesPlaceholder.setText("Could not read this commit: " + failure);
                    return;
                }
                detailBody.setText(found.body());
                filesPlaceholder.setText("No files in this folder changed.");
                commitFiles.setAll(found.files());
            });
        });
        Platform.runLater(fileList::requestFocus);
    }

    private void closeCommit() {
        Git.Commit was = openCommit.get();
        openCommit.set(null);
        commitFiles.clear();
        if (was != null) {
            historyList.getSelectionModel().select(was);
        }
        historyList.requestFocus();
    }

    // ---------- Comparisons ----------

    /** Staged rows compare with the last commit, Changes rows with the staged version. Conflicts open the file. */
    private void compare(Git.Change change) {
        Path file = resolve(change.path());
        if (file == null || Files.isDirectory(file)) {
            return; // a nested repository: nothing to compare
        }
        if (change.kind() == Git.Kind.CONFLICT) {
            openFile(change);
            return;
        }
        boolean partly = !change.staged() && staged.stream().anyMatch(other -> other.path().equals(change.path()));
        String detail = switch (change.kind()) {
            case UNTRACKED -> "New file, not yet in Git";
            case DELETED -> change.staged() ? "Deleted, staged for the next commit" : "Deleted from disk, not staged";
            default -> change.staged() ? "Staged changes, compared with the last commit"
                    : partly ? "Changes not staged yet, compared with the staged version"
                    : "Changes not staged yet, compared with the last commit";
        };
        String title = file.getFileName() + (change.staged() ? " (Staged)" : " (Changes)");
        Path folder = project;
        showComparison(file, title, change.path() + "\n" + detail, detail,
                () -> Git.compare(folder, change));
    }

    private void compare(Git.Commit entry, Git.CommitFile file) {
        if (entry == null) {
            return;
        }
        Path onDisk = resolve(file.path());
        if (onDisk == null) {
            return;
        }
        String what = switch (file.kind()) {
            case ADDED -> "Added";
            case DELETED -> "Deleted";
            case RENAMED -> "Renamed from " + file.oldPath();
            default -> "Changed";
        };
        String detail = what + " in " + entry.shortId() + " “" + entry.subject() + "”, "
                + entry.author() + ", " + entry.age();
        Path folder = project;
        showComparison(onDisk, onDisk.getFileName() + " @ " + entry.shortId(), file.path() + "\n" + detail, detail,
                () -> Git.compare(folder, entry.id(), file));
    }

    private interface ComparisonRead {
        Git.Comparison read() throws Git.GitException;
    }

    private void showComparison(Path file, String title, String tooltip, String detail, ComparisonRead read) {
        Path folder = project;
        long current = compareRequest.incrementAndGet();
        worker.execute(() -> {
            Git.Comparison comparison = null;
            String problem = null;
            try {
                comparison = read.read();
            } catch (Git.GitException e) {
                problem = e.getMessage();
            }
            Git.Comparison result = comparison;
            String failure = problem;
            Platform.runLater(() -> {
                if (compareRequest.get() != current || !folder.equals(project)) {
                    return;
                }
                if (failure != null) {
                    showError("Could not compare " + file.getFileName(), failure);
                    return;
                }
                Runnable open = Files.isRegularFile(file) ? () -> editors.open(file) : null;
                ComparisonView view = new ComparisonView(file, file.getFileName().toString(), detail, result, open);
                editors.showReadOnly(title, tooltip, Icons.compare(), view.node());
            });
        });
    }

    // ---------- Actions ----------

    private void openFile(Git.Change change) {
        Path file = resolve(change.path());
        // Deleted files and nested repositories have nothing to open.
        if (file != null && Files.isRegularFile(file)) {
            // A comparison still loading from the first click of a double-click must not cover the file.
            compareRequest.incrementAndGet();
            editors.open(file);
        }
    }

    /** Space and the row button. A conflict is only staged from the menu, where it says what that means. */
    private void toggleStaged(Git.Change change) {
        if (change.staged()) {
            unstage(change);
        } else if (change.kind() != Git.Kind.CONFLICT) {
            stage(change);
        }
    }

    private void stage(Git.Change change) {
        Path folder = project;
        perform("Could not stage " + fileName(change.path()), () -> {
            Git.stage(folder, change);
            return null;
        }, done -> { });
    }

    private void stageAll() {
        Path folder = project;
        perform("Could not stage the changes", () -> {
            Git.stageAll(folder);
            return null;
        }, done -> { });
    }

    private void unstage(Git.Change change) {
        Path folder = project;
        perform("Could not unstage " + fileName(change.path()), () -> {
            Git.unstage(folder, change);
            return null;
        }, done -> { });
    }

    private void unstageAll() {
        Path folder = project;
        perform("Could not unstage the changes", () -> {
            Git.unstageAll(folder);
            return null;
        }, done -> { });
    }

    private ContextMenu menuFor(Git.Change change) {
        Path file = resolve(change.path());
        boolean onDisk = file != null && Files.isRegularFile(file);
        List<MenuItem> items = new ArrayList<>();
        if (change.staged()) {
            items.add(item("Unstage", () -> unstage(change)));
        } else {
            String stage = change.kind() == Git.Kind.CONFLICT ? "Mark as Resolved (Stage)" : "Stage";
            items.add(item(stage, () -> stage(change)));
        }
        if (change.kind() != Git.Kind.CONFLICT) {
            items.add(item("Show Changes", () -> compare(change)));
        }
        if (onDisk) {
            items.add(item("Open File", () -> openFile(change)));
        }
        List<MenuItem> risky = new ArrayList<>();
        if (!change.staged() && change.kind() == Git.Kind.UNTRACKED && file != null) {
            // Git has no copy of a new file, so discarding it means deleting it.
            risky.add(item("Delete File...", () -> deleteFile.accept(file)));
        } else if (!change.staged() && (change.kind() == Git.Kind.MODIFIED || change.kind() == Git.Kind.DELETED)) {
            risky.add(item(change.kind() == Git.Kind.DELETED ? "Restore File..." : "Discard Changes...",
                    () -> confirmDiscard(change)));
        }
        if (change.kind() == Git.Kind.MODIFIED && onDisk) {
            risky.add(item("Stop Tracking...", () -> confirmStopTracking(change)));
        }
        if (!risky.isEmpty()) {
            items.add(new SeparatorMenuItem());
            items.addAll(risky);
        }
        for (MenuItem item : items) {
            item.disableProperty().bind(busy);
        }
        ContextMenu contextMenu = new ContextMenu(items.toArray(MenuItem[]::new));
        contextMenu.setId("git-change-menu");
        return contextMenu;
    }

    private void showMenu(ContextMenu next, double screenX, double screenY) {
        if (menu != null) {
            menu.hide();
        }
        menu = next;
        menu.show(changeList, screenX, screenY);
    }

    private void showBranchMenu(Node anchor, List<Git.Branch> branches, Runnable openSourceControl) {
        List<MenuItem> items = new ArrayList<>();
        MenuItem create = new MenuItem("New Branch...", Icons.plus());
        create.setOnAction(event -> createBranchDialog());
        items.add(create);
        items.add(new SeparatorMenuItem());
        if (branches.isEmpty() && !branchName.get().isEmpty()) {
            CheckMenuItem unborn = new CheckMenuItem(branchName.get());
            unborn.setSelected(true);
            unborn.setDisable(true);
            items.add(unborn);
        } else {
            for (Git.Branch entry : branches) {
                CheckMenuItem item = new CheckMenuItem(entry.name());
                item.setSelected(entry.current());
                item.setOnAction(event -> {
                    if (!entry.current()) {
                        switchBranch(entry.name());
                    }
                });
                items.add(item);
            }
        }
        if (openSourceControl != null) {
            items.add(new SeparatorMenuItem());
            items.add(item("Open Source Control", openSourceControl));
        }
        if (menu != null) {
            menu.hide();
        }
        menu = new ContextMenu(items.toArray(MenuItem[]::new));
        menu.setId("git-branch-menu");
        menu.show(anchor, Side.BOTTOM, 0, 6);
    }

    private void switchBranch(String target) {
        Path folder = project;
        if (folder == null || busy.get()) {
            return;
        }
        perform("Could not switch to " + target, () -> {
            Git.switchBranch(folder, target);
            return target;
        }, switched -> {
            editors.reloadCleanFiles();
            filesChanged.run();
            status.accept("Switched to branch " + switched);
        });
    }

    private void createBranchDialog() {
        Path folder = project;
        if (folder == null || busy.get()) {
            return;
        }
        TextField nameField = new TextField();
        nameField.setId("new-branch-name");
        nameField.setPromptText("feature/my-branch");
        Label note = new Label("Creates a new branch from " + branchName.get() + " and switches to it.");
        note.setWrapText(true);
        VBox content = new VBox(8, note, nameField);
        content.setPrefWidth(340);

        ButtonType create = new ButtonType("Create Branch", ButtonBar.ButtonData.OK_DONE);
        Dialog<ButtonType> dialog = theme.style(new Dialog<>());
        dialog.initOwner(owner);
        dialog.setTitle("New Branch");
        dialog.setHeaderText("Create a new Git branch");
        dialog.getDialogPane().setContent(content);
        dialog.getDialogPane().getButtonTypes().addAll(create, ButtonType.CANCEL);
        Node createButton = dialog.getDialogPane().lookupButton(create);
        createButton.disableProperty().bind(Bindings.createBooleanBinding(
                () -> {
                    String raw = nameField.getText();
                    if (raw == null || raw.isBlank()) {
                        return true;
                    }
                    String trimmed = raw.strip();
                    return trimmed.chars().anyMatch(Character::isWhitespace) || trimmed.startsWith("-");
                },
                nameField.textProperty()));
        Platform.runLater(nameField::requestFocus);
        if (dialog.showAndWait().orElse(ButtonType.CANCEL) != create) {
            return;
        }
        String newName = nameField.getText().strip();
        perform("Could not create branch " + newName, () -> {
            Git.createBranch(folder, newName);
            return newName;
        }, created -> {
            editors.reloadCleanFiles();
            filesChanged.run();
            status.accept("Switched to new branch " + created);
        });
    }

    private void confirmDiscard(Git.Change change) {
        Path folder = project;
        Path file = resolve(change.path());
        if (folder == null || file == null) {
            return;
        }
        String name = fileName(change.path());
        boolean deleted = change.kind() == Git.Kind.DELETED;
        boolean partly = staged.stream().anyMatch(other -> other.path().equals(change.path()));
        List<String> details = new ArrayList<>();
        if (deleted) {
            details.add(name + (partly ? " comes back as it is staged." : " comes back as it was in the last commit."));
        } else {
            details.add("Your changes on disk are lost and " + name + " goes back to "
                    + (partly ? "its staged version." : "how it was in the last commit."));
            details.add("This can't be undone.");
            if (editors.hasUnsavedUnder(file)) {
                details.add("Unsaved edits in its open tab are lost too.");
            }
        }
        if (!confirm(deleted ? "Restore File" : "Discard Changes",
                deleted ? "Restore " + name + "?" : "Discard your changes to " + name + "?",
                String.join("\n", details), deleted ? "Restore" : "Discard Changes")) {
            return;
        }
        perform(deleted ? "Could not restore " + name : "Could not discard the changes to " + name, () -> {
            Git.discard(folder, change);
            return null;
        }, done -> {
            editors.reload(file);
            filesChanged.run();
            status.accept(deleted ? "Restored " + name : "Discarded the changes to " + name);
        });
    }

    private void confirmStopTracking(Git.Change change) {
        Path folder = project;
        String name = fileName(change.path());
        if (folder == null || !confirm("Stop Tracking", "Stop tracking " + name + "?",
                "Git leaves it out of the repository from the next commit on. The file stays on your disk "
                        + "as it is now and is listed as a new file. Add it to .gitignore to stop Git listing it.",
                "Stop Tracking")) {
            return;
        }
        perform("Could not stop tracking " + name, () -> {
            Git.stopTracking(folder, change);
            return null;
        }, done -> status.accept("Stopped tracking " + name));
    }

    private void commit() {
        Path folder = project;
        String text = message.getText();
        if (folder == null || busy.get() || rows.isEmpty() || text.isBlank()) {
            return;
        }
        boolean all = staged.isEmpty();
        // On a PC where git has never been set up, ask for a name and email first instead of failing.
        perform("Commit failed", () -> Git.hasIdentity(folder) ? "known" : "", known -> {
            if (!known.isEmpty()) {
                finishCommit(folder, text, all, null);
                return;
            }
            String[] identity = askIdentity();
            if (identity != null) {
                finishCommit(folder, text, all, identity);
            }
        });
    }

    private void finishCommit(Path folder, String text, boolean all, String[] identity) {
        perform("Commit failed", () -> {
            if (identity != null) {
                Git.setIdentity(folder, identity[0], identity[1]);
            }
            return Git.commit(folder, text, all);
        }, id -> {
            if (folder.equals(project)) {
                message.clear();
            }
            status.accept("Committed " + id);
        });
    }

    /** Name and email for commits, or null when cancelled. Saved for every repository on this PC. */
    private String[] askIdentity() {
        TextField name = new TextField();
        name.setPromptText("Your name");
        TextField email = new TextField();
        email.setPromptText("you@example.com");
        Label note = new Label("Git puts these on every commit. They are saved for all projects on this PC.");
        note.setWrapText(true);
        VBox fields = new VBox(8, note, name, email);
        fields.setPrefWidth(360);

        ButtonType save = new ButtonType("Save and Commit", ButtonBar.ButtonData.OK_DONE);
        Dialog<ButtonType> dialog = theme.style(new Dialog<>());
        dialog.initOwner(owner);
        dialog.setTitle("Who Is Committing?");
        dialog.setHeaderText("Git needs your name and email to commit");
        dialog.getDialogPane().setContent(fields);
        dialog.getDialogPane().getButtonTypes().addAll(save, ButtonType.CANCEL);
        Node saveButton = dialog.getDialogPane().lookupButton(save);
        saveButton.disableProperty().bind(Bindings.createBooleanBinding(
                () -> name.getText().isBlank() || !email.getText().strip().matches("[^\\s@]+@[^\\s@]+"),
                name.textProperty(), email.textProperty()));
        Platform.runLater(name::requestFocus);
        if (dialog.showAndWait().orElse(ButtonType.CANCEL) != save) {
            return null;
        }
        return new String[] {name.getText().strip(), email.getText().strip()};
    }

    private void confirmInit() {
        Path folder = project;
        if (folder == null) {
            return;
        }
        String name = folder.getFileName() == null ? folder.toString() : folder.getFileName().toString();
        ButtonType create = new ButtonType("Initialize", ButtonBar.ButtonData.OK_DONE);
        Alert alert = theme.style(new Alert(Alert.AlertType.CONFIRMATION,
                "Git will track changes in " + folder + ". Nothing is committed until you commit.",
                create, ButtonType.CANCEL));
        alert.initOwner(owner);
        alert.setTitle("Initialize Repository");
        alert.setHeaderText("Create a Git repository in " + name + "?");
        if (alert.showAndWait().orElse(ButtonType.CANCEL) != create) {
            return;
        }
        perform("Could not create the repository", () -> {
            Git.init(folder);
            return name;
        }, created -> status.accept("Created a Git repository in " + created));
    }

    /** Asks before a change that can't be taken back; Cancel is the default, so Enter does nothing harmful. */
    private boolean confirm(String title, String header, String text, String action) {
        ButtonType confirm = new ButtonType(action, ButtonBar.ButtonData.OK_DONE);
        Alert alert = theme.style(new Alert(Alert.AlertType.CONFIRMATION, text, confirm, ButtonType.CANCEL));
        alert.initOwner(owner);
        alert.setTitle(title);
        alert.setHeaderText(header);
        ((Button) alert.getDialogPane().lookupButton(confirm)).setDefaultButton(false);
        ((Button) alert.getDialogPane().lookupButton(ButtonType.CANCEL)).setDefaultButton(true);
        return alert.showAndWait().orElse(ButtonType.CANCEL) == confirm;
    }

    private interface GitAction {
        String run() throws Git.GitException;
    }

    /** Runs a command that changes the repository, then reports on the JavaFX thread and reads status again. */
    private void perform(String failureHeader, GitAction action, Consumer<String> done) {
        if (project == null) {
            return;
        }
        busy.set(true);
        worker.execute(() -> {
            String result = null;
            String problem = null;
            try {
                result = action.run();
            } catch (Git.GitException e) {
                problem = e.getMessage();
            } catch (RuntimeException e) {
                problem = e.toString();
            }
            String outcome = result;
            String failure = problem;
            Platform.runLater(() -> {
                busy.set(false);
                if (failure == null) {
                    done.accept(outcome);
                } else {
                    showError(failureHeader, failure);
                }
                refresh();
            });
        });
    }

    private void showError(String header, String text) {
        Alert alert = theme.style(new Alert(Alert.AlertType.ERROR, text));
        alert.initOwner(owner);
        alert.setTitle("Source Control");
        alert.setHeaderText(header);
        alert.show();
    }

    private static MenuItem item(String text, Runnable action) {
        MenuItem item = new MenuItem(text);
        item.setOnAction(event -> action.run());
        return item;
    }

    // ---------- Text ----------

    private Path resolve(String path) {
        try {
            return project == null ? null : project.resolve(path).normalize();
        } catch (InvalidPathException e) {
            return null;
        }
    }

    private static String fileName(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private static String date(Git.Commit entry) {
        return DATE.format(Instant.ofEpochSecond(entry.time()).atZone(ZoneId.systemDefault()));
    }

    private static String describe(Git.Change change) {
        String what = switch (change.kind()) {
            case MODIFIED -> "Modified";
            case ADDED -> "Added";
            case DELETED -> "Deleted";
            case RENAMED -> "Renamed from " + change.renamedFrom();
            case UNTRACKED -> "New file, not yet in Git";
            case CONFLICT -> "Merge conflict: fix the file, then stage it to mark it resolved";
        };
        String where = change.staged() ? ", staged for the next commit" : "";
        return change.path() + "\n" + what + where;
    }

    private static String syncText(int ahead, int behind) {
        List<String> parts = new ArrayList<>();
        if (ahead > 0) {
            parts.add(ahead + " ahead");
        }
        if (behind > 0) {
            parts.add(behind + " behind");
        }
        return String.join(", ", parts);
    }
}

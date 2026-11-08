package com.mocktroid.ui;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.prefs.Preferences;

import com.mocktroid.export.BatchExporter;
import com.mocktroid.export.MediaExporter;
import com.mocktroid.format.audio.VgmstreamClient;
import com.mocktroid.model.AssetEntry;
import com.mocktroid.model.AssetType;

import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.RadioButton;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleGroup;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.stage.DirectoryChooser;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.stage.Window;

/**
 * Exports many assets at once (GitHub issue #1): either everything the browse list shows, or
 * every asset in the selected paks (including types with no tab), as raw data or with sounds
 * converted. Each run writes into a new timestamped folder inside the chosen one, so it never
 * overwrites an earlier export.
 */
public final class BatchExportDialog {

    private static final Preferences PREFS = Preferences.userNodeForPackage(BatchExportDialog.class);
    private static final String KEY_LAST_DIR = "batchExport.lastDir";

    /** A format choice: null sound format = everything raw. */
    private record FormatChoice(String label, MediaExporter.SoundFormat soundFormat) {
        @Override
        public String toString() {
            return label;
        }
    }

    private final Stage stage = new Stage(StageStyle.TRANSPARENT);
    private final List<AssetEntry> shown;
    private final List<Path> paks;
    private final Function<UUID, String> nameOf;
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private volatile boolean running;

    private final RadioButton shownScope = new RadioButton();
    private final RadioButton pakScope = new RadioButton();
    private final ComboBox<FormatChoice> formatBox = new ComboBox<>();
    private final CheckBox byPak = new CheckBox("A folder per pak (keeps every pak's copy of shared assets)");
    private final CheckBox byType = new CheckBox("A folder per asset type (CSMP, TXTR, CMDL, ...)");
    private final CheckBox manifest = new CheckBox("Write manifest.tsv (file, type, GUID, name, pak, size)");
    private final TextField folderField = new TextField();
    private final ProgressBar progressBar = new ProgressBar(0);
    private final Label status = new Label();
    private final Button exportButton = new Button("Export");
    private final Button closeButton = new Button("Cancel");
    private final Button openFolderButton = new Button("Open folder");
    private Path lastOutDir;

    /**
     * @param shown    the entries the browse list shows right now
     * @param tabLabel the tab they're from, e.g. "Sounds"
     * @param paks     the paks selected in the Paks filter (every pak when none is filtered out)
     * @param nameOf   a readable name for a GUID (custom / derived name), or null
     */
    public static void show(Window owner, List<AssetEntry> shown, String tabLabel, List<Path> paks,
                            Function<UUID, String> nameOf) {
        new BatchExportDialog(owner, shown, tabLabel, paks, nameOf).stage.show();
    }

    private BatchExportDialog(Window owner, List<AssetEntry> shown, String tabLabel, List<Path> paks,
                              Function<UUID, String> nameOf) {
        this.shown = shown;
        this.paks = paks;
        this.nameOf = nameOf;

        Label title = new Label("BATCH EXPORT");
        title.getStyleClass().add("onboarding-title");

        // What
        ToggleGroup scope = new ToggleGroup();
        shownScope.setToggleGroup(scope);
        pakScope.setToggleGroup(scope);
        shownScope.getStyleClass().add("settings-radio");
        pakScope.getStyleClass().add("settings-radio");
        shownScope.setText(String.format("The %,d %s shown in the list (%s tab, with your search and pak filter)",
            shown.size(), shown.size() == 1 ? "asset" : "assets", tabLabel));
        pakScope.setText(String.format("Everything inside the %,d selected %s (every asset type, even ones without a tab)",
            paks.size(), paks.size() == 1 ? "pak" : "paks"));
        shownScope.setDisable(shown.isEmpty());
        pakScope.setDisable(paks.isEmpty());
        (shown.isEmpty() ? pakScope : shownScope).setSelected(true);
        scope.selectedToggleProperty().addListener((obs, old, val) -> applyScopeDefaults());

        // Format
        formatBox.getStyleClass().add("settings-combo");
        formatBox.getItems().add(new FormatChoice("Raw data (decompressed, exactly as the game reads it)", null));
        boolean vgm = VgmstreamClient.isAvailable();
        if (vgm) {
            for (MediaExporter.SoundFormat f : MediaExporter.soundFormats()) {
                formatBox.getItems().add(new FormatChoice(
                    "Sounds as " + f.extension.toUpperCase() + ", everything else raw", f));
            }
        }
        formatBox.getSelectionModel().selectFirst();
        formatBox.setMaxWidth(Double.MAX_VALUE);
        Label formatHint = hint(vgm
            ? "Raw files keep the game's own format (.csmp, .txtr, .cmdl, ...) for use in other tools."
            : "Raw files keep the game's own format (.csmp, .txtr, .cmdl, ...). Install vgmstream-cli to also convert sounds.");

        for (CheckBox cb : List.of(byPak, byType, manifest)) {
            cb.getStyleClass().add("settings-checkbox");
        }
        manifest.setSelected(true);
        byType.setSelected(tabLabel.equals(AssetType.ALL.displayName));
        applyScopeDefaults();

        // Where
        folderField.getStyleClass().add("settings-textfield");
        folderField.setPromptText("Choose a folder");
        String last = PREFS.get(KEY_LAST_DIR, "");
        folderField.setText(!last.isBlank() && Files.isDirectory(Path.of(last)) ? last : System.getProperty("user.home"));
        HBox.setHgrow(folderField, Priority.ALWAYS);
        Button browse = new Button("Browse…");
        browse.getStyleClass().add("settings-secondary-button");
        browse.setOnAction(e -> {
            DirectoryChooser chooser = new DirectoryChooser();
            chooser.setTitle("Export into");
            File current = new File(folderField.getText());
            if (current.isDirectory()) {
                chooser.setInitialDirectory(current);
            }
            File dir = chooser.showDialog(stage);
            if (dir != null) {
                folderField.setText(dir.getAbsolutePath());
            }
        });
        HBox folderRow = new HBox(8, folderField, browse);
        folderRow.setAlignment(Pos.CENTER_LEFT);
        Label folderHint = hint("A new \"Mocktroid export <date>\" folder is made inside it, so nothing gets overwritten.");

        // Progress
        progressBar.getStyleClass().add("settings-progress");
        progressBar.setMaxWidth(Double.MAX_VALUE);
        progressBar.setVisible(false);
        status.getStyleClass().add("settings-hint");
        status.setWrapText(true);
        status.setStyle("-fx-max-width: 560px;");

        // Buttons
        exportButton.getStyleClass().add("onboarding-primary-button");
        exportButton.setDefaultButton(true);
        exportButton.setOnAction(e -> start());
        closeButton.getStyleClass().add("settings-secondary-button");
        closeButton.setOnAction(e -> close());
        openFolderButton.getStyleClass().add("settings-secondary-button");
        openFolderButton.setVisible(false);
        openFolderButton.setOnAction(e -> openFolder(lastOutDir));
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox buttons = new HBox(8, openFolderButton, spacer, closeButton, exportButton);
        buttons.setAlignment(Pos.CENTER_RIGHT);

        VBox card = new VBox(10,
            title,
            section("WHAT"), shownScope, pakScope,
            section("FORMAT"), formatBox, formatHint,
            section("LAYOUT"), byPak, byType, manifest,
            section("WHERE"), folderRow, folderHint,
            progressBar, status, buttons);
        card.getStyleClass().add("batch-export-card");
        card.setPadding(new Insets(24, 28, 20, 28));
        card.setPrefWidth(620);
        VBox.setMargin(buttons, new Insets(8, 0, 0, 0));

        // Drag the borderless dialog by its title.
        double[] drag = new double[2];
        title.setOnMousePressed(e -> {
            drag[0] = e.getScreenX() - stage.getX();
            drag[1] = e.getScreenY() - stage.getY();
        });
        title.setOnMouseDragged(e -> {
            stage.setX(e.getScreenX() - drag[0]);
            stage.setY(e.getScreenY() - drag[1]);
        });

        VBox root = new VBox(card);
        root.setPadding(new Insets(16)); // room for the drop shadow
        root.setStyle("-fx-background-color: transparent;");
        Scene scene = new Scene(root);
        scene.setFill(Color.TRANSPARENT);
        if (owner != null && owner.getScene() != null) {
            scene.getStylesheets().addAll(owner.getScene().getStylesheets());
        }
        scene.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ESCAPE) {
                close();
            }
        });
        stage.setScene(scene);
        stage.setTitle("Batch export");
        if (owner != null) {
            stage.initOwner(owner);
            stage.initModality(Modality.WINDOW_MODAL);
            stage.setOnShown(e -> {
                stage.setX(owner.getX() + (owner.getWidth() - stage.getWidth()) / 2);
                stage.setY(owner.getY() + (owner.getHeight() - stage.getHeight()) / 3);
            });
        }
        stage.setOnCloseRequest(e -> cancelled.set(true));
    }

    /** Whole-pak exports default to a folder per pak and per type; list exports to neither. */
    private void applyScopeDefaults() {
        boolean wholePaks = pakScope.isSelected();
        byPak.setSelected(wholePaks);
        if (wholePaks) {
            byType.setSelected(true);
        }
    }

    private void start() {
        Path base = Path.of(folderField.getText().strip());
        if (folderField.getText().isBlank() || !Files.isDirectory(base)) {
            status.setText("Choose a folder that exists.");
            return;
        }
        PREFS.put(KEY_LAST_DIR, base.toString());
        Path outDir = base.resolve("Mocktroid export " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm.ss")));
        lastOutDir = outDir;
        BatchExporter.Options options = new BatchExporter.Options(outDir,
            formatBox.getValue() == null ? null : formatBox.getValue().soundFormat(),
            byPak.isSelected(), byType.isSelected(), manifest.isSelected());
        boolean wholePaks = pakScope.isSelected();

        setInputsDisabled(true);
        running = true;
        cancelled.set(false);
        exportButton.setDisable(true);
        closeButton.setText("Cancel");
        openFolderButton.setVisible(false);
        progressBar.setVisible(true);
        progressBar.setProgress(ProgressBar.INDETERMINATE_PROGRESS);
        status.setText(wholePaks ? "Reading the paks…" : "Starting…");

        Thread worker = new Thread(() -> {
            String message;
            try {
                List<BatchExporter.Item> items = wholePaks
                    ? BatchExporter.itemsFromPaks(paks, nameOf)
                    : BatchExporter.itemsFromEntries(shown);
                AtomicBoolean uiPending = new AtomicBoolean();
                int[] latest = new int[2];
                String[] latestName = new String[1];
                BatchExporter.Result result = BatchExporter.run(items, options, (done, total, current) -> {
                    synchronized (latest) {
                        latest[0] = done;
                        latest[1] = total;
                        latestName[0] = current;
                    }
                    // Coalesce: at most one pending UI update, however fast files finish.
                    if (uiPending.compareAndSet(false, true)) {
                        Platform.runLater(() -> {
                            uiPending.set(false);
                            synchronized (latest) {
                                progressBar.setProgress(latest[1] == 0 ? 1 : latest[0] / (double) latest[1]);
                                status.setText(String.format("%,d / %,d  ·  %s", latest[0], latest[1], latestName[0]));
                            }
                        });
                    }
                }, cancelled::get);
                message = summary(result);
            } catch (Exception | OutOfMemoryError ex) {
                message = "Export failed: " + ex.getMessage();
            }
            String text = message;
            Platform.runLater(() -> finish(text));
        }, "batch-export-main");
        worker.setDaemon(true);
        worker.start();
    }

    private static String summary(BatchExporter.Result r) {
        StringBuilder sb = new StringBuilder(r.cancelled() ? "Cancelled. " : "✓ Done. ");
        sb.append(String.format("%,d %s written", r.written(), r.written() == 1 ? "file" : "files"));
        if (r.duplicatesSkipped() > 0) {
            sb.append(String.format(", %,d repeat %s of the same asset skipped", r.duplicatesSkipped(),
                r.duplicatesSkipped() == 1 ? "copy" : "copies"));
        }
        if (r.failed() > 0) {
            sb.append(String.format(", %,d failed (listed in export-errors.txt)", r.failed()));
        }
        return sb.append('.').toString();
    }

    private void finish(String message) {
        running = false;
        progressBar.setProgress(1);
        status.setText(message);
        setInputsDisabled(false);
        exportButton.setDisable(false);
        exportButton.setText("Export again");
        closeButton.setText("Close");
        openFolderButton.setVisible(lastOutDir != null && Files.isDirectory(lastOutDir));
    }

    private void close() {
        if (running) {
            cancelled.set(true); // finish() runs once the workers stop
            status.setText("Cancelling…");
            return;
        }
        stage.close();
    }

    private void setInputsDisabled(boolean disabled) {
        shownScope.setDisable(disabled || shown.isEmpty());
        pakScope.setDisable(disabled || paks.isEmpty());
        for (javafx.scene.Node n : List.of(formatBox, byPak, byType, manifest, folderField)) {
            n.setDisable(disabled);
        }
    }

    private static void openFolder(Path dir) {
        if (dir == null) {
            return;
        }
        String os = System.getProperty("os.name", "").toLowerCase();
        List<String> cmd = os.contains("win") ? List.of("explorer", dir.toString())
            : os.contains("mac") ? List.of("open", dir.toString())
            : List.of("xdg-open", dir.toString());
        try {
            new ProcessBuilder(cmd).start();
        } catch (Exception ignored) {
            // no file manager; the path is in the folder field anyway
        }
    }

    private static Label section(String text) {
        Label l = new Label(text);
        l.getStyleClass().add("batch-export-section");
        VBox.setMargin(l, new Insets(6, 0, 0, 0));
        return l;
    }

    private static Label hint(String text) {
        Label l = new Label(text);
        l.getStyleClass().add("settings-hint");
        l.setWrapText(true);
        l.setStyle("-fx-max-width: 560px;");
        return l;
    }
}

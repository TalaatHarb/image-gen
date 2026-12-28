package net.talaatharb.imagegen.ui;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import javax.imageio.ImageIO;

import com.google.inject.Inject;

import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.SplitPane;
import javafx.scene.control.Tooltip;
import javafx.scene.image.ImageView;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import net.talaatharb.imagegen.config.AppSettings;
import net.talaatharb.imagegen.service.PbrTextureResult;
import net.talaatharb.imagegen.service.PbrTextureService;

/** Creates PBR material maps (base color, normal, roughness, height) from a surface image. */
public final class PbrTexturePane extends SplitPane {
    static final String[] MAP_NAMES = {"Base color", "Normal", "Roughness", "Height"};
    private static final int PREVIEW_TILE_LIMIT = 512;
    private final TaskRunner runner;
    private final VBox controls = new VBox(10);
    private final Label status = new Label();
    private final ImageView inputPreview = new ImageView();
    private final ImageView preview = new ImageView();
    private final ComboBox<String> mapSelect = new ComboBox<>();
    private final CheckBox tilePreview = new CheckBox("Tile 2x2 preview");
    private final Label info = new Label("Load an input surface image to begin");
    private final Button save = new Button("Save PNG...");
    private final Button saveAll = new Button("Save all maps...");
    private final Button copy = new Button("Copy");
    private BufferedImage input;
    private PbrTextureResult result;

    @Inject
    public PbrTexturePane(TaskRunner runner, AppSettings settings, List<PbrTextureService> services) {
        this.runner = runner;
        setId("pbrPane");
        setDividerPositions(0.36);
        controls.setPadding(new Insets(12));
        controls.setMinWidth(340);
        Button load = new Button("Open input image...");
        load.setId("pbrOpenButton");
        load.setOnAction(e -> {
            BufferedImage image = UiSupport.openImage(getScene().getWindow(), "Open surface image");
            if (image != null) {
                input = image;
                inputPreview.setImage(UiSupport.toFxImage(image));
            }
        });
        inputPreview.setFitWidth(280);
        inputPreview.setFitHeight(160);
        inputPreview.setPreserveRatio(true);

        ComboBox<PbrTextureService> model = UiSupport.modelCombo(services);
        model.setId("pbrModel");
        model.setValue(services.stream().filter(s -> s.id().equals(settings.mcpPbrModel())).findFirst()
                .orElse(services.get(0)));
        model.disableProperty().bind(runner.runningProperty());
        Button download = new Button("Download model");
        download.setId("pbrDownloadButton");
        download.disableProperty().bind(runner.runningProperty());
        download.setOnAction(e -> UiSupport.install(runner, model.getValue(), status));
        UiSupport.updateStatus(model.getValue(), status);
        model.valueProperty().addListener((o, old, value) -> UiSupport.updateStatus(value, status));

        Button create = new Button("Create PBR maps");
        create.setId("pbrButton");
        create.getStyleClass().add("primary");
        create.disableProperty().bind(runner.runningProperty());
        create.setOnAction(e -> {
            if (input == null) {
                UiSupport.error("Input image required", "Open an input surface image first");
                return;
            }
            var source = input;
            var service = model.getValue();
            if (!UiSupport.confirmDownload(service)) {
                return;
            }
            runner.submit("Creating PBR maps with " + service.displayName(), progress -> {
                service.install(progress);
                return service.createPbrMaps(source, progress);
            }, created -> {
                UiSupport.updateStatus(service, status);
                result = created;
                save.setDisable(false);
                saveAll.setDisable(false);
                copy.setDisable(false);
                mapSelect.setDisable(false);
                tilePreview.setDisable(false);
                if (mapSelect.getValue() == null) {
                    mapSelect.setValue(MAP_NAMES[0]);
                }
                refreshPreview();
                info.setText(created.baseColor().getWidth() + "x" + created.baseColor().getHeight()
                        + " — base color, normal, roughness, height — " + created.elapsed().toSeconds() + " s");
            }, error -> UiSupport.updateStatus(service, status));
        });
        controls.getChildren().addAll(load, inputPreview, model, download, status,
                new Label("Single-image maps from the albedo: tangent-space normal, roughness and height. "
                        + "Normal maps use the OpenGL (+Y up) convention."),
                create);
        ScrollPane left = new ScrollPane(controls);
        left.setFitToWidth(true);

        preview.setId("pbrPreview");
        StackPane canvas = new StackPane(preview);
        canvas.getStyleClass().add("canvas");
        preview.setPreserveRatio(true);
        preview.fitWidthProperty().bind(canvas.widthProperty().subtract(20));
        preview.fitHeightProperty().bind(canvas.heightProperty().subtract(20));

        mapSelect.setId("pbrMapSelect");
        mapSelect.getItems().setAll(MAP_NAMES);
        mapSelect.setValue(MAP_NAMES[0]);
        mapSelect.setDisable(true);
        mapSelect.setPrefWidth(130);
        mapSelect.valueProperty().addListener((o, old, now) -> refreshPreview());
        tilePreview.setId("pbrTileCheck");
        tilePreview.setDisable(true);
        tilePreview.setTooltip(new Tooltip("Preview the selected map repeated 2x2 to check tiling"));
        tilePreview.selectedProperty().addListener((o, old, now) -> refreshPreview());
        save.setId("pbrSaveButton");
        save.setDisable(true);
        save.setOnAction(e -> {
            if (result != null) {
                UiSupport.savePng(getScene().getWindow(), selectedMap(),
                        "material-" + mapSuffix(mapSelect.getValue()) + ".png");
            }
        });
        saveAll.setId("pbrSaveAllButton");
        saveAll.setDisable(true);
        saveAll.setTooltip(new Tooltip("Writes <name>-basecolor.png, <name>-normal.png, <name>-roughness.png "
                + "and <name>-height.png next to the chosen file"));
        saveAll.setOnAction(e -> saveAllMaps());
        copy.setId("pbrCopyButton");
        copy.setDisable(true);
        copy.setOnAction(e -> {
            if (result != null) {
                ClipboardContent data = new ClipboardContent();
                data.putImage(UiSupport.toFxImage(selectedMap()));
                Clipboard.getSystemClipboard().setContent(data);
            }
        });
        info.setId("pbrInfo");
        VBox bottom = new VBox(8, new HBox(8, mapSelect, tilePreview, save, saveAll, copy), info);
        bottom.setPadding(new Insets(12));
        BorderPane right = new BorderPane(canvas);
        right.setBottom(bottom);
        getItems().addAll(left, right);
    }

    private void refreshPreview() {
        if (result == null) {
            return;
        }
        BufferedImage map = selectedMap();
        preview.setImage(UiSupport.toFxImage(tilePreview.isSelected() ? tiled(map) : map));
    }

    private BufferedImage selectedMap() {
        return switch (mapSelect.getValue() == null ? "" : mapSelect.getValue()) {
            case "Normal" -> result.normal();
            case "Roughness" -> result.roughness();
            case "Height" -> result.height();
            default -> result.baseColor();
        };
    }

    /** Downscales large maps for a compact 2x2 tiling preview. */
    static BufferedImage tiled(BufferedImage map) {
        int width = map.getWidth();
        int height = map.getHeight();
        double scale = Math.min(1, PREVIEW_TILE_LIMIT / (double) Math.max(width, height));
        int tileWidth = Math.max(1, (int) Math.round(width * scale));
        int tileHeight = Math.max(1, (int) Math.round(height * scale));
        BufferedImage out = new BufferedImage(tileWidth * 2, tileHeight * 2, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            for (int ty = 0; ty < 2; ty++) {
                for (int tx = 0; tx < 2; tx++) {
                    g.drawImage(map, tx * tileWidth, ty * tileHeight, tileWidth, tileHeight, null);
                }
            }
        } finally {
            g.dispose();
        }
        return out;
    }

    private static String mapSuffix(String map) {
        return switch (map == null ? "" : map) {
            case "Normal" -> "normal";
            case "Roughness" -> "roughness";
            case "Height" -> "height";
            default -> "basecolor";
        };
    }

    private void saveAllMaps() {
        if (result == null) {
            return;
        }
        FileChooser chooser = new FileChooser();
        chooser.setTitle("Save PBR maps");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("PNG images", "*.png"));
        chooser.setInitialFileName("material.png");
        File file = chooser.showSaveDialog(getScene().getWindow());
        if (file == null) {
            return;
        }
        String name = file.getName();
        String base = name.toLowerCase(Locale.ROOT).endsWith(".png")
                ? name.substring(0, name.length() - 4) : name;
        Path dir = file.toPath().toAbsolutePath().getParent();
        try {
            write(dir.resolve(base + "-basecolor.png"), result.baseColor());
            write(dir.resolve(base + "-normal.png"), result.normal());
            write(dir.resolve(base + "-roughness.png"), result.roughness());
            write(dir.resolve(base + "-height.png"), result.height());
        } catch (IOException e) {
            UiSupport.error("Could not save PBR maps", e.getMessage());
        }
    }

    private static void write(Path path, BufferedImage image) throws IOException {
        if (!ImageIO.write(image, "png", path.toFile())) {
            throw new IOException("No PNG encoder available");
        }
    }
}

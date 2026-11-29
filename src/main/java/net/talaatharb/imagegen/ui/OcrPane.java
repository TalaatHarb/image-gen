package net.talaatharb.imagegen.ui;

import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import com.google.inject.Inject;

import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.SplitPane;
import javafx.scene.control.TextArea;
import javafx.scene.image.ImageView;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import net.talaatharb.imagegen.config.AppSettings;
import net.talaatharb.imagegen.service.OcrService;

/** Reads the text in an image and shows it as editable Markdown/plain text. */
public final class OcrPane extends SplitPane {
    private final VBox controls = new VBox(10);
    private final Label status = new Label();
    private final ImageView inputPreview = new ImageView();
    private final TextArea text = new TextArea();
    private final Label info = new Label("Load an image to begin");
    private BufferedImage input;

    @Inject
    public OcrPane(TaskRunner runner, AppSettings settings, List<OcrService> services) {
        setId("ocrPane");
        setDividerPositions(0.36);
        controls.setPadding(new Insets(12));
        controls.setMinWidth(340);
        Button load = new Button("Open input image...");
        load.setId("ocrOpenButton");
        load.setOnAction(e -> {
            BufferedImage image = UiSupport.openImage(getScene().getWindow(), "Open image with text");
            if (image != null) { setInput(image); }
        });
        inputPreview.setFitWidth(280);
        inputPreview.setFitHeight(160);
        inputPreview.setPreserveRatio(true);

        ComboBox<OcrService> model = UiSupport.modelCombo(services);
        model.setId("ocrModel");
        model.setValue(services.stream().filter(s -> s.id().equals(settings.mcpOcrModel())).findFirst()
                .orElse(services.get(0)));
        model.disableProperty().bind(runner.runningProperty());
        Button download = new Button("Download model");
        download.disableProperty().bind(runner.runningProperty());
        download.setOnAction(e -> UiSupport.install(runner, model.getValue(), status));
        UiSupport.updateStatus(model.getValue(), status);
        model.valueProperty().addListener((o, old, value) -> UiSupport.updateStatus(value, status));

        Button recognize = new Button("Read text");
        recognize.setId("ocrButton");
        recognize.getStyleClass().add("primary");
        recognize.disableProperty().bind(runner.runningProperty());
        recognize.setOnAction(e -> {
            if (input == null) {
                UiSupport.error("Input image required", "Open an image first");
                return;
            }
            var source = input;
            var service = model.getValue();
            if (!UiSupport.confirmDownload(service)) { return; }
            runner.submit("Reading text with " + service.displayName(), progress -> {
                service.install(progress);
                return service.recognize(source, progress);
            }, result -> {
                UiSupport.updateStatus(service, status);
                text.setText(result.text());
                info.setText(result.text().length() + " characters, " + result.elapsed().toSeconds() + " s");
            }, error -> UiSupport.updateStatus(service, status));
        });
        controls.getChildren().addAll(load, inputPreview, model, download, status,
                new Label("OCR runs locally with llama.cpp vision-language models."), recognize);
        ScrollPane left = new ScrollPane(controls);
        left.setFitToWidth(true);

        text.setId("ocrText");
        text.setWrapText(true);
        text.setPromptText("Recognized text appears here");
        Button copy = new Button("Copy");
        copy.setId("ocrCopyButton");
        copy.disableProperty().bind(text.textProperty().isEmpty());
        copy.setOnAction(e -> {
            ClipboardContent data = new ClipboardContent();
            data.putString(text.getText());
            Clipboard.getSystemClipboard().setContent(data);
        });
        Button save = new Button("Save text...");
        save.disableProperty().bind(text.textProperty().isEmpty());
        save.setOnAction(e -> saveText());
        info.setId("ocrInfo");
        VBox bottom = new VBox(8, new HBox(8, copy, save), info);
        bottom.setPadding(new Insets(12));
        BorderPane right = new BorderPane(text);
        right.setBottom(bottom);
        getItems().addAll(left, right);
    }

    private void setInput(BufferedImage image) {
        input = image;
        inputPreview.setImage(UiSupport.toFxImage(image));
    }

    private void saveText() {
        FileChooser chooser = new FileChooser();
        chooser.setTitle("Save recognized text");
        chooser.setInitialFileName("recognized-text.md");
        chooser.getExtensionFilters().addAll(new FileChooser.ExtensionFilter("Markdown", "*.md"),
                new FileChooser.ExtensionFilter("Text", "*.txt"));
        File file = chooser.showSaveDialog(getScene().getWindow());
        if (file == null) { return; }
        try {
            Files.writeString(file.toPath(), text.getText(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            UiSupport.error("Could not save text", e.getMessage());
        }
    }
}

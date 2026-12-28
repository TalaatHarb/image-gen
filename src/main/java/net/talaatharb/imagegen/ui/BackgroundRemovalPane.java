package net.talaatharb.imagegen.ui;

import java.awt.image.BufferedImage;
import java.util.List;

import com.google.inject.Inject;

import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import net.talaatharb.imagegen.config.AppSettings;
import net.talaatharb.imagegen.service.BackgroundRemovalService;

/** Removes the background from an image and shows the transparent cutout (or its matte). */
public final class BackgroundRemovalPane extends ImageTaskPane {
    private final CheckBox showMask = new CheckBox("Show mask");
    private BufferedImage resultImage;
    private BufferedImage resultMask;
    private String resultInfo = "";
    private boolean hasResult;

    @Inject
    public BackgroundRemovalPane(TaskRunner runner, AppSettings settings, List<BackgroundRemovalService> services) {
        super(runner);
        setId("backgroundRemovalPane");
        ComboBox<BackgroundRemovalService> model = UiSupport.modelCombo(services);
        model.setId("removeBgModel");
        model.setValue(services.stream().filter(s -> s.id().equals(settings.mcpBackgroundRemovalModel()))
                .findFirst().orElse(services.get(0)));
        addModelActions(model);
        UiSupport.updateStatus(model.getValue(), status);
        model.valueProperty().addListener((o, old, value) -> UiSupport.updateStatus(value, status));

        showMask.setId("removeBgMaskCheck");
        showMask.setDisable(true);
        showMask.selectedProperty().addListener((o, old, now) -> {
            if (hasResult) {
                showResult(now ? resultMask : resultImage, resultInfo);
            }
        });
        Button remove = new Button("Remove background");
        remove.setId("removeBgButton");
        remove.getStyleClass().add("primary");
        remove.disableProperty().bind(runner.runningProperty());
        remove.setOnAction(e -> {
            if (input == null) {
                UiSupport.error("Input image required", "Open an input image first");
                return;
            }
            var source = input;
            var service = model.getValue();
            if (!UiSupport.confirmDownload(service)) {
                return;
            }
            runner.submit("Removing background with " + service.displayName(), progress -> {
                service.install(progress);
                return service.removeBackground(source, progress);
            }, result -> {
                UiSupport.updateStatus(service, status);
                resultImage = result.image();
                resultMask = result.mask();
                resultInfo = result.image().getWidth() + "x" + result.image().getHeight() + ", "
                        + result.elapsed().toSeconds() + " s";
                hasResult = true;
                showMask.setDisable(false);
                showMask.setSelected(false);
                showResult(resultImage, resultInfo);
            }, error -> UiSupport.updateStatus(service, status));
        });
        controls.getChildren().addAll(new Label("Transparent PNG output; BEN3 runs at 1024x1024 and upsamples "
                + "the matte to the original size."), showMask, remove);
    }

    @Override
    protected void setInput(BufferedImage image) {
        super.setInput(image);
        hasResult = false;
        resultImage = null;
        resultMask = null;
        showMask.setSelected(false);
        showMask.setDisable(true);
    }
}

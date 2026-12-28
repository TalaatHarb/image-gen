package net.talaatharb.imagegen.service;

import java.awt.image.BufferedImage;
import java.time.Duration;
import java.util.Objects;

/**
 * @param image   the input pixels with the predicted matte applied as alpha ({@link BufferedImage#TYPE_INT_ARGB})
 * @param mask    the foreground matte as an 8-bit grayscale image (white = foreground)
 * @param modelId {@link ImageModelService#id()} of the model that produced the matte
 * @param elapsed wall-clock time including model loading
 */
public record BackgroundRemovalResult(BufferedImage image, BufferedImage mask, String modelId, Duration elapsed) {
    public BackgroundRemovalResult {
        Objects.requireNonNull(image, "image");
        Objects.requireNonNull(mask, "mask");
    }
}

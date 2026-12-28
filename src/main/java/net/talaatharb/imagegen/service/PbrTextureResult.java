package net.talaatharb.imagegen.service;

import java.awt.image.BufferedImage;
import java.time.Duration;
import java.util.Objects;

/**
 * Maps produced from one surface image. All maps have the input dimensions.
 *
 * @param baseColor opaque RGB copy of the input surface image
 * @param normal    tangent-space normal map (OpenGL convention, +Y up), encoded as RGB
 * @param roughness 8-bit grayscale roughness map (white = rough)
 * @param height    8-bit grayscale height/displacement map (white = high)
 * @param modelId   {@link ImageModelService#id()} of the models that produced the maps
 * @param elapsed   wall-clock time including model loading
 */
public record PbrTextureResult(BufferedImage baseColor, BufferedImage normal, BufferedImage roughness,
        BufferedImage height, String modelId, Duration elapsed) {
    public PbrTextureResult {
        Objects.requireNonNull(baseColor, "baseColor");
        Objects.requireNonNull(normal, "normal");
        Objects.requireNonNull(roughness, "roughness");
        Objects.requireNonNull(height, "height");
    }
}

package net.talaatharb.imagegen.generation.onnx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import net.talaatharb.imagegen.model.HuggingFaceDownloader;
import net.talaatharb.imagegen.model.ModelStore;
import net.talaatharb.imagegen.model.ProgressListener;

/** End-to-end inference checks for the ONNX background-removal and PBR models. */
@EnabledIfSystemProperty(named = "imagegen.integration", matches = "true")
class BackgroundRemovalAndPbrIntegrationTest {
    private final ModelStore store = new ModelStore(ModelStore.defaultRoot());
    private final HuggingFaceDownloader downloader = new HuggingFaceDownloader();
    private final Path output = Path.of("target", "integration-images");

    static BufferedImage shapeOnBackground(int width, int height) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(new Color(236, 238, 240));
        g.fillRect(0, 0, width, height);
        g.setColor(new Color(180, 40, 40));
        g.fillOval(width / 4, height / 4, width / 2, height / 2);
        g.dispose();
        return image;
    }

    @Test
    void ben3RemovesBackground() throws Exception {
        var service = new Ben3OnnxBackgroundRemovalService(store, downloader);
        if (!service.isInstalled()) {
            service.install(ProgressListener.NONE);
        }
        assertTrue(service.isInstalled());
        BufferedImage source = shapeOnBackground(400, 300);
        var result = service.removeBackground(source, ProgressListener.NONE);
        assertEquals(400, result.image().getWidth());
        assertEquals(300, result.image().getHeight());
        assertEquals(BufferedImage.TYPE_INT_ARGB, result.image().getType());
        assertNotNull(result.mask());
        int centerAlpha = (result.image().getRGB(200, 150) >>> 24) & 255;
        int cornerAlpha = (result.image().getRGB(5, 5) >>> 24) & 255;
        System.out.println("BEN3 center alpha=" + centerAlpha + " corner alpha=" + cornerAlpha
                + " elapsed=" + result.elapsed());
        assertTrue(centerAlpha > 128, "center alpha was " + centerAlpha);
        assertTrue(cornerAlpha < 128, "corner alpha was " + cornerAlpha);
        Files.createDirectories(output);
        javax.imageio.ImageIO.write(result.image(), "png", output.resolve("ben3-cutout.png").toFile());
    }

    @Test
    void pbrifyCreatesAllMaps() throws Exception {
        var service = new OnnxPbrTextureService(store, downloader);
        if (!service.isInstalled()) {
            service.install(ProgressListener.NONE);
        }
        assertTrue(service.isInstalled());
        // Larger than one 512x512 tile in both directions, exercising feathered tile blending.
        BufferedImage source = new BufferedImage(700, 600, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < source.getHeight(); y++) {
            for (int x = 0; x < source.getWidth(); x++) {
                int v = (x * 3 + y * 5) % 256;
                source.setRGB(x, y, (v << 16) | ((v / 2) << 8) | (255 - v));
            }
        }
        var result = service.createPbrMaps(source, ProgressListener.NONE);
        assertEquals(700, result.baseColor().getWidth());
        assertEquals(600, result.normal().getHeight());
        assertEquals(BufferedImage.TYPE_INT_RGB, result.normal().getType());
        assertEquals(BufferedImage.TYPE_BYTE_GRAY, result.roughness().getType());
        assertEquals(BufferedImage.TYPE_BYTE_GRAY, result.height().getType());
        int distinctNormal = 0;
        int previous = -1;
        for (int x = 0; x < 700; x++) {
            int rgb = result.normal().getRGB(x, 110);
            if (rgb != previous) {
                distinctNormal++;
                previous = rgb;
            }
        }
        System.out.println("PBR distinct normal colors across row=" + distinctNormal + " elapsed=" + result.elapsed());
        assertTrue(distinctNormal > 1);
        assertTrue(distinctValues(result.roughness()) > 1, "roughness map is flat");
        assertTrue(distinctValues(result.height()) > 1, "height map is flat");
        Files.createDirectories(output);
        javax.imageio.ImageIO.write(result.normal(), "png", output.resolve("pbr-normal.png").toFile());
        javax.imageio.ImageIO.write(result.roughness(), "png", output.resolve("pbr-roughness.png").toFile());
        javax.imageio.ImageIO.write(result.height(), "png", output.resolve("pbr-height.png").toFile());
    }

    private static int distinctValues(BufferedImage image) {
        boolean[] seen = new boolean[256];
        int count = 0;
        var raster = image.getRaster();
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                int value = raster.getSample(x, y, 0);
                if (!seen[value]) {
                    seen[value] = true;
                    count++;
                }
            }
        }
        return count;
    }
}

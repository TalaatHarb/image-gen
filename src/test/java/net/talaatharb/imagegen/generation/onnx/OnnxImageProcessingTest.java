package net.talaatharb.imagegen.generation.onnx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.talaatharb.imagegen.model.HuggingFaceDownloader;
import net.talaatharb.imagegen.model.ModelStore;
import net.talaatharb.imagegen.model.ProgressListener;
import net.talaatharb.imagegen.service.ImageServiceException;

/** Pure preprocessing/postprocessing checks for the BEN3 and PBRify ONNX services (no models needed). */
class OnnxImageProcessingTest {
    @TempDir Path dir;

    @Test
    void ben3SelectsHighestScoringMaskAndRejectsShortOutputs() {
        float[] scores = {0.1f, 2.5f, 1.2f};
        float[] masks = {0, 0, 0, 1, 1, 1, 0, 0, 0};
        float[] selected = Ben3OnnxBackgroundRemovalService.selectMask(masks, scores, 3, 3);
        assertEquals(1f, selected[0]);
        assertEquals(1f, selected[2]);

        float[] tied = Ben3OnnxBackgroundRemovalService.selectMask(masks, new float[] {1, 1, 0.5f}, 3, 3);
        assertEquals(0f, tied[0]);

        assertThrows(ImageServiceException.class,
                () -> Ben3OnnxBackgroundRemovalService.selectMask(new float[8], scores, 3, 3));
        assertThrows(ImageServiceException.class,
                () -> Ben3OnnxBackgroundRemovalService.selectMask(masks, new float[2], 3, 3));
    }

    @Test
    void ben3ResizesBilinearlyWithAlignCornersFalse() {
        float[] src = {0, 1, 1, 0};
        float[] scaled = Ben3OnnxBackgroundRemovalService.resizeBilinear(src, 2, 2, 4, 4);
        assertEquals(16, scaled.length);
        assertEquals(0f, scaled[0], 1e-6f);
        // Coordinates (1,1) map to (0.25, 0.25) in source space, giving 0.375.
        assertEquals(0.375f, scaled[1 * 4 + 1], 1e-6f);
        assertEquals(0.375f, scaled[2 * 4 + 2], 1e-6f);
        assertEquals(0f, scaled[3 * 4 + 3], 1e-6f);

        float[] same = Ben3OnnxBackgroundRemovalService.resizeBilinear(src, 2, 2, 2, 2);
        assertEquals(0f, same[0], 1e-6f);
        assertEquals(1f, same[1], 1e-6f);
        float[] single = Ben3OnnxBackgroundRemovalService.resizeBilinear(new float[] {0.7f}, 1, 1, 2, 2);
        for (float value : single) {
            assertEquals(0.7f, value, 1e-6f);
        }
    }

    @Test
    void ben3PacksNchwAndKeepsRgbWhenApplyingAlpha() {
        BufferedImage image = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, 0x00112233);
        float[] nchw = Ben3OnnxBackgroundRemovalService.toNchw(image, 1);
        assertEquals(0x11 / 255f, nchw[0], 1e-6f);
        assertEquals(0x22 / 255f, nchw[1], 1e-6f);
        assertEquals(0x33 / 255f, nchw[2], 1e-6f);

        BufferedImage cutout = Ben3OnnxBackgroundRemovalService.applyMask(image, new float[] {0.5f});
        assertEquals(BufferedImage.TYPE_INT_ARGB, cutout.getType());
        assertEquals(0x80112233, cutout.getRGB(0, 0));
        BufferedImage clipped = Ben3OnnxBackgroundRemovalService.applyMask(image, new float[] {2f});
        assertEquals(0xFF112233, clipped.getRGB(0, 0));
        BufferedImage mask = Ben3OnnxBackgroundRemovalService.maskImage(new float[] {0f, 1f}, 2, 1);
        assertEquals(0, mask.getRaster().getSample(0, 0, 0));
        assertEquals(255, mask.getRaster().getSample(1, 0, 0));
    }

    @Test
    void pbrTilingCoversImageWithFeatheredOverlap() {
        int[] single = OnnxPbrTextureService.tileStarts(400, 512, 32);
        assertEquals(1, single.length);
        assertEquals(0, single[0]);
        int[] starts = OnnxPbrTextureService.tileStarts(1024, 512, 32);
        assertTrue(starts.length >= 2);
        assertEquals(0, starts[0]);
        assertEquals(1024 - 512, starts[starts.length - 1]);
        for (int i = 1; i < starts.length; i++) {
            assertTrue(starts[i] > starts[i - 1]);
        }
        int[] small = OnnxPbrTextureService.tileStarts(513, 512, 32);
        assertEquals(0, small[0]);
        assertEquals(1, small[small.length - 1]);

        assertEquals(1f, OnnxPbrTextureService.feather(0, 100, 0));
        assertEquals(1f / 16f, OnnxPbrTextureService.feather(0, 100, 16), 1e-6f);
        assertEquals(1f, OnnxPbrTextureService.feather(16, 100, 16), 1e-6f);
        assertEquals(1f, OnnxPbrTextureService.feather(99, 100, 16) * 16, 1e-6f);
    }

    @Test
    void pbrPacksTilesAndDecodesMaps() {
        int[] pixels = {0xFFFF0000, 0xFF00FF00, 0xFF0000FF, 0xFF808080};
        float[] tile = OnnxPbrTextureService.packTile(pixels, 2, 0, 0, 2, 2);
        assertEquals(1f, tile[0], 1e-6f);
        assertEquals(0f, tile[1], 1e-6f);
        assertEquals(128 / 255f, tile[3], 1e-6f);
        assertEquals(0f, tile[4], 1e-6f);
        assertEquals(1f, tile[4 + 1], 1e-6f);
        assertEquals(1f, tile[8 + 2], 1e-6f);

        BufferedImage normal = OnnxPbrTextureService.decodeNormal(
                new float[] {0.5f, 0.5f, 1f, 0.5f, 0.5f, 0.5f, 1f, 0.5f, 0.5f}, 3, 1);
        assertEquals(0xFF8080FF, normal.getRGB(0, 0));
        assertEquals(0xFF8080FF, normal.getRGB(1, 0));
        int tilted = normal.getRGB(2, 0);
        assertEquals(255, (tilted >> 16) & 255);
        assertEquals(128, (tilted >> 8) & 255);
        assertEquals(128, tilted & 255);

        float[] data = {1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f};
        BufferedImage gray = OnnxPbrTextureService.decodeGrayscale(data, 3, 1);
        assertEquals(76, gray.getRaster().getSample(0, 0, 0));
        assertEquals(150, gray.getRaster().getSample(1, 0, 0));
        assertEquals(29, gray.getRaster().getSample(2, 0, 0));
    }

    @Test
    void servicesReportMissingModelsBeforeLoading() {
        var store = new ModelStore(dir);
        var downloader = new HuggingFaceDownloader();
        var ben3 = new Ben3OnnxBackgroundRemovalService(store, downloader);
        assertEquals("ben3", ben3.id());
        assertEquals(Ben3OnnxBackgroundRemovalService.MODEL_BYTES, ben3.missingDownloadBytes());
        assertTrue(!ben3.isInstalled());
        assertThrows(ImageServiceException.class,
                () -> ben3.removeBackground(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), ProgressListener.NONE));
        assertThrows(IllegalArgumentException.class, () -> ben3.removeBackground(null, ProgressListener.NONE));

        var pbr = new OnnxPbrTextureService(store, downloader);
        assertEquals("pbrify-remix", pbr.id());
        assertEquals(3 * 1_640_690L, pbr.missingDownloadBytes());
        assertTrue(!pbr.isInstalled());
        assertThrows(ImageServiceException.class,
                () -> pbr.createPbrMaps(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), ProgressListener.NONE));
        assertThrows(IllegalArgumentException.class, () -> pbr.createPbrMaps(null, ProgressListener.NONE));
    }
}

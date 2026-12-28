package net.talaatharb.imagegen.generation.onnx;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.FloatBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import net.talaatharb.imagegen.model.GpuRuntime;
import net.talaatharb.imagegen.model.HuggingFaceDownloader;
import net.talaatharb.imagegen.model.HuggingFaceDownloader.RemoteFile;
import net.talaatharb.imagegen.model.ModelStore;
import net.talaatharb.imagegen.model.Onnx;
import net.talaatharb.imagegen.model.ProgressListener;
import net.talaatharb.imagegen.service.BackgroundRemovalResult;
import net.talaatharb.imagegen.service.BackgroundRemovalService;
import net.talaatharb.imagegen.service.ImageServiceException;

/**
 * Background removal with PramaLLC's BEN3 ONNX graph (MIT license). The graph expects a dynamic batch of 1024x1024
 * RGB images scaled to [0, 1]; ImageNet normalization is part of the graph. It returns three foreground hypotheses
 * ({@code masks}, already sigmoid probabilities) and their ranking scores ({@code scores}). The highest-scoring mask
 * is upsampled bilinearly to the original size and applied as the alpha channel. See {@code ben3.onnx.py} in the
 * upstream repository.
 */
public final class Ben3OnnxBackgroundRemovalService implements BackgroundRemovalService {
    public static final String ID = "ben3";
    public static final int INPUT_SIZE = 1024;
    private static final String REPO = "PramaLLC/BEN3";
    private static final String FILE = "ben3.onnx";
    static final long MODEL_BYTES = 431_727_379L;
    private static final int HYPOTHESES = 3;

    private final Path directory;
    private final HuggingFaceDownloader downloader;
    private OrtSession session;
    private boolean loadedGpu;

    public Ben3OnnxBackgroundRemovalService(ModelStore store, HuggingFaceDownloader downloader) {
        this.directory = store.directory("hf").resolve(REPO.replace("/", "--"));
        this.downloader = downloader;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String displayName() {
        return "BEN3";
    }

    @Override
    public String description() {
        return "BEN3 background removal by PramaLLC (MIT license). About 432 MB download; runs at 1024x1024 on "
                + "the CPU or DirectML and upsamples the matte to the original size.";
    }

    List<RemoteFile> files() {
        return List.of(new RemoteFile(REPO, FILE, directory.resolve(FILE)));
    }

    @Override
    public boolean isInstalled() {
        return HuggingFaceDownloader.allPresent(files());
    }

    @Override
    public void install(ProgressListener progress) throws IOException {
        downloader.ensure(files(), progress);
    }

    @Override
    public long missingDownloadBytes() {
        return HuggingFaceDownloader.allPresent(files()) ? 0 : MODEL_BYTES;
    }

    private void load() throws OrtException {
        boolean gpu = GpuRuntime.isEnabled();
        if (session != null && loadedGpu == gpu) {
            return;
        }
        close();
        session = Onnx.openAccelerated(directory.resolve(FILE), OrtSession.SessionOptions.OptLevel.EXTENDED_OPT);
        loadedGpu = gpu;
    }

    @Override
    public synchronized BackgroundRemovalResult removeBackground(BufferedImage image, ProgressListener progress) {
        if (image == null) {
            throw new IllegalArgumentException("Input image is required");
        }
        if (!isInstalled()) {
            throw new ImageServiceException(displayName() + " is not downloaded yet");
        }
        long started = System.nanoTime();
        try {
            load();
            progress.checkCancelled();
            progress.update("Preparing image", 0.05);
            int width = image.getWidth();
            int height = image.getHeight();
            float[] input = toNchw(image, INPUT_SIZE);
            progress.update("Removing background with " + displayName(), 0.15);
            float[] masks;
            float[] scores;
            String inputName = session.getInputNames().iterator().next();
            try (OnnxTensor tensor = OnnxTensor.createTensor(Onnx.env(), FloatBuffer.wrap(input),
                    new long[] {1, 3, INPUT_SIZE, INPUT_SIZE});
                    OrtSession.Result result = session.run(java.util.Map.of(inputName, tensor))) {
                OnnxValue maskValue = result.get("masks").orElseGet(() -> result.get(0));
                OnnxValue scoreValue = result.get("scores").orElseGet(() -> result.get(1));
                masks = floats(maskValue);
                scores = floats(scoreValue);
            }
            progress.checkCancelled();
            progress.update("Refining mask", 0.85);
            float[] selected = selectMask(masks, scores, HYPOTHESES, INPUT_SIZE * INPUT_SIZE);
            float[] matte = resizeBilinear(selected, INPUT_SIZE, INPUT_SIZE, width, height);
            BufferedImage mask = maskImage(matte, width, height);
            BufferedImage cutout = applyMask(image, matte);
            progress.update("Done", 1);
            return new BackgroundRemovalResult(cutout, mask, id(), Duration.ofNanos(System.nanoTime() - started));
        } catch (OrtException e) {
            throw new ImageServiceException("Background removal failed: " + e.getMessage(), e);
        }
    }

    private static float[] floats(OnnxValue value) {
        FloatBuffer buffer = ((OnnxTensor) value).getFloatBuffer();
        float[] data = new float[buffer.remaining()];
        buffer.get(data);
        return data;
    }

    /** Packs the image resized to {@code size x size} as planar NCHW floats in [0, 1], ignoring any alpha channel. */
    static float[] toNchw(BufferedImage image, int size) {
        BufferedImage rgb = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
        int[] source = image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth());
        for (int i = 0; i < source.length; i++) {
            source[i] &= 0xFFFFFF;
        }
        rgb.setRGB(0, 0, image.getWidth(), image.getHeight(), source, 0, image.getWidth());
        BufferedImage resized = rgb;
        if (rgb.getWidth() != size || rgb.getHeight() != size) {
            resized = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = resized.createGraphics();
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.drawImage(rgb, 0, 0, size, size, null);
            } finally {
                g.dispose();
            }
        }
        int plane = size * size;
        int[] pixels = resized.getRGB(0, 0, size, size, null, 0, size);
        float[] data = new float[3 * plane];
        for (int i = 0; i < plane; i++) {
            int rgbPixel = pixels[i];
            data[i] = ((rgbPixel >> 16) & 255) / 255f;
            data[plane + i] = ((rgbPixel >> 8) & 255) / 255f;
            data[2 * plane + i] = (rgbPixel & 255) / 255f;
        }
        return data;
    }

    /** Picks the highest-scoring hypothesis and returns its {@code plane}-long probability map. */
    static float[] selectMask(float[] masks, float[] scores, int hypotheses, int plane) {
        if (masks.length < (long) hypotheses * plane || scores.length < hypotheses) {
            throw new ImageServiceException("Unexpected BEN3 output shape: expected " + hypotheses
                    + " masks of " + plane + " pixels");
        }
        int best = 0;
        for (int i = 1; i < hypotheses; i++) {
            if (scores[i] > scores[best]) {
                best = i;
            }
        }
        float[] selected = new float[plane];
        System.arraycopy(masks, best * plane, selected, 0, plane);
        return selected;
    }

    /** Bilinear resize with PyTorch's {@code align_corners=False} coordinate mapping. */
    static float[] resizeBilinear(float[] src, int srcWidth, int srcHeight, int width, int height) {
        if (srcWidth == width && srcHeight == height) {
            return src.clone();
        }
        float[] dst = new float[width * height];
        double scaleX = (double) srcWidth / width;
        double scaleY = (double) srcHeight / height;
        for (int y = 0; y < height; y++) {
            double fy = (y + 0.5) * scaleY - 0.5;
            int y0 = (int) Math.floor(fy);
            double wy = fy - y0;
            int ya = clamp(y0, 0, srcHeight - 1);
            int yb = clamp(y0 + 1, 0, srcHeight - 1);
            for (int x = 0; x < width; x++) {
                double fx = (x + 0.5) * scaleX - 0.5;
                int x0 = (int) Math.floor(fx);
                double wx = fx - x0;
                int xa = clamp(x0, 0, srcWidth - 1);
                int xb = clamp(x0 + 1, 0, srcWidth - 1);
                double top = src[ya * srcWidth + xa] * (1 - wx) + src[ya * srcWidth + xb] * wx;
                double bottom = src[yb * srcWidth + xa] * (1 - wx) + src[yb * srcWidth + xb] * wx;
                dst[y * width + x] = (float) (top * (1 - wy) + bottom * wy);
            }
        }
        return dst;
    }

    /** Grayscale 8-bit foreground mask (white = foreground). */
    static BufferedImage maskImage(float[] values, int width, int height) {
        BufferedImage mask = new BufferedImage(width, height, BufferedImage.TYPE_BYTE_GRAY);
        var raster = mask.getRaster();
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                raster.setSample(x, y, 0, toByte(values[y * width + x]));
            }
        }
        return mask;
    }

    /** Keeps the input RGB pixels and writes the matte probabilities to the alpha channel. */
    static BufferedImage applyMask(BufferedImage image, float[] values) {
        int width = image.getWidth();
        int height = image.getHeight();
        int[] source = image.getRGB(0, 0, width, height, null, 0, width);
        int[] pixels = new int[source.length];
        for (int i = 0; i < source.length; i++) {
            pixels[i] = (toByte(values[i]) << 24) | (source[i] & 0xFFFFFF);
        }
        BufferedImage result = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        result.setRGB(0, 0, width, height, pixels, 0, width);
        return result;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    static int toByte(float value) {
        return Math.round(Math.max(0f, Math.min(1f, value)) * 255f);
    }

    @Override
    public synchronized void close() {
        Onnx.closeQuietly(session);
        session = null;
    }
}

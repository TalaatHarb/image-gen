package net.talaatharb.imagegen.generation.onnx;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.FloatBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import net.talaatharb.imagegen.model.GpuRuntime;
import net.talaatharb.imagegen.model.HuggingFaceDownloader;
import net.talaatharb.imagegen.model.HuggingFaceDownloader.RemoteFile;
import net.talaatharb.imagegen.model.ModelStore;
import net.talaatharb.imagegen.model.Onnx;
import net.talaatharb.imagegen.model.ProgressListener;
import net.talaatharb.imagegen.service.ImageServiceException;
import net.talaatharb.imagegen.service.PbrTextureResult;
import net.talaatharb.imagegen.service.PbrTextureService;

/**
 * PBR map synthesis with the CC0 PBRify_Remix SPAN ONNX models (normal, roughness, height) exported by
 * QtMeshEditor. Each model maps a {@code 1x3xHxW} RGB tile in [0, 1] to a {@code 1x3xHxW} float output; large
 * textures are processed in overlapping feathered tiles. The normal is renormalized into tangent space (OpenGL
 * convention, +Y up), and the roughness/height outputs are reduced to Rec.601 luminance.
 */
public final class OnnxPbrTextureService implements PbrTextureService {
    public static final String ID = "pbrify-remix";
    private static final String REPO = "fernandotonon/QtMeshEditor-pbrify-onnx";
    static final String NORMAL_FILE = "1x-PBRify_NormalV3.onnx";
    static final String ROUGHNESS_FILE = "1x-PBRify_RoughnessV2.onnx";
    static final String HEIGHT_FILE = "1x-PBRify_Height.onnx";
    private static final long FILE_BYTES = 1_640_690L;
    /** Tiles keep memory bounded on large textures; the overlap is feathered to hide seams. */
    static final int TILE_SIZE = 512;
    static final int TILE_OVERLAP = 32;

    private final Path directory;
    private final HuggingFaceDownloader downloader;
    private OrtSession normalSession;
    private OrtSession roughnessSession;
    private OrtSession heightSession;
    private boolean loadedGpu;

    public OnnxPbrTextureService(ModelStore store, HuggingFaceDownloader downloader) {
        this.directory = store.directory("hf").resolve(REPO.replace("/", "--"));
        this.downloader = downloader;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String displayName() {
        return "PBRify Remix (normal, roughness, height)";
    }

    @Override
    public String description() {
        return "PBRify Remix ONNX models (CC0): tangent-space normal, roughness and height from a surface image. "
                + "About 4.7 MB download; runs on the CPU or DirectML.";
    }

    List<RemoteFile> files() {
        return List.of(
                new RemoteFile(REPO, NORMAL_FILE, directory.resolve(NORMAL_FILE)),
                new RemoteFile(REPO, ROUGHNESS_FILE, directory.resolve(ROUGHNESS_FILE)),
                new RemoteFile(REPO, HEIGHT_FILE, directory.resolve(HEIGHT_FILE)));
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
        return files().stream().filter(f -> !java.nio.file.Files.isRegularFile(f.target())).count() * FILE_BYTES;
    }

    private void load(ProgressListener progress) throws OrtException {
        boolean gpu = GpuRuntime.isEnabled();
        if (normalSession != null && roughnessSession != null && heightSession != null && loadedGpu == gpu) {
            return;
        }
        close();
        progress.update("Loading PBRify normal model", 0.01);
        try {
            normalSession = Onnx.openAccelerated(directory.resolve(NORMAL_FILE));
            progress.update("Loading PBRify roughness model", 0.03);
            roughnessSession = Onnx.openAccelerated(directory.resolve(ROUGHNESS_FILE));
            progress.update("Loading PBRify height model", 0.05);
            heightSession = Onnx.openAccelerated(directory.resolve(HEIGHT_FILE));
            loadedGpu = gpu;
        } catch (OrtException | RuntimeException e) {
            close();
            throw e;
        }
    }

    @Override
    public synchronized PbrTextureResult createPbrMaps(BufferedImage image, ProgressListener progress) {
        if (image == null) {
            throw new IllegalArgumentException("Input image is required");
        }
        if (!isInstalled()) {
            throw new ImageServiceException(displayName() + " is not downloaded yet");
        }
        long started = System.nanoTime();
        try {
            load(progress);
            progress.checkCancelled();
            int width = image.getWidth();
            int height = image.getHeight();
            int[] pixels = opaquePixels(image);
            BufferedImage baseColor = rgbImage(pixels, width, height);
            BufferedImage normal = decodeNormal(runMap(normalSession, pixels, width, height, "normal",
                    progress.slice(0.08, 0.4)), width, height);
            progress.checkCancelled();
            BufferedImage roughness = decodeGrayscale(runMap(roughnessSession, pixels, width, height, "roughness",
                    progress.slice(0.4, 0.7)), width, height);
            progress.checkCancelled();
            BufferedImage heightMap = decodeGrayscale(runMap(heightSession, pixels, width, height, "height",
                    progress.slice(0.7, 0.96)), width, height);
            progress.checkCancelled();
            progress.update("Building material maps", 0.97);
            PbrTextureResult result = new PbrTextureResult(baseColor, normal, roughness, heightMap, id(),
                    Duration.ofNanos(System.nanoTime() - started));
            progress.update("Done", 1);
            return result;
        } catch (OrtException e) {
            throw new ImageServiceException("PBR map creation failed: " + e.getMessage(), e);
        }
    }

    private static int[] opaquePixels(BufferedImage image) {
        int width = image.getWidth();
        int height = image.getHeight();
        int[] pixels = image.getRGB(0, 0, width, height, null, 0, width);
        for (int i = 0; i < pixels.length; i++) {
            pixels[i] &= 0xFFFFFF;
        }
        return pixels;
    }

    private static BufferedImage rgbImage(int[] pixels, int width, int height) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, width, height, pixels, 0, width);
        return image;
    }

    /** Runs one model over the whole image in overlapping tiles and returns planar {@code [3, H, W]} floats. */
    private static float[] runMap(OrtSession session, int[] pixels, int width, int height, String mapName,
            ProgressListener progress) throws OrtException {
        int plane = width * height;
        float[] acc = new float[3 * plane];
        float[] weights = new float[plane];
        int[] xs = tileStarts(width, TILE_SIZE, TILE_OVERLAP);
        int[] ys = tileStarts(height, TILE_SIZE, TILE_OVERLAP);
        int total = xs.length * ys.length;
        int done = 0;
        String inputName = session.getInputNames().iterator().next();
        for (int ty : ys) {
            for (int tx : xs) {
                progress.checkCancelled();
                int tw = Math.min(TILE_SIZE, width - tx);
                int th = Math.min(TILE_SIZE, height - ty);
                float[] input = packTile(pixels, width, tx, ty, tw, th);
                float[] output;
                try (OnnxTensor tensor = OnnxTensor.createTensor(Onnx.env(), FloatBuffer.wrap(input),
                        new long[] {1, 3, th, tw});
                        OrtSession.Result result = session.run(Map.of(inputName, tensor))) {
                    OnnxTensor out = (OnnxTensor) result.get(0);
                    long[] shape = out.getInfo().getShape();
                    if (shape.length != 4 || shape[1] != 3 || shape[2] != th || shape[3] != tw) {
                        throw new ImageServiceException(mapName + " model returned an unexpected shape "
                                + java.util.Arrays.toString(shape));
                    }
                    FloatBuffer buffer = out.getFloatBuffer();
                    output = new float[buffer.remaining()];
                    buffer.get(output);
                }
                if (output.length < 3L * tw * th) {
                    throw new ImageServiceException(mapName + " model returned too few values");
                }
                int tilePlane = tw * th;
                for (int y = 0; y < th; y++) {
                    float wy = feather(y, th, TILE_OVERLAP);
                    int row = (ty + y) * width + tx;
                    for (int x = 0; x < tw; x++) {
                        float weight = wy * feather(x, tw, TILE_OVERLAP);
                        int gi = row + x;
                        int ti = y * tw + x;
                        weights[gi] += weight;
                        acc[gi] += output[ti] * weight;
                        acc[plane + gi] += output[tilePlane + ti] * weight;
                        acc[2 * plane + gi] += output[2 * tilePlane + ti] * weight;
                    }
                }
                done++;
                progress.update("Generating " + mapName + " map (" + done + " of " + total + ")",
                        done / (double) total);
            }
        }
        for (int i = 0; i < plane; i++) {
            float weight = weights[i] > 1e-6f ? weights[i] : 1f;
            acc[i] /= weight;
            acc[plane + i] /= weight;
            acc[2 * plane + i] /= weight;
        }
        return acc;
    }

    /** Start offsets of full tiles that cover {@code length}; the last tile ends flush with the edge. */
    static int[] tileStarts(int length, int tile, int overlap) {
        if (length <= tile) {
            return new int[] {0};
        }
        int step = Math.max(1, tile - overlap);
        int count = Math.max(2, (int) Math.ceil((length - overlap) / (double) step));
        int[] starts = new int[count];
        for (int i = 0; i < count; i++) {
            starts[i] = (int) Math.round(i * (length - tile) / (double) (count - 1));
        }
        return starts;
    }

    /** Linear feather weight: 0 at the tile edge, 1 in the interior. */
    static float feather(int index, int length, int overlap) {
        if (overlap <= 0) {
            return 1f;
        }
        int band = Math.min(overlap, length);
        return Math.min(1f, Math.min((index + 1f) / band, (length - index) / (float) band));
    }

    /** Packs a tile of opaque ARGB pixels as planar NCHW floats in [0, 1]. */
    static float[] packTile(int[] pixels, int stride, int x0, int y0, int width, int height) {
        int plane = width * height;
        float[] data = new float[3 * plane];
        for (int y = 0; y < height; y++) {
            int row = (y0 + y) * stride + x0;
            for (int x = 0; x < width; x++) {
                int rgb = pixels[row + x];
                int i = y * width + x;
                data[i] = ((rgb >> 16) & 255) / 255f;
                data[plane + i] = ((rgb >> 8) & 255) / 255f;
                data[2 * plane + i] = (rgb & 255) / 255f;
            }
        }
        return data;
    }

    /**
     * Decodes the model normal ({@code [0, 1]} encoding of xyz in {@code [-1, 1]}) into an RGB tangent-space
     * normal map, normalizing the vector and keeping Z positive.
     */
    static BufferedImage decodeNormal(float[] data, int width, int height) {
        int plane = width * height;
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        int[] pixels = new int[plane];
        for (int i = 0; i < plane; i++) {
            float nx = data[i] * 2f - 1f;
            float ny = data[plane + i] * 2f - 1f;
            float nz = data[2 * plane + i] * 2f - 1f;
            float length = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (length < 1e-6f) {
                nx = 0f;
                ny = 0f;
                nz = 1f;
                length = 1f;
            }
            nx /= length;
            ny /= length;
            nz = Math.abs(nz / length);
            int r = toByte(nx * 0.5f + 0.5f);
            int g = toByte(ny * 0.5f + 0.5f);
            int b = toByte(nz * 0.5f + 0.5f);
            pixels[i] = (r << 16) | (g << 8) | b;
        }
        image.setRGB(0, 0, width, height, pixels, 0, width);
        return image;
    }

    /** Reduces a 3-channel planar output to Rec.601 luminance as an 8-bit grayscale image. */
    static BufferedImage decodeGrayscale(float[] data, int width, int height) {
        int plane = width * height;
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_BYTE_GRAY);
        var raster = image.getRaster();
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int i = y * width + x;
                float value = 0.299f * data[i] + 0.587f * data[plane + i] + 0.114f * data[2 * plane + i];
                raster.setSample(x, y, 0, toByte(value));
            }
        }
        return image;
    }

    private static int toByte(float value) {
        return Math.round(Math.max(0f, Math.min(1f, value)) * 255f);
    }

    @Override
    public synchronized void close() {
        Onnx.closeQuietly(normalSession, roughnessSession, heightSession);
        normalSession = null;
        roughnessSession = null;
        heightSession = null;
    }
}

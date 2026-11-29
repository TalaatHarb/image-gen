package net.talaatharb.imagegen.generation.llamacpp;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import javax.imageio.ImageIO;

import net.talaatharb.imagegen.model.HuggingFaceDownloader;
import net.talaatharb.imagegen.model.HuggingFaceDownloader.RemoteFile;
import net.talaatharb.imagegen.model.ModelStore;
import net.talaatharb.imagegen.model.ProgressListener;
import net.talaatharb.imagegen.service.ImageServiceException;
import net.talaatharb.imagegen.service.OcrResult;
import net.talaatharb.imagegen.service.OcrService;

/** OCR with a GGUF vision-language model served by llama.cpp. */
public final class LlamaCppOcrService implements OcrService {
    /** The tested OCRia-1 setup resizes pages to at most about 4.1 megapixels. */
    static final long MAX_PIXELS = 4_100_000;
    private static final long ENGINE_BYTES = 40L << 20;
    private static final Pattern THINK = Pattern.compile("(?s)<think>.*?</think>");
    private static final Pattern FENCE = Pattern.compile("(?s)```markdown\\n(.*?)(?:\\n```|$)");

    private final LlamaCppOcrModel model;
    private final LlamaCppEngine engine;
    private final HuggingFaceDownloader downloader;
    private final Path directory;

    public LlamaCppOcrService(LlamaCppOcrModel model, LlamaCppEngine engine, ModelStore store,
            HuggingFaceDownloader downloader) {
        this.model = model;
        this.engine = engine;
        this.downloader = downloader;
        this.directory = store.directory("ocr").resolve(model.id());
    }

    @Override public String id() { return model.id(); }
    @Override public String displayName() { return model.name(); }
    @Override public String description() {
        return model.description() + " " + (model.bytes() >> 20) + " MB download.";
    }

    List<RemoteFile> files() {
        List<RemoteFile> files = new ArrayList<>();
        files.add(new RemoteFile(model.repo(), model.revision(), model.modelFile(), directory.resolve(model.modelFile())));
        files.add(new RemoteFile(model.repo(), model.revision(), model.mmprojFile(), directory.resolve(model.mmprojFile())));
        if (model.promptFile() != null) {
            files.add(new RemoteFile(model.repo(), model.revision(), model.promptFile(), directory.resolve(model.promptFile())));
        }
        return files;
    }

    @Override public boolean isInstalled() {
        return engine.isInstalled() && isModelInstalled();
    }

    @Override public boolean isModelInstalled() { return HuggingFaceDownloader.allPresent(files()); }
    @Override public void installRuntime(ProgressListener progress) throws IOException { engine.install(progress); }

    @Override public long missingDownloadBytes() {
        return (engine.isInstalled() ? 0 : ENGINE_BYTES) + (HuggingFaceDownloader.allPresent(files()) ? 0 : model.bytes());
    }

    @Override public void install(ProgressListener progress) throws IOException {
        engine.install(progress.slice(0, 0.05));
        downloader.ensure(files(), progress.slice(0.05, 1));
    }

    @Override public OcrResult recognize(BufferedImage image, ProgressListener progress) {
        if (image == null) {
            throw new IllegalArgumentException("Input image is required");
        }
        if (!isInstalled()) {
            throw new ImageServiceException(displayName() + " is not downloaded yet");
        }
        long started = System.nanoTime();
        try {
            String system = model.promptFile() == null ? null
                    : Files.readString(directory.resolve(model.promptFile()), StandardCharsets.UTF_8);
            var request = new LlamaCppEngine.ChatRequest(directory.resolve(model.modelFile()),
                    directory.resolve(model.mmprojFile()), system, model.userText(), png(limit(image)),
                    model.contextSize(), model.maxTokens());
            String text = clean(engine.chat(request, progress));
            return new OcrResult(text, id(), Duration.ofNanos(System.nanoTime() - started));
        } catch (IOException e) {
            throw new ImageServiceException("OCR failed: " + e.getMessage(), e);
        }
    }

    /** Removes reasoning output and the Markdown fence OCRia wraps its transcription in. */
    static String clean(String reply) {
        String text = THINK.matcher(reply).replaceAll("");
        var fenced = FENCE.matcher(text);
        if (fenced.find()) {
            text = fenced.group(1);
        }
        return text.strip();
    }

    static BufferedImage limit(BufferedImage image) {
        long pixels = (long) image.getWidth() * image.getHeight();
        double scale = pixels > MAX_PIXELS ? Math.sqrt((double) MAX_PIXELS / pixels) : 1;
        BufferedImage rgb = new BufferedImage(Math.max(1, (int) (image.getWidth() * scale)),
                Math.max(1, (int) (image.getHeight() * scale)), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = rgb.createGraphics();
        try {
            g.setColor(java.awt.Color.WHITE);
            g.fillRect(0, 0, rgb.getWidth(), rgb.getHeight());
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.drawImage(image, 0, 0, rgb.getWidth(), rgb.getHeight(), null);
        } finally {
            g.dispose();
        }
        return rgb;
    }

    private static byte[] png(BufferedImage image) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!ImageIO.write(image, "png", out)) {
            throw new IOException("No PNG encoder available");
        }
        return out.toByteArray();
    }
}

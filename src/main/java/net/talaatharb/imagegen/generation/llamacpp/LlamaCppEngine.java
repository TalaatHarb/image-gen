package net.talaatharb.imagegen.generation.llamacpp;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import net.talaatharb.imagegen.model.HuggingFaceDownloader;
import net.talaatharb.imagegen.model.ModelStore;
import net.talaatharb.imagegen.model.ProgressListener;
import net.talaatharb.imagegen.config.AppSettings;
import net.talaatharb.imagegen.generation.sdcpp.WindowsVulkanDrivers;
import net.talaatharb.imagegen.service.ImageServiceException;

/**
 * Runs the prebuilt llama.cpp {@code llama-server} for vision-language models. The release archive for the current
 * platform is downloaded once into the model cache. Every request starts a localhost-only server for the model,
 * sends one chat completion and stops the server again, so no memory is held between requests.
 */
public class LlamaCppEngine {
    /** Path of a custom {@code llama-server} executable (e.g. a CUDA build). */
    public static final String PATH_PROPERTY = "imagegen.llamacpp.path";
    private static final Logger LOG = LoggerFactory.getLogger(LlamaCppEngine.class);
    private static final Duration STARTUP_TIMEOUT = Duration.ofMinutes(10);
    private static final long POLL_MILLIS = 250;

    private final ModelStore store;
    private final HuggingFaceDownloader downloader;
    private final BooleanSupplier gpuRequested;
    private final AppSettings settings;
    private final ObjectMapper json = new ObjectMapper();
    private final Object runLock = new Object();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public LlamaCppEngine(ModelStore store, HuggingFaceDownloader downloader, BooleanSupplier gpuRequested) {
        this(store, downloader, gpuRequested, null);
    }

    public LlamaCppEngine(ModelStore store, HuggingFaceDownloader downloader, BooleanSupplier gpuRequested,
            AppSettings settings) {
        this.store = store;
        this.downloader = downloader;
        this.gpuRequested = gpuRequested;
        this.settings = settings;
    }

    /** A chat request: the optional system prompt and user text, plus one PNG image. */
    public record ChatRequest(Path model, Path mmproj, String systemPrompt, String userText, byte[] png,
            int contextSize, int maxTokens) {
    }

    public LlamaCppPlatform platform() {
        return LlamaCppPlatform.current(gpuRequested.getAsBoolean()).orElseThrow(() -> new ImageServiceException(
                "No prebuilt llama.cpp is published for " + System.getProperty("os.name") + " ("
                        + System.getProperty("os.arch") + "); build llama-server yourself and set -D"
                        + PATH_PROPERTY));
    }

    static Path customExecutable() {
        String custom = System.getProperty(PATH_PROPERTY);
        return custom == null || custom.isBlank() ? null : Path.of(custom.trim());
    }

    Path directory(LlamaCppPlatform platform) {
        return store.directory("llama-cpp-" + LlamaCppPlatform.RELEASE + "-" + platform.variant());
    }

    public Path executable() {
        Path custom = customExecutable();
        if (custom != null) {
            return custom;
        }
        LlamaCppPlatform platform = platform();
        return directory(platform).resolve(platform.executable());
    }

    public boolean isInstalled() {
        Path custom = customExecutable();
        if (custom != null) {
            return Files.isRegularFile(custom);
        }
        return LlamaCppPlatform.current(gpuRequested.getAsBoolean())
                .map(p -> Files.isRegularFile(directory(p).resolve(p.executable()))).orElse(false);
    }

    /** Downloads and unpacks the release archive for this platform if it is missing. */
    public void install(ProgressListener progress) throws IOException {
        if (isInstalled()) {
            return;
        }
        if (customExecutable() != null) {
            throw new IOException("The configured llama-server does not exist: " + customExecutable());
        }
        LlamaCppPlatform platform = platform();
        Path archive = store.directory("downloads").resolve(platform.asset());
        downloader.download(HuggingFaceDownloader.RemoteFile.url(platform.url(), archive), progress.slice(0, 0.9));
        progress.update("Unpacking llama.cpp", 0.95);
        extract(platform, archive, directory(platform));
        Files.deleteIfExists(archive);
        progress.update("llama.cpp is available", 1);
    }

    static void extract(LlamaCppPlatform platform, Path archive, Path dir) throws IOException {
        Path staging = dir.resolveSibling(dir.getFileName() + ".tmp");
        deleteRecursively(staging);
        Files.createDirectories(staging);
        if (platform.isTarball()) {
            // The release tarballs contain a single top-level directory next to the executables.
            Process process = new ProcessBuilder("tar", "-xzf", archive.toAbsolutePath().toString(),
                    "-C", staging.toAbsolutePath().toString(), "--strip-components=1")
                    .redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            try {
                if (process.waitFor() != 0) {
                    throw new IOException("Could not unpack " + archive.getFileName() + ": " + output.trim());
                }
            } catch (InterruptedException e) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                throw new CancellationException("Cancelled");
            }
            try (var walk = Files.walk(staging)) {
                walk.filter(Files::isRegularFile).forEach(LlamaCppEngine::makeExecutable);
            }
        } else {
            try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(archive))) {
                ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    Path target = staging.resolve(entry.getName()).normalize();
                    if (!target.startsWith(staging)) {
                        throw new IOException("Unsafe entry in archive: " + entry.getName());
                    }
                    if (entry.isDirectory()) {
                        Files.createDirectories(target);
                    } else {
                        Files.createDirectories(target.getParent());
                        Files.copy(zip, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        }
        if (!Files.isRegularFile(staging.resolve(platform.executable()))) {
            throw new IOException(platform.executable() + " is missing from " + archive.getFileName());
        }
        deleteRecursively(dir);
        Files.move(staging, dir, StandardCopyOption.ATOMIC_MOVE);
    }

    private static void makeExecutable(Path file) {
        try {
            if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
                var permissions = EnumSet.copyOf(Files.getPosixFilePermissions(file));
                permissions.addAll(EnumSet.of(PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.GROUP_EXECUTE,
                        PosixFilePermission.OTHERS_EXECUTE));
                Files.setPosixFilePermissions(file, permissions);
            }
        } catch (IOException | UnsupportedOperationException e) {
            LOG.debug("Could not mark {} executable", file, e);
        }
    }

    static void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (var walk = Files.walk(path)) {
            for (Path p : walk.sorted((a, b) -> b.getNameCount() - a.getNameCount()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    static List<String> serverArguments(ChatRequest request, int port, int threads, boolean gpu, String device) {
        List<String> args = new ArrayList<>(List.of("-m", request.model().toAbsolutePath().toString(),
                "--mmproj", request.mmproj().toAbsolutePath().toString(), "--jinja",
                "-c", Integer.toString(request.contextSize()), "-np", "1",
                "-t", Integer.toString(threads), "-tb", Integer.toString(threads), "--temp", "0",
                "--host", "127.0.0.1", "--port", Integer.toString(port)));
        if (gpu) {
            args.addAll(List.of("--n-gpu-layers", "auto", "--mmproj-offload"));
            if (!device.isEmpty()) {
                args.addAll(List.of("--device", device));
            }
        } else {
            args.addAll(List.of("--device", "none", "--n-gpu-layers", "0", "--no-mmproj-offload"));
        }
        return args;
    }

    record Device(String name, String description) {}

    static List<Device> parseDevices(String output) {
        var pattern = java.util.regex.Pattern.compile("^\\s+([^\\s:]+): (.+) \\(\\d+ MiB, \\d+ MiB free\\)\\s*$");
        return output.lines().map(pattern::matcher).filter(java.util.regex.Matcher::matches)
                .map(m -> new Device(m.group(1), m.group(2))).toList();
    }

    static String selectedDevice(List<Device> devices, String description) {
        if (devices.isEmpty()) {
            throw new ImageServiceException("llama.cpp found no GPU devices. Check the GPU driver and runtime.");
        }
        if (description.isEmpty()) {
            return "";
        }
        List<Device> matches = devices.stream().filter(d -> d.description().equals(description)).toList();
        if (matches.size() != 1) {
            throw new ImageServiceException("The selected sd.cpp GPU cannot be uniquely matched in llama.cpp: "
                    + description + ". Choose Automatic or another GPU in GPU settings.");
        }
        return matches.get(0).name();
    }

    private String gpuDevice(Path exe) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(exe.toString(), "--list-devices").redirectErrorStream(true);
        builder.directory(exe.getParent().toFile());
        LibraryPath.add(builder.environment(), exe.getParent());
        WindowsVulkanDrivers.configure(builder.environment());
        Path output = Files.createTempFile("llama-devices-", ".log");
        Process process = null;
        try {
            process = builder.redirectOutput(output.toFile()).start();
            if (!process.waitFor(20, TimeUnit.SECONDS)) {
                throw new ImageServiceException("Listing llama.cpp GPU devices timed out");
            }
            String text = Files.readString(output, StandardCharsets.UTF_8);
            if (process.exitValue() != 0) {
                throw new ImageServiceException("Could not list llama.cpp GPU devices: " + text.trim());
            }
            return selectedDevice(parseDevices(text), settings == null ? "" : settings.sdCppDeviceDescription());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Cancelled");
        } finally {
            if (process != null && process.isAlive()) {
                kill(process);
            }
            Files.deleteIfExists(output);
        }
    }

    /** Builds the OpenAI-style chat completion body; thinking stays off for models that support it. */
    Map<String, Object> chatBody(ChatRequest request) {
        List<Object> content = new ArrayList<>();
        content.add(Map.of("type", "image_url", "image_url", Map.of("url",
                "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(request.png()))));
        if (request.userText() != null && !request.userText().isBlank()) {
            content.add(Map.of("type", "text", "text", request.userText()));
        }
        List<Object> messages = new ArrayList<>();
        if (request.systemPrompt() != null && !request.systemPrompt().isBlank()) {
            messages.add(Map.of("role", "system", "content", request.systemPrompt()));
        }
        messages.add(Map.of("role", "user", "content", content));
        return Map.of("messages", messages, "temperature", 0.0, "max_tokens", request.maxTokens(),
                "chat_template_kwargs", Map.of("enable_thinking", false));
    }

    /** Starts a server for the request, returns the assistant's reply and stops the server. One run at a time. */
    public String chat(ChatRequest request, ProgressListener progress) {
        synchronized (runLock) {
            return chatLocked(request, progress);
        }
    }

    private String chatLocked(ChatRequest request, ProgressListener progress) {
        Path exe = executable().toAbsolutePath();
        if (!Files.isRegularFile(exe)) {
            throw new ImageServiceException("llama.cpp is not installed: " + exe);
        }
        Path work = null;
        Process process = null;
        try {
            boolean gpu = gpuRequested.getAsBoolean()
                    || (customExecutable() == null && LlamaCppPlatform.current(false)
                            .map(LlamaCppPlatform::gpu).orElse(false));
            String device = gpu ? gpuDevice(exe) : "";
            work = Files.createTempDirectory("llama-ocr-");
            Path log = work.resolve("server.log");
            int port = freePort();
            int threads = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
            List<String> command = new ArrayList<>(List.of(exe.toString()));
            command.addAll(serverArguments(request, port, threads, gpu, device));
            LOG.info("Running {}", String.join(" ", command));
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(log.toFile());
            builder.directory(exe.getParent().toFile());
            LibraryPath.add(builder.environment(), exe.getParent());
            if (gpu) {
                WindowsVulkanDrivers.configure(builder.environment());
            }
            process = builder.start();
            String base = "http://127.0.0.1:" + port;
            progress.update("Loading the OCR model", -1);
            awaitHealthy(base, process, log, progress);
            progress.update("Reading text", -1);
            return complete(base, request, process, log, progress);
        } catch (IOException e) {
            throw new ImageServiceException("Could not run llama.cpp: " + e.getMessage(), e);
        } finally {
            if (process != null) {
                kill(process);
            }
            if (work != null) {
                try {
                    deleteRecursively(work);
                } catch (IOException e) {
                    LOG.warn("Could not remove {}", work, e);
                }
            }
        }
    }

    private void awaitHealthy(String base, Process process, Path log, ProgressListener progress) {
        long deadline = System.nanoTime() + STARTUP_TIMEOUT.toNanos();
        HttpRequest health = HttpRequest.newBuilder(URI.create(base + "/health")).timeout(Duration.ofSeconds(5)).build();
        while (true) {
            progress.checkCancelled();
            if (!process.isAlive()) {
                throw new ImageServiceException("llama.cpp stopped while loading the model (exit code "
                        + process.exitValue() + "): " + tail(log));
            }
            try {
                if (client.send(health, HttpResponse.BodyHandlers.discarding()).statusCode() == 200) {
                    return;
                }
            } catch (IOException e) {
                // The server is still starting.
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancellationException("Cancelled");
            }
            if (System.nanoTime() > deadline) {
                throw new ImageServiceException("llama.cpp did not become ready in time: " + tail(log));
            }
            sleep();
        }
    }

    private String complete(String base, ChatRequest request, Process process, Path log, ProgressListener progress)
            throws IOException {
        HttpRequest http = HttpRequest.newBuilder(URI.create(base + "/v1/chat/completions"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(chatBody(request))))
                .timeout(Duration.ofHours(2)).build();
        CompletableFuture<HttpResponse<String>> response = client.sendAsync(http,
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        try {
            while (true) {
                try {
                    HttpResponse<String> done = response.get(POLL_MILLIS, TimeUnit.MILLISECONDS);
                    return parseReply(done.statusCode(), done.body());
                } catch (java.util.concurrent.TimeoutException e) {
                    progress.checkCancelled();
                    if (!process.isAlive()) {
                        throw new ImageServiceException("llama.cpp stopped while reading the image: " + tail(log));
                    }
                }
            }
        } catch (java.util.concurrent.ExecutionException e) {
            throw new ImageServiceException("llama.cpp request failed: " + e.getCause().getMessage(), e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Cancelled");
        } finally {
            response.cancel(true);
        }
    }

    String parseReply(int status, String body) throws IOException {
        JsonNode root = json.readTree(body);
        if (status != 200) {
            throw new ImageServiceException("llama.cpp returned HTTP " + status + ": "
                    + root.path("error").path("message").asText(body));
        }
        JsonNode message = root.path("choices").path(0).path("message");
        if (!message.path("content").isTextual()) {
            throw new ImageServiceException("llama.cpp returned no text");
        }
        return message.path("content").asText();
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    private static String tail(Path log) {
        try {
            List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
            return String.join("\n", lines.subList(Math.max(0, lines.size() - 8), lines.size())).trim();
        } catch (IOException | RuntimeException e) {
            return "(no log)";
        }
    }

    private static void sleep() {
        try {
            Thread.sleep(POLL_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Cancelled");
        }
    }

    private static void kill(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        try {
            process.waitFor(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Shared libraries ship next to the executable on Linux and macOS. */
    static final class LibraryPath {
        static void add(Map<String, String> environment, Path dir) {
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            if (os.startsWith("windows")) {
                return;
            }
            String variable = os.startsWith("mac") || os.startsWith("darwin") ? "DYLD_LIBRARY_PATH" : "LD_LIBRARY_PATH";
            String existing = environment.get(variable);
            environment.put(variable, existing == null || existing.isBlank() ? dir.toString()
                    : dir + java.io.File.pathSeparator + existing);
        }
    }
}

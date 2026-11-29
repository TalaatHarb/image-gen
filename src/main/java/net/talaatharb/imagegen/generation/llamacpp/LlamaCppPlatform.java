package net.talaatharb.imagegen.generation.llamacpp;

import java.util.Locale;
import java.util.Optional;

/**
 * Picks the prebuilt <a href="https://github.com/ggml-org/llama.cpp">llama.cpp</a> release archive for the current
 * OS, CPU architecture and GPU preference.
 *
 * @param variant    short name used for the install directory ({@code cpu}, {@code vulkan} or {@code metal})
 * @param asset      file name of the release archive
 * @param executable name of the server program inside the archive
 * @param gpu        true when the build runs on the GPU
 */
public record LlamaCppPlatform(String variant, String asset, String executable, boolean gpu) {
    /** Pinned release; newer releases can change command line flags. */
    public static final String RELEASE = "b12845";
    static final String DOWNLOAD_BASE = "https://github.com/ggml-org/llama.cpp/releases/download/" + RELEASE + "/";

    public String url() {
        return DOWNLOAD_BASE + asset;
    }

    public boolean isTarball() {
        return asset.endsWith(".tar.gz");
    }

    public static Optional<LlamaCppPlatform> current(boolean gpu) {
        return detect(System.getProperty("os.name", ""), System.getProperty("os.arch", ""), gpu);
    }

    static Optional<LlamaCppPlatform> detect(String osName, String osArch, boolean gpu) {
        String os = osName.toLowerCase(Locale.ROOT);
        String arch = osArch.toLowerCase(Locale.ROOT);
        boolean x64 = arch.equals("amd64") || arch.equals("x86_64");
        boolean arm64 = arch.equals("aarch64") || arch.equals("arm64");
        String prefix = "llama-" + RELEASE + "-bin-";
        if (os.startsWith("windows") && x64) {
            return Optional.of(gpu
                    ? new LlamaCppPlatform("vulkan", prefix + "win-vulkan-x64.zip", "llama-server.exe", true)
                    : new LlamaCppPlatform("cpu", prefix + "win-cpu-x64.zip", "llama-server.exe", false));
        }
        if (os.startsWith("linux") && x64) {
            return Optional.of(gpu
                    ? new LlamaCppPlatform("vulkan", prefix + "ubuntu-vulkan-x64.tar.gz", "llama-server", true)
                    : new LlamaCppPlatform("cpu", prefix + "ubuntu-x64.tar.gz", "llama-server", false));
        }
        if ((os.startsWith("mac") || os.startsWith("darwin")) && arm64) {
            return Optional.of(new LlamaCppPlatform("metal", prefix + "macos-arm64.tar.gz", "llama-server", true));
        }
        return Optional.empty();
    }
}

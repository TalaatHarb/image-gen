package net.talaatharb.imagegen.generation.llamacpp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.talaatharb.imagegen.model.HuggingFaceDownloader;
import net.talaatharb.imagegen.model.ModelStore;
import net.talaatharb.imagegen.service.ImageServiceException;

class LlamaCppOcrTest {
    @TempDir Path dir;

    @Test
    void followsGpuPreferenceWhenChoosingInstalledRuntime() throws Exception {
        assumeTrue(System.getProperty(LlamaCppEngine.PATH_PROPERTY, "").isBlank());
        var cpu = LlamaCppPlatform.current(false);
        var gpu = LlamaCppPlatform.current(true);
        assumeTrue(cpu.isPresent() && gpu.isPresent() && !cpu.get().equals(gpu.get()));
        var enabled = new AtomicBoolean(false);
        var engine = new LlamaCppEngine(new ModelStore(dir), new HuggingFaceDownloader(), enabled::get);
        Path cpuExe = engine.directory(cpu.get()).resolve(cpu.get().executable());
        Files.createDirectories(cpuExe.getParent());
        Files.createFile(cpuExe);
        assertTrue(engine.isInstalled());
        assertEquals(cpuExe, engine.executable());
        enabled.set(true);
        assertFalse(engine.isInstalled());
        Path gpuExe = engine.directory(gpu.get()).resolve(gpu.get().executable());
        Files.createDirectories(gpuExe.getParent());
        Files.createFile(gpuExe);
        assertTrue(engine.isInstalled());
        assertEquals(gpuExe, engine.executable());
    }

    @Test
    void picksReleaseAssetPerPlatform() {
        assertEquals("llama-b12845-bin-win-cpu-x64.zip",
                LlamaCppPlatform.detect("Windows 11", "amd64", false).orElseThrow().asset());
        assertEquals("llama-b12845-bin-ubuntu-vulkan-x64.tar.gz",
                LlamaCppPlatform.detect("Linux", "x86_64", true).orElseThrow().asset());
        assertTrue(LlamaCppPlatform.detect("Mac OS X", "aarch64", false).orElseThrow().gpu());
        assertTrue(LlamaCppPlatform.detect("Linux", "riscv64", false).isEmpty());
    }

    @Test
    void cleansReasoningAndMarkdownFence() {
        assertEquals("# Title\n\ntext", LlamaCppOcrService.clean("<think>hmm</think>\n```markdown\n# Title\n\ntext\n```"));
        assertEquals("plain", LlamaCppOcrService.clean(" plain \n"));
    }

    @Test
    void shrinksLargePagesToTheTestedPixelLimit() {
        BufferedImage large = new BufferedImage(4000, 3000, BufferedImage.TYPE_INT_ARGB);
        BufferedImage limited = LlamaCppOcrService.limit(large);
        assertTrue((long) limited.getWidth() * limited.getHeight() <= LlamaCppOcrService.MAX_PIXELS);
        assertEquals(4.0 / 3, (double) limited.getWidth() / limited.getHeight(), 0.01);
    }

    @Test
    void buildsChatRequestWithSystemPromptAndImage() throws Exception {
        var engine = new LlamaCppEngine(new ModelStore(Path.of("unused")), new HuggingFaceDownloader(), () -> false);
        var request = new LlamaCppEngine.ChatRequest(Path.of("m.gguf"), Path.of("p.gguf"), "system", null,
                new byte[] {1}, 4096, 100);
        var body = new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(engine.chatBody(request));
        assertEquals("system", body.path("messages").get(0).path("content").asText());
        assertEquals("image_url", body.path("messages").get(1).path("content").get(0).path("type").asText());
        assertEquals(1, body.path("messages").get(1).path("content").size());
        assertEquals(false, body.path("chat_template_kwargs").path("enable_thinking").asBoolean());
        assertTrue(LlamaCppEngine.serverArguments(request, 9000, 2, false, "").containsAll(List.of(
                "--jinja", "9000", "--device", "none", "--n-gpu-layers", "0", "--no-mmproj-offload")));
        assertTrue(LlamaCppEngine.serverArguments(request, 9000, 2, true, "Vulkan1").containsAll(List.of(
                "--n-gpu-layers", "auto", "--mmproj-offload", "--device", "Vulkan1")));
    }

    @Test
    void matchesSelectedGpuByDescriptionAndRejectsMissingOrAmbiguousDevices() {
        var devices = LlamaCppEngine.parseDevices("Available devices:\n"
                + "  Vulkan0: Intel Graphics (2048 MiB, 1024 MiB free)\n"
                + "  Vulkan1: NVIDIA RTX (8192 MiB, 7000 MiB free)\n");
        assertEquals("", LlamaCppEngine.selectedDevice(devices, ""));
        assertEquals("Vulkan1", LlamaCppEngine.selectedDevice(devices, "NVIDIA RTX"));
        assertThrows(ImageServiceException.class, () -> LlamaCppEngine.selectedDevice(devices, "missing"));
        assertThrows(ImageServiceException.class, () -> LlamaCppEngine.selectedDevice(List.of(), ""));
        assertThrows(ImageServiceException.class, () -> LlamaCppEngine.selectedDevice(
                List.of(new LlamaCppEngine.Device("Vulkan0", "RTX"), new LlamaCppEngine.Device("Vulkan1", "RTX")),
                "RTX"));
    }
}

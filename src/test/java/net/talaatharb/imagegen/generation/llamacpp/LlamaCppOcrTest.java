package net.talaatharb.imagegen.generation.llamacpp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.talaatharb.imagegen.model.HuggingFaceDownloader;
import net.talaatharb.imagegen.model.ModelStore;

class LlamaCppOcrTest {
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
        assertTrue(LlamaCppEngine.serverArguments(request, 9000, 2).containsAll(List.of("--jinja", "9000")));
    }
}

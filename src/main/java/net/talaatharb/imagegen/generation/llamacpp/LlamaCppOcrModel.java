package net.talaatharb.imagegen.generation.llamacpp;

import java.util.List;

/**
 * A vision-language OCR model in GGUF form.
 *
 * @param promptFile file in the repository holding the system prompt (null when {@code userText} is used)
 * @param userText   instruction sent next to the image (null when the model only needs its system prompt)
 * @param bytes      approximate download size of all model files
 */
public record LlamaCppOcrModel(String id, String name, String description, String repo, String revision,
        String modelFile, String mmprojFile, String promptFile, String userText, int contextSize, int maxTokens,
        long bytes) {

    public static LlamaCppOcrModel ocria1() {
        return new LlamaCppOcrModel("ocria-1-q8", "OCRia-1 4B (best quality, slow on CPU)",
                "LlamaIndex OCRia-1 (4B, Q8_0); OCRia license (restricts large organizations and competing OCR "
                        + "products; read it before commercial use). Needs about 8 GB RAM; a page takes minutes on a CPU.",
                "llamaindex/OCRia-1-GGUF", "95798d024f7142f49de8ac9806cf7610b1d41c75", "OCRia-1-Q8_0.gguf",
                "mmproj-OCRia-1-f16.gguf", "prompt.txt", null, 32768, 8192, 6_000_000_000L);
    }

    public static LlamaCppOcrModel smolVlm() {
        return new LlamaCppOcrModel("smolvlm-500m", "SmolVLM 500M (fast, basic)",
                "SmolVLM-500M-Instruct Q8_0; Apache 2.0. A small general model: quick, but weaker on dense pages.",
                "ggml-org/SmolVLM-500M-Instruct-GGUF", "main", "SmolVLM-500M-Instruct-Q8_0.gguf",
                "mmproj-SmolVLM-500M-Instruct-Q8_0.gguf", null,
                "Transcribe all the text in this image exactly as written. Reply with the text only.",
                8192, 2048, 550_000_000L);
    }

    public static List<LlamaCppOcrModel> all() {
        return List.of(smolVlm(), ocria1());
    }
}

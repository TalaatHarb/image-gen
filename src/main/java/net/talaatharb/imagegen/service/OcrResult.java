package net.talaatharb.imagegen.service;

import java.time.Duration;

public record OcrResult(String text, String modelId, Duration elapsed) {
}

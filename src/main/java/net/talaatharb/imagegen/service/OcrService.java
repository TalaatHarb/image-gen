package net.talaatharb.imagegen.service;

import java.awt.image.BufferedImage;

import net.talaatharb.imagegen.model.ProgressListener;

/** Reads the text in an image. */
public interface OcrService extends ImageModelService {
    /** Transcribes the image to Markdown or plain text; blocks until the model has finished. */
    OcrResult recognize(BufferedImage image, ProgressListener progress);
}

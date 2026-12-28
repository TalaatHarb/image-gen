package net.talaatharb.imagegen.service;

import java.awt.image.BufferedImage;

import net.talaatharb.imagegen.model.ProgressListener;

/** Cuts the foreground out of an image and returns it as a transparent PNG-ready ARGB image. */
public interface BackgroundRemovalService extends ImageModelService {
    /** Removes the background; blocks until the model has finished. */
    BackgroundRemovalResult removeBackground(BufferedImage image, ProgressListener progress);
}

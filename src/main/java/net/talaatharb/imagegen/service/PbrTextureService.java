package net.talaatharb.imagegen.service;

import java.awt.image.BufferedImage;

import net.talaatharb.imagegen.model.ProgressListener;

/** Derives a set of PBR material maps (base color, normal, roughness, height) from a surface image. */
public interface PbrTextureService extends ImageModelService {
    /** Creates the material maps; blocks until the models have finished. */
    PbrTextureResult createPbrMaps(BufferedImage image, ProgressListener progress);
}

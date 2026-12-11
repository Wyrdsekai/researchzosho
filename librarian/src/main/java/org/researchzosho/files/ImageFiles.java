package org.researchzosho.files;

import javax.imageio.ImageIO;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;

/**
 * A picture read from or written to a file through streams, so the file can be a path of the file layer ({@link Layer}): ImageIO's own
 * {@code read(File)} and {@code write(…, File)} go round the layer by the old file API.
 */
public final class ImageFiles {
    private ImageFiles() { }

    /** The picture in {@code f}; null when no reader of this machine opens it, as {@code ImageIO.read} says. */
    public static BufferedImage read(Path f) throws IOException {
        try (InputStream in = Files.newInputStream(f)) { return ImageIO.read(in); }
    }

    /**
     * {@code image} written to {@code f} in {@code format} (the file made or replaced); false when no writer of the format is found, and
     * then the file is as it was. The picture is encoded in memory first: ImageIO given a stream would encode through a cache file in the
     * system's temporary folder, a copy of the picture outside the layer, and a format with no writer would leave the file empty.
     */
    public static boolean write(BufferedImage image, String format, Path f) throws IOException {
        Iterator<ImageWriter> writers = ImageIO.getImageWriters(ImageTypeSpecifier.createFromRenderedImage(image), format);
        if (!writers.hasNext()) return false;
        ImageWriter writer = writers.next();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ImageOutputStream out = new MemoryCacheImageOutputStream(bytes)) {
            writer.setOutput(out);
            writer.write(image);
        } finally { writer.dispose(); }
        Files.write(f, bytes.toByteArray());
        return true;
    }
}

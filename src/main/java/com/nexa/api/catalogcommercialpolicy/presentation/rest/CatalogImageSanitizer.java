package com.nexa.api.catalogcommercialpolicy.presentation.rest;

import com.nexa.api.catalogcommercialpolicy.application.model.CatalogProductImages.ImageBody;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Locale;

import static com.nexa.api.catalogcommercialpolicy.application.port.in.CatalogProductImagesUseCase.MAX_IMAGE_BYTES;

final class CatalogImageSanitizer {
    private static final int MAX_DIMENSION = 2048;

    private CatalogImageSanitizer() { }

    static ImageBody sanitize(byte[] source) {
        if (source.length == 0 || source.length > MAX_IMAGE_BYTES) throw invalidImage();
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(source))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw invalidImage();
            var reader = readers.next();
            try {
                var format = reader.getFormatName().toLowerCase(Locale.ROOT);
                if (!"jpeg".equals(format) && !"png".equals(format)) throw invalidImage();
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width < 1 || width > MAX_DIMENSION || height < 1 || height > MAX_DIMENSION) {
                    throw invalidImage();
                }
                return encodePixels(reader.read(0), format);
            } finally {
                reader.dispose();
            }
        } catch (IOException | IndexOutOfBoundsException exception) {
            throw invalidImage();
        }
    }

    private static ImageBody encodePixels(BufferedImage decoded, String format) throws IOException {
        boolean alpha = "png".equals(format) && decoded.getColorModel().hasAlpha();
        var pixels = new BufferedImage(decoded.getWidth(), decoded.getHeight(),
                alpha ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        var graphics = pixels.createGraphics();
        try {
            graphics.drawImage(decoded, 0, 0, null);
        } finally {
            graphics.dispose();
            decoded.flush();
        }
        var writer = ImageIO.getImageWritersByFormatName(format).next();
        var bytes = new ByteArrayOutputStream();
        try (var output = new MemoryCacheImageOutputStream(bytes)) {
            writer.setOutput(output);
            writer.write(null, new IIOImage(pixels, null, null), writer.getDefaultWriteParam());
            output.flush();
            if (bytes.size() > MAX_IMAGE_BYTES) throw invalidImage();
            return new ImageBody("image/" + format, bytes.toByteArray());
        } finally {
            writer.dispose();
            pixels.flush();
        }
    }

    private static IllegalArgumentException invalidImage() {
        return new IllegalArgumentException("Catalog image must be a PNG or JPEG within the supported size");
    }
}

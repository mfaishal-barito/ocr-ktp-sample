package com.barito.ktpocr.util;

import com.barito.ktpocr.model.OcrFailure;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Locale;

import static com.barito.ktpocr.model.OcrFailure.Kind.INVALID_IMAGE;
import static com.barito.ktpocr.model.OcrFailure.Kind.UNSUPPORTED_FORMAT;

public final class KtpImageValidator {

    private KtpImageValidator() {}

    public static String validatedMediaType(byte[] bytes) {
        try (var image = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(image);
            if (!readers.hasNext()) {
                throw new OcrFailure(UNSUPPORTED_FORMAT);
            }
            var reader = readers.next();
            try {
                String mediaType = switch (reader.getFormatName().toLowerCase(Locale.ROOT)) {
                    case "jpeg" -> "image/jpeg";
                    case "png" -> "image/png";
                    default -> throw new OcrFailure(UNSUPPORTED_FORMAT);
                };
                reader.setInput(image, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width < 50 || width > 10_000 || height < 50 || height > 10_000) {
                    throw new OcrFailure(INVALID_IMAGE);
                }
                return mediaType;
            } finally {
                reader.dispose();
            }
        } catch (IOException ex) {
            throw new OcrFailure(INVALID_IMAGE);
        }
    }
}

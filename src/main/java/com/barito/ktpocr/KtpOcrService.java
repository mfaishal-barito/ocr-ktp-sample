package com.barito.ktpocr;

import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Locale;

import static com.barito.ktpocr.OcrFailure.Kind.IMAGE_TOO_LARGE;
import static com.barito.ktpocr.OcrFailure.Kind.INVALID_IMAGE;
import static com.barito.ktpocr.OcrFailure.Kind.UNSUPPORTED_FORMAT;

@Service
final class KtpOcrService {

    private static final long MAX_IMAGE_BYTES = 4_000_000;

    private final AzureDocumentClient azure;
    private final KtpFieldMapper mapper;

    KtpOcrService(AzureDocumentClient azure, KtpFieldMapper mapper) {
        this.azure = azure;
        this.mapper = mapper;
    }

    KtpFields extract(MultipartFile file) {
        if (file.isEmpty()) {
            throw new OcrFailure(INVALID_IMAGE);
        }
        if (file.getSize() > MAX_IMAGE_BYTES) {
            throw new OcrFailure(IMAGE_TOO_LARGE);
        }

        try {
            byte[] image = file.getBytes();
            return mapper.map(azure.analyze(image, imageType(image)));
        } catch (IOException ex) {
            throw new OcrFailure(INVALID_IMAGE);
        }
    }

    private static String imageType(byte[] bytes) throws IOException {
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
        }
    }
}

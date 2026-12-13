package com.barito.ktpocr.service;

import com.barito.ktpocr.client.AzureDocumentClient;
import com.barito.ktpocr.model.KtpFields;
import com.barito.ktpocr.model.OcrFailure;
import com.barito.ktpocr.model.OcrMethod;
import com.barito.ktpocr.util.KtpImageValidator;
import org.springframework.core.io.InputStreamSource;
import org.springframework.stereotype.Service;

import java.io.IOException;

import static com.barito.ktpocr.model.OcrFailure.Kind.IMAGE_TOO_LARGE;
import static com.barito.ktpocr.model.OcrFailure.Kind.INVALID_IMAGE;

@Service
public final class KtpOcrService {

    private static final int MAX_IMAGE_BYTES = 4_000_000;

    private final AzureDocumentClient azure;
    private final KtpFieldMapper mapper;
    private final BenchmarkAnalyses benchmark;

    KtpOcrService(AzureDocumentClient azure, KtpFieldMapper mapper, BenchmarkAnalyses benchmark) {
        this.azure = azure;
        this.mapper = mapper;
        this.benchmark = benchmark;
    }

    public KtpFields extract(InputStreamSource file, OcrMethod method) {
        byte[] image;
        try (var input = file.getInputStream()) {
            image = input.readNBytes(MAX_IMAGE_BYTES + 1);
            if (image.length == 0) {
                throw new OcrFailure(INVALID_IMAGE);
            }
            if (image.length > MAX_IMAGE_BYTES) {
                throw new OcrFailure(IMAGE_TOO_LARGE);
            }
        } catch (IOException ex) {
            throw new OcrFailure(INVALID_IMAGE);
        }
        String mediaType = KtpImageValidator.validatedMediaType(image);
        var analysis = benchmark.analyze(image, method, () -> azure.analyze(image, mediaType, method));
        return mapper.map(analysis, method.usesStructuredId());
    }
}

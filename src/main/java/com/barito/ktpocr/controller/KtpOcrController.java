package com.barito.ktpocr.controller;

import com.barito.ktpocr.model.BatchResult;
import com.barito.ktpocr.model.BatchResult.BatchItem;
import com.barito.ktpocr.model.KtpFields;
import com.barito.ktpocr.model.OcrFailure;
import com.barito.ktpocr.model.OcrMethod;
import com.barito.ktpocr.service.KtpOcrService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.List;

import static com.barito.ktpocr.model.OcrFailure.Kind.INVALID_REQUEST;

@RestController
@RequestMapping(path = "/api/v1/ktp/extract", produces = MediaType.APPLICATION_JSON_VALUE)
final class KtpOcrController {

    private static final int MAX_BATCH_FILES = 5;
    private final KtpOcrService ocr;

    KtpOcrController(KtpOcrService ocr) {
        this.ocr = ocr;
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<KtpFields> extract(@RequestParam("file") List<MultipartFile> files, HttpServletRequest request) {
        if (files.size() != 1) {
            throw new OcrFailure(INVALID_REQUEST);
        }
        OcrMethod method = OcrMethod.fromParameter(request.getParameterValues("method"));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ocr.extract(files.getFirst()::getInputStream, method));
    }

    @PostMapping(path = "/batch", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<BatchResult> extractBatch(@RequestParam("files") List<MultipartFile> files,
                                             HttpServletRequest request) {
        if (files.isEmpty() || files.size() > MAX_BATCH_FILES) {
            throw new OcrFailure(INVALID_REQUEST);
        }
        OcrMethod method = OcrMethod.fromParameter(request.getParameterValues("method"));
        List<BatchItem> items = new ArrayList<>(files.size());
        for (int index = 0; index < files.size(); index++) {
            try {
                items.add(new BatchItem(index, 200, ocr.extract(files.get(index)::getInputStream, method), null));
            } catch (OcrFailure failure) {
                items.add(new BatchItem(index, OcrErrorHandler.statusFor(failure).value(), null,
                        OcrErrorHandler.bodyFor(failure)));
            }
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new BatchResult(List.copyOf(items)));
    }
}

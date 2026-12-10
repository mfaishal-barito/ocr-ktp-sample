package com.barito.ktpocr;

import com.fasterxml.jackson.annotation.JsonInclude;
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

import static com.barito.ktpocr.OcrFailure.Kind.INVALID_REQUEST;

@RestController
@RequestMapping(path = "/api/v1/ktp/extract", produces = MediaType.APPLICATION_JSON_VALUE)
final class KtpOcrController {

    private static final int MAX_BATCH_FILES = 5;
    private final KtpOcrService ocr;

    KtpOcrController(KtpOcrService ocr) {
        this.ocr = ocr;
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<KtpFields> extract(@RequestParam("file") List<MultipartFile> files) {
        if (files.size() != 1) {
            throw new OcrFailure(INVALID_REQUEST);
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ocr.extract(files.getFirst()));
    }

    @PostMapping(path = "/batch", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<BatchResult> extractBatch(@RequestParam("files") List<MultipartFile> files) {
        if (files.isEmpty() || files.size() > MAX_BATCH_FILES) {
            throw new OcrFailure(INVALID_REQUEST);
        }
        List<BatchItem> items = new ArrayList<>(files.size());
        for (int index = 0; index < files.size(); index++) {
            try {
                items.add(new BatchItem(index, 200, ocr.extract(files.get(index)), null));
            } catch (OcrFailure failure) {
                items.add(new BatchItem(index, failure.status().value(), null, failure.body()));
            }
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new BatchResult(List.copyOf(items)));
    }

    record BatchResult(List<BatchItem> items) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record BatchItem(int index, int status, KtpFields data, OcrFailure.ErrorBody error) {}
}

package com.barito.ktpocr;

import org.springframework.http.HttpStatus;

final class OcrFailure extends RuntimeException {

    enum Kind {
        INVALID_REQUEST(HttpStatus.BAD_REQUEST, "Use one 'file' part for single extraction or one to five 'files' parts for a batch."),
        INVALID_IMAGE(HttpStatus.BAD_REQUEST, "Send a readable image between 50 and 10000 pixels on each side."),
        IMAGE_TOO_LARGE(HttpStatus.PAYLOAD_TOO_LARGE, "Each image must be 4 MB or smaller."),
        REQUEST_TOO_LARGE(HttpStatus.PAYLOAD_TOO_LARGE, "The multipart request is too large."),
        UNSUPPORTED_FORMAT(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Send a JPEG or PNG image."),
        UNSUPPORTED_REQUEST_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Use multipart/form-data."),
        KTP_UNREADABLE(HttpStatus.UNPROCESSABLE_CONTENT, "Use a clearer image of the front of a KTP."),
        AZURE_THROTTLED(HttpStatus.SERVICE_UNAVAILABLE, "Azure is rate limiting OCR requests. Try again later."),
        AZURE_TIMEOUT(HttpStatus.GATEWAY_TIMEOUT, "Azure did not finish analyzing the image in time."),
        AZURE_FAILURE(HttpStatus.BAD_GATEWAY, "Azure could not analyze the image.");

        private final HttpStatus status;
        private final String message;

        Kind(HttpStatus status, String message) {
            this.status = status;
            this.message = message;
        }
    }

    record ErrorBody(String code, String message) {}

    private final Kind kind;

    OcrFailure(Kind kind) {
        super(kind.message);
        this.kind = kind;
    }

    HttpStatus status() {
        return kind.status;
    }

    ErrorBody body() {
        return new ErrorBody(kind.name(), kind.message);
    }
}

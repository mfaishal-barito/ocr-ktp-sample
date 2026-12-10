package com.barito.ktpocr.model;

public final class OcrFailure extends RuntimeException {

    public enum Kind {
        INVALID_REQUEST("Use one 'file' part for single extraction or one to five 'files' parts for a batch."),
        INVALID_IMAGE("Send a readable image between 50 and 10000 pixels on each side."),
        IMAGE_TOO_LARGE("Each image must be 4 MB or smaller."),
        REQUEST_TOO_LARGE("The multipart request is too large."),
        UNSUPPORTED_FORMAT("Send a JPEG or PNG image."),
        UNSUPPORTED_REQUEST_TYPE("Use multipart/form-data."),
        KTP_UNREADABLE("Use a clearer image of the front of a KTP."),
        AZURE_THROTTLED("Azure is rate limiting OCR requests. Try again later."),
        AZURE_TIMEOUT("Azure did not finish analyzing the image in time."),
        AZURE_FAILURE("Azure could not analyze the image.");

        private final String message;

        Kind(String message) {
            this.message = message;
        }
    }

    private final Kind kind;

    public OcrFailure(Kind kind) {
        super(kind.message);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}

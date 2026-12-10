package com.barito.ktpocr.controller;

import com.barito.ktpocr.model.OcrError;
import com.barito.ktpocr.model.OcrFailure;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

import static com.barito.ktpocr.model.OcrFailure.Kind.INVALID_REQUEST;
import static com.barito.ktpocr.model.OcrFailure.Kind.REQUEST_TOO_LARGE;
import static com.barito.ktpocr.model.OcrFailure.Kind.UNSUPPORTED_REQUEST_TYPE;

@RestControllerAdvice
final class OcrErrorHandler {

    @ExceptionHandler(OcrFailure.class)
    ResponseEntity<OcrError> failure(OcrFailure failure) {
        return ResponseEntity.status(statusFor(failure)).cacheControl(CacheControl.noStore()).body(bodyFor(failure));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<OcrError> requestTooLarge() {
        return failure(new OcrFailure(REQUEST_TOO_LARGE));
    }

    @ExceptionHandler({MissingServletRequestPartException.class, MultipartException.class})
    ResponseEntity<OcrError> invalidRequest() {
        return failure(new OcrFailure(INVALID_REQUEST));
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ResponseEntity<OcrError> unsupportedRequestType() {
        return failure(new OcrFailure(UNSUPPORTED_REQUEST_TYPE));
    }

    static HttpStatus statusFor(OcrFailure failure) {
        return switch (failure.kind()) {
            case INVALID_REQUEST, INVALID_IMAGE -> HttpStatus.BAD_REQUEST;
            case IMAGE_TOO_LARGE, REQUEST_TOO_LARGE -> HttpStatus.PAYLOAD_TOO_LARGE;
            case UNSUPPORTED_FORMAT, UNSUPPORTED_REQUEST_TYPE -> HttpStatus.UNSUPPORTED_MEDIA_TYPE;
            case KTP_UNREADABLE -> HttpStatus.UNPROCESSABLE_CONTENT;
            case AZURE_THROTTLED -> HttpStatus.SERVICE_UNAVAILABLE;
            case AZURE_TIMEOUT -> HttpStatus.GATEWAY_TIMEOUT;
            case AZURE_FAILURE -> HttpStatus.BAD_GATEWAY;
        };
    }

    static OcrError bodyFor(OcrFailure failure) {
        return new OcrError(failure.kind().name(), failure.getMessage());
    }
}

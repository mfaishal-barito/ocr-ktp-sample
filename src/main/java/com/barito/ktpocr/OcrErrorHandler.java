package com.barito.ktpocr;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

import static com.barito.ktpocr.OcrFailure.Kind.INVALID_REQUEST;
import static com.barito.ktpocr.OcrFailure.Kind.REQUEST_TOO_LARGE;
import static com.barito.ktpocr.OcrFailure.Kind.UNSUPPORTED_REQUEST_TYPE;

@RestControllerAdvice
final class OcrErrorHandler {

    @ExceptionHandler(OcrFailure.class)
    ResponseEntity<OcrFailure.ErrorBody> failure(OcrFailure failure) {
        return ResponseEntity.status(failure.status()).cacheControl(CacheControl.noStore()).body(failure.body());
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<OcrFailure.ErrorBody> requestTooLarge() {
        return failure(new OcrFailure(REQUEST_TOO_LARGE));
    }

    @ExceptionHandler({MissingServletRequestPartException.class, MultipartException.class})
    ResponseEntity<OcrFailure.ErrorBody> invalidRequest() {
        return failure(new OcrFailure(INVALID_REQUEST));
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ResponseEntity<OcrFailure.ErrorBody> unsupportedRequestType() {
        return failure(new OcrFailure(UNSUPPORTED_REQUEST_TYPE));
    }
}

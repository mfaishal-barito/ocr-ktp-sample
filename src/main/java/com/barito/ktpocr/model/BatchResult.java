package com.barito.ktpocr.model;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

public record BatchResult(List<BatchItem> items) {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record BatchItem(int index, int status, KtpFields data, OcrError error) {}
}

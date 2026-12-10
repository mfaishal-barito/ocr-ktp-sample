package com.barito.ktpocr;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
record AzureAnalysis(List<KeyValuePair> keyValuePairs, List<Page> pages) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    record KeyValuePair(Text key, Text value, Double confidence) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Text(String content) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Page(List<Text> lines) {}
}

package com.barito.ktpocr.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public record AzureAnalysis(List<KeyValuePair> keyValuePairs, List<Page> pages, List<Document> documents) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Document(String docType, Map<String, DocumentField> fields) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DocumentField(String content, String valueString, String valueDate, String valueCountryRegion) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record KeyValuePair(Text key, Text value, Double confidence) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Text(String content, List<Double> polygon, List<Span> spans) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Page(List<Text> lines, List<Word> words, Double width) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Word(String content, List<Double> polygon, Span span) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Span(int offset, int length) {
        private long end() {
            return (long) offset + length;
        }

        public boolean contains(Span other) {
            return offset >= 0 && length > 0 && other.offset >= offset && other.length > 0 && other.end() <= end();
        }

        public boolean overlaps(Span other) {
            return offset >= 0 && other.offset >= 0 && length > 0 && other.length > 0
                    && offset < other.end() && other.offset < end();
        }
    }
}

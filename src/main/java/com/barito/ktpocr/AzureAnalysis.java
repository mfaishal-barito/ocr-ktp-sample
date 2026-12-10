package com.barito.ktpocr;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
record AzureAnalysis(List<KeyValuePair> keyValuePairs, List<Page> pages) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    record KeyValuePair(Text key, Text value, Double confidence) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Text(String content, List<Double> polygon, List<Span> spans) {
        Text(String content) {
            this(content, null, null);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Page(List<Text> lines, List<Word> words, Double width) {
        Page(List<Text> lines) {
            this(lines, null, null);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Word(String content, List<Double> polygon, Span span) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Span(int offset, int length) {
        private long end() {
            return (long) offset + length;
        }

        boolean contains(Span other) {
            return offset >= 0 && length > 0 && other.offset >= offset && other.length > 0 && other.end() <= end();
        }

        boolean overlaps(Span other) {
            return offset >= 0 && other.offset >= 0 && length > 0 && other.length > 0
                    && offset < other.end() && other.offset < end();
        }
    }
}

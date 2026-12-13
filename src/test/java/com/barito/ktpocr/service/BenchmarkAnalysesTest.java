package com.barito.ktpocr.service;

import com.barito.ktpocr.model.AzureAnalysis;
import com.barito.ktpocr.model.OcrFailure;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.barito.ktpocr.model.OcrFailure.Kind.AZURE_FAILURE;
import static com.barito.ktpocr.model.OcrMethod.V31_DOCUMENT;
import static com.barito.ktpocr.model.OcrMethod.V40_ID_DOCUMENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BenchmarkAnalysesTest {

    @TempDir
    Path directory;

    @Test
    void capturesOneAnalysisAndReplaysItWithoutCallingAzure() throws Exception {
        var json = JsonMapper.builder().build();
        var capture = new BenchmarkAnalyses(json, directory.toString(), "");
        var replay = new BenchmarkAnalyses(json, "", directory.toString());
        byte[] image = {1, 2, 3};
        var expected = json.readValue("""
                {"pages":[{"lines":[{"content":"Nama: CONTOH"}]}]}
                """, AzureAnalysis.class);
        var submissions = new AtomicInteger();

        assertThat(capture.analyze(image, V31_DOCUMENT, () -> {
            submissions.incrementAndGet();
            return expected;
        })).isEqualTo(expected);
        assertThat(replay.analyze(image, V31_DOCUMENT, () -> {
            throw new AssertionError("Replay submitted the image");
        })).isEqualTo(expected);
        assertThat(submissions).hasValue(1);

        assertThatThrownBy(() -> replay.analyze(image, V40_ID_DOCUMENT, () -> expected))
                .isInstanceOfSatisfying(OcrFailure.class, failure -> assertThat(failure.kind()).isEqualTo(AZURE_FAILURE));
        assertThatThrownBy(() -> replay.analyze(new byte[]{3, 2, 1}, V31_DOCUMENT, () -> expected))
                .isInstanceOf(OcrFailure.class);
        List<Path> files;
        try (var entries = Files.list(directory)) {
            files = entries.toList();
        }
        assertThat(files).hasSize(1);
        Files.writeString(files.getFirst(), "{}");
        assertThatThrownBy(() -> replay.analyze(image, V31_DOCUMENT, () -> expected))
                .isInstanceOf(OcrFailure.class);
    }
}

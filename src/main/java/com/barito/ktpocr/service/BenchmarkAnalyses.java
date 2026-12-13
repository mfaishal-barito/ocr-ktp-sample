package com.barito.ktpocr.service;

import com.barito.ktpocr.model.AzureAnalysis;
import com.barito.ktpocr.model.OcrFailure;
import com.barito.ktpocr.model.OcrMethod;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.function.Supplier;

import static com.barito.ktpocr.model.OcrFailure.Kind.AZURE_FAILURE;

@Component
final class BenchmarkAnalyses {

    private final JsonMapper json;
    private final Path captureDir;
    private final Path replayDir;

    BenchmarkAnalyses(JsonMapper json,
                      @Value("${ktp.benchmark.capture-dir:}") String captureDir,
                      @Value("${ktp.benchmark.replay-dir:}") String replayDir) {
        this.json = json;
        this.captureDir = captureDir.isBlank() ? null : Path.of(captureDir);
        this.replayDir = replayDir.isBlank() ? null : Path.of(replayDir);
        if (this.captureDir != null && this.replayDir != null) {
            throw new IllegalArgumentException("Choose either benchmark capture or replay.");
        }
    }

    AzureAnalysis analyze(byte[] image, OcrMethod method, Supplier<AzureAnalysis> live) {
        if (captureDir == null && replayDir == null) {
            return live.get();
        }
        String filename = method.name() + "-" + imageHash(image) + ".json";
        try {
            if (replayDir != null) {
                var capture = json.readValue(Files.readAllBytes(replayDir.resolve(filename)), Capture.class);
                if (capture == null || capture.version() != 1 || capture.analysis() == null) {
                    throw new OcrFailure(AZURE_FAILURE);
                }
                return capture.analysis();
            }
            var analysis = live.get();
            Files.createDirectories(captureDir);
            Path pending = Files.createTempFile(captureDir, "analysis-", ".tmp");
            try {
                Files.write(pending, json.writeValueAsBytes(new Capture(1, analysis)));
                Files.move(pending, captureDir.resolve(filename),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(pending);
            }
            return analysis;
        } catch (IOException | JacksonException ex) {
            throw new OcrFailure(AZURE_FAILURE);
        }
    }

    private static String imageHash(byte[] image) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(image));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable.", ex);
        }
    }

    private record Capture(int version, AzureAnalysis analysis) {}
}

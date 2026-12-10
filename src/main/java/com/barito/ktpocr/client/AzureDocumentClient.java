package com.barito.ktpocr.client;

import com.barito.ktpocr.model.AzureAnalysis;
import com.barito.ktpocr.model.OcrFailure;
import com.barito.ktpocr.model.OcrMethod;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.barito.ktpocr.model.OcrFailure.Kind.AZURE_FAILURE;
import static com.barito.ktpocr.model.OcrFailure.Kind.AZURE_THROTTLED;
import static com.barito.ktpocr.model.OcrFailure.Kind.AZURE_TIMEOUT;
import static com.barito.ktpocr.model.OcrFailure.Kind.INVALID_IMAGE;

@Component
public final class AzureDocumentClient {

    private static final Logger LOG = LoggerFactory.getLogger(AzureDocumentClient.class);
    private static final String KEY_HEADER = "Ocp-Apim-Subscription-Key";
    private static final Duration POLL_INTERVAL = Duration.ofSeconds(1);
    private static final Set<String> INVALID_IMAGE_CODES = Set.of("InvalidContent", "InvalidContentDimensions");

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final JsonMapper json;
    private final URI endpoint;
    private final String key;
    private final Duration timeout;

    AzureDocumentClient(JsonMapper json,
                        @Value("${azure.document-intelligence.endpoint}") String endpoint,
                        @Value("${azure.document-intelligence.key}") String key,
                        @Value("${azure.document-intelligence.analysis-timeout-ms}") long timeoutMillis) {
        this.json = json;
        this.endpoint = parseEndpoint(endpoint);
        if (key.isBlank()) {
            throw new IllegalArgumentException("Set AZURE_DOCUMENT_INTELLIGENCE_KEY.");
        }
        if (timeoutMillis <= 0) {
            throw new IllegalArgumentException("The Azure analysis timeout must be positive.");
        }
        this.key = key;
        this.timeout = Duration.ofMillis(timeoutMillis);
    }

    public AzureAnalysis analyze(byte[] image, String mediaType, OcrMethod method) {
        long deadline = System.nanoTime() + timeout.toNanos();
        HttpRequest submit = request(endpoint.resolve(method.analyzePath()), deadline)
                .header("Content-Type", mediaType)
                .POST(HttpRequest.BodyPublishers.ofByteArray(image))
                .build();
        HttpResponse<byte[]> response = send(submit, deadline);
        if (response.statusCode() != 202) {
            throw rejected(response);
        }

        URI operation = operationLocation(response, method);
        while (true) {
            waitToPoll(response, deadline);
            response = send(request(operation, deadline).GET().build(), deadline);
            if (response.statusCode() == 429) {
                continue;
            }
            if (response.statusCode() != 200) {
                throw rejected(response);
            }

            AnalysisResponse result = decode(response.body(), AnalysisResponse.class);
            if (result == null || result.status() == null) {
                throw new OcrFailure(AZURE_FAILURE);
            }
            switch (result.status()) {
                case "notStarted", "running" -> { }
                case "succeeded" -> {
                    if (result.analyzeResult() == null) {
                        throw new OcrFailure(AZURE_FAILURE);
                    }
                    logAnalysisResult(response.body());
                    return result.analyzeResult();
                }
                case "failed" -> throw failureFor(result.error());
                default -> throw new OcrFailure(AZURE_FAILURE);
            }
        }
    }

    private void logAnalysisResult(byte[] body) {
        if (!LOG.isDebugEnabled()) {
            return;
        }
        try {
            var result = json.readTree(body).path("analyzeResult");
            LOG.debug("Azure Document Intelligence analyzeResult\n{}", result.toPrettyString());
        } catch (JacksonException ex) {
            LOG.debug("Could not format Azure Document Intelligence analyzeResult as JSON.");
        }
    }

    private HttpRequest.Builder request(URI uri, long deadline) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw new OcrFailure(AZURE_TIMEOUT);
        }
        return HttpRequest.newBuilder(uri)
                .timeout(Duration.ofNanos(remaining))
                .header(KEY_HEADER, key)
                .header("Accept", "application/json");
    }

    private HttpResponse<byte[]> send(HttpRequest request, long deadline) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw new OcrFailure(AZURE_TIMEOUT);
        }
        var exchange = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        try {
            return exchange.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException ex) {
            exchange.cancel(true);
            throw new OcrFailure(AZURE_TIMEOUT);
        } catch (InterruptedException ex) {
            exchange.cancel(true);
            Thread.currentThread().interrupt();
            throw new OcrFailure(AZURE_FAILURE);
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof HttpTimeoutException) {
                throw new OcrFailure(AZURE_TIMEOUT);
            }
            throw new OcrFailure(AZURE_FAILURE);
        }
    }

    private URI operationLocation(HttpResponse<?> response, OcrMethod method) {
        try {
            URI operation = URI.create(response.headers().firstValue("Operation-Location").orElse(""));
            String path = operation.getRawPath();
            String expectedPrefix = method.resultPathPrefix();
            if (!endpoint.getScheme().equalsIgnoreCase(operation.getScheme())
                    || !endpoint.getHost().equalsIgnoreCase(operation.getHost())
                    || port(endpoint) != port(operation)
                    || operation.getRawUserInfo() != null
                    || operation.getRawFragment() != null
                    || path == null || !path.startsWith(expectedPrefix)
                    || !path.substring(expectedPrefix.length()).matches("[A-Za-z0-9_-]+")) {
                throw new OcrFailure(AZURE_FAILURE);
            }
            return operation;
        } catch (IllegalArgumentException ex) {
            throw new OcrFailure(AZURE_FAILURE);
        }
    }

    private static void waitToPoll(HttpResponse<?> response, long deadline) {
        Duration delay = response.headers().firstValue("Retry-After")
                .map(AzureDocumentClient::retryDelay)
                .filter(value -> value.compareTo(POLL_INTERVAL) > 0)
                .orElse(POLL_INTERVAL);
        if (delay.compareTo(Duration.ofNanos(deadline - System.nanoTime())) >= 0) {
            throw new OcrFailure(response.statusCode() == 429 ? AZURE_THROTTLED : AZURE_TIMEOUT);
        }
        try {
            TimeUnit.NANOSECONDS.sleep(delay.toNanos());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new OcrFailure(AZURE_FAILURE);
        }
    }

    private static Duration retryDelay(String value) {
        try {
            return Duration.ofSeconds(Long.parseLong(value));
        } catch (NumberFormatException ex) {
            try {
                Instant retryAt = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                return Duration.between(Instant.now(), retryAt);
            } catch (DateTimeParseException ignored) {
                return POLL_INTERVAL;
            }
        }
    }

    private OcrFailure rejected(HttpResponse<byte[]> response) {
        return switch (response.statusCode()) {
            case 429 -> new OcrFailure(AZURE_THROTTLED);
            case 400 -> {
                ErrorResponse error = decode(response.body(), ErrorResponse.class);
                yield failureFor(error == null ? null : error.error());
            }
            default -> new OcrFailure(AZURE_FAILURE);
        };
    }

    private static OcrFailure failureFor(AzureError error) {
        for (AzureError current = error; current != null; current = current.innererror()) {
            if (current.code() != null && INVALID_IMAGE_CODES.contains(current.code())) {
                return new OcrFailure(INVALID_IMAGE);
            }
        }
        return new OcrFailure(AZURE_FAILURE);
    }

    private <T> T decode(byte[] body, Class<T> type) {
        try {
            return json.readValue(body, type);
        } catch (JacksonException ex) {
            throw new OcrFailure(AZURE_FAILURE);
        }
    }

    private static URI parseEndpoint(String value) {
        try {
            URI uri = URI.create(value.strip());
            boolean secure = "https".equalsIgnoreCase(uri.getScheme());
            boolean localStub = "http".equalsIgnoreCase(uri.getScheme()) && "127.0.0.1".equals(uri.getHost());
            if ((secure || localStub) && uri.getHost() != null && uri.getRawUserInfo() == null
                    && uri.getRawQuery() == null && uri.getRawFragment() == null
                    && (uri.getPath().isEmpty() || Objects.equals(uri.getPath(), "/"))) {
                return uri;
            }
        } catch (IllegalArgumentException ignored) {
        }
        throw new IllegalArgumentException("Set AZURE_DOCUMENT_INTELLIGENCE_ENDPOINT to the Azure resource URL.");
    }

    private static int port(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record AnalysisResponse(String status, AzureAnalysis analyzeResult, AzureError error) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ErrorResponse(AzureError error) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record AzureError(String code, AzureError innererror) {}
}

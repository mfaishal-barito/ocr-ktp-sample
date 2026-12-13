package com.barito.ktpocr.client;

import com.azure.core.http.HttpHeaderName;
import com.azure.core.http.HttpHeaders;
import com.azure.core.http.HttpMethod;
import com.azure.core.http.HttpPipelineCallContext;
import com.azure.core.http.HttpPipelineNextPolicy;
import com.azure.core.http.HttpResponse;
import com.azure.core.http.policy.HttpPipelinePolicy;
import com.azure.core.util.polling.PollerFlux;
import com.barito.ktpocr.model.AzureAnalysis;
import com.barito.ktpocr.model.OcrFailure;
import com.barito.ktpocr.model.OcrMethod;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.barito.ktpocr.model.OcrFailure.Kind.AZURE_FAILURE;
import static com.barito.ktpocr.model.OcrFailure.Kind.AZURE_THROTTLED;
import static com.barito.ktpocr.model.OcrFailure.Kind.AZURE_TIMEOUT;
import static com.barito.ktpocr.model.OcrFailure.Kind.INVALID_IMAGE;

final class AzureAnalysisPolicy implements HttpPipelinePolicy {

    private static final Duration POLL_INTERVAL = Duration.ofSeconds(1);
    private static final Set<String> INVALID_IMAGE_CODES = Set.of("InvalidContent", "InvalidContentDimensions");

    private final JsonMapper json;
    private final URI endpoint;
    private final String formRecognizerApiVersion;

    AzureAnalysisPolicy(JsonMapper json, URI endpoint, String formRecognizerApiVersion) {
        this.json = json;
        this.endpoint = endpoint;
        this.formRecognizerApiVersion = formRecognizerApiVersion;
    }

    Result await(PollerFlux<?, ?> poller, OcrMethod method, String mediaType, long deadline) {
        var operation = new AnalysisOperation(method, mediaType, deadline);
        var polling = poller.setPollInterval(POLL_INTERVAL).then(Mono.<Result>error(new OcrFailure(AZURE_FAILURE)));
        // Form Recognizer fetches the final result with another GET. Complete on the first successful poll body.
        var exchange = Mono.firstWithSignal(operation.result.asMono(), polling)
                .contextWrite(context -> context.put(AnalysisOperation.class, operation))
                .toFuture();
        try {
            return exchange.get(Math.max(0, operation.remainingNanos()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException ex) {
            exchange.cancel(true);
            throw new OcrFailure(AZURE_TIMEOUT);
        } catch (InterruptedException ex) {
            exchange.cancel(true);
            Thread.currentThread().interrupt();
            throw new OcrFailure(AZURE_FAILURE);
        } catch (ExecutionException ex) {
            throw azureFailure(ex.getCause());
        }
    }

    @Override
    public Mono<HttpResponse> process(HttpPipelineCallContext context, HttpPipelineNextPolicy next) {
        return Mono.deferContextual(reactorContext -> {
            AnalysisOperation operation = reactorContext.get(AnalysisOperation.class);
            var request = context.getHttpRequest();
            request.getHeaders().remove(HttpHeaderName.CONTENT_LENGTH);
            if (request.getHttpMethod() == HttpMethod.GET && operation.location != null) {
                request.setUrl(operation.location.toString());
                return poll(next, operation);
            }
            if (request.getHttpMethod() != HttpMethod.POST || !sameOrigin(URI.create(request.getUrl().toString()))) {
                return Mono.error(new OcrFailure(AZURE_FAILURE));
            }
            if (!operation.method.usesDocumentIntelligence()) {
                request.getHeaders().set(HttpHeaderName.CONTENT_TYPE, operation.mediaType);
            }
            return readResponse(next, operation).map(response -> acceptSubmission(response, operation));
        });
    }

    private HttpResponse acceptSubmission(BufferedResponse response, AnalysisOperation operation) {
        if (response.getStatusCode() != 202) {
            throw rejected(response);
        }

        operation.location = validatedLocation(response, operation.method);
        operation.schedulePoll(response);
        if (!operation.method.usesDocumentIntelligence()) {
            // The v3.1 poller extracts its operation ID from a URL with a query string.
            URI location = operation.location;
            response.getHeaders().set(HttpHeaderName.OPERATION_LOCATION, location.getScheme() + "://"
                    + location.getRawAuthority() + location.getRawPath() + "?api-version=" + formRecognizerApiVersion);
        }
        return response;
    }

    private Mono<HttpResponse> poll(HttpPipelineNextPolicy next, AnalysisOperation operation) {
        return Mono.defer(() -> {
            long waitNanos = operation.nextPoll - System.nanoTime();
            Mono<BufferedResponse> exchange = readResponse(next, operation);
            if (waitNanos > 0) {
                exchange = exchange.delaySubscription(Duration.ofNanos(waitNanos));
            }
            return exchange.flatMap(response -> {
                if (response.getStatusCode() == 429) {
                    operation.schedulePoll(response);
                    return poll(next, operation);
                }
                return Mono.just(acceptPoll(response, operation));
            });
        });
    }

    private HttpResponse acceptPoll(BufferedResponse response, AnalysisOperation operation) {
        if (response.getStatusCode() != 200) {
            throw rejected(response);
        }

        AnalysisResponse result = decode(response.body, AnalysisResponse.class);
        if (result == null || result.status() == null) {
            throw new OcrFailure(AZURE_FAILURE);
        }
        switch (result.status()) {
            case "notStarted", "running" -> operation.schedulePoll(response);
            case "succeeded" -> {
                if (result.analyzeResult() == null) {
                    throw new OcrFailure(AZURE_FAILURE);
                }
                operation.result.tryEmitValue(new Result(result.analyzeResult(), response.body));
            }
            case "failed" -> throw failureFor(result.error());
            default -> throw new OcrFailure(AZURE_FAILURE);
        }
        return response;
    }

    private static Mono<BufferedResponse> readResponse(HttpPipelineNextPolicy next, AnalysisOperation operation) {
        return Mono.defer(() -> {
            long remaining = operation.remainingNanos();
            if (remaining <= 0) {
                return Mono.error(new OcrFailure(AZURE_TIMEOUT));
            }
            return next.clone().process()
                    .flatMap(response -> response.getBodyAsByteArray().defaultIfEmpty(new byte[0])
                            .map(body -> new BufferedResponse(response, body)))
                    .timeout(Duration.ofNanos(remaining), Mono.error(new OcrFailure(AZURE_TIMEOUT)));
        });
    }

    private URI validatedLocation(HttpResponse response, OcrMethod method) {
        try {
            String header = response.getHeaderValue(HttpHeaderName.OPERATION_LOCATION);
            URI operation = URI.create(header == null ? "" : header);
            String path = operation.getRawPath();
            String expectedPrefix = method.resultPathPrefix();
            if (sameOrigin(operation) && path != null && path.startsWith(expectedPrefix)
                    && path.substring(expectedPrefix.length()).matches("[A-Za-z0-9_-]+")) {
                return operation;
            }
        } catch (IllegalArgumentException ignored) {
        }
        throw new OcrFailure(AZURE_FAILURE);
    }

    private boolean sameOrigin(URI uri) {
        return endpoint.getScheme().equalsIgnoreCase(uri.getScheme())
                && endpoint.getHost().equalsIgnoreCase(uri.getHost())
                && port(endpoint) == port(uri)
                && uri.getRawUserInfo() == null
                && uri.getRawFragment() == null;
    }

    private static int port(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private OcrFailure rejected(BufferedResponse response) {
        return switch (response.getStatusCode()) {
            case 429 -> new OcrFailure(AZURE_THROTTLED);
            case 400 -> {
                ErrorResponse error = decode(response.body, ErrorResponse.class);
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

    private static OcrFailure azureFailure(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof OcrFailure failure) {
                return failure;
            }
            if (cause instanceof HttpTimeoutException || cause instanceof TimeoutException) {
                return new OcrFailure(AZURE_TIMEOUT);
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

    private static Duration retryDelay(String value) {
        if (value == null) {
            return POLL_INTERVAL;
        }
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

    private static final class AnalysisOperation {
        private final OcrMethod method;
        private final String mediaType;
        private final long deadline;
        private URI location;
        private long nextPoll;
        private final Sinks.One<Result> result = Sinks.one();

        private AnalysisOperation(OcrMethod method, String mediaType, long deadline) {
            this.method = method;
            this.mediaType = mediaType;
            this.deadline = deadline;
        }

        private long remainingNanos() {
            return deadline - System.nanoTime();
        }

        private void schedulePoll(HttpResponse response) {
            long now = System.nanoTime();
            Duration delay = retryDelay(response.getHeaderValue(HttpHeaderName.RETRY_AFTER));
            if (delay.compareTo(POLL_INTERVAL) < 0) {
                delay = POLL_INTERVAL;
            }
            if (delay.compareTo(Duration.ofNanos(deadline - now)) >= 0) {
                throw new OcrFailure(response.getStatusCode() == 429 ? AZURE_THROTTLED : AZURE_TIMEOUT);
            }
            nextPoll = now + delay.toNanos();
            response.getHeaders().remove(HttpHeaderName.RETRY_AFTER);
        }
    }

    private static final class BufferedResponse extends HttpResponse {
        private final int statusCode;
        private final HttpHeaders headers;
        private final byte[] body;

        private BufferedResponse(HttpResponse response, byte[] body) {
            super(response.getRequest());
            this.statusCode = response.getStatusCode();
            this.headers = new HttpHeaders(response.getHeaders());
            this.body = body;
        }

        @Override
        public int getStatusCode() {
            return statusCode;
        }

        @Override
        public String getHeaderValue(String name) {
            return headers.getValue(name);
        }

        @Override
        public HttpHeaders getHeaders() {
            return headers;
        }

        @Override
        public Flux<ByteBuffer> getBody() {
            return Flux.defer(() -> Flux.just(ByteBuffer.wrap(body)));
        }

        @Override
        public Mono<byte[]> getBodyAsByteArray() {
            return Mono.just(body);
        }

        @Override
        public Mono<String> getBodyAsString() {
            return getBodyAsString(StandardCharsets.UTF_8);
        }

        @Override
        public Mono<String> getBodyAsString(Charset charset) {
            return Mono.fromSupplier(() -> new String(body, charset));
        }
    }

    record Result(AzureAnalysis analysis, byte[] body) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record AnalysisResponse(String status, AzureAnalysis analyzeResult, AzureError error) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ErrorResponse(AzureError error) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record AzureError(String code, AzureError innererror) {}
}

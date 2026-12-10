package com.barito.ktpocr;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "logging.level.com.barito.ktpocr.client.AzureDocumentClient=DEBUG")
class KtpOcrApiTest {

    private static final String MODEL = "/formrecognizer/documentModels/prebuilt-document";
    private static final String VERSION = "api-version=2023-07-31";
    private static final String KEY = "synthetic-test-key";
    private static final String EXTRACT = "/api/v1/ktp/extract";
    private static final String SUCCESS = """
            {"status":"succeeded","analyzeResult":{
              "content":"SYNTHETIC OCR CONTENT",
              "keyValuePairs":[{"key":{"content":"NIK"},"value":{"content":"0000000000000001"},"confidence":0.99}],
              "pages":[{"lines":[{"content":"Nama: CONTOH SATU"}]}]
            }}
            """;
    private static final String LAYOUT_SUCCESS = """
            {"status":"succeeded","analyzeResult":{"pages":[{"lines":[
              {"content":"NIK: 0000000000000001"},{"content":"Nama: CONTOH SATU"}
            ]}]}}
            """;
    private static final String ID_SUCCESS = """
            {"status":"succeeded","analyzeResult":{"documents":[{
              "docType":"idDocument.nationalIdentityCard","fields":{
                "CountryRegion":{"valueCountryRegion":"IDN"},
                "DocumentNumber":{"valueString":"0000000000000001"},
                "FirstName":{"valueString":"CONTOH"},"LastName":{"valueString":"SATU"}
              }
            }]}}
            """;
    private static final Queue<Reply> SUBMISSIONS = new ConcurrentLinkedQueue<>();
    private static final Queue<Reply> POLLS = new ConcurrentLinkedQueue<>();
    private static final Queue<Call> CALLS = new ConcurrentLinkedQueue<>();
    private static final HttpServer AZURE = startAzure();

    private final JsonMapper json = JsonMapper.builder().build();
    private final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort
    private int appPort;

    @DynamicPropertySource
    static void azureProperties(DynamicPropertyRegistry registry) {
        registry.add("azure.document-intelligence.endpoint", KtpOcrApiTest::azureEndpoint);
        registry.add("azure.document-intelligence.key", () -> KEY);
    }

    @BeforeEach
    void resetAzure() {
        CALLS.clear();
        SUBMISSIONS.clear();
        POLLS.clear();
    }

    @AfterAll
    static void stopAzure() {
        AZURE.stop(0);
    }

    @Test
    void postsImageBytesAndPollsUntilTheAnalysisSucceeds(CapturedOutput output) throws Exception {
        POLLS.add(new Reply(200, "{\"status\":\"running\"}", Map.of()));
        POLLS.add(new Reply(200, SUCCESS, Map.of()));
        byte[] image = image("png");

        var response = upload(EXTRACT, "file", image);
        var fields = json.readTree(response.body());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(fields.path("nik").asString()).isEqualTo("0000000000000001");
        assertThat(fields.path("nama").asString()).isEqualTo("CONTOH SATU");
        assertThat(fields.path("golonganDarah").isNull()).isTrue();
        assertThat(CALLS).extracting(Call::method).containsExactly("POST", "GET", "GET");
        assertThat(CALLS).allSatisfy(call -> assertThat(call.key()).isEqualTo(KEY));
        assertThat(CALLS.element().path()).isEqualTo(MODEL + ":analyze?" + VERSION);
        assertThat(CALLS.element().mediaType()).isEqualTo("image/png");
        assertThat(CALLS.element().body()).containsExactly(image);
        assertThat(CALLS.stream().skip(1)).allSatisfy(call ->
                assertThat(call.path()).isEqualTo(MODEL + "/analyzeResults/sample?" + VERSION));
        assertThat(output.getOut())
                .contains("Azure Document Intelligence analyzeResult\n{", "  \"content\" : \"SYNTHETIC OCR CONTENT\"")
                .doesNotContain(KEY);
    }

    @ParameterizedTest
    @CsvSource({
            "v3.1-document,formrecognizer,2023-07-31,prebuilt-document,false",
            "v3.1-layout,formrecognizer,2023-07-31,prebuilt-layout,false",
            "v3.1-id-document,formrecognizer,2023-07-31,prebuilt-idDocument,false",
            "v4.0-layout-kv,documentintelligence,2024-11-30,prebuilt-layout,true",
            "v4.0-id-document,documentintelligence,2024-11-30,prebuilt-idDocument,false"
    })
    void selectsAndPollsTheRequestedMethod(String method, String prefix, String version, String model,
                                            boolean keyValuePairs) throws Exception {
        String body = switch (method) {
            case "v3.1-layout" -> LAYOUT_SUCCESS;
            case "v3.1-id-document", "v4.0-id-document" -> ID_SUCCESS;
            default -> SUCCESS;
        };
        POLLS.add(new Reply(200, body, Map.of()));

        var response = upload(EXTRACT + "?method=" + method, "file", image("png"));

        assertThat(response.statusCode()).isEqualTo(200);
        var fields = json.readTree(response.body());
        assertThat(fields.size()).isEqualTo(20);
        assertThat(fields.path("nik").asString()).isEqualTo("0000000000000001");
        assertThat(fields.path("nama").asString()).isEqualTo("CONTOH SATU");
        String modelPath = "/" + prefix + "/documentModels/" + model;
        String versionQuery = "api-version=" + version;
        assertThat(CALLS).extracting(Call::path).containsExactly(
                modelPath + ":analyze?" + versionQuery + (keyValuePairs ? "&features=keyValuePairs" : ""),
                modelPath + "/analyzeResults/sample?" + versionQuery);
    }

    @Test
    void appliesOneMethodToEveryImageInTheBatch() throws Exception {
        POLLS.add(new Reply(200, SUCCESS, Map.of()));
        POLLS.add(new Reply(200, SUCCESS, Map.of()));

        var response = upload(EXTRACT + "/batch?method=v4.0-layout-kv", "files", image("png"), image("jpeg"));

        assertThat(response.statusCode()).isEqualTo(200);
        var items = json.readTree(response.body()).path("items");
        assertThat(items.size()).isEqualTo(2);
        assertThat(items.get(0).path("status").asInt()).isEqualTo(200);
        assertThat(items.get(1).path("status").asInt()).isEqualTo(200);
        String submit = "/documentintelligence/documentModels/prebuilt-layout:analyze"
                + "?api-version=2024-11-30&features=keyValuePairs";
        assertThat(CALLS.stream().filter(call -> call.method().equals("POST"))).extracting(Call::path)
                .containsExactly(submit, submit);
    }

    @Test
    void rejectsAnUnsupportedMethodOrWrongResultPath() throws Exception {
        var image = image("png");
        assertError(upload(EXTRACT + "?method=", "file", image), 400, "INVALID_REQUEST");
        assertError(upload(EXTRACT + "?method=custom", "file", image), 400, "INVALID_REQUEST");
        assertError(upload(EXTRACT + "/batch?method=v4.0-id-document&method=v4.0-id-document", "files", image),
                400, "INVALID_REQUEST");
        assertThat(CALLS).isEmpty();

        SUBMISSIONS.add(new Reply(202, "", Map.of("Operation-Location", operationLocation())));
        assertError(upload(EXTRACT + "?method=v4.0-id-document", "file", image), 502, "AZURE_FAILURE");
        assertThat(CALLS).extracting(Call::method).containsExactly("POST");
    }

    @Test
    void keepsOrderedSuccessesAndErrorsInABatch() throws Exception {
        POLLS.add(new Reply(200, SUCCESS, Map.of()));
        POLLS.add(new Reply(200, """
                {"status":"succeeded","analyzeResult":{"keyValuePairs":[{"key":{"content":"Nama"},"value":{"content":"Other"}}]}}
                """, Map.of()));
        POLLS.add(new Reply(200, SUCCESS.replace("CONTOH SATU", "CONTOH DUA"), Map.of()));

        var response = upload(EXTRACT + "/batch", "files", image("png"), new byte[4_000_001],
                "%PDF-1.7".getBytes(StandardCharsets.UTF_8), image("png"), image("jpeg"));
        var items = json.readTree(response.body()).path("items");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(items.size()).isEqualTo(5);
        for (int index = 0; index < items.size(); index++) {
            assertThat(items.get(index).path("index").asInt()).isEqualTo(index);
        }
        assertThat(items.get(0).path("data").path("nama").asString()).isEqualTo("CONTOH SATU");
        assertThat(items.get(0).has("error")).isFalse();
        assertThat(items.get(1).path("status").asInt()).isEqualTo(413);
        assertThat(items.get(2).path("status").asInt()).isEqualTo(415);
        assertThat(items.get(3).path("status").asInt()).isEqualTo(422);
        assertThat(items.get(3).has("data")).isFalse();
        assertThat(items.get(4).path("data").path("nama").asString()).isEqualTo("CONTOH DUA");
        assertThat(CALLS.stream().filter(call -> call.method().equals("POST")))
                .extracting(Call::mediaType).containsExactly("image/png", "image/png", "image/jpeg");
    }

    @Test
    void rejectsInvalidRequestsWithoutCallingAzure() throws Exception {
        assertError(upload(EXTRACT, "wrong", image("png")), 400, "INVALID_REQUEST");
        assertError(upload(EXTRACT, "file", image("png"), image("png")), 400, "INVALID_REQUEST");
        assertError(upload(EXTRACT, "file", new byte[0]), 400, "INVALID_IMAGE");
        assertError(upload(EXTRACT + "/batch", "files", new byte[0], new byte[0], new byte[0], new byte[0],
                new byte[0], new byte[0]), 400, "INVALID_REQUEST");
        assertError(upload(EXTRACT + "/batch", "files"), 400, "INVALID_REQUEST");
        var wrongType = HttpRequest.newBuilder(appUri(EXTRACT))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
        assertError(http.send(wrongType, HttpResponse.BodyHandlers.ofString()), 415, "UNSUPPORTED_REQUEST_TYPE");
        assertThat(CALLS).isEmpty();
    }

    @Test
    void rejectsARequestOverTheMultipartLimit() throws Exception {
        assertError(upload(EXTRACT + "/batch", "files", new byte[21 * 1024 * 1024]), 413, "REQUEST_TOO_LARGE");
        assertThat(CALLS).isEmpty();
    }

    @Test
    void retriesThrottledPollingButDoesNotResubmitTheImage() throws Exception {
        POLLS.add(new Reply(429, "{}", Map.of("Retry-After", "1")));
        POLLS.add(new Reply(200, SUCCESS, Map.of()));

        assertThat(upload(EXTRACT, "file", image("png")).statusCode()).isEqualTo(200);
        assertThat(CALLS).extracting(Call::method).containsExactly("POST", "GET", "GET");

        SUBMISSIONS.add(new Reply(429, "{}", Map.of("Retry-After", "1")));
        assertError(upload(EXTRACT, "file", image("png")), 503, "AZURE_THROTTLED");
        assertThat(CALLS).extracting(Call::method).containsExactly("POST", "GET", "GET", "POST");
    }

    @Test
    void returnsTimeoutWhenTheNextPollWouldExceedTheDeadline() throws Exception {
        SUBMISSIONS.add(new Reply(202, "", Map.of("Operation-Location", operationLocation(), "Retry-After", "60")));

        assertError(upload(EXTRACT, "file", image("png")), 504, "AZURE_TIMEOUT");
        assertThat(CALLS).extracting(Call::method).containsExactly("POST");
    }

    @Test
    void sanitizesAzureFailuresAndOnlyPollsTheConfiguredOrigin() throws Exception {
        SUBMISSIONS.add(new Reply(202, "", Map.of("Operation-Location",
                operationLocation().replace("127.0.0.1", "localhost"))));
        assertError(upload(EXTRACT, "file", image("png")), 502, "AZURE_FAILURE");
        assertThat(CALLS).extracting(Call::method).containsExactly("POST");

        POLLS.add(new Reply(200, """
                {"status":"failed","error":{"code":"InvalidRequest","message":"synthetic upstream content",
                  "innererror":{"code":"InvalidContent"}}}
                """, Map.of()));
        var rejectedImage = upload(EXTRACT, "file", image("png"));
        assertError(rejectedImage, 400, "INVALID_IMAGE");
        assertThat(rejectedImage.body()).doesNotContain("synthetic upstream content");
    }

    private void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(json.readTree(response.body()).path("code").asString()).isEqualTo(code);
    }

    private HttpResponse<String> upload(String path, String part, byte[]... images) throws Exception {
        String boundary = "ktp-ocr-test-boundary";
        var body = new ByteArrayOutputStream();
        for (byte[] image : images) {
            body.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + part
                    + "\"; filename=\"upload\"\r\nContent-Type: application/octet-stream\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            body.writeBytes(image);
            body.writeBytes("\r\n".getBytes(StandardCharsets.UTF_8));
        }
        body.writeBytes(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        var request = HttpRequest.newBuilder(appUri(path))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .timeout(Duration.ofSeconds(15))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private URI appUri(String path) {
        return URI.create("http://127.0.0.1:" + appPort + path);
    }

    private static byte[] image(String format) throws IOException {
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB), format, bytes);
        return bytes.toByteArray();
    }

    private static HttpServer startAzure() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", KtpOcrApiTest::handleAzure);
            server.start();
            return server;
        } catch (IOException ex) {
            throw new IllegalStateException("Cannot bind the test Azure endpoint", ex);
        }
    }

    private static void handleAzure(HttpExchange exchange) throws IOException {
        try (exchange) {
            var headers = exchange.getRequestHeaders();
            var call = new Call(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                    headers.getFirst("Ocp-Apim-Subscription-Key"), headers.getFirst("Content-Type"),
                    exchange.getRequestBody().readAllBytes());
            CALLS.add(call);

            Reply reply = call.method().equals("POST") ? SUBMISSIONS.poll() : POLLS.poll();
            if (reply == null && call.method().equals("POST")) {
                var request = exchange.getRequestURI();
                String model = request.getPath().split(":", 2)[0];
                String version = request.getRawQuery().split("&", 2)[0];
                String operation = azureEndpoint() + model + "/analyzeResults/sample?" + version;
                reply = new Reply(202, "", Map.of("Operation-Location", operation));
            }
            if (reply == null) {
                reply = new Reply(500, "{}", Map.of());
            }
            reply.headers().forEach((name, value) -> exchange.getResponseHeaders().set(name, value));
            byte[] data = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(reply.status(), data.length == 0 ? -1 : data.length);
            exchange.getResponseBody().write(data);
        }
    }

    private static String azureEndpoint() {
        return "http://127.0.0.1:" + AZURE.getAddress().getPort();
    }

    private static String operationLocation() {
        return azureEndpoint() + MODEL + "/analyzeResults/sample?" + VERSION;
    }

    private record Reply(int status, String body, Map<String, String> headers) {}

    private record Call(String method, String path, String key, String mediaType, byte[] body) {}
}

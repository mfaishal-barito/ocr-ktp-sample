package com.barito.ktpocr.client;

import com.azure.ai.documentintelligence.DocumentIntelligenceAsyncClient;
import com.azure.ai.documentintelligence.DocumentIntelligenceClientBuilder;
import com.azure.ai.documentintelligence.DocumentIntelligenceServiceVersion;
import com.azure.ai.documentintelligence.models.AnalyzeDocumentOptions;
import com.azure.ai.documentintelligence.models.DocumentAnalysisFeature;
import com.azure.ai.formrecognizer.documentanalysis.DocumentAnalysisAsyncClient;
import com.azure.ai.formrecognizer.documentanalysis.DocumentAnalysisClientBuilder;
import com.azure.ai.formrecognizer.documentanalysis.DocumentAnalysisServiceVersion;
import com.azure.core.credential.AzureKeyCredential;
import com.azure.core.http.HttpPipelineBuilder;
import com.azure.core.http.jdk.httpclient.JdkHttpClientBuilder;
import com.azure.core.http.policy.AzureKeyCredentialPolicy;
import com.azure.core.http.policy.HttpPipelinePolicy;
import com.azure.core.util.BinaryData;
import com.azure.core.util.Configuration;
import com.azure.core.util.polling.PollerFlux;
import com.barito.ktpocr.model.AzureAnalysis;
import com.barito.ktpocr.model.OcrMethod;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Locale;

@Component
public final class AzureDocumentClient {

    private static final Logger LOG = LoggerFactory.getLogger(AzureDocumentClient.class);
    private static final DocumentAnalysisServiceVersion FORM_RECOGNIZER_VERSION =
            DocumentAnalysisServiceVersion.V2023_07_31;
    private static final String KEY_HEADER = "Ocp-Apim-Subscription-Key";

    private final JsonMapper json;
    private final AzureAnalysisPolicy analysisPolicy;
    private final DocumentAnalysisAsyncClient formRecognizer;
    private final DocumentIntelligenceAsyncClient documentIntelligence;
    private final Duration timeout;

    AzureDocumentClient(JsonMapper json,
                        @Value("${azure.document-intelligence.endpoint}") String endpoint,
                        @Value("${azure.document-intelligence.key}") String key,
                        @Value("${azure.document-intelligence.analysis-timeout-ms}") long timeoutMillis) {
        this.json = json;
        URI resource = parseEndpoint(endpoint);
        if (key.isBlank()) {
            throw new IllegalArgumentException("Set AZURE_DOCUMENT_INTELLIGENCE_KEY.");
        }
        if (timeoutMillis <= 0) {
            throw new IllegalArgumentException("The Azure analysis timeout must be positive.");
        }
        this.timeout = Duration.ofMillis(timeoutMillis);

        var http = new JdkHttpClientBuilder(HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER))
                .configuration(Configuration.NONE)
                .connectionTimeout(Duration.ofSeconds(5))
                .readTimeout(Duration.ZERO)
                .responseTimeout(Duration.ZERO)
                .build();
        boolean localStub = "http".equalsIgnoreCase(resource.getScheme());
        this.analysisPolicy = new AzureAnalysisPolicy(json, resource, FORM_RECOGNIZER_VERSION.getVersion());
        HttpPipelinePolicy credentialPolicy = new AzureKeyCredentialPolicy(KEY_HEADER, new AzureKeyCredential(key));
        if (localStub) {
            credentialPolicy = (context, next) -> {
                context.getHttpRequest().getHeaders().set(KEY_HEADER, key);
                return next.process();
            };
        }
        var pipeline = new HttpPipelineBuilder()
                .httpClient(http)
                .policies(analysisPolicy, credentialPolicy)
                .build();
        this.formRecognizer = new DocumentAnalysisClientBuilder()
                .endpoint(resource.toString())
                .serviceVersion(FORM_RECOGNIZER_VERSION)
                .pipeline(pipeline)
                .buildAsyncClient();
        this.documentIntelligence = new DocumentIntelligenceClientBuilder()
                .endpoint(resource.toString())
                .serviceVersion(DocumentIntelligenceServiceVersion.V2024_11_30)
                .pipeline(pipeline)
                .buildAsyncClient();
    }

    public AzureAnalysis analyze(byte[] image, String mediaType, OcrMethod method) {
        long deadline = System.nanoTime() + timeout.toNanos();
        PollerFlux<?, ?> poller;
        if (method.usesDocumentIntelligence()) {
            var options = new AnalyzeDocumentOptions(image);
            if (method.requestsKeyValuePairs()) {
                options.setDocumentAnalysisFeatures(DocumentAnalysisFeature.KEY_VALUE_PAIRS);
            }
            poller = documentIntelligence.beginAnalyzeDocument(method.modelId(), options);
        } else {
            poller = formRecognizer.beginAnalyzeDocument(method.modelId(), BinaryData.fromBytes(image));
        }

        var result = analysisPolicy.await(poller, method, mediaType, deadline);
        logAnalysisResult(result.body());
        return result.analysis();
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

    private static URI parseEndpoint(String value) {
        try {
            URI uri = URI.create(value.strip());
            boolean secure = "https".equalsIgnoreCase(uri.getScheme());
            boolean localStub = "http".equalsIgnoreCase(uri.getScheme()) && "127.0.0.1".equals(uri.getHost());
            if ((secure || localStub) && uri.getHost() != null && uri.getRawUserInfo() == null
                    && uri.getRawQuery() == null && uri.getRawFragment() == null
                    && (uri.getPath().isEmpty() || "/".equals(uri.getPath()))) {
                return URI.create(uri.getScheme().toLowerCase(Locale.ROOT) + "://" + uri.getRawAuthority());
            }
        } catch (IllegalArgumentException ignored) {
        }
        throw new IllegalArgumentException("Set AZURE_DOCUMENT_INTELLIGENCE_ENDPOINT to the Azure resource URL.");
    }
}

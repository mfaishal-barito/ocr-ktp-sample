package com.barito.ktpocr.model;

public enum OcrMethod {
    V31_DOCUMENT("v3.1-document", "prebuilt-document", false, false),
    V31_LAYOUT("v3.1-layout", "prebuilt-layout", false, false),
    V31_ID_DOCUMENT("v3.1-id-document", "prebuilt-idDocument", false, false),
    V40_LAYOUT_KV("v4.0-layout-kv", "prebuilt-layout", true, true),
    V40_ID_DOCUMENT("v4.0-id-document", "prebuilt-idDocument", true, false);

    private final String parameter;
    private final String modelId;
    private final boolean documentIntelligence;
    private final boolean keyValuePairs;

    OcrMethod(String parameter, String modelId, boolean documentIntelligence, boolean keyValuePairs) {
        this.parameter = parameter;
        this.modelId = modelId;
        this.documentIntelligence = documentIntelligence;
        this.keyValuePairs = keyValuePairs;
    }

    public static OcrMethod fromParameter(String[] parameters) {
        if (parameters == null) {
            return V31_DOCUMENT;
        }
        if (parameters.length == 1) {
            for (OcrMethod method : values()) {
                if (method.parameter.equals(parameters[0])) {
                    return method;
                }
            }
        }
        throw new OcrFailure(OcrFailure.Kind.INVALID_REQUEST);
    }

    public String modelId() {
        return modelId;
    }

    public boolean usesDocumentIntelligence() {
        return documentIntelligence;
    }

    public boolean requestsKeyValuePairs() {
        return keyValuePairs;
    }

    public String resultPathPrefix() {
        String servicePath = documentIntelligence ? "/documentintelligence" : "/formrecognizer";
        return servicePath + "/documentModels/" + modelId + "/analyzeResults/";
    }

    public boolean usesStructuredId() {
        return this == V31_ID_DOCUMENT || this == V40_ID_DOCUMENT;
    }
}

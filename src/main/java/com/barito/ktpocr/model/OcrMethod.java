package com.barito.ktpocr.model;

public enum OcrMethod {
    V31_DOCUMENT("v3.1-document", "prebuilt-document", false, false),
    V31_LAYOUT("v3.1-layout", "prebuilt-layout", false, false),
    V31_ID_DOCUMENT("v3.1-id-document", "prebuilt-idDocument", false, false),
    V40_LAYOUT_KV("v4.0-layout-kv", "prebuilt-layout", true, true),
    V40_ID_DOCUMENT("v4.0-id-document", "prebuilt-idDocument", true, false);

    private final String parameter;
    private final String modelPath;
    private final String analyzePath;

    OcrMethod(String parameter, String modelId, boolean v4, boolean keyValuePairs) {
        this.parameter = parameter;
        this.modelPath = (v4 ? "/documentintelligence" : "/formrecognizer") + "/documentModels/" + modelId;
        this.analyzePath = modelPath + ":analyze?api-version=" + (v4 ? "2024-11-30" : "2023-07-31")
                + (keyValuePairs ? "&features=keyValuePairs" : "");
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

    public String analyzePath() {
        return analyzePath;
    }

    public String resultPathPrefix() {
        return modelPath + "/analyzeResults/";
    }

    public boolean usesStructuredId() {
        return this == V31_ID_DOCUMENT || this == V40_ID_DOCUMENT;
    }
}

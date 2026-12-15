package com.barito.ktpocr.service;

import java.text.Normalizer;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

final class KtpMasterData {
    private static final Pattern SEPARATORS = Pattern.compile("(?U)[\\s\\p{Pd}/]+");
    static final String OTHER_RELIGION = "LAIN-LAIN";
    static final KtpMasterData RELIGION = new KtpMasterData(new Value("ISLAM"), new Value("KRISTEN"),
            new Value("KATOLIK"), new Value("HINDU"), new Value("BUDDHA"), new Value(OTHER_RELIGION));
    static final KtpMasterData MARITAL = new KtpMasterData(new Value("BELUM KAWIN"), new Value("KAWIN"),
            new Value("CERAI", "CERAI HIDUP", "CERAI MATI"), new Value("JANDA / DUDA", "JANDA", "DUDA"));
    static final KtpMasterData SEX = new KtpMasterData(new Value("LAKI-LAKI"), new Value("PEREMPUAN"));

    private final Map<String, String> labels;

    private KtpMasterData(Value... values) {
        Map<String, String> labels = new HashMap<>();
        for (var value : values) {
            labels.put(key(value.canonical()), value.canonical());
            for (String alias : value.aliases()) {
                labels.put(key(alias), value.canonical());
            }
        }
        this.labels = Map.copyOf(labels);
    }

    String match(String text) {
        String input = key(text);
        String exact = labels.get(input);
        if (exact != null) {
            return exact;
        }

        String best = null;
        int bestDistance = Integer.MAX_VALUE;
        boolean tied = false;
        for (var entry : labels.entrySet()) {
            String spelling = entry.getKey();
            String canonical = entry.getValue();
            int limit = spelling.length() <= 7 ? 1 : 2;
            if (canonical.equals(OTHER_RELIGION) || Math.abs(input.length() - spelling.length()) > limit) {
                continue;
            }
            int distance = editDistance(input, spelling);
            if (distance <= limit && distance < bestDistance) {
                best = canonical;
                bestDistance = distance;
                tied = false;
            } else if (distance == bestDistance && distance <= limit && !canonical.equals(best)) {
                tied = true;
            }
        }
        return tied ? null : best;
    }

    private static String key(String text) {
        return SEPARATORS.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC)
                .toUpperCase(Locale.ROOT)).replaceAll("");
    }

    private static int editDistance(String input, String spelling) {
        int[][] edits = new int[input.length() + 1][spelling.length() + 1];
        for (int row = 1; row <= input.length(); row++) {
            edits[row][0] = row;
        }
        for (int column = 1; column <= spelling.length(); column++) {
            edits[0][column] = column;
        }
        for (int row = 1; row <= input.length(); row++) {
            for (int column = 1; column <= spelling.length(); column++) {
                char inputLetter = input.charAt(row - 1);
                char expectedLetter = spelling.charAt(column - 1);
                int substitution = edits[row - 1][column - 1] + (inputLetter == expectedLetter ? 0 : 1);
                edits[row][column] = Math.min(substitution, 1 + Math.min(edits[row - 1][column], edits[row][column - 1]));
                if (row > 1 && column > 1 && inputLetter == spelling.charAt(column - 2)
                        && expectedLetter == input.charAt(row - 2)) {
                    edits[row][column] = Math.min(edits[row][column], edits[row - 2][column - 2] + 1);
                }
            }
        }
        return edits[input.length()][spelling.length()];
    }

    private record Value(String canonical, String... aliases) {}
}

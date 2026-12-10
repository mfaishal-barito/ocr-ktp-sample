package com.barito.ktpocr;

import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.barito.ktpocr.KtpFieldMapper.Field.*;
import static com.barito.ktpocr.OcrFailure.Kind.KTP_UNREADABLE;

@Component
final class KtpFieldMapper {

    enum Field {
        NIK("NIK", "NOMOR INDUK KEPENDUDUKAN"),
        NAME("NAMA", "NAMA LENGKAP"),
        BIRTH("TEMPAT TGL LAHIR", "TEMPAT TANGGAL LAHIR"),
        BIRTH_PLACE("TEMPAT LAHIR"),
        BIRTH_DATE("TGL LAHIR", "TANGGAL LAHIR"),
        SEX("JENIS KELAMIN"),
        BLOOD("GOL DARAH", "GOLONGAN DARAH"),
        ADDRESS("ALAMAT"),
        RT_RW("RT RW"),
        RT("RT"),
        RW("RW"),
        VILLAGE("KEL DESA", "KELURAHAN DESA", "DESA KELURAHAN", "KELURAHAN", "DESA"),
        DISTRICT("KECAMATAN"),
        CITY("KABUPATEN KOTA", "KAB KOTA"),
        PROVINCE("PROVINSI"),
        RELIGION("AGAMA"),
        MARITAL("STATUS PERKAWINAN"),
        OCCUPATION("PEKERJAAN"),
        NATIONALITY("KEWARGANEGARAAN"),
        VALIDITY("BERLAKU HINGGA", "MASA BERLAKU"),
        ISSUE("TEMPAT TGL TERBIT", "TEMPAT TANGGAL TERBIT", "TEMPAT TANGGAL DIKELUARKAN"),
        ISSUE_PLACE("TEMPAT TERBIT", "TEMPAT DIKELUARKAN"),
        ISSUE_DATE("TGL TERBIT", "TANGGAL TERBIT", "TGL DIKELUARKAN", "TANGGAL DIKELUARKAN");

        private final List<String> aliases;

        Field(String... aliases) {
            this.aliases = List.of(aliases);
        }
    }

    private static final Map<String, Field> LABELS = labels();
    private static final String LABEL_PATTERN = LABELS.keySet().stream()
            .sorted(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()))
            .map(label -> label.replace(" ", "[\\s./,\\-]+"))
            .collect(Collectors.joining("|", "(", ")"));
    private static final Pattern LEADING_LABEL = Pattern.compile(
            "^" + LABEL_PATTERN + "(?=\\s|[:：]|$)\\s*[:：]?\\s*", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_LABEL = Pattern.compile(
            "(?<!\\S)" + LABEL_PATTERN + "\\s*[:：]\\s*", Pattern.CASE_INSENSITIVE);
    private static final Pattern CITY_HEADER = Pattern.compile(
            "^(?:KABUPATEN|KAB\\.|KOTA)[: ]+(.+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern DATE_AT_END = Pattern.compile(
            "(?<![0-9])([0-9]{4}-[0-9]{2}-[0-9]{2}|[0-9]{1,2}[-/.][0-9]{1,2}[-/.][0-9]{4})$");
    private static final DateTimeFormatter PRINTED_DATE = DateTimeFormatter.ofPattern("d-M-uuuu")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final Set<Field> KTP_LABELS = EnumSet.of(NIK, BIRTH, BLOOD, RT_RW, VALIDITY);

    KtpFields map(AzureAnalysis analysis) {
        Map<Field, String> values = new EnumMap<>(Field.class);
        Set<Field> observed = EnumSet.noneOf(Field.class);
        readPairs(analysis.keyValuePairs(), values, observed);
        PlaceAndDate footer = readLines(analysis.pages(), values, observed);
        putIfReadable(values, ISSUE_PLACE, footer.place());
        putIfReadable(values, ISSUE_DATE, footer.date());

        long markers = observed.stream().filter(KTP_LABELS::contains).count();
        if (!values.containsKey(NIK) && (markers < 2 || values.isEmpty())) {
            throw new OcrFailure(KTP_UNREADABLE);
        }
        return new KtpFields(values.get(NIK), values.get(NAME), values.get(BIRTH_PLACE), values.get(BIRTH_DATE),
                values.get(SEX), values.get(BLOOD), values.get(ADDRESS), values.get(RT), values.get(RW),
                values.get(VILLAGE), values.get(DISTRICT), values.get(CITY), values.get(PROVINCE),
                values.get(RELIGION), values.get(MARITAL), values.get(OCCUPATION), values.get(NATIONALITY),
                values.get(VALIDITY), values.get(ISSUE_PLACE), values.get(ISSUE_DATE));
    }

    private static void readPairs(List<AzureAnalysis.KeyValuePair> pairs, Map<Field, String> values,
                                  Set<Field> observed) {
        Map<Field, Double> confidence = new EnumMap<>(Field.class);
        if (pairs == null) {
            return;
        }
        for (var pair : pairs) {
            if (pair == null || pair.key() == null || pair.key().content() == null) {
                continue;
            }
            Field field = LABELS.get(normalizeLabel(pair.key().content()));
            if (field == null) {
                continue;
            }
            observed.add(field);
            if (pair.value() == null || pair.value().content() == null) {
                continue;
            }
            double score = pair.confidence() == null ? 0 : pair.confidence();
            for (LabeledValue candidate : inlineValues(field, pair.value().content().strip())) {
                observed.add(candidate.field());
                for (LabeledValue normalized : normalizeValue(candidate)) {
                    Field target = normalized.field();
                    if (normalized.value() != null && score > confidence.getOrDefault(target, -1.0)) {
                        values.put(target, normalized.value());
                        confidence.put(target, score);
                    }
                }
            }
        }
    }

    private static PlaceAndDate readLines(List<AzureAnalysis.Page> pages, Map<Field, String> values,
                                          Set<Field> observed) {
        if (pages == null || pages.isEmpty() || pages.getFirst() == null || pages.getFirst().lines() == null) {
            return new PlaceAndDate(null, null);
        }
        List<String> lines = pages.getFirst().lines().stream()
                .filter(line -> line != null && line.content() != null)
                .map(line -> line.content().strip())
                .filter(line -> !line.isBlank())
                .toList();
        boolean startedBody = false;
        int validityLine = -1;
        for (int index = 0; index < lines.size(); index++) {
            String line = lines.get(index);
            var leading = LEADING_LABEL.matcher(line);
            if (!leading.find()) {
                if (!startedBody && CITY_HEADER.matcher(line).matches()) {
                    values.putIfAbsent(CITY, line);
                }
                continue;
            }
            Field first = LABELS.get(normalizeLabel(leading.group(1)));
            startedBody |= first != PROVINCE && first != CITY;
            List<LabeledValue> candidates = inlineValues(first, line.substring(leading.end()));
            for (LabeledValue candidate : candidates) {
                Field field = candidate.field();
                observed.add(field);
                String raw = candidate.value();
                if (raw.isBlank() && candidates.size() == 1 && index + 1 < lines.size()
                        && !LEADING_LABEL.matcher(lines.get(index + 1)).find()) {
                    raw = lines.get(++index);
                }
                for (LabeledValue normalized : normalizeValue(new LabeledValue(field, raw))) {
                    putIfReadable(values, normalized.field(), normalized.value());
                }
                if (field == VALIDITY) {
                    validityLine = index;
                }
            }
        }
        return issuanceFooter(lines, validityLine);
    }

    private static PlaceAndDate issuanceFooter(List<String> lines, int validityLine) {
        if (validityLine >= 0 && validityLine + 1 < lines.size()) {
            String next = lines.get(validityLine + 1);
            if (!LEADING_LABEL.matcher(next).find()) {
                PlaceAndDate combined = placeAndDate(next);
                if (combined.place() != null && combined.date() != null) {
                    return combined;
                }
                if (next.matches("[\\p{L}][\\p{L} .'’\\-]*") && validityLine + 2 < lines.size()) {
                    String date = isoDate(lines.get(validityLine + 2));
                    if (date != null) {
                        return new PlaceAndDate(next, date);
                    }
                }
            }
        }
        return new PlaceAndDate(null, null);
    }

    private static List<LabeledValue> inlineValues(Field first, String rest) {
        List<LabeledValue> values = new ArrayList<>();
        var matcher = INLINE_LABEL.matcher(rest);
        int start = 0;
        Field field = first;
        while (matcher.find()) {
            values.add(new LabeledValue(field, rest.substring(start, matcher.start())));
            field = LABELS.get(normalizeLabel(matcher.group(1)));
            start = matcher.end();
        }
        values.add(new LabeledValue(field, rest.substring(start)));
        return values;
    }

    private static List<LabeledValue> normalizeValue(LabeledValue candidate) {
        String value = candidate.value().strip().replaceFirst("^[:：]\\s*", "");
        if (value.isEmpty() || value.matches("[-–—]+")) {
            return List.of();
        }
        Field field = candidate.field();
        return switch (field) {
            case NIK -> {
                String digits = value.replaceAll("[\\s\\p{Zs}]", "");
                yield List.of(new LabeledValue(NIK, digits.matches("[0-9]{16}") ? digits : null));
            }
            case BIRTH_DATE, ISSUE_DATE -> List.of(new LabeledValue(field, isoDate(value)));
            case BIRTH, ISSUE -> {
                PlaceAndDate parts = placeAndDate(value);
                yield field == BIRTH
                        ? List.of(new LabeledValue(BIRTH_PLACE, parts.place()), new LabeledValue(BIRTH_DATE, parts.date()))
                        : List.of(new LabeledValue(ISSUE_PLACE, parts.place()), new LabeledValue(ISSUE_DATE, parts.date()));
            }
            case RT, RW -> List.of(new LabeledValue(field, neighborhood(value)));
            case RT_RW -> {
                String[] parts = value.split("/", -1);
                yield parts.length == 2
                        ? List.of(new LabeledValue(RT, neighborhood(parts[0].strip())),
                                new LabeledValue(RW, neighborhood(parts[1].strip())))
                        : List.of();
            }
            case VALIDITY -> List.of(new LabeledValue(VALIDITY,
                    value.matches("(?i)SEUMUR\\s+HIDUP") ? "SEUMUR HIDUP" : isoDate(value)));
            default -> List.of(new LabeledValue(field, value));
        };
    }

    private static String neighborhood(String value) {
        return value.matches("[0-9]{1,3}") ? value : null;
    }

    private static PlaceAndDate placeAndDate(String value) {
        if (value == null) {
            return new PlaceAndDate(null, null);
        }
        var date = DATE_AT_END.matcher(value);
        if (!date.find()) {
            return new PlaceAndDate(value.matches("[\\p{L}][\\p{L} .'’\\-]*") ? value : null, null);
        }
        String place = value.substring(0, date.start()).replaceFirst("[\\s,/;\\-]+$", "");
        return new PlaceAndDate(place.isBlank() ? null : place, isoDate(date.group(1)));
    }

    private static String isoDate(String value) {
        try {
            if (value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
                return LocalDate.parse(value).toString();
            }
            return LocalDate.parse(value.replace('/', '-').replace('.', '-'), PRINTED_DATE).toString();
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private static void putIfReadable(Map<Field, String> values, Field field, String value) {
        if (value != null) {
            values.putIfAbsent(field, value);
        }
    }

    private static Map<String, Field> labels() {
        Map<String, Field> labels = new HashMap<>();
        for (Field field : Field.values()) {
            field.aliases.forEach(alias -> labels.put(alias, field));
        }
        return Map.copyOf(labels);
    }

    private static String normalizeLabel(String label) {
        return label.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]+", " ").strip();
    }

    private record LabeledValue(Field field, String value) {}

    private record PlaceAndDate(String place, String date) {}
}

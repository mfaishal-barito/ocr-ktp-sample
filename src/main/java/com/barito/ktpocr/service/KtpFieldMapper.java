package com.barito.ktpocr.service;

import com.barito.ktpocr.model.AzureAnalysis;
import com.barito.ktpocr.model.KtpFields;
import com.barito.ktpocr.model.OcrFailure;
import org.springframework.stereotype.Component;

import java.text.Normalizer;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Arrays;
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
import java.util.stream.Stream;

import static com.barito.ktpocr.model.OcrFailure.Kind.KTP_UNREADABLE;
import static com.barito.ktpocr.service.KtpFieldMapper.Field.*;

@Component
final class KtpFieldMapper {

    enum Field {
        NIK("NIK", "NOMOR INDUK KEPENDUDUKAN"),
        NAME("NAMA", "NAMA LENGKAP", "NEMA"),
        BIRTH("TEMPAT TGL LAHIR", "TEMPAT TANGGAL LAHIR", "TEMPAT T GL LAHIR", "TAMPAT TGL LAHIT"),
        BIRTH_PLACE("TEMPAT LAHIR"),
        BIRTH_DATE("TGL LAHIR", "TANGGAL LAHIR"),
        SEX("JENIS KELAMIN", "JANIS KELAMIN"),
        BLOOD("GOL DARAH", "GOLONGAN DARAH", "GOL DARAN", "GIOL DARATR"),
        ADDRESS("ALAMAT", "ALAMA"),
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
            "^" + LABEL_PATTERN + "(?=\\s|[:：·!]|$)\\s*[:：·!]?\\s*",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern INLINE_LABEL = Pattern.compile(
            "(?<!\\S)" + LABEL_PATTERN + "\\s*[:：·]\\s*", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern CITY_HEADER = Pattern.compile(
            "^(?:KABUPATEN|KAB\\.|KOTA)[: ]+(.+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern DATE_AT_END = Pattern.compile(
            "(?<![0-9])([0-9]{4}\\s*-\\s*[0-9]{2}\\s*-\\s*[0-9]{2}"
                    + "|[0-9]{1,2}\\s*[-/.]\\s*[0-9]{1,2}\\s*[-/.]\\s*[0-9]{4})$");
    private static final Pattern PLACE_TEXT = Pattern.compile("[\\p{L}][\\p{L} .'’\\-]*");
    private static final Pattern BIRTH_DATE_WITH_SPACES = Pattern.compile(
            "(?<!\\S)([0-9]{1,2})\\s+([0-9]{1,2})\\s+([0-9]{4})$");
    private static final DateTimeFormatter PRINTED_DATE = DateTimeFormatter.ofPattern("d-M-uuuu")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final Pattern MALE = Pattern.compile("LAKI[\\s\\p{Pd}]*LAKI");
    private static final Pattern SEX_BEFORE_BLOOD = Pattern.compile(
            "^(.+?)\\s+(?:GOL\\.?\\s+DARA[HN]|GOLONGAN\\s+DARAH)\\b.*$",
            Pattern.DOTALL);
    private static final Pattern BLANK_VALUE = Pattern.compile("(?U)[\\s\\p{Pd}]*");
    private static final Pattern BLOOD_TYPE = Pattern.compile("(?:AB|A|B|O)[+-]?");
    private static final Set<Field> KTP_LABELS = EnumSet.of(NIK, BIRTH, BLOOD, RT_RW, VALIDITY);
    private static final Set<Field> FOOTER_ADJACENT_FIELDS = EnumSet.of(OCCUPATION, NATIONALITY, VALIDITY);
    private static final Set<Field> DETACHED_FIELDS = EnumSet.of(BLOOD, OCCUPATION, NATIONALITY, VALIDITY);
    private static final Set<Field> COMPARED_FIELDS = EnumSet.of(NAME, ADDRESS, BIRTH_PLACE, BIRTH_DATE, SEX);
    private static final String NATIONAL_ID_TYPE = "idDocument.nationalIdentityCard";
    private static final Set<String> INDONESIA = Set.of("ID", "IDN", "INDONESIA");

    KtpFields map(AzureAnalysis analysis, boolean useStructuredId) {
        Map<Field, String> values = new EnumMap<>(Field.class);
        Map<Field, String> lineValues = new EnumMap<>(Field.class);
        Map<Field, List<Reading>> readings = new EnumMap<>(Field.class);
        Set<Field> observed = EnumSet.noneOf(Field.class);
        Set<Field> unmatched = EnumSet.noneOf(Field.class);
        var page = analysis.pages() == null || analysis.pages().isEmpty() ? null : analysis.pages().getFirst();
        Layout layout = readLayout(page);
        PlaceAndDate footer = readLines(page, layout, lineValues, observed, readings, unmatched);
        if (layout != null) {
            putIfReadable(lineValues, CITY, layout.headerCity());
        }
        readPairs(analysis.keyValuePairs(), values, observed, layout, lineValues, readings, unmatched);
        lineValues.forEach(values::putIfAbsent);
        Set<Field> ambiguous = EnumSet.noneOf(Field.class);
        if (layout != null) {
            ambiguous.addAll(layout.ambiguous());
        }
        for (var entry : readings.entrySet()) {
            String value = resolveReadings(entry.getKey(), entry.getValue());
            if (value == null) {
                ambiguous.add(entry.getKey());
            } else if (!ambiguous.contains(entry.getKey())) {
                values.put(entry.getKey(), value);
            }
        }
        putIfReadable(values, ISSUE_PLACE, footer.place());
        putIfReadable(values, ISSUE_DATE, footer.date());

        long markers = observed.stream().filter(KTP_LABELS::contains).count();
        boolean readableKtp = values.containsKey(NIK) || (markers >= 2 && !values.isEmpty());
        if (useStructuredId) {
            readableKtp = readStructuredId(analysis.documents(), values, ambiguous, readableKtp);
        }
        if (!readableKtp) {
            throw new OcrFailure(KTP_UNREADABLE);
        }
        String religion = values.getOrDefault(RELIGION,
                unmatched.contains(RELIGION) ? KtpMasterData.OTHER_RELIGION : null);
        return new KtpFields(values.get(NIK), values.get(NAME), values.get(BIRTH_PLACE), values.get(BIRTH_DATE),
                values.get(SEX), values.get(BLOOD), values.get(ADDRESS), values.get(RT), values.get(RW),
                values.get(VILLAGE), values.get(DISTRICT), values.get(CITY), values.get(PROVINCE),
                religion, values.get(MARITAL), values.get(OCCUPATION), values.get(NATIONALITY),
                values.get(VALIDITY), values.get(ISSUE_PLACE), values.get(ISSUE_DATE));
    }

    private static boolean readStructuredId(List<AzureAnalysis.Document> documents, Map<Field, String> values,
                                            Set<Field> ambiguous, boolean readableKtp) {
        if (documents == null || documents.size() != 1) {
            return readableKtp;
        }
        var document = documents.getFirst();
        if (document == null || document.fields() == null) {
            return readableKtp;
        }
        boolean nationalId = NATIONAL_ID_TYPE.equals(document.docType());
        if (!nationalId && !"idDocument".equals(document.docType())) {
            return readableKtp;
        }
        var fields = document.fields();
        String country = structuredValue(fields, "CountryRegion");
        boolean indonesian = country != null && INDONESIA.contains(country.toUpperCase(Locale.ROOT));
        String nik = normalizedIdNumber(structuredValue(fields, "PersonalNumber"));
        if (nik == null) {
            nik = normalizedIdNumber(structuredValue(fields, "DocumentNumber"));
        }
        String printedNik = values.get(NIK);
        if ((country != null && !indonesian) || (printedNik != null && nik != null && !printedNik.equals(nik))) {
            return readableKtp;
        }
        if (!readableKtp && !(nationalId && indonesian && nik != null)) {
            return false;
        }

        putIfReadable(values, NIK, nik);
        String name = Stream.of("FirstName", "MiddleName", "LastName")
                .map(field -> structuredValue(fields, field)).filter(value -> value != null)
                .collect(Collectors.joining(" "));
        var sex = structuredValue(fields, "Sex");
        if (sex != null) {
            sex = switch (sex.toUpperCase(Locale.ROOT)) {
                case "M", "MALE" -> "LAKI-LAKI";
                case "F", "FEMALE" -> "PEREMPUAN";
                default -> sex;
            };
        }
        var nationality = structuredValue(fields, "Nationality");
        if (nationality != null) {
            String normalized = nationality.toUpperCase(Locale.ROOT);
            if (INDONESIA.contains(normalized) || "WNI".equals(normalized)) {
                putIfReadable(values, NATIONALITY, "WNI");
            } else if ("WNA".equals(normalized)) {
                putIfReadable(values, NATIONALITY, "WNA");
            }
        }
        fillFromId(values, ambiguous, NAME, name);
        fillFromId(values, ambiguous, BIRTH_PLACE, structuredValue(fields, "PlaceOfBirth"));
        fillFromId(values, ambiguous, BIRTH_DATE, structuredValue(fields, "DateOfBirth"));
        fillFromId(values, ambiguous, SEX, sex);
        fillFromId(values, ambiguous, ADDRESS, structuredValue(fields, "Address"));
        fillFromId(values, ISSUE_PLACE, structuredValue(fields, "PlaceOfIssue"));
        fillFromId(values, ISSUE_DATE, structuredValue(fields, "DateOfIssue"));
        fillFromId(values, VALIDITY, structuredValue(fields, "DateOfExpiration"));
        return true;
    }

    private static String structuredValue(Map<String, AzureAnalysis.DocumentField> fields, String key) {
        var field = fields.get(key);
        if (field == null) {
            return null;
        }
        return Stream.of(field.valueString(), field.valueDate(), field.valueCountryRegion(), field.content())
                .filter(value -> value != null && !value.isBlank()).findFirst()
                .map(KtpFieldMapper::cleanOcrText).map(String::strip).orElse(null);
    }

    private static String normalizedIdNumber(String value) {
        if (value == null) {
            return null;
        }
        return normalizeValue(new LabeledValue(NIK, value)).stream().findFirst().map(LabeledValue::value).orElse(null);
    }

    private static void fillFromId(Map<Field, String> values, Field field, String value) {
        if (value != null && !values.containsKey(field)) {
            for (var normalized : normalizeValue(new LabeledValue(field, value))) {
                putIfReadable(values, normalized.field(), normalized.value());
            }
        }
    }

    private static void fillFromId(Map<Field, String> values, Set<Field> ambiguous, Field field, String value) {
        if (!ambiguous.contains(field)) {
            fillFromId(values, field, value);
        }
    }

    private static void addReading(Map<Field, List<Reading>> readings, LabeledValue value, boolean positioned) {
        if (value.value() != null) {
            readings.computeIfAbsent(value.field(), ignored -> new ArrayList<>())
                    .add(new Reading(value.value(), positioned));
        }
    }

    private static String resolveReadings(Field field, List<Reading> readings) {
        String first = comparableText(readings.getFirst().text());
        if (readings.stream().allMatch(reading -> comparableText(reading.text()).equals(first))) {
            return readings.getFirst().text();
        }
        if (field == NAME || field == ADDRESS || field == BIRTH_PLACE) {
            for (Reading reading : readings) {
                String complete = comparableText(reading.text());
                if (reading.positioned() && readings.stream().map(candidate -> comparableText(candidate.text()))
                        .allMatch(candidate -> complete.equals(candidate) || complete.startsWith(candidate + " "))) {
                    return reading.text();
                }
            }
        }
        return null;
    }

    private static String comparableText(String value) {
        return value.strip().replaceAll("(?U)\\s+", " ").toUpperCase(Locale.ROOT);
    }

    private static void readPairs(List<AzureAnalysis.KeyValuePair> pairs, Map<Field, String> values,
                                  Set<Field> observed, Layout layout, Map<Field, String> lineValues,
                                  Map<Field, List<Reading>> readings, Set<Field> unmatched) {
        Map<Field, Double> confidence = new EnumMap<>(Field.class);
        if (pairs == null) {
            return;
        }
        for (var pair : pairs) {
            if (pair == null || pair.key() == null || pair.key().content() == null) {
                continue;
            }
            Field field = LABELS.get(normalizeLabel(cleanOcrText(pair.key().content())));
            if (field == null) {
                continue;
            }
            observed.add(field);
            if (pair.value() == null || pair.value().content() == null) {
                continue;
            }
            double score = pair.confidence() == null ? 0 : pair.confidence();
            for (LabeledValue candidate : inlineValues(field, cleanOcrText(pair.value().content()).strip())) {
                observed.add(candidate.field());
                for (LabeledValue normalized : normalizeReading(candidate, unmatched)) {
                    Field target = normalized.field();
                    if (COMPARED_FIELDS.contains(target)) {
                        addReading(readings, normalized, false);
                        continue;
                    }
                    if (layout != null && FOOTER_ADJACENT_FIELDS.contains(target) && lineValues.containsKey(target)
                            && layout.includesFooter(pair.value(), candidate.value(), lineValues.get(target))) {
                        continue;
                    }
                    if (normalized.value() != null && score > confidence.getOrDefault(target, -1.0)) {
                        values.put(target, normalized.value());
                        confidence.put(target, score);
                    }
                }
            }
        }
    }

    private static PlaceAndDate readLines(AzureAnalysis.Page page, Layout layout, Map<Field, String> values,
                                          Set<Field> observed, Map<Field, List<Reading>> readings,
                                          Set<Field> unmatched) {
        if (page == null || page.lines() == null) {
            return new PlaceAndDate(null, null);
        }
        Map<AzureAnalysis.Text, String> replacements = layout == null ? Map.of() : layout.replacements();
        List<String> lines = page.lines().stream()
                .filter(line -> line != null && line.content() != null)
                .map(line -> replacements.getOrDefault(line, cleanOcrText(line.content())).strip())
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
            if (first == null) {
                continue;
            }
            startedBody |= first != PROVINCE && first != CITY;
            List<LabeledValue> candidates = inlineValues(first, line.substring(leading.end()));
            for (LabeledValue candidate : candidates) {
                Field field = candidate.field();
                observed.add(field);
                String raw = candidate.value();
                boolean compared = COMPARED_FIELDS.contains(field) || field == BIRTH;
                boolean positioned = layout != null && layout.positionedLabels().contains(field);
                if (raw.isBlank() && (!compared || !positioned) && candidates.size() == 1 && index + 1 < lines.size()
                        && !LEADING_LABEL.matcher(lines.get(index + 1)).find()) {
                    raw = lines.get(++index);
                }
                for (LabeledValue normalized : normalizeReading(new LabeledValue(field, raw), unmatched)) {
                    if (COMPARED_FIELDS.contains(normalized.field())) {
                        addReading(readings, normalized, positioned);
                    } else {
                        putIfReadable(values, normalized.field(), normalized.value());
                    }
                }
                if (field == VALIDITY) {
                    validityLine = index;
                }
            }
        }
        return layout != null && layout.sawFooterText() ? layout.issueDetails() : issuanceFooter(lines, validityLine);
    }

    private static Layout readLayout(AzureAnalysis.Page page) {
        if (page == null || page.lines() == null || page.width() == null
                || !Double.isFinite(page.width()) || page.width() <= 0) {
            return null;
        }
        PageAxes axes = PageAxes.from(page.lines());
        List<PositionedLine> lines = page.lines().stream().filter(line -> line != null && line.content() != null)
                .map(line -> {
                    String text = cleanOcrText(line.content());
                    return new PositionedLine(line, Box.from(line.polygon(), axes), leadingField(text), text);
                })
                .filter(line -> line.box() != null).toList();
        Map<AzureAnalysis.Text, String> replacements = new HashMap<>();
        Set<Field> ambiguous = EnumSet.noneOf(Field.class);
        Set<Field> positionedLabels = EnumSet.noneOf(Field.class);
        lines.stream().map(PositionedLine::field).filter(field -> field != null).forEach(positionedLabels::add);
        List<PositionedWord> words = positionedWords(page.words(), axes);
        String city = positionedCityHeader(lines);
        attachBirthDetails(lines, page.width(), replacements, ambiguous);
        attachComparedValues(lines, words, page.width(), replacements, ambiguous);
        recoverSexBesideBloodLabel(lines, replacements, positionedLabels, ambiguous);
        attachDetachedValues(lines, page.width(), replacements);
        List<PositionedLine> anchors = lines.stream().filter(line -> FOOTER_ADJACENT_FIELDS.contains(line.field()))
                .sorted(Comparator.comparingDouble(line -> line.box().centerY())).toList();
        if (anchors.isEmpty()) {
            return new Layout(replacements, List.of(), false, city, positionedLabels, ambiguous);
        }

        double rowHeight = anchors.stream().mapToDouble(line -> line.box().height()).average().orElseThrow();
        double columnStart = anchors.stream().mapToDouble(line -> line.box().left()).min().orElseThrow()
                + page.width() / 2;
        double top = anchors.getFirst().box().centerY() - 2 * rowHeight;
        double bottom = anchors.getLast().box().centerY() + 2 * rowHeight;
        List<IssueText> candidates = new ArrayList<>();
        for (var line : lines) {
            double centerY = line.box().centerY();
            if (centerY < top || centerY > bottom || line.box().right() < columnStart) {
                continue;
            }
            if (line.field() == null && line.box().left() >= columnStart) {
                candidates.add(new IssueText(line, line.text().strip(), "", line.box(),
                        spans(line.source())));
            } else if (FOOTER_ADJACENT_FIELDS.contains(line.field())) {
                candidates.addAll(splitFooterText(line, words, columnStart, rowHeight));
            }
        }

        List<IssueText> places = candidates.stream()
                .filter(candidate -> PLACE_TEXT.matcher(candidate.content()).matches()).toList();
        List<IssueText> dates = candidates.stream()
                .filter(candidate -> DATE_AT_END.matcher(candidate.content()).matches()
                        && isoDate(candidate.content()) != null).toList();
        List<IssueText> footer = uniqueFooter(places, dates, rowHeight);
        footer.forEach(text -> replacements.put(text.line().source(), text.body()));
        return new Layout(replacements, footer, !places.isEmpty() || !dates.isEmpty(), city,
                positionedLabels, ambiguous);
    }

    private static List<PositionedWord> positionedWords(List<AzureAnalysis.Word> words, PageAxes axes) {
        if (words == null) {
            return List.of();
        }
        return words.stream().filter(word -> word != null && word.span() != null && word.content() != null)
                .map(word -> new PositionedWord(word, Box.from(word.polygon(), axes), cleanOcrText(word.content())))
                .filter(word -> word.box() != null)
                .sorted(Comparator.comparingInt(word -> word.source().span().offset())).toList();
    }

    private static List<IssueText> splitFooterText(PositionedLine line, List<PositionedWord> words,
                                                   double columnStart, double rowHeight) {
        var lineSpans = spans(line.source());
        List<PositionedWord> lineWords = words.stream()
                .filter(word -> lineSpans.stream().anyMatch(span -> span.contains(word.source().span()))).toList();
        List<IssueText> candidates = new ArrayList<>();
        for (int i = 1; i < lineWords.size(); i++) {
            Box next = lineWords.get(i).box();
            if (next.left() < columnStart || next.left() - lineWords.get(i - 1).box().right() < 2 * rowHeight) {
                continue;
            }
            List<PositionedWord> right = lineWords.subList(i, lineWords.size());
            String suffix = right.stream().map(PositionedWord::text).collect(Collectors.joining(" "));
            String body = withoutSuffix(line.text(), suffix);
            if (body != null && !body.isBlank()) {
                candidates.add(new IssueText(line, suffix, body, next.union(right.getLast().box()),
                        right.stream().map(word -> word.source().span()).toList()));
            }
        }
        return candidates;
    }

    private static List<IssueText> uniqueFooter(List<IssueText> places, List<IssueText> dates, double rowHeight) {
        List<IssueText> footer = List.of();
        for (IssueText date : dates) {
            var above = places.stream().filter(place -> {
                double distance = date.box().centerY() - place.box().centerY();
                return distance >= rowHeight / 2 && distance <= 3 * rowHeight && place.box().alignedWith(date.box());
            }).sorted(Comparator.comparingDouble(place -> place.box().centerY())).toList();
            if (above.isEmpty()) {
                continue;
            }
            if (!footer.isEmpty() || above.size() > 2) {
                return List.of();
            }
            if (above.size() == 1) {
                footer = List.of(above.getFirst(), date);
                continue;
            }
            IssueText upper = above.getFirst();
            IssueText lower = above.getLast();
            double placeGap = lower.box().centerY() - upper.box().centerY();
            if (placeGap < rowHeight / 2 || placeGap > 1.6 * rowHeight
                    || !upper.box().alignedWith(lower.box()) || CITY_HEADER.matcher(lower.content()).matches()) {
                return List.of();
            }
            footer = List.of(upper, lower, date);
        }
        return footer;
    }

    private static String positionedCityHeader(List<PositionedLine> lines) {
        double nikRow = lines.stream().filter(line -> line.field() == NIK)
                .mapToDouble(line -> line.box().centerY()).min().orElse(Double.NEGATIVE_INFINITY);
        var candidates = lines.stream().filter(line -> line.box().centerY() < nikRow)
                .map(line -> line.text().strip())
                .filter(text -> CITY_HEADER.matcher(text).matches()).distinct().limit(2).toList();
        return candidates.size() == 1 ? candidates.getFirst() : null;
    }

    private static void attachBirthDetails(List<PositionedLine> lines, double pageWidth,
                                           Map<AzureAnalysis.Text, String> replacements, Set<Field> ambiguous) {
        for (var label : lines) {
            if (label.field() != BIRTH) {
                continue;
            }
            String text = label.text().strip();
            var leading = LEADING_LABEL.matcher(text);
            leading.find();
            String firstPart = text.substring(leading.end());
            PositionedLine valueLine = label;
            if (firstPart.isBlank()) {
                var detached = detachedValues(lines, label, bodyRightLimit(lines, label, pageWidth), replacements)
                        .stream().filter(line -> {
                            var parts = birthDetails(detachedText(line));
                            return parts.place() != null || parts.date() != null;
                        }).toList();
                if (detached.isEmpty()) {
                    continue;
                }
                if (detached.size() > 1) {
                    var places = detached.stream().filter(line -> PLACE_TEXT.matcher(detachedText(line)).matches())
                            .toList();
                    var dates = detached.stream().filter(line -> birthDate(detachedText(line)) != null).toList();
                    if (places.size() == 1 && places.size() + dates.size() == detached.size()
                            && dates.stream().allMatch(date -> date.box().left() >= places.getFirst().box().right())) {
                        String place = detachedText(places.getFirst());
                        String date = uniqueDate(dates);
                        if (date == null) {
                            ambiguous.add(BIRTH_DATE);
                        }
                        replacements.put(label.source(), text + " " + place + (date == null ? "" : " " + date));
                        detached.forEach(line -> replacements.put(line.source(), ""));
                    } else {
                        ambiguous.add(BIRTH_PLACE);
                        ambiguous.add(BIRTH_DATE);
                    }
                    continue;
                }
                valueLine = detached.getFirst();
                firstPart = detachedText(valueLine);
            }
            String complete = firstPart;
            if (PLACE_TEXT.matcher(firstPart).matches()) {
                var continuations = birthContinuations(lines, label, valueLine, replacements);
                var distinct = continuations.stream().map(KtpFieldMapper::detachedText)
                        .map(KtpFieldMapper::comparableText).distinct().limit(2).toList();
                if (distinct.size() == 1) {
                    complete += " " + detachedText(continuations.getFirst());
                    continuations.forEach(line -> replacements.put(line.source(), ""));
                } else if (distinct.size() > 1) {
                    ambiguous.add(BIRTH_DATE);
                    if (continuations.stream().map(line -> birthDetails(detachedText(line)).place())
                            .anyMatch(place -> place != null)) {
                        ambiguous.add(BIRTH_PLACE);
                    }
                }
            }
            if (valueLine != label || !complete.equals(firstPart)) {
                replacements.put(label.source(), text.substring(0, leading.end()).stripTrailing() + " " + complete);
                if (valueLine != label) {
                    replacements.put(valueLine.source(), "");
                }
            }
        }
    }

    private static List<PositionedLine> birthContinuations(List<PositionedLine> lines, PositionedLine label,
                                                           PositionedLine valueLine,
                                                           Map<AzureAnalysis.Text, String> replacements) {
        Box first = valueLine.box();
        double height = first.height();
        double minLeft = valueLine == label ? label.box().left() + 4 * height : first.left() - height;
        double maxLeft = valueLine == label ? first.right() : first.left() + height;
        double nextLabelRow = lines.stream()
                .filter(line -> line.field() != null && line.box().left() <= label.box().left() + height
                        && line.box().centerY() > label.box().centerY() + height / 2)
                .mapToDouble(line -> line.box().centerY()).min().orElse(Double.POSITIVE_INFINITY);
        return lines.stream().filter(line -> line.field() == null && !replacements.containsKey(line.source())
                        && line.box().left() >= minLeft && line.box().left() <= maxLeft
                        && line.box().centerY() >= first.centerY() + height / 2
                        && line.box().centerY() <= first.centerY() + 1.6 * height
                        && line.box().centerY() < nextLabelRow
                        && birthDetails(detachedText(line)).date() != null).toList();
    }

    private static String uniqueDate(List<PositionedLine> lines) {
        var dates = lines.stream().map(line -> birthDate(detachedText(line))).distinct().limit(2).toList();
        return dates.size() == 1 ? dates.getFirst() : null;
    }

    private static void attachComparedValues(List<PositionedLine> lines, List<PositionedWord> words, double pageWidth,
                                             Map<AzureAnalysis.Text, String> replacements, Set<Field> ambiguous) {
        for (var label : lines) {
            Field field = label.field();
            if (!COMPARED_FIELDS.contains(field)) {
                continue;
            }
            String text = label.text().strip();
            var leading = LEADING_LABEL.matcher(text);
            if (!leading.find()) {
                continue;
            }
            String raw = text.substring(leading.end());
            boolean wraps = field == NAME || field == ADDRESS;
            PositionedLine first = label;
            if (raw.isBlank()) {
                var candidates = detachedValues(lines, label, bodyRightLimit(lines, label, pageWidth), replacements)
                        .stream().filter(line -> plausibleDetached(field, detachedText(line))).toList();
                if (candidates.isEmpty()) {
                    continue;
                }
                if (candidates.stream().map(line -> field == SEX ? KtpMasterData.SEX.match(sexText(detachedText(line)))
                                : comparableText(detachedText(line)))
                        .distinct().limit(2).count() > 1) {
                    ambiguous.add(field);
                    continue;
                }
                first = candidates.getFirst();
                raw = detachedText(first);
                candidates.forEach(line -> replacements.put(line.source(), ""));
            }
            if (wraps && !INLINE_LABEL.matcher(raw).find()) {
                double valueLeft = first == label ? inlineValueLeft(label, words, raw) : first.box().left();
                if (Double.isFinite(valueLeft)) {
                    double height = first.box().height();
                    double stop = lines.stream().filter(line -> line.field() != null
                                    && line.box().centerY() > label.box().centerY() + height / 2)
                            .mapToDouble(line -> line.box().centerY()).min().orElse(Double.POSITIVE_INFINITY);
                    var row = first.box();
                    while (true) {
                        double center = row.centerY();
                        var next = lines.stream().filter(line -> line.field() == null
                                        && !replacements.containsKey(line.source())
                                        && Math.abs(line.box().left() - valueLeft) <= height
                                        && line.box().centerY() > center + height / 2
                                        && line.box().centerY() <= center + 1.6 * height
                                        && line.box().centerY() < stop - height / 2
                                        && plausibleDetached(field, detachedText(line)))
                                .limit(2).toList();
                        if (next.size() != 1) {
                            if (next.size() > 1) {
                                ambiguous.add(field);
                            }
                            break;
                        }
                        var continuation = next.getFirst();
                        raw += " " + detachedText(continuation);
                        replacements.put(continuation.source(), "");
                        row = continuation.box();
                    }
                }
            }
            replacements.put(label.source(), text.substring(0, leading.end()).stripTrailing() + " " + raw);
        }
    }

    private static double bodyRightLimit(List<PositionedLine> lines, PositionedLine label, double pageWidth) {
        return lines.stream().filter(line -> line.field() != null && line.box().left() >= label.box().right()
                        && Math.abs(line.box().centerY() - label.box().centerY()) <= label.box().height() / 2)
                .mapToDouble(line -> line.box().left()).min().orElse(label.box().left() + pageWidth / 2);
    }

    private static double inlineValueLeft(PositionedLine label, List<PositionedWord> words, String value) {
        var lineSpans = spans(label.source());
        String firstToken = value.split("\\s+", 2)[0];
        var starts = words.stream().filter(word -> lineSpans.stream().anyMatch(span -> span.contains(word.source().span()))
                        && word.text().equals(firstToken))
                .limit(2).toList();
        return starts.size() == 1 ? starts.getFirst().box().left() : Double.NaN;
    }

    private static String detachedText(PositionedLine line) {
        return line.text().strip().replaceFirst("^(?:[:：·]\\s*|[.]\\s+)", "");
    }

    private static boolean plausibleDetached(Field field, String value) {
        if (field == SEX) {
            return KtpMasterData.SEX.match(sexText(value)) != null;
        }
        if (INLINE_LABEL.matcher(value).find() || value.isBlank()) {
            return false;
        }
        if (field == NAME || field == BIRTH_PLACE) {
            return value.matches("[\\p{L}][\\p{L}\\p{M} .,'’\\-]*");
        }
        if (field == ADDRESS) {
            return value.codePoints().anyMatch(Character::isLetter);
        }
        return normalizeValue(new LabeledValue(field, value)).stream().anyMatch(item -> item.value() != null);
    }

    private static void attachDetachedValues(List<PositionedLine> lines, double pageWidth,
                                             Map<AzureAnalysis.Text, String> replacements) {
        for (var anchor : lines) {
            if (!DETACHED_FIELDS.contains(anchor.field())) {
                continue;
            }
            String label = replacements.getOrDefault(anchor.source(), anchor.text()).strip();
            var leading = LEADING_LABEL.matcher(label);
            if (!leading.find() || leading.end() != label.length()) {
                continue;
            }
            double rightLimit = anchor.field() == BLOOD ? pageWidth : anchor.box().left() + pageWidth / 2;
            var nearby = detachedValues(lines, anchor, rightLimit, replacements);
            if (nearby.size() == 1) {
                var value = nearby.getFirst();
                replacements.put(anchor.source(), label + " " + value.text().strip());
                replacements.put(value.source(), "");
            }
        }
    }

    private static void recoverSexBesideBloodLabel(List<PositionedLine> lines,
                                                   Map<AzureAnalysis.Text, String> replacements,
                                                   Set<Field> positionedLabels, Set<Field> ambiguous) {
        if (positionedLabels.contains(SEX)) {
            return;
        }
        var candidates = lines.stream().filter(line -> line.field() == null && !replacements.containsKey(line.source())
                        && exactSex(detachedText(line))
                        && lines.stream().anyMatch(blood -> blood.field() == BLOOD
                            && blood.box().left() >= line.box().right()
                            && Math.abs(blood.box().centerY() - line.box().centerY()) <= line.box().height() / 2))
                .toList();
        if (candidates.size() == 1) {
            var source = candidates.getFirst().source();
            replacements.put(source, "JENIS KELAMIN: " + detachedText(candidates.getFirst()));
        } else if (candidates.size() > 1) {
            ambiguous.add(SEX);
        }
    }

    private static List<PositionedLine> detachedValues(List<PositionedLine> lines, PositionedLine anchor,
                                                        double rightLimit,
                                                        Map<AzureAnalysis.Text, String> replacements) {
        return lines.stream()
                .filter(line -> line.field() == null && !replacements.containsKey(line.source())
                        && line.box().left() >= anchor.box().right() && line.box().left() < rightLimit
                        && Math.abs(line.box().centerY() - anchor.box().centerY()) <= anchor.box().height() / 2)
                .toList();
    }

    private static Field leadingField(String line) {
        var leading = LEADING_LABEL.matcher(line.strip());
        return leading.find() ? LABELS.get(normalizeLabel(leading.group(1))) : null;
    }

    private static List<AzureAnalysis.Span> spans(AzureAnalysis.Text text) {
        return text.spans() == null ? List.of() : text.spans().stream().filter(span -> span != null).toList();
    }

    private static String withoutSuffix(String text, String suffix) {
        if (suffix.isBlank()) {
            return null;
        }
        String pattern = Arrays.stream(suffix.strip().split("\\s+")).map(Pattern::quote)
                .collect(Collectors.joining("\\s+"));
        var match = Pattern.compile("(?iu)(?<!\\S)" + pattern + "\\s*$").matcher(text);
        return match.find() ? text.substring(0, match.start()).stripTrailing() : null;
    }

    private static PlaceAndDate issuanceFooter(List<String> lines, int validityLine) {
        if (validityLine >= 0 && validityLine + 1 < lines.size()) {
            String next = lines.get(validityLine + 1);
            if (!LEADING_LABEL.matcher(next).find()) {
                PlaceAndDate combined = placeAndDate(next);
                if (combined.place() != null && combined.date() != null) {
                    return combined;
                }
                if (PLACE_TEXT.matcher(next).matches() && validityLine + 2 < lines.size()) {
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
            Field next = LABELS.get(normalizeLabel(matcher.group(1)));
            if (next == null) {
                continue;
            }
            values.add(new LabeledValue(field, rest.substring(start, matcher.start())));
            field = next;
            start = matcher.end();
        }
        values.add(new LabeledValue(field, rest.substring(start)));
        return values;
    }

    private static List<LabeledValue> normalizeReading(LabeledValue candidate, Set<Field> unmatched) {
        var normalized = normalizeValue(candidate);
        if (candidate.field() == RELIGION && !normalized.isEmpty() && normalized.getFirst().value() == null) {
            unmatched.add(RELIGION);
        }
        return normalized;
    }

    private static List<LabeledValue> normalizeValue(LabeledValue candidate) {
        String value = candidate.value().strip().replaceFirst("^[:：·]\\s*", "");
        if (BLANK_VALUE.matcher(value).matches()) {
            return List.of();
        }
        Field field = candidate.field();
        return switch (field) {
            case NIK -> {
                String digits = value.replaceAll("[\\s\\p{Zs}]", "");
                yield List.of(new LabeledValue(NIK, digits.matches("[0-9]{16}") ? digits : null));
            }
            case SEX -> List.of(new LabeledValue(SEX, KtpMasterData.SEX.match(sexText(value))));
            case RELIGION -> List.of(new LabeledValue(RELIGION, KtpMasterData.RELIGION.match(value)));
            case MARITAL -> List.of(new LabeledValue(MARITAL, KtpMasterData.MARITAL.match(value)));
            case BLOOD -> {
                String bloodType = value.toUpperCase(Locale.ROOT);
                yield List.of(new LabeledValue(BLOOD, BLOOD_TYPE.matcher(bloodType).matches() ? bloodType : null));
            }
            case BIRTH_DATE -> List.of(new LabeledValue(field, birthDate(value)));
            case ISSUE_DATE -> List.of(new LabeledValue(field, isoDate(value)));
            case BIRTH, ISSUE -> {
                PlaceAndDate parts = field == BIRTH ? birthDetails(value) : placeAndDate(value);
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

    private static String sexText(String value) {
        String sex = value.strip().replaceFirst("^(?:[:：·]\\s*|[.]\\s+)", "").toUpperCase(Locale.ROOT);
        var merged = SEX_BEFORE_BLOOD.matcher(sex);
        return merged.matches() ? merged.group(1) : sex;
    }

    private static boolean exactSex(String value) {
        String sex = sexText(value);
        return sex.equals("PEREMPUAN") || MALE.matcher(sex).matches();
    }

    private static String birthDate(String value) {
        return isoDate(BIRTH_DATE_WITH_SPACES.matcher(value).replaceFirst("$1-$2-$3"));
    }

    private static PlaceAndDate birthDetails(String value) {
        return placeAndDate(BIRTH_DATE_WITH_SPACES.matcher(value).replaceFirst("$1-$2-$3"));
    }

    private static PlaceAndDate placeAndDate(String value) {
        if (value == null) {
            return new PlaceAndDate(null, null);
        }
        var date = DATE_AT_END.matcher(value);
        if (!date.find()) {
            return new PlaceAndDate(PLACE_TEXT.matcher(value).matches() ? value : null, null);
        }
        String place = value.substring(0, date.start()).replaceFirst("[\\s,/;\\-]+$", "");
        return new PlaceAndDate(place.isBlank() ? null : place, isoDate(date.group(1)));
    }

    private static String isoDate(String value) {
        try {
            value = value.replaceAll("(?<=\\d)\\s*([-/.])\\s*(?=\\d)", "$1");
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
        return Normalizer.normalize(label, Normalizer.Form.NFKD).toUpperCase(Locale.ROOT)
                .replaceAll("\\p{M}+", "").replaceAll("[^A-Z0-9]+", " ").strip();
    }

    private static String cleanOcrText(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFC)
                .replace('ı', 'i').replace('İ', 'I')
                .replace('Ş', 'S').replace('ş', 's').replace('Ș', 'S').replace('ș', 's')
                .replace('Ø', 'O').replace('ø', 'o').replace('Ų', 'U').replace('ų', 'u');
    }

    private record LabeledValue(Field field, String value) {}

    private record Reading(String text, boolean positioned) {}

    private record PlaceAndDate(String place, String date) {}

    private record Layout(Map<AzureAnalysis.Text, String> replacements, List<IssueText> footer,
                          boolean sawFooterText, String headerCity, Set<Field> positionedLabels, Set<Field> ambiguous) {
        PlaceAndDate issueDetails() {
            if (footer.isEmpty()) {
                return new PlaceAndDate(null, null);
            }
            String place = footer.subList(0, footer.size() - 1).stream()
                    .map(IssueText::content).collect(Collectors.joining(" "));
            return new PlaceAndDate(place, isoDate(footer.getLast().content()));
        }

        boolean includesFooter(AzureAnalysis.Text value, String raw, String clean) {
            var valueSpans = spans(value);
            for (IssueText text : footer) {
                if (valueSpans.stream().anyMatch(span -> text.spans().stream().anyMatch(span::overlaps))) {
                    return true;
                }
                String prefix = withoutSuffix(raw, text.content());
                if (prefix != null && prefix.strip().replaceAll("\\s+", " ")
                        .equalsIgnoreCase(clean.replaceAll("\\s+", " "))) {
                    return true;
                }
            }
            return false;
        }
    }

    private record IssueText(PositionedLine line, String content, String body, Box box,
                             List<AzureAnalysis.Span> spans) {}

    private record PositionedLine(AzureAnalysis.Text source, Box box, Field field, String text) {}

    private record PositionedWord(AzureAnalysis.Word source, Box box, String text) {}

    private record PageAxes(double cos, double sin) {
        static PageAxes from(List<AzureAnalysis.Text> lines) {
            double horizontal = 0;
            double vertical = 0;
            for (var line : lines) {
                if (line == null || !Box.validPolygon(line.polygon())) {
                    continue;
                }
                var p = line.polygon();
                horizontal += p.get(2) - p.get(0);
                vertical += p.get(3) - p.get(1);
            }
            double length = Math.hypot(horizontal, vertical);
            return length > 0 ? new PageAxes(horizontal / length, vertical / length) : new PageAxes(1, 0);
        }
    }

    private record Box(double left, double top, double right, double bottom) {
        static boolean validPolygon(List<Double> polygon) {
            return polygon != null && polygon.size() == 8
                    && polygon.stream().allMatch(value -> value != null && Double.isFinite(value));
        }

        static Box from(List<Double> polygon, PageAxes axes) {
            if (!validPolygon(polygon)) {
                return null;
            }
            double left = Double.POSITIVE_INFINITY;
            double top = Double.POSITIVE_INFINITY;
            double right = Double.NEGATIVE_INFINITY;
            double bottom = Double.NEGATIVE_INFINITY;
            for (int i = 0; i < polygon.size(); i += 2) {
                double x = polygon.get(i) * axes.cos() + polygon.get(i + 1) * axes.sin();
                double y = polygon.get(i + 1) * axes.cos() - polygon.get(i) * axes.sin();
                left = Math.min(left, x);
                right = Math.max(right, x);
                top = Math.min(top, y);
                bottom = Math.max(bottom, y);
            }
            return left < right && top < bottom ? new Box(left, top, right, bottom) : null;
        }

        double height() {
            return bottom - top;
        }

        double centerY() {
            return (top + bottom) / 2;
        }

        Box union(Box other) {
            return new Box(Math.min(left, other.left), Math.min(top, other.top), Math.max(right, other.right),
                    Math.max(bottom, other.bottom));
        }

        boolean alignedWith(Box other) {
            double centerX = (left + right) / 2;
            double otherCenterX = (other.left + other.right) / 2;
            return (otherCenterX >= left && otherCenterX <= right)
                    || (centerX >= other.left && centerX <= other.right);
        }
    }
}

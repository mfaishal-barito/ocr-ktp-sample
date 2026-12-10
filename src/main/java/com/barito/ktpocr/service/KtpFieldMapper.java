package com.barito.ktpocr.service;

import com.barito.ktpocr.model.AzureAnalysis;
import com.barito.ktpocr.model.KtpFields;
import com.barito.ktpocr.model.OcrFailure;
import org.springframework.stereotype.Component;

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
    private static final Pattern PLACE_TEXT = Pattern.compile("[\\p{L}][\\p{L} .'’\\-]*");
    private static final DateTimeFormatter PRINTED_DATE = DateTimeFormatter.ofPattern("d-M-uuuu")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final Pattern MALE = Pattern.compile("LAKI[\\s\\p{Pd}]*LAKI");
    private static final Pattern BLOOD_TYPE = Pattern.compile("(?:AB|A|B|O)[+-]?");
    private static final Set<Field> KTP_LABELS = EnumSet.of(NIK, BIRTH, BLOOD, RT_RW, VALIDITY);
    private static final Set<Field> FOOTER_ADJACENT_FIELDS = EnumSet.of(OCCUPATION, NATIONALITY, VALIDITY);
    private static final Set<Field> DETACHED_FIELDS = EnumSet.of(SEX, BLOOD, OCCUPATION, NATIONALITY, VALIDITY);
    private static final String NATIONAL_ID_TYPE = "idDocument.nationalIdentityCard";
    private static final Set<String> INDONESIA = Set.of("ID", "IDN", "INDONESIA");

    KtpFields map(AzureAnalysis analysis, boolean useStructuredId) {
        Map<Field, String> values = new EnumMap<>(Field.class);
        Map<Field, String> lineValues = new EnumMap<>(Field.class);
        Set<Field> observed = EnumSet.noneOf(Field.class);
        var page = analysis.pages() == null || analysis.pages().isEmpty() ? null : analysis.pages().getFirst();
        Layout layout = readLayout(page);
        PlaceAndDate footer = readLines(page, layout, lineValues, observed);
        if (layout != null) {
            putIfReadable(lineValues, CITY, layout.headerCity());
        }
        readPairs(analysis.keyValuePairs(), values, observed, layout, lineValues);
        String pairBirthPlace = values.get(BIRTH_PLACE);
        String lineBirthPlace = lineValues.get(BIRTH_PLACE);
        if (!values.containsKey(BIRTH_DATE) && lineValues.containsKey(BIRTH_DATE)
                && pairBirthPlace != null && lineBirthPlace != null
                && normalizeLabel(lineBirthPlace).startsWith(normalizeLabel(pairBirthPlace) + " ")) {
            values.put(BIRTH_PLACE, lineBirthPlace);
        }
        lineValues.forEach(values::putIfAbsent);
        putIfReadable(values, ISSUE_PLACE, footer.place());
        putIfReadable(values, ISSUE_DATE, footer.date());

        long markers = observed.stream().filter(KTP_LABELS::contains).count();
        boolean readableKtp = values.containsKey(NIK) || (markers >= 2 && !values.isEmpty());
        if (useStructuredId) {
            readableKtp = readStructuredId(analysis.documents(), values, readableKtp);
        }
        if (!readableKtp) {
            throw new OcrFailure(KTP_UNREADABLE);
        }
        return new KtpFields(values.get(NIK), values.get(NAME), values.get(BIRTH_PLACE), values.get(BIRTH_DATE),
                values.get(SEX), values.get(BLOOD), values.get(ADDRESS), values.get(RT), values.get(RW),
                values.get(VILLAGE), values.get(DISTRICT), values.get(CITY), values.get(PROVINCE),
                values.get(RELIGION), values.get(MARITAL), values.get(OCCUPATION), values.get(NATIONALITY),
                values.get(VALIDITY), values.get(ISSUE_PLACE), values.get(ISSUE_DATE));
    }

    private static boolean readStructuredId(List<AzureAnalysis.Document> documents, Map<Field, String> values,
                                            boolean readableKtp) {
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
        fillFromId(values, NAME, name);
        fillFromId(values, BIRTH_PLACE, structuredValue(fields, "PlaceOfBirth"));
        fillFromId(values, BIRTH_DATE, structuredValue(fields, "DateOfBirth"));
        fillFromId(values, SEX, sex);
        fillFromId(values, ADDRESS, structuredValue(fields, "Address"));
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
                .filter(value -> value != null && !value.isBlank()).findFirst().map(String::strip).orElse(null);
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

    private static void readPairs(List<AzureAnalysis.KeyValuePair> pairs, Map<Field, String> values,
                                  Set<Field> observed, Layout layout, Map<Field, String> lineValues) {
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
                                          Set<Field> observed) {
        if (page == null || page.lines() == null) {
            return new PlaceAndDate(null, null);
        }
        Map<AzureAnalysis.Text, String> replacements = layout == null ? Map.of() : layout.replacements();
        List<String> lines = page.lines().stream()
                .filter(line -> line != null && line.content() != null)
                .map(line -> replacements.getOrDefault(line, line.content()).strip())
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
        return layout != null && layout.sawFooterText() ? layout.issueDetails() : issuanceFooter(lines, validityLine);
    }

    private static Layout readLayout(AzureAnalysis.Page page) {
        if (page == null || page.lines() == null || page.width() == null
                || !Double.isFinite(page.width()) || page.width() <= 0) {
            return null;
        }
        List<PositionedLine> lines = page.lines().stream().filter(line -> line != null && line.content() != null)
                .map(line -> new PositionedLine(line, Box.from(line.polygon()), leadingField(line.content())))
                .filter(line -> line.box() != null).toList();
        Map<AzureAnalysis.Text, String> replacements = new HashMap<>();
        String city = positionedCityHeader(lines);
        attachBirthDetails(lines, page.width(), replacements);
        attachDetachedValues(lines, page.width(), replacements);
        List<PositionedLine> anchors = lines.stream().filter(line -> FOOTER_ADJACENT_FIELDS.contains(line.field()))
                .sorted(Comparator.comparingDouble(line -> line.box().centerY())).toList();
        if (anchors.isEmpty()) {
            return new Layout(replacements, List.of(), false, city);
        }

        double rowHeight = anchors.stream().mapToDouble(line -> line.box().height()).average().orElseThrow();
        double columnStart = anchors.stream().mapToDouble(line -> line.box().left()).min().orElseThrow()
                + page.width() / 2;
        double top = anchors.getFirst().box().centerY() - 2 * rowHeight;
        double bottom = anchors.getLast().box().centerY() + 2 * rowHeight;
        List<IssueText> candidates = new ArrayList<>();
        List<PositionedWord> words = positionedWords(page.words());
        for (var line : lines) {
            double centerY = line.box().centerY();
            if (centerY < top || centerY > bottom || line.box().right() < columnStart) {
                continue;
            }
            if (line.field() == null && line.box().left() >= columnStart) {
                candidates.add(new IssueText(line, line.source().content().strip(), "", line.box(),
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
        return new Layout(replacements, footer, !places.isEmpty() || !dates.isEmpty(), city);
    }

    private static List<PositionedWord> positionedWords(List<AzureAnalysis.Word> words) {
        if (words == null) {
            return List.of();
        }
        return words.stream().filter(word -> word != null && word.span() != null && word.content() != null)
                .map(word -> new PositionedWord(word, Box.from(word.polygon())))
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
            String suffix = right.stream().map(word -> word.source().content()).collect(Collectors.joining(" "));
            String body = withoutSuffix(line.source().content(), suffix);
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
                .map(line -> line.source().content().strip())
                .filter(text -> CITY_HEADER.matcher(text).matches()).distinct().limit(2).toList();
        return candidates.size() == 1 ? candidates.getFirst() : null;
    }

    private static void attachBirthDetails(List<PositionedLine> lines, double pageWidth,
                                           Map<AzureAnalysis.Text, String> replacements) {
        for (var label : lines) {
            if (label.field() != BIRTH) {
                continue;
            }
            String text = label.source().content().strip();
            var leading = LEADING_LABEL.matcher(text);
            leading.find();
            String firstPart = text.substring(leading.end());
            PositionedLine valueLine = label;
            if (firstPart.isBlank()) {
                var detached = detachedValues(lines, label, label.box().left() + pageWidth / 2, replacements);
                if (detached.size() != 1) {
                    continue;
                }
                valueLine = detached.getFirst();
                firstPart = valueLine.source().content().strip().replaceFirst("^[:：]\\s*", "");
            }
            String complete = firstPart;
            if (PLACE_TEXT.matcher(firstPart).matches()) {
                var continuation = birthContinuation(lines, label, valueLine);
                if (continuation != null) {
                    complete += " " + continuation.source().content().strip();
                    replacements.put(continuation.source(), "");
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

    private static PositionedLine birthContinuation(List<PositionedLine> lines, PositionedLine label,
                                                      PositionedLine valueLine) {
        Box first = valueLine.box();
        double height = first.height();
        double minLeft = valueLine == label ? label.box().left() + 4 * height : first.left() - height;
        double maxLeft = valueLine == label ? first.right() : first.left() + height;
        double nextLabelRow = lines.stream()
                .filter(line -> line.field() != null && line.box().left() <= label.box().left() + height
                        && line.box().centerY() > label.box().centerY() + height / 2)
                .mapToDouble(line -> line.box().centerY()).min().orElse(Double.POSITIVE_INFINITY);
        var candidates = lines.stream().filter(line -> line.field() == null
                        && line.box().left() >= minLeft && line.box().left() <= maxLeft
                        && line.box().centerY() >= first.centerY() + height / 2
                        && line.box().centerY() <= first.centerY() + 1.6 * height
                        && line.box().centerY() < nextLabelRow
                        && placeAndDate(line.source().content().strip()).date() != null)
                .limit(2).toList();
        return candidates.size() == 1 ? candidates.getFirst() : null;
    }

    private static void attachDetachedValues(List<PositionedLine> lines, double pageWidth,
                                             Map<AzureAnalysis.Text, String> replacements) {
        for (var anchor : lines) {
            if (!DETACHED_FIELDS.contains(anchor.field())) {
                continue;
            }
            String label = replacements.getOrDefault(anchor.source(), anchor.source().content()).strip();
            var leading = LEADING_LABEL.matcher(label);
            if (!leading.find() || leading.end() != label.length()) {
                continue;
            }
            double rightLimit = anchor.field() == BLOOD ? pageWidth : anchor.box().left() + pageWidth / 2;
            var nearby = detachedValues(lines, anchor, rightLimit, replacements);
            if (nearby.size() == 1) {
                var source = nearby.getFirst().source();
                replacements.put(anchor.source(), label + " " + source.content().strip());
                replacements.put(source, "");
            }
        }
    }

    private static List<PositionedLine> detachedValues(List<PositionedLine> lines, PositionedLine anchor,
                                                        double rightLimit,
                                                        Map<AzureAnalysis.Text, String> replacements) {
        return lines.stream()
                .filter(line -> line.field() == null && !replacements.containsKey(line.source())
                        && line.box().left() >= anchor.box().right() && line.box().left() < rightLimit
                        && Math.abs(line.box().centerY() - anchor.box().centerY()) <= anchor.box().height() / 2)
                .limit(2).toList();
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
            case SEX -> {
                String sex = value.toUpperCase(Locale.ROOT);
                yield List.of(new LabeledValue(SEX, sex.equals("PEREMPUAN") ? sex
                        : MALE.matcher(sex).matches() ? "LAKI-LAKI" : null));
            }
            case BLOOD -> {
                String bloodType = value.toUpperCase(Locale.ROOT);
                yield List.of(new LabeledValue(BLOOD, BLOOD_TYPE.matcher(bloodType).matches() ? bloodType : null));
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
            return new PlaceAndDate(PLACE_TEXT.matcher(value).matches() ? value : null, null);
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

    private record Layout(Map<AzureAnalysis.Text, String> replacements, List<IssueText> footer,
                          boolean sawFooterText, String headerCity) {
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

    private record PositionedLine(AzureAnalysis.Text source, Box box, Field field) {}

    private record PositionedWord(AzureAnalysis.Word source, Box box) {}

    private record Box(double left, double top, double right, double bottom) {
        static Box from(List<Double> polygon) {
            if (polygon == null || polygon.size() != 8
                    || polygon.stream().anyMatch(value -> value == null || !Double.isFinite(value))) {
                return null;
            }
            double left = polygon.getFirst();
            double top = polygon.get(1);
            double right = left;
            double bottom = top;
            for (int i = 2; i < polygon.size(); i += 2) {
                left = Math.min(left, polygon.get(i));
                right = Math.max(right, polygon.get(i));
                top = Math.min(top, polygon.get(i + 1));
                bottom = Math.max(bottom, polygon.get(i + 1));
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

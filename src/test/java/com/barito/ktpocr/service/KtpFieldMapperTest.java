package com.barito.ktpocr.service;

import com.barito.ktpocr.model.AzureAnalysis;
import com.barito.ktpocr.model.KtpFields;
import com.barito.ktpocr.model.OcrFailure;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.Arrays;
import java.util.List;

import static com.barito.ktpocr.model.OcrFailure.Kind.KTP_UNREADABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KtpFieldMapperTest {

    private final KtpFieldMapper mapper = new KtpFieldMapper();
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void fillsGapsFromOneCompatibleIdDocument() {
        var result = mapper.map(json.readValue("""
                {"pages":[{"lines":[{"content":"NIK: 0000000000000001"},{"content":"Nama: NAMA CETAK"}]}],
                 "documents":[{"docType":"idDocument","fields":{
                   "FirstName":{"valueString":"NAMA MODEL"},
                   "DocumentNumber":{"valueString":"0000000000000001"},
                   "DateOfBirth":{"valueDate":"1980-03-14","content":"14-03-1980"},
                   "Sex":{"valueString":"F"}, "Nationality":{"valueCountryRegion":"IDN"},
                   "Address":{"content":"JALAN CONTOH 1","valueAddress":{"road":"JALAN CONTOH"}},
                   "DateOfIssue":{"content":"21-01-2020"}, "DateOfExpiration":{"content":"SEUMUR HIDUP"}
                 }}]}
                """, AzureAnalysis.class), true);

        assertThat(result.nama()).isEqualTo("NAMA CETAK");
        assertThat(result.tanggalLahir()).isEqualTo("1980-03-14");
        assertThat(result.jenisKelamin()).isEqualTo("PEREMPUAN");
        assertThat(result.kewarganegaraan()).isEqualTo("WNI");
        assertThat(result.alamat()).isEqualTo("JALAN CONTOH 1");
        assertThat(result.tanggalTerbit()).isEqualTo("2020-01-21");
        assertThat(result.berlakuHingga()).isEqualTo("SEUMUR HIDUP");
    }

    @Test
    void requiresAnIndonesianNationalIdAndValidNumberWhenKtpTextIsSparse() {
        String nationalId = """
                {"documents":[{"docType":"idDocument.nationalIdentityCard","fields":{
                  "CountryRegion":{"valueCountryRegion":"IDN"},
                  "PersonalNumber":{"content":"-"},
                  "DocumentNumber":{"valueString":"0000000000000001"}
                }}]}
                """;
        var analysis = json.readValue(nationalId, AzureAnalysis.class);
        assertThat(mapper.map(analysis, true).nik()).isEqualTo("0000000000000001");
        assertThatThrownBy(() -> mapper.map(analysis, false)).isInstanceOf(OcrFailure.class);
        for (String other : List.of(nationalId.replace("IDN", "USA"),
                nationalId.replace("nationalIdentityCard", "passport"),
                nationalId.replace("0000000000000001", "000000000000000X"))) {
            assertThatThrownBy(() -> mapper.map(json.readValue(other, AzureAnalysis.class), true))
                    .isInstanceOfSatisfying(OcrFailure.class,
                            failure -> assertThat(failure.kind()).isEqualTo(KTP_UNREADABLE));
        }
    }

    @Test
    void mapsKtpTextAndKeepsAmbiguousNamesBlank() {
        var result = mapper.map(analysis(List.of(pair(" NIK: ", "0000 0000 0000 0001", 0.99),
                pair("Nama", "CONTOH RENDAH", 0.4), pair("Nama", "CONTOH SATU", 0.99),
                pair("Tempat/Tgl Lahir", "KOTA CONTOH", 0.9), pair("RT/RW", "001 / -", 0.9)),
                "PROVINSI CONTOH", "KOTA CONTOH", "NIK: 9999999999999999", "Nama: CONTOH BARIS",
                "Tempat/Tgl Lahir: KOTA CONTOH, 4-2-1990", "Jenis kelamin: PEREMPUAN Gol. Darah: A",
                "Alamat:", "JALAN CONTOH 1", "RT/RW: 002/003", "Kel/Desa: DESA CONTOH",
                "Kecamatan: KECAMATAN CONTOH", "Agama: ISLAM", "Status Perkawinan: BELUM KAWIN",
                "Pekerjaan: PELAJAR", "Kewarganegaraan: WNI", "Berlaku Hingga: SEUMUR HIDUP",
                "KOTA CONTOH", "21-01-2020"), false);

        assertThat(result).isEqualTo(new KtpFields("0000000000000001", null, "KOTA CONTOH",
                "1990-02-04", "PEREMPUAN", "A", "JALAN CONTOH 1", "001", "003", "DESA CONTOH",
                "KECAMATAN CONTOH", "KOTA CONTOH", "CONTOH", "ISLAM", "BELUM KAWIN", "PELAJAR", "WNI",
                "SEUMUR HIDUP", "KOTA CONTOH", "2020-01-21"));
    }

    @Test
    void leavesUnreadableFieldsNullAndNormalizesNumericValidity() {
        var result = mapper.map(analysis(List.of(pair("NIK", "000000000000000O", 0.9)),
                "Nama: CONTOH DUA", "Tempat, Tgl Lahir: KOTA CONTOH, 30-02-1990",
                "Gol. Darah: -", "Berlaku Hingga: 15/10/2029"), false);

        assertThat(result.nik()).isNull();
        assertThat(result.nama()).isEqualTo("CONTOH DUA");
        assertThat(result.tempatLahir()).isEqualTo("KOTA CONTOH");
        assertThat(result.tanggalLahir()).isNull();
        assertThat(result.golonganDarah()).isNull();
        assertThat(result.berlakuHingga()).isEqualTo("2029-10-15");
    }

    @Test
    void rejectsUnrelatedTextAndUnlabeledNumbers() {
        assertThatThrownBy(() -> mapper.map(analysis(null, "Nama: NAMA CONTOH", "0000000000000001"), false))
                .isInstanceOfSatisfying(OcrFailure.class,
                        failure -> assertThat(failure.kind()).isEqualTo(KTP_UNREADABLE));
        assertThatThrownBy(() -> mapper.map(analysis(null, "NIK:", "Gol. Darah: -"), false))
                .isInstanceOfSatisfying(OcrFailure.class,
                        failure -> assertThat(failure.kind()).isEqualTo(KTP_UNREADABLE));
    }

    @Test
    void findsIssueDetailsBesideTheMainFieldsEvenWhenAzureReturnsTheDateFirst() {
        var result = mapAzure("""
                {"pages":[{"width":1000,"lines":[
                  {"content":"NIK: 0000000000000001","polygon":[50,100,600,100,600,120,50,120]},
                  {"content":"Pekerjaan:","polygon":[50,420,170,420,170,440,50,440]},
                  {"content":"01-01-2020","polygon":[740,445,850,445,850,465,740,465]},
                  {"content":"Kewarganegaraan: WNI","polygon":[50,445,280,445,280,465,50,465]},
                  {"content":"KOTA CONTOH","polygon":[720,420,870,420,870,440,720,440]},
                  {"content":"Berlaku Hingga:","polygon":[50,470,215,470,215,490,50,490]},
                  {"content":"PELAJAR","polygon":[250,420,340,420,340,440,250,440]},
                  {"content":"SEUMUR HIDUP","polygon":[250,470,400,470,400,490,250,490]}
                ]}]}
                """);

        assertThat(result.pekerjaan()).isEqualTo("PELAJAR");
        assertThat(result.kewarganegaraan()).isEqualTo("WNI");
        assertThat(result.berlakuHingga()).isEqualTo("SEUMUR HIDUP");
        assertThat(result.tempatTerbit()).isEqualTo("KOTA CONTOH");
        assertThat(result.tanggalTerbit()).isEqualTo("2020-01-01");
    }

    @Test
    void excludesIssueDetailsFromMergedLinesAndKeyValuePairs() {
        var result = mapAzure("""
                {"keyValuePairs":[
                  {"key":{"content":"Pekerjaan"},"value":{"content":"PELAJAR KOTA CONTOH"},"confidence":0.99},
                  {"key":{"content":"Kewarganegaraan"},"value":{"content":"WNI 01/01/2020", "spans":[{"offset":70,"length":14}]},"confidence":0.99}
                ],"pages":[{"width":1000,"lines":[
                  {"content":"NIK: 0000000000000001","polygon":[50,100,600,100,600,120,50,120]},
                  {"content":"Pekerjaan: PELAJAR KOTA CONTOH","polygon":[50,420,870,420,870,440,50,440],"spans":[{"offset":22,"length":30}]},
                  {"content":"Kewarganegaraan: WNI 01-01-2020","polygon":[50,445,850,445,850,465,50,465],"spans":[{"offset":53,"length":31}]},
                  {"content":"Berlaku Hingga: SEUMUR HIDUP","polygon":[50,470,400,470,400,490,50,490]}
                ],"words":[
                  {"content":"Pekerjaan:","span":{"offset":22,"length":10},"polygon":[50,420,170,420,170,440,50,440]},
                  {"content":"PELAJAR","span":{"offset":33,"length":7},"polygon":[180,420,270,420,270,440,180,440]},
                  {"content":"KOTA","span":{"offset":41,"length":4},"polygon":[720,420,765,420,765,440,720,440]},
                  {"content":"CONTOH","span":{"offset":46,"length":6},"polygon":[775,420,870,420,870,440,775,440]},
                  {"content":"Kewarganegaraan:","span":{"offset":53,"length":16},"polygon":[50,445,230,445,230,465,50,465]},
                  {"content":"WNI","span":{"offset":70,"length":3},"polygon":[240,445,280,445,280,465,240,465]},
                  {"content":"01-01-2020","span":{"offset":74,"length":10},"polygon":[740,445,850,445,850,465,740,465]}
                ]}]}
                """);

        assertThat(result.pekerjaan()).isEqualTo("PELAJAR");
        assertThat(result.kewarganegaraan()).isEqualTo("WNI");
        assertThat(result.tempatTerbit()).isEqualTo("KOTA CONTOH");
        assertThat(result.tanggalTerbit()).isEqualTo("2020-01-01");
        assertThat(result.nik()).isEqualTo("0000000000000001");
    }

    @Test
    void leavesIssueDetailsEmptyWhenTheRightColumnContainsTwoPlausibleDates() {
        var result = mapAzure("""
                {"pages":[{"width":1000,"lines":[
                  {"content":"NIK: 0000000000000001","polygon":[50,100,600,100,600,120,50,120]},
                  {"content":"Pekerjaan: PELAJAR","polygon":[50,420,270,420,270,440,50,440]},
                  {"content":"Kewarganegaraan: WNI","polygon":[50,445,280,445,280,465,50,465]},
                  {"content":"Berlaku Hingga: 21-01-2040","polygon":[50,470,400,470,400,490,50,490]},
                  {"content":"KOTA CONTOH","polygon":[720,420,870,420,870,440,720,440]},
                  {"content":"01-01-2020","polygon":[740,445,850,445,850,465,740,465]},
                  {"content":"01-02-2020","polygon":[740,470,850,470,850,490,740,490]}
                ]}]}
                """);

        assertThat(result.pekerjaan()).isEqualTo("PELAJAR");
        assertThat(result.kewarganegaraan()).isEqualTo("WNI");
        assertThat(result.berlakuHingga()).isEqualTo("2040-01-21");
        assertThat(result.tempatTerbit()).isNull();
        assertThat(result.tanggalTerbit()).isNull();
    }

    @Test
    void recoversWrappedBirthAndIssueDetailsFromTheSecondCardLayout() {
        var result = mapAzure("""
                {"keyValuePairs":[
                  {"key":{"content":"Nama"},"value":{"content":"CONTOH WARGA"},"confidence":0.99},
                  {"key":{"content":"Jenis kelamin"},"value":{"content":"CONTOH WARGA"},"confidence":0.99},
                  {"key":{"content":"Tempat/Tgl Lahir"},"value":{"content":"BANDAR"},"confidence":0.99}
                ],"pages":[{"width":1000,"lines":[
                  {"content":"PROVINSI LAMPUNG","polygon":[355,25,666,25,666,56,355,56]},
                  {"content":"NIK: 0000000000000002","polygon":[45,100,600,100,600,129,45,129]},
                  {"content":"Nama: CONTOH WARGA","polygon":[45,157,525,157,525,184,45,184]},
                  {"content":"Tempat/Tgl Lahir","polygon":[46,185,252,185,252,215,46,215]},
                  {"content":"BANDAR","polygon":[278,187,388,187,388,214,278,214]},
                  {"content":"LAMPUNG, 14-03-1980","polygon":[278,215,533,215,533,241,278,241]},
                  {"content":"Jenis kelamin","polygon":[44,240,205,240,205,269,44,269]},
                  {"content":"Gol. Darah : A","polygon":[493,245,658,245,658,272,493,272]},
                  {"content":"PEREMPUAN","polygon":[273,243,448,243,448,270,273,270]},
                  {"content":"Pekerjaan: PELAJAR","polygon":[42,434,380,434,380,463,42,463]},
                  {"content":"KOTA BANDAR","polygon":[743,426,913,426,913,454,743,454]},
                  {"content":"Kewarganegaraan: WNI","polygon":[42,462,330,462,330,491,42,491]},
                  {"content":"LAMPUNG","polygon":[767,457,888,457,888,484,767,484]},
                  {"content":"Berlaku Hingga: SEUMUR HIDUP","polygon":[41,489,480,489,480,521,41,521]},
                  {"content":"27-07-2016","polygon":[767,486,891,486,891,514,767,514]},
                  {"content":"KOTA BANDAR LAMPUNG","polygon":[319,59,703,59,703,92,319,92]}
                ]}]}
                """);

        assertThat(result.nama()).isEqualTo("CONTOH WARGA");
        assertThat(result.jenisKelamin()).isEqualTo("PEREMPUAN");
        assertThat(result.golonganDarah()).isEqualTo("A");
        assertThat(result.tempatLahir()).isEqualTo("BANDAR LAMPUNG");
        assertThat(result.tanggalLahir()).isEqualTo("1980-03-14");
        assertThat(result.kabupatenKota()).isEqualTo("KOTA BANDAR LAMPUNG");
        assertThat(result.tempatTerbit()).isEqualTo("KOTA BANDAR LAMPUNG");
        assertThat(result.tanggalTerbit()).isEqualTo("2016-07-27");
    }

    @Test
    void leavesSexAndBloodTypeEmptyWhenTheTextIsAnUnrelatedValue() {
        var result = mapper.map(analysis(List.of(pair("Jenis kelamin", "CONTOH WARGA", 0.99),
                pair("Gol. Darah", "ISLAM", 0.99)), "NIK: 0000000000000002", "Jenis Kelamin:",
                "CONTOH WARGA", "Gol. Darah: ISLAM"), false);

        assertThat(result.jenisKelamin()).isNull();
        assertThat(result.golonganDarah()).isNull();
    }

    @Test
    void joinsWrappedTextAndSeparatesTheBirthDateFromOtherSameRowText() {
        var result = mapAzure("""
                {"keyValuePairs":[
                  {"key":{"content":"Nama"},"value":{"content":"DWI"},"confidence":0.99},
                  {"key":{"content":"Alamat"},"value":{"content":"JL. CONTOH"},"confidence":0.99}
                ],"pages":[{"width":1000,"lines":[
                  {"content":"NIK: 0000000000000002","polygon":[40,50,550,50,550,70,40,70]},
                  {"content":"Nama:","polygon":[40,90,180,90,180,110,40,110]},
                  {"content":"DWI","polygon":[230,90,300,90,300,110,230,110]},
                  {"content":"CONTOH, JR.","polygon":[235,113,400,113,400,133,235,133]},
                  {"content":"FOTO","polygon":[720,113,800,113,800,133,720,133]},
                  {"content":"Tempat/Tgl Lahir:","polygon":[40,150,180,150,180,170,40,170]},
                  {"content":"BANDUNG","polygon":[230,150,360,150,360,170,230,170]},
                  {"content":"4 / 2 / 1990","polygon":[390,150,520,150,520,170,390,170]},
                  {"content":"Jenis Kelamin:","polygon":[40,180,180,180,180,200,40,200]},
                  {"content":"PEREMPUAN","polygon":[230,180,390,180,390,200,230,200]},
                  {"content":"A","polygon":[470,180,485,180,485,200,470,200]},
                  {"content":"Alamat:","polygon":[40,212,180,212,180,232,40,232]},
                  {"content":"JL. CONTOH","polygon":[230,212,370,212,370,232,230,232]},
                  {"content":"BLOK A/2","polygon":[230,236,370,236,370,256,230,256]},
                  {"content":"RT/RW: 001/002","polygon":[40,266,380,266,380,286,40,286]}
                ]}]}
                """);
        assertThat(result.nama()).isEqualTo("DWI CONTOH, JR.");
        assertThat(result.alamat()).isEqualTo("JL. CONTOH BLOK A/2");
        assertThat(result.tempatLahir()).isEqualTo("BANDUNG");
        assertThat(result.tanggalLahir()).isEqualTo("1990-02-04");
        assertThat(result.jenisKelamin()).isEqualTo("PEREMPUAN");
        assertThat(result.rt()).isEqualTo("001");
    }

    @Test
    void leavesConflictingBirthDatesAndSexBlankEvenWithStructuredValues() {
        var result = mapper.map(json.readValue("""
                {"pages":[{"lines":[
                  {"content":"NIK: 0000000000000002"},
                  {"content":"Tempat/Tgl Lahir: BANDUNG, 4-2-1990"},
                  {"content":"Tanggal Lahir: 5-2-1990"},
                  {"content":"Jenis Kelamin: LAKI-LAKI"},
                  {"content":"Jenis Kelamin: PEREMPUAN"}
                ]}],"documents":[{"docType":"idDocument","fields":{
                  "DateOfBirth":{"valueDate":"1990-02-04"},
                  "Sex":{"valueString":"F"}
                }}]}
                """, AzureAnalysis.class), true);
        assertThat(result.tempatLahir()).isEqualTo("BANDUNG");
        assertThat(result.tanggalLahir()).isNull();
        assertThat(result.jenisKelamin()).isNull();
    }

    @Test
    void handlesObservedLabelErrorsAndMissingDateSeparators() {
        var result = mapAzure("""
                {"pages":[{"lines":[
                  {"content":"NIK: 0000000000000002"},
                  {"content":"Nema: CONTOH DUA"},
                  {"content":"Tampat/Tgl Lahit: BANDUNG, 04 02 1990"},
                  {"content":"Janis kelamın: PEREMPUAN Gol. Darah: AB"},
                  {"content":"Alama! JL. CONTOH 1"}
                ]}]}
                """);
        assertThat(result.nama()).isEqualTo("CONTOH DUA");
        assertThat(result.tempatLahir()).isEqualTo("BANDUNG");
        assertThat(result.tanggalLahir()).isEqualTo("1990-02-04");
        assertThat(result.jenisKelamin()).isEqualTo("PEREMPUAN");
        assertThat(result.golonganDarah()).isEqualTo("AB");
        assertThat(result.alamat()).isEqualTo("JL. CONTOH 1");
    }

    @Test
    void associatesValuesOnARotatedCardAndRecoversSexBesideTheBloodLabel() {
        var result = mapAzure("""
                {"pages":[{"width":600,"lines":[
                  {"content":"NIK: 0000000000000002","polygon":[90,40,90,400,70,400,70,40]},
                  {"content":"Nama:","polygon":[120,40,120,160,100,160,100,40]},
                  {"content":"CONTOH DUA","polygon":[120,220,120,320,100,320,100,220]},
                  {"content":"PEREMPUAN","polygon":[150,220,150,340,130,340,130,220]},
                  {"content":"Gol. Darah: A","polygon":[150,380,150,500,130,500,130,380]},
                  {"content":"Alamat:","polygon":[180,40,180,160,160,160,160,40]},
                  {"content":"JL. CONTOH 1","polygon":[180,220,180,370,160,370,160,220]}
                ]}]}
                """);
        assertThat(result.nama()).isEqualTo("CONTOH DUA");
        assertThat(result.jenisKelamin()).isEqualTo("PEREMPUAN");
        assertThat(result.alamat()).isEqualTo("JL. CONTOH 1");
    }

    @Test
    void correctsMasterDataSpellingsAndKeepsExistingSourcePrecedence() {
        var result = mapper.map(analysis(List.of(pair("Agama", "H1NDU", 0.8), pair("Agama", "KRSITEN", 0.9),
                        pair("Status Perkawinan", "unrelated text", 0.99), pair("Jenis Kelamin", "PEREMPAUN", 0.9)),
                "NIK: 0000000000000002", "Agama: ISLAM", "Status Perkawinan: belumkawim",
                "Jenis Kelamin: PEREMPUAN Gol. Darah: A"), false);

        assertThat(result.agama()).isEqualTo("KRISTEN");
        assertThat(result.statusPerkawinan()).isEqualTo("BELUM KAWIN");
        assertThat(result.jenisKelamin()).isEqualTo("PEREMPUAN");
        assertThat(result.golonganDarah()).isEqualTo("A");
    }

    @Test
    void convertsMasterDataVariantsToCanonicalValues() {
        for (String value : List.of("CERAI HIDUP", "CERAI MATI")) {
            assertThat(mapper.map(analysis(null, "NIK: 0000000000000002", "Status Perkawinan: " + value),
                    false).statusPerkawinan()).isEqualTo("CERAI");
        }
        for (String value : List.of("JANDA", "DUDA", "janda/duda")) {
            assertThat(mapper.map(analysis(null, "NIK: 0000000000000002", "Status Perkawinan: " + value),
                    false).statusPerkawinan()).isEqualTo("JANDA / DUDA");
        }
        var result = mapper.map(analysis(null, "NIK: 0000000000000002", "Agama: KATHOLIK",
                "Status Perkawinan: kawin", "Jenis Kelamin: LAKL—LAKL"), false);
        assertThat(result.agama()).isEqualTo("KATOLIK");
        assertThat(result.statusPerkawinan()).isEqualTo("KAWIN");
        assertThat(result.jenisKelamin()).isEqualTo("LAKI-LAKI");
    }

    @Test
    void usesOtherReligionOnlyForUnmatchedTextWithNoMatchingReading() {
        var pairs = List.of(pair("Agama", "unknown", 0.99));
        assertThat(mapper.map(analysis(pairs, "NIK: 0000000000000002", "Agama: BUDHA"), false).agama())
                .isEqualTo("BUDDHA");
        assertThat(mapper.map(analysis(pairs, "NIK: 0000000000000002"), false).agama()).isEqualTo("LAIN-LAIN");
        assertThat(mapper.map(analysis(null, "NIK: 0000000000000002", "Agama: —  -"), false).agama()).isNull();
        assertThat(mapper.map(analysis(null, "NIK: 0000000000000002", "Agama:"), false).agama()).isNull();
        assertThat(mapper.map(analysis(null, "NIK: 0000000000000002", "Status Perkawinan: BELUM"), false)
                .statusPerkawinan()).isNull();
    }

    @Test
    void cleansPositionedLabelsAndWordsBeforeJoiningReadings() {
        var result = mapAzure("""
                {"keyValuePairs":[
                  {"key":{"content":"Nama"},"value":{"content":"SA"}},
                  {"key":{"content":"Ştatus Perkawınan"},"value":{"content":"KAWİN Agama · İSLAM"}}
                ],"pages":[{"width":1000,"lines":[
                  {"content":"NIK: 0000000000000002","polygon":[40,50,550,50,550,70,40,70]},
                  {"content":"Nama · ŞA","polygon":[40,90,270,90,270,110,40,110],
                   "spans":[{"offset":0,"length":9}]},
                  {"content":"D'Étoile","polygon":[230,114,350,114,350,134,230,134]},
                  {"content":"Tempat/Tgl Lahır · BØGOR, 4-2-1990","polygon":[40,150,540,150,540,170,40,170]}
                ],"words":[{"content":"SA","polygon":[230,90,270,90,270,110,230,110],
                            "span":{"offset":7,"length":2}}]}]}
                """);

        assertThat(result.nama()).isEqualTo("SA D'Étoile");
        assertThat(result.tempatLahir()).isEqualTo("BOGOR");
        assertThat(result.tanggalLahir()).isEqualTo("1990-02-04");
        assertThat(result.statusPerkawinan()).isEqualTo("KAWIN");
        assertThat(result.agama()).isEqualTo("ISLAM");
    }

    @Test
    void cleansStructuredIdTextAndPreservesOtherAccentsAndPunctuation() {
        var result = mapper.map(json.readValue("""
                {"documents":[{"docType":"idDocument.nationalIdentityCard","fields":{
                  "CountryRegion":{"valueCountryRegion":"ıDN"},
                  "DocumentNumber":{"valueString":"0000000000000002"},
                  "FirstName":{"valueString":"ȘŲŞİ"},
                  "LastName":{"valueString":"José"},
                  "Address":{"content":"Jl. Bøgor · 2/3"},
                  "Sex":{"valueString":"F"}
                }}]}
                """, AzureAnalysis.class), true);

        assertThat(result.nama()).isEqualTo("SUSI José");
        assertThat(result.alamat()).isEqualTo("Jl. Bogor · 2/3");
        assertThat(result.jenisKelamin()).isEqualTo("PEREMPUAN");
    }

    private KtpFields mapAzure(String json) {
        return mapper.map(this.json.readValue(json, AzureAnalysis.class), false);
    }

    private static AzureAnalysis analysis(List<AzureAnalysis.KeyValuePair> pairs, String... lines) {
        var text = Arrays.stream(lines).map(line -> new AzureAnalysis.Text(line, null, null)).toList();
        return new AzureAnalysis(pairs, List.of(new AzureAnalysis.Page(text, null, null)), null);
    }

    private static AzureAnalysis.KeyValuePair pair(String key, String value, double confidence) {
        return new AzureAnalysis.KeyValuePair(
                new AzureAnalysis.Text(key, null, null), new AzureAnalysis.Text(value, null, null), confidence);
    }
}

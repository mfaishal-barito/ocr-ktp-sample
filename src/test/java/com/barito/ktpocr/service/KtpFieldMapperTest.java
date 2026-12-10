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
    void mapsKtpTextAndPrefersTheBestPairForEachField() {
        var result = mapper.map(analysis(List.of(pair(" NIK: ", "0000 0000 0000 0001", 0.99),
                pair("Nama", "CONTOH RENDAH", 0.4), pair("Nama", "CONTOH SATU", 0.99),
                pair("Tempat/Tgl Lahir", "KOTA CONTOH", 0.9), pair("RT/RW", "001 / -", 0.9)),
                "PROVINSI CONTOH", "KOTA CONTOH", "NIK: 9999999999999999", "Nama: CONTOH BARIS",
                "Tempat/Tgl Lahir: TEMPAT LAIN, 4-2-1990", "Jenis kelamin: PEREMPUAN Gol. Darah: A",
                "Alamat:", "JALAN CONTOH 1", "RT/RW: 002/003", "Kel/Desa: DESA CONTOH",
                "Kecamatan: KECAMATAN CONTOH", "Agama: ISLAM", "Status Perkawinan: BELUM KAWIN",
                "Pekerjaan: PELAJAR", "Kewarganegaraan: WNI", "Berlaku Hingga: SEUMUR HIDUP",
                "KOTA CONTOH", "21-01-2020"), false);

        assertThat(result).isEqualTo(new KtpFields("0000000000000001", "CONTOH SATU", "KOTA CONTOH",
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

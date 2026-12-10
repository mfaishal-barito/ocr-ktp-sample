package com.barito.ktpocr;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KtpFieldMapperTest {

    private final KtpFieldMapper mapper = new KtpFieldMapper();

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
                "KOTA CONTOH", "21-01-2020"));

        assertThat(result).isEqualTo(new KtpFields("0000000000000001", "CONTOH SATU", "KOTA CONTOH",
                "1990-02-04", "PEREMPUAN", "A", "JALAN CONTOH 1", "001", "003", "DESA CONTOH",
                "KECAMATAN CONTOH", "KOTA CONTOH", "CONTOH", "ISLAM", "BELUM KAWIN", "PELAJAR", "WNI",
                "SEUMUR HIDUP", "KOTA CONTOH", "2020-01-21"));
    }

    @Test
    void leavesUnreadableFieldsNullAndNormalizesNumericValidity() {
        var result = mapper.map(analysis(List.of(pair("NIK", "000000000000000O", 0.9)),
                "Nama: CONTOH DUA", "Tempat, Tgl Lahir: KOTA CONTOH, 30-02-1990",
                "Gol. Darah: -", "Berlaku Hingga: 15/10/2029"));

        assertThat(result.nik()).isNull();
        assertThat(result.nama()).isEqualTo("CONTOH DUA");
        assertThat(result.tempatLahir()).isEqualTo("KOTA CONTOH");
        assertThat(result.tanggalLahir()).isNull();
        assertThat(result.golonganDarah()).isNull();
        assertThat(result.berlakuHingga()).isEqualTo("2029-10-15");
    }

    @Test
    void rejectsUnrelatedTextAndUnlabeledNumbers() {
        assertThatThrownBy(() -> mapper.map(analysis(null, "Nama: NAMA CONTOH", "0000000000000001")))
                .isInstanceOfSatisfying(OcrFailure.class,
                        failure -> assertThat(failure.body().code()).isEqualTo("KTP_UNREADABLE"));
        assertThatThrownBy(() -> mapper.map(analysis(null, "NIK:", "Gol. Darah: -")))
                .isInstanceOfSatisfying(OcrFailure.class,
                        failure -> assertThat(failure.body().code()).isEqualTo("KTP_UNREADABLE"));
    }

    private static AzureAnalysis analysis(List<AzureAnalysis.KeyValuePair> pairs, String... lines) {
        return new AzureAnalysis(pairs,
                List.of(new AzureAnalysis.Page(Arrays.stream(lines).map(AzureAnalysis.Text::new).toList())));
    }

    private static AzureAnalysis.KeyValuePair pair(String key, String value, double confidence) {
        return new AzureAnalysis.KeyValuePair(new AzureAnalysis.Text(key), new AzureAnalysis.Text(value), confidence);
    }
}

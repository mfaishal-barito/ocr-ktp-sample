package com.barito.ktpocr.model;

import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record KtpFields(
        String nik,
        String nama,
        String tempatLahir,
        String tanggalLahir,
        String jenisKelamin,
        String golonganDarah,
        String alamat,
        String rt,
        String rw,
        String kelurahanDesa,
        String kecamatan,
        String kabupatenKota,
        String provinsi,
        String agama,
        String statusPerkawinan,
        String pekerjaan,
        String kewarganegaraan,
        String berlakuHingga,
        String tempatTerbit,
        String tanggalTerbit
) {}

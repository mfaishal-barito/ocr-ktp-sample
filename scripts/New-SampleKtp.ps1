param(
    [string] $Destination = (Join-Path (Split-Path -Parent $PSScriptRoot) 'target/demo')
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing
$destinationPath = (New-Item -ItemType Directory -Force -Path $Destination).FullName
$heading = [System.Drawing.Font]::new('Segoe UI', 33, [System.Drawing.FontStyle]::Bold, [System.Drawing.GraphicsUnit]::Pixel)
$body = [System.Drawing.Font]::new('Segoe UI', 28, [System.Drawing.FontStyle]::Regular, [System.Drawing.GraphicsUnit]::Pixel)

try {
    $names = @('CONTOH SATU', 'CONTOH DUA')
    for ($index = 0; $index -lt $names.Count; $index++) {
        $number = $index + 1
        $nik = '000000000000000{0}' -f $number
        $bitmap = [System.Drawing.Bitmap]::new(1280, 850)
        $graphics = [System.Drawing.Graphics]::FromImage($bitmap)
        try {
            $graphics.Clear([System.Drawing.Color]::AliceBlue)
            $graphics.TextRenderingHint = [System.Drawing.Text.TextRenderingHint]::AntiAliasGridFit
            $ink = [System.Drawing.Brushes]::Black
            $graphics.DrawString('PROVINSI CONTOH', $heading, $ink, 370, 30)
            $graphics.DrawString('KOTA CONTOH', $heading, $ink, 400, 77)
            $graphics.DrawString('SAMPEL OCR', $heading, [System.Drawing.Brushes]::DarkBlue, 960, 30)

            $lines = @(
                "NIK                         : $nik"
                "Nama                     : $($names[$index])"
                'Tempat/Tgl Lahir    : KOTA CONTOH, 04-02-1990'
                'Jenis Kelamin        : PEREMPUAN    Gol. Darah : -'
                'Alamat                   : JALAN CONTOH 1'
                '     RT/RW              : 001/002'
                '     Kel/Desa           : DESA CONTOH'
                '     Kecamatan       : KECAMATAN CONTOH'
                'Agama                   : ISLAM'
                'Status Perkawinan : BELUM KAWIN'
                'Pekerjaan               : PELAJAR'
                'Kewarganegaraan : WNI'
                'Berlaku Hingga      : SEUMUR HIDUP'
            )
            $y = 155
            foreach ($line in $lines) {
                $graphics.DrawString($line, $body, $ink, 76, $y)
                $y += 45
            }
            $graphics.DrawString('KOTA CONTOH', $body, $ink, 920, 665)
            $graphics.DrawString('21-01-2020', $body, $ink, 920, 710)

            $imagePath = Join-Path $destinationPath "ktp-contoh-$number.png"
            $bitmap.Save($imagePath, [System.Drawing.Imaging.ImageFormat]::Png)
            Write-Output $imagePath
        }
        finally {
            $graphics.Dispose()
            $bitmap.Dispose()
        }
    }
}
finally {
    $heading.Dispose()
    $body.Dispose()
}

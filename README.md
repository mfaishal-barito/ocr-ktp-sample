# Indonesian KTP OCR

A local Spring Boot 4 API for extracting printed fields from the front of an Indonesian KTP. It supports five Azure Document Intelligence methods and defaults to v3.1 `prebuilt-document`. You need Java 21 and Maven to run the app, and an Azure subscription and the Azure CLI for the live demo.

## Create an Azure Document Intelligence resource

Run the following in PowerShell. Pick a subscription from the table and use its ID in the next block.

```powershell
az login --output none
az account list --query "[?state=='Enabled'].{Name:name,Id:id}" --output table
```

The example uses Southeast Asia and the `F0` free tier. If the SKU check fails, choose another region or look for an existing `F0` account in your subscription. [Azure CLI account commands](https://learn.microsoft.com/en-us/cli/azure/cognitiveservices/account)

```powershell
$subscription = '1330399f-469f-4706-acbf-3beef6cf7322'
$location = 'eastus'
$resourceGroup = 'poc-manulife-lms'
$suffix = [guid]::NewGuid().ToString('N').Substring(0, 10)
$account = "ktp-ocr-$suffix"

$freeSku = az cognitiveservices account list-skus --kind FormRecognizer --location $location --subscription $subscription --query "[?name=='F0'].name" --output tsv
if ($LASTEXITCODE -ne 0 -or $freeSku -notcontains 'F0') { throw 'Could not verify F0 in this region.' }

az group create --name $resourceGroup --location $location --subscription $subscription --output none
if ($LASTEXITCODE -ne 0) { throw 'Could not create the resource group.' }

az cognitiveservices account create --name $account --resource-group $resourceGroup --kind FormRecognizer --sku F0 --location $location --custom-domain $account --subscription $subscription --yes --output none
if ($LASTEXITCODE -ne 0) { throw 'Could not create the F0 Document Intelligence account.' }
```

If Azure reports an unregistered provider, use `az provider register --namespace Microsoft.CognitiveServices --subscription $subscription --wait`, then retry. If Azure reports that the subscription already has an F0 account, list your accounts and set `$account` and `$resourceGroup` to the existing resource before continuing.

```powershell
az cognitiveservices account list --subscription $subscription --query "[?kind=='FormRecognizer' && sku.name=='F0'].{Account:name,Group:resourceGroup,Region:location}" --output table
```

Set the endpoint and key in the current PowerShell session, then start the app in that session. The key assignment keeps the key out of terminal output.

```powershell
$env:AZURE_DOCUMENT_INTELLIGENCE_ENDPOINT = az cognitiveservices account show --name $account --resource-group $resourceGroup --subscription $subscription --query properties.endpoint --output tsv
if ($LASTEXITCODE -ne 0 -or -not $env:AZURE_DOCUMENT_INTELLIGENCE_ENDPOINT) { throw 'Endpoint lookup failed.' }

$env:AZURE_DOCUMENT_INTELLIGENCE_KEY = az cognitiveservices account keys list --name $account --resource-group $resourceGroup --subscription $subscription --query key1 --output tsv
if ($LASTEXITCODE -ne 0 -or -not $env:AZURE_DOCUMENT_INTELLIGENCE_KEY) { throw 'Key lookup failed.' }

mvn spring-boot:run
```

## Run and debug in VS Code

Open the project folder and install the recommended Extension Pack for Java if prompted. Create a `.env` file next to `pom.xml` and add the Azure endpoint and key from the setup above. Git ignores `.env`.

```dotenv
AZURE_DOCUMENT_INTELLIGENCE_ENDPOINT=https://your-resource.cognitiveservices.azure.com/
AZURE_DOCUMENT_INTELLIGENCE_KEY=your-resource-key
```

Select **KTP OCR API** in **Run and Debug**. Press **F5** to debug or **Ctrl+F5** to run. The app logs appear in the integrated terminal. [VS Code Java debugging](https://code.visualstudio.com/docs/java/java-debugging)

The VS Code launch configuration prints each successful Azure `analyzeResult` as indented JSON at `DEBUG` level. Use synthetic KTP images when inspecting the log because the result contains recognized card details. To enable the same output with Maven, run this in the PowerShell session where you set the Azure endpoint and key.

```powershell
mvn spring-boot:run '-Dspring-boot.run.arguments=--logging.level.com.barito.ktpocr.client.AzureDocumentClient=DEBUG'
```

## Try the API

In a second PowerShell session in this directory, generate two synthetic KTP images and submit them. The app listens on `127.0.0.1:8080`. Azure can retain submitted images and analysis results temporarily, so use the synthetic samples for this demo. [Azure Document Intelligence data and privacy](https://learn.microsoft.com/en-us/azure/foundry/responsible-ai/document-intelligence/data-privacy-security)

```powershell
.\scripts\New-SampleKtp.ps1

curl.exe --fail-with-body -sS -F 'file=@target/demo/ktp-contoh-1.png' `
    http://127.0.0.1:8080/api/v1/ktp/extract

curl.exe --fail-with-body -sS -F 'files=@target/demo/ktp-contoh-1.png' `
    -F 'files=@target/demo/ktp-contoh-2.png' `
    http://127.0.0.1:8080/api/v1/ktp/extract/batch
```

Use one front-side JPEG or PNG per file, up to 4,000,000 bytes per image. Batch requests accept one to five files. Both endpoints wait for extraction. A batch processes its images sequentially, with an Azure analysis timeout of 20 seconds per image.

Pass `?method=v4.0-layout-kv` on either route to select the v4.0 layout method, or use any of the values below. A batch uses the selected method for every image.

| `method` | Azure API version | Java SDK | Model | Features |
| --- | --- | --- | --- | --- |
| `v3.1-document` (default) | `2023-07-31` | `azure-ai-formrecognizer` | `prebuilt-document` | |
| `v3.1-layout` | `2023-07-31` | `azure-ai-formrecognizer` | `prebuilt-layout` | |
| `v3.1-id-document` | `2023-07-31` | `azure-ai-formrecognizer` | `prebuilt-idDocument` | |
| `v4.0-layout-kv` | `2024-11-30` | `azure-ai-documentintelligence` | `prebuilt-layout` | `keyValuePairs` |
| `v4.0-id-document` | `2024-11-30` | `azure-ai-documentintelligence` | `prebuilt-idDocument` | |

Both ID methods can use structured fields from the same Azure response to fill gaps in the KTP extraction. Azure documents broader identity card coverage in v4.0. [Azure ID model documentation](https://learn.microsoft.com/en-us/azure/ai-services/document-intelligence/prebuilt/id-document?view=doc-intel-4.0.0)

The single endpoint returns this field structure on HTTP `200`. All fields are nullable strings. Dates use `YYYY-MM-DD`, and `berlakuHingga` can also be `SEUMUR HIDUP`.

The API corrects OCR lookalikes such as `ı` → `i`, `Ş` → `S`, and `ø` → `o` while preserving other accents, digits, and punctuation in the extracted text. It uses exact and close spelling matches to return these master-data values.

| Field | Canonical values | Fallback for unmatched text |
| --- | --- | --- |
| `agama` | `ISLAM`, `KRISTEN`, `KATOLIK`, `HINDU`, `BUDDHA`, `LAIN-LAIN` | `LAIN-LAIN` |
| `statusPerkawinan` | `BELUM KAWIN`, `KAWIN`, `CERAI`, `JANDA / DUDA` | `null` |
| `jenisKelamin` | `LAKI-LAKI`, `PEREMPUAN` | `null` |

Missing, blank, and dash-only values return `null`. `CERAI HIDUP` and `CERAI MATI` map to `CERAI`. `JANDA` and `DUDA` map to `JANDA / DUDA`.

```json
{
  "nik": "0000000000000001",
  "nama": "CONTOH SATU",
  "tempatLahir": "KOTA CONTOH",
  "tanggalLahir": "1990-02-04",
  "jenisKelamin": "PEREMPUAN",
  "golonganDarah": null,
  "alamat": "JALAN CONTOH 1",
  "rt": "001",
  "rw": "002",
  "kelurahanDesa": "DESA CONTOH",
  "kecamatan": "KECAMATAN CONTOH",
  "kabupatenKota": "KOTA CONTOH",
  "provinsi": "CONTOH",
  "agama": "ISLAM",
  "statusPerkawinan": "BELUM KAWIN",
  "pekerjaan": "PELAJAR",
  "kewarganegaraan": "WNI",
  "berlakuHingga": "SEUMUR HIDUP",
  "tempatTerbit": "KOTA CONTOH",
  "tanggalTerbit": "2020-01-21"
}
```

A valid batch returns HTTP `200` with an `items` array in upload order. Each item includes a zero-based `index` and `status`. A successful item includes `data` with the same fields as the single endpoint. A failed item includes an `error` object with `code` and `message`. Single-image and request-level failures return that error object directly.

| Status | Code | Meaning |
| --- | --- | --- |
| `400` | `INVALID_REQUEST`, `INVALID_IMAGE` | The selected method is blank, repeated, or unknown, the multipart parts are missing or out of bounds, or the image is empty, invalid, or outside Azure's pixel limits. |
| `413` | `IMAGE_TOO_LARGE`, `REQUEST_TOO_LARGE` | A file exceeds 4,000,000 bytes or the multipart request exceeds 21 MiB. |
| `415` | `UNSUPPORTED_FORMAT`, `UNSUPPORTED_REQUEST_TYPE` | The file format or request content type is unsupported. |
| `422` | `KTP_UNREADABLE` | The OCR output has too few readable KTP fields or labels. |
| `502` | `AZURE_FAILURE` | Azure returned an unexpected or unsuccessful response. |
| `503` | `AZURE_THROTTLED` | Azure rate limited the request. |
| `504` | `AZURE_TIMEOUT` | Azure analysis exceeded the image deadline. |

## Compare KTP extraction accuracy

Start the app with the configured Azure resource and leave raw OCR debug logging disabled. In a second terminal, run the benchmark with Python 3.

```powershell
python samples/benchmark_ktp.py --report samples/benchmark-results.json --csv samples/benchmark-summary-per-ktp.csv
```

The script reads `samples/ground_truth.json`, then submits each listed image to all five methods through the local API. The answer key is a JSON object keyed by image filename, with expected `KtpFields` values under each filename. Use strings for printed values, ISO dates, canonical master-data values such as `KATOLIK` for a card that prints `KATHOLIK`, and `null` for confirmed absences. Omit fields you cannot verify. The images, answer key, and report in `samples/` are Git-ignored.

Accuracy is the number of matching fields divided by the number of fields with a verified value. Text comparison ignores case and collapses whitespace. Punctuation, date strings, NIK, RT, and RW must match exactly. Failed requests count as missed fields. The script prints per-card scores and errors. The optional JSON report includes per-field counts and unexpected values for fields marked absent, expressed as outcome counts. Pass `--csv` to export one row per KTP with the labeled field count and each method's correct field count and accuracy percentage.

After each method's per-card scores, the script lists fields with errors, ranked by the number of wrong or missing verified values. It breaks ties by higher error rate, then by field name. Each row gives the error count, verified count, error rate, and breakdown of wrong and missing values. Confirmed absences are tracked separately. When multiple methods run, the combined ranking pools counts across them, so three methods missing the NIK on one card count as three errors. The optional JSON report includes the same `field_error_ranking` at the top level and for each method.

Use `--graph` to save a PNG from the same run. The chart shows wrong and missing values by field, the error rate for each field, and the per-method error counts and overall accuracy. Install Matplotlib with `python -m pip install matplotlib` to enable this option.

```powershell
python samples/benchmark_ktp.py --report samples/benchmark-results.json --graph samples/benchmark-field-errors.png
```

The benchmark waits 12 seconds between uploads by default to reduce Azure throttling. Use `--pause-seconds` to change the delay. Use `--base-url` to point to a different app address or `--ground-truth` to use another answer key. Keep the images beside the answer key. The script exits with `1` when a request fails for a reason other than `KTP_UNREADABLE`, and with `2` if it cannot read its inputs or write an output file.

### Compare mapper changes against the same Azure responses

Start a local baseline build with the Spring argument `--ktp.benchmark.capture-dir=target/ocr-capture` and run the benchmark. Use a fresh capture directory for each baseline. The app saves the analysis before mapping it, so responses for unreadable cards can be replayed too. Use `--method v3.1-document` to run only the default method. The benchmark otherwise runs all five.

Start the revised build with `--ktp.benchmark.replay-dir=target/ocr-capture` and repeat the benchmark with the same manifest, methods, and `--pause-seconds 0`. For offline startup set the Azure endpoint to `http://127.0.0.1:1` and the key to a placeholder. Replay matches the method and image bytes. A missing or invalid capture makes the benchmark incomplete. Save baseline and revised reports to distinct paths.

Captures can contain identity data. Keep them local and Git-ignored, and keep raw OCR logging disabled. Use the 10-card set for development and a separate labeled set for rollout evaluation.

### Export benchmark graphs and detailed CSVs

Run the exporter from the repository root with two saved `--report` JSON files. The baseline and revised reports must evaluate the same methods, images, and fields with the same expected field presence. The exporter runs offline. Install Matplotlib once with `python -m pip install matplotlib`.

```powershell
python -m samples.benchmark_report --baseline target/ocr-baseline-matrix.json --revised target/ocr-revised-matrix.json --dataset "Development set (10 cards)" --output-dir target/benchmark-report/development
python -m samples.benchmark_report --baseline target/ocr-holdout-20261213/baseline.json --revised target/ocr-holdout-20261213/revised.json --dataset "Holdout set (9 cards)" --output-dir target/benchmark-report/holdout
```

| File | Contents |
| --- | --- |
| `accuracy.png` | Baseline and revised accuracy bars, ranked by revised score, with verified counts and percentage-point changes. |
| `field-deltas.png` | Accuracy change by field and method. `n` is the verified field count. `N/A` marks a field with zero verified values. |
| `method-summary.csv` | Paired scores, field outcome counts, successful and failed request counts, and each run's completeness flag. |
| `card-summary.csv` | Paired scores and request outcomes for each method and image. |
| `field-details.csv` | Both scoring outcomes and request statuses for each evaluated field, keyed by dataset, method, and image filename. |

In `field-details.csv`, `correct_delta` is `1` for a newly correct field, `-1` for a regression, and `0` for unchanged correctness. It is blank for fields expected to be absent, whose outcomes remain available in the two outcome columns. The `confirmed_absences` count combines observed `absent` and `unexpected` outcomes. CSVs contain outcome labels and filenames. Raw OCR text and answer key values are excluded.

## Run the tests

```powershell
mvn verify
python -B -m unittest discover -s src/test/python
```

The tests use generated images and a local Azure stub. They require no Azure credentials.

import argparse
from collections import Counter
import csv
from http.client import HTTPException
import json
from math import isfinite
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
from time import sleep
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import Request, urlopen
from uuid import uuid4


METHODS = (
    "v3.1-document", "v3.1-layout", "v3.1-id-document", "v4.0-layout-kv", "v4.0-id-document",
)
FIELDS = (
    "nik", "nama", "tempatLahir", "tanggalLahir", "jenisKelamin", "golonganDarah",
    "alamat", "rt", "rw", "kelurahanDesa", "kecamatan", "kabupatenKota", "provinsi",
    "agama", "statusPerkawinan", "pekerjaan", "kewarganegaraan", "berlakuHingga",
    "tempatTerbit", "tanggalTerbit",
)
EXACT_FIELDS = {"nik", "rt", "rw", "tanggalLahir", "tanggalTerbit"}
API_ERRORS = {
    "INVALID_REQUEST", "INVALID_IMAGE", "IMAGE_TOO_LARGE", "REQUEST_TOO_LARGE",
    "UNSUPPORTED_FORMAT", "UNSUPPORTED_REQUEST_TYPE", "KTP_UNREADABLE", "AZURE_FAILURE",
    "AZURE_THROTTLED", "AZURE_TIMEOUT",
}


def read_samples(manifest):
    entries = json.loads(manifest.read_text(encoding="utf-8"))
    if not isinstance(entries, dict) or not entries:
        raise ValueError("The answer key must be a nonempty JSON object keyed by image filename.")

    samples = []
    for filename, labels in entries.items():
        relative = Path(filename)
        suffix = relative.suffix.lower()
        if relative.name != filename or suffix not in {".jpg", ".jpeg", ".png"}:
            raise ValueError("Each sample must name a JPEG or PNG next to the answer key.")
        if not isinstance(labels, dict) or set(labels).difference(FIELDS):
            raise ValueError(f"Invalid KTP fields for {filename}.")
        if any(value is not None and (not isinstance(value, str) or not value.strip())
               for value in labels.values()) or not any(value is not None for value in labels.values()):
            raise ValueError(f"Use nonempty strings or null and provide at least one value for {filename}.")

        media_type = "image/png" if suffix == ".png" else "image/jpeg"
        samples.append((filename, (manifest.parent / relative).read_bytes(), media_type, labels))
    return samples


def extract(base_url, method, image, media_type):
    boundary = uuid4().hex
    body = (
        f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="ktp"\r\n'
        f"Content-Type: {media_type}\r\n\r\n"
    ).encode("ascii") + image + f"\r\n--{boundary}--\r\n".encode("ascii")
    url = f"{base_url.rstrip('/')}/api/v1/ktp/extract?{urlencode({'method': method})}"
    request = Request(url, body, {
        "Content-Type": f"multipart/form-data; boundary={boundary}",
        "Accept": "application/json",
    })

    status = None
    try:
        with urlopen(request, timeout=30) as response:
            status = response.status
            fields = json.load(response)
        if status != 200 or not isinstance(fields, dict) or any(
                field not in fields or (fields[field] is not None and not isinstance(fields[field], str))
                for field in FIELDS):
            return {}, status, "INVALID_RESPONSE"
        return fields, status, None
    except HTTPError as response:
        with response:
            try:
                payload = json.load(response)
                code = payload.get("code") if isinstance(payload, dict) else None
            except (ValueError, OSError, HTTPException):
                code = None
        return {}, response.code, code if isinstance(code, str) and code in API_ERRORS else "HTTP_ERROR"
    except (OSError, HTTPException):
        return {}, status, "TRANSPORT_ERROR"
    except ValueError:
        return {}, status, "INVALID_RESPONSE"


def normalize_text(value):
    return " ".join(value.split()).casefold()


def compare(field, expected, actual, failed):
    if expected is None:
        if failed:
            return "unobserved_absence"
        return "absent" if actual is None else "unexpected"
    if actual is None or not actual.strip():
        return "missing"
    if field not in EXACT_FIELDS and (field != "berlakuHingga" or normalize_text(expected) == "seumur hidup"):
        expected = normalize_text(expected)
        actual = normalize_text(actual)
    return "correct" if expected == actual else "wrong"


def totals(counts):
    correct = counts["correct"]
    labeled = correct + counts["wrong"] + counts["missing"]
    return {
        "correct": correct,
        "labeled": labeled,
        "wrong": counts["wrong"],
        "missing": counts["missing"],
        "confirmed_absences": counts["absent"] + counts["unexpected"],
        "unexpected": counts["unexpected"],
        "unobserved_absences": counts["unobserved_absence"],
    }


def rank_field_errors(field_scores):
    ranking = []
    for field, score in field_scores.items():
        wrong, missing, labeled = score["wrong"], score["missing"], score["labeled"]
        errors = wrong + missing
        if errors:
            ranking.append({
                "field": field, "errors": errors, "wrong": wrong, "missing": missing,
                "labeled": labeled, "error_rate_pct": 100 * errors / labeled,
            })
    return sorted(ranking, key=lambda row: (-row["errors"], -row["error_rate_pct"], row["field"]))


def benchmark(base_url, samples, pause_seconds=0, *, methods=METHODS, progress=None):
    results = {}
    combined_scores = {field: Counter() for field in FIELDS}
    complete = True
    total_requests = len(methods) * len(samples) if progress is not None else 0
    request_number = 0
    for method in methods:
        by_field = {field: Counter() for field in FIELDS}
        by_card = {}
        counts = Counter()
        for filename, image, media_type, labels in samples:
            request_number += 1
            delay = pause_seconds if request_number > 1 else 0
            if progress is not None:
                activity = f"Uploading in {delay:g}s" if delay else "Uploading"
                print(f"[{request_number}/{total_requests}] {method} | {filename} | {activity}",
                      file=progress, flush=True)
            if delay:
                sleep(delay)
            fields, status, error = extract(base_url, method, image, media_type)
            if progress is not None:
                outcome = error or f"HTTP {status}"
                print(f"  {outcome}", file=progress, flush=True)
            complete = complete and error in (None, "KTP_UNREADABLE")
            outcomes = {field: compare(field, expected, fields.get(field), error is not None)
                        for field, expected in labels.items()}
            for field, outcome in outcomes.items():
                by_field[field][outcome] += 1
            card_counts = Counter(outcomes.values())
            counts.update(card_counts)
            by_card[filename] = {**totals(card_counts), "status": status, "error": error, "fields": outcomes}
        field_scores = {field: totals(field_counts) for field, field_counts in by_field.items()}
        for field, score in field_scores.items():
            combined_scores[field].update(score)
        results[method] = {
            **totals(counts), "cards": by_card, "fields": field_scores,
            "field_error_ranking": rank_field_errors(field_scores),
        }
    return {"complete": complete, "methods": results,
            "field_error_ranking": rank_field_errors(combined_scores)}


def print_field_errors(heading, ranking, *, indent=""):
    print(f"{indent}{heading}")
    if not ranking:
        print(f"{indent}  No field errors.")
    for row in ranking:
        print(f"{indent}  {row['field']}  {row['errors']}/{row['labeled']} errors "
              f"({row['error_rate_pct']:.1f}%, {row['wrong']} wrong, {row['missing']} missing)")


def print_summary(report):
    for method, result in report["methods"].items():
        correct, labeled = result["correct"], result["labeled"]
        print(f"{method}: {correct}/{labeled} ({correct / labeled:.1%})")
        for filename, card in result["cards"].items():
            error = f" [{card['error']}]" if card["error"] else ""
            print(f"  {filename}: {card['correct']}/{card['labeled']}{error}")
        print_field_errors("Field errors", result["field_error_ranking"], indent="  ")
    if len(report["methods"]) > 1:
        print_field_errors("Field errors across methods", report["field_error_ranking"])
    if not report["complete"]:
        print("Benchmark incomplete due to request failures.")


def write_csv_summary(path, report):
    methods = report["methods"]
    cards_by_method = [result["cards"] for result in methods.values()]
    header = ["ktp_image", "labeled_fields"]
    for method in methods:
        header.extend([f"{method}_correct_fields", f"{method}_accuracy_pct"])

    with path.open("w", encoding="utf-8", newline="") as output:
        writer = csv.writer(output)
        writer.writerow(header)
        for filename, card in cards_by_method[0].items():
            labeled = card["labeled"]
            row = [filename, labeled]
            for method_cards in cards_by_method:
                correct = method_cards[filename]["correct"]
                row.extend([correct, f"{100 * correct / labeled:.1f}"])
            writer.writerow(row)


def write_graph(path, report, figure):
    from matplotlib.ticker import MaxNLocator

    methods = sorted(report["methods"].items(), key=lambda item: (-item[1]["correct"] / item[1]["labeled"], item[0]))
    ranking = report["field_error_ranking"]
    card_count = len(methods[0][1]["cards"])
    coverage = f"{card_count} cards | {len(methods)} OCR method" + ("s" if len(methods) > 1 else "")
    if not report["complete"]:
        coverage += " | Incomplete due to request failures"
    figure.suptitle(f"KTP benchmark field errors\n{coverage}", fontsize=14)
    figure.set_size_inches(12, max(3.3, 2.1 + 0.34 * len(ranking)))

    if not ranking:
        chart = figure.subplots()
        chart.set_axis_off()
        accuracy = "\n".join(f"{method}  {score['correct'] / score['labeled']:.1%}" for method, score in methods)
        chart.text(0.5, 0.5, f"No field errors\n\n{accuracy}", ha="center", va="center", transform=chart.transAxes)
    else:
        chart, matrix = figure.subplots(1, 2, sharey=True, gridspec_kw={"width_ratios": [1.2, 1]})
        positions = range(len(ranking))
        wrong = [row["wrong"] for row in ranking]
        missing = [row["missing"] for row in ranking]
        chart.barh(positions, wrong, color="#245b87", label="Wrong")
        chart.barh(positions, missing, left=wrong, color="#d89231", label="Missing")
        chart.set_yticks(positions, [row["field"] for row in ranking])
        chart.set_ylim(len(ranking) - 0.5, -0.5)
        chart.set_xlim(0, ranking[0]["errors"] * 1.45)
        chart.xaxis.set_major_locator(MaxNLocator(integer=True))
        chart.set_xlabel("Errors")
        chart.set_axisbelow(True)
        chart.grid(axis="x", alpha=0.2)
        chart.spines[["top", "right", "left"]].set_visible(False)
        chart.tick_params(axis="y", length=0)
        chart.legend(loc="lower left", bbox_to_anchor=(0, 1), ncols=2, frameon=False, borderaxespad=0)
        for position, row in enumerate(ranking):
            label = f"{row['errors']}/{row['labeled']} ({row['error_rate_pct']:.1f}%)"
            chart.annotate(label, (row["errors"], position), xytext=(5, 0), textcoords="offset points",
                           va="center", fontsize=9)

        counts = [[score["fields"][row["field"]]["wrong"] + score["fields"][row["field"]]["missing"]
                   for _, score in methods] for row in ranking]
        maximum = max(max(row) for row in counts)
        matrix.imshow(counts, aspect="auto", cmap="Blues", vmin=0, vmax=maximum)
        method_labels = [name.replace("-", "\n", 1) + f"\n{score['correct'] / score['labeled']:.1%}"
                         for name, score in methods]
        matrix.set_xticks(range(len(methods)), method_labels, fontsize=8)
        matrix.xaxis.tick_top()
        matrix.tick_params(axis="both", length=0, labelleft=False)
        matrix.set_xlabel("Errors by method · Overall accuracy above each column")
        matrix.spines[:].set_visible(False)
        for y, row in enumerate(counts):
            for x, count in enumerate(row):
                matrix.text(x, y, count, ha="center", va="center", fontsize=9,
                            color="white" if count / maximum > 0.6 else "#183044")

    with TemporaryDirectory(dir=path.parent) as staging:
        image = Path(staging) / "benchmark.png"
        figure.savefig(image, dpi=160)
        image.replace(path)


def main():
    parser = argparse.ArgumentParser(description="Compare KTP extraction fields across the five Azure methods.")
    parser.add_argument("--base-url", default="http://127.0.0.1:8080", help="KTP API base URL")
    parser.add_argument("--method", choices=METHODS, help="Run one method (default: run all five)")
    parser.add_argument("--ground-truth", type=Path, default=Path(__file__).with_name("ground_truth.json"),
                        help="JSON answer key next to the sample images")
    parser.add_argument("--report", type=Path, help="Write detailed counts to this JSON file")
    parser.add_argument("--csv", type=Path, help="Write per-KTP scores to this CSV file")
    parser.add_argument("--graph", type=Path, help="Write a PNG of field errors and OCR method accuracy")
    parser.add_argument("--pause-seconds", type=float, default=12,
                        help="Seconds to wait between uploads (default: %(default)s)")
    args = parser.parse_args()
    if not isfinite(args.pause_seconds) or args.pause_seconds < 0:
        parser.error("--pause-seconds must be a finite nonnegative number")

    try:
        samples = read_samples(args.ground_truth)
        inputs = {args.ground_truth.resolve(),
                  *((args.ground_truth.parent / filename).resolve() for filename, *_ in samples)}
        outputs = [path.resolve() for path in (args.report, args.csv, args.graph) if path is not None]
        if inputs.intersection(outputs):
            raise ValueError("Choose output paths separate from the answer key and sample images.")
        if len(outputs) != len(set(outputs)):
            raise ValueError("Choose different paths for the JSON report, CSV summary, and graph.")
        figure = None
        if args.graph:
            if args.graph.suffix.lower() != ".png":
                raise ValueError("Choose a .png path for --graph.")
            try:
                from matplotlib.figure import Figure
            except ModuleNotFoundError as error:
                raise ValueError("Install Matplotlib with python -m pip install matplotlib.") from error
            figure = Figure(layout="constrained")
        report = benchmark(args.base_url, samples, args.pause_seconds,
                           methods=(args.method,) if args.method else METHODS, progress=sys.stderr)
        print_summary(report)
        if args.report:
            args.report.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        if args.csv:
            write_csv_summary(args.csv, report)
        if figure is not None:
            write_graph(args.graph, report, figure)
            print(f"Wrote benchmark graph to {args.graph}")
    except (OSError, ValueError) as error:
        print(error, file=sys.stderr)
        return 2
    return 0 if report["complete"] else 1


if __name__ == "__main__":
    sys.exit(main())

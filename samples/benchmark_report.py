import argparse
from collections import Counter
import csv
import json
from pathlib import Path
from tempfile import TemporaryDirectory

from .benchmark_ktp import FIELDS, totals


STAGES = ("baseline", "revised")
VALUE_OUTCOMES = {"correct", "wrong", "missing"}
ABSENCE_OUTCOMES = {"absent", "unexpected", "unobserved_absence"}
OUTCOMES = VALUE_OUTCOMES | ABSENCE_OUTCOMES


def read_report(path):
    report = json.loads(path.read_text(encoding="utf-8-sig"))
    if not isinstance(report, dict) or not isinstance(report.get("complete"), bool):
        raise ValueError(f"{path}: expected a benchmark JSON report with a complete flag.")
    methods = report.get("methods")
    if not isinstance(methods, dict) or not methods:
        raise ValueError(f"{path}: no benchmark methods found.")

    for method, result in methods.items():
        cards = result.get("cards") if isinstance(result, dict) else None
        if not isinstance(cards, dict) or not cards:
            raise ValueError(f"{path}: no cards found for {method}.")
        for image, card in cards.items():
            fields = card.get("fields") if isinstance(card, dict) else None
            if not isinstance(fields, dict) or not fields or set(fields).difference(FIELDS):
                raise ValueError(f"{path}: invalid fields for {method} / {image}.")
            for field, outcome in fields.items():
                if not isinstance(outcome, str) or outcome not in OUTCOMES:
                    raise ValueError(f"{path}: invalid outcome for {method} / {image} / {field}.")
            status, error = card.get("status"), card.get("error")
            if (not {"status", "error"} <= card.keys() or status is not None and type(status) is not int
                    or error is not None and not isinstance(error, str)):
                raise ValueError(f"{path}: invalid HTTP status or error code for {method} / {image}.")
    return report


def accuracy(correct, labeled):
    return 100 * correct / labeled if labeled else None


def summarize(details):
    summary = {}
    for stage in STAGES:
        counts = Counter(row[f"{stage}_outcome"] for row in details)
        score = totals(counts)
        for name, count in score.items():
            column = name if name.endswith("_absences") else f"{name}_fields"
            summary[f"{stage}_{column}"] = count
        summary[f"{stage}_absent_fields"] = counts["absent"]
        summary[f"{stage}_accuracy_pct"] = accuracy(score["correct"], score["labeled"])

    changes = Counter(row["correct_delta"] for row in details)
    summary.update(fields_gained=changes[1], fields_lost=changes[-1],
                   accuracy_delta_pp=accuracy(changes[1] - changes[-1], summary["baseline_labeled_fields"]))
    return summary


def request_details(baseline, revised):
    return {
        "baseline_http_status": baseline["status"],
        "baseline_error_code": baseline["error"],
        "revised_http_status": revised["status"],
        "revised_error_code": revised["error"],
    }


def make_tables(dataset, baseline, revised):
    before, after = baseline["methods"], revised["methods"]
    if before.keys() != after.keys():
        raise ValueError("Baseline and revised reports contain different methods.")

    methods, cards, details = [], [], []
    for method in before:
        before_cards, after_cards = before[method]["cards"], after[method]["cards"]
        if before_cards.keys() != after_cards.keys():
            raise ValueError(f"Baseline and revised reports contain different images for {method}.")

        method_start = len(details)
        for image, old_card in before_cards.items():
            new_card = after_cards[image]
            old_fields, new_fields = old_card["fields"], new_card["fields"]
            if old_fields.keys() != new_fields.keys():
                raise ValueError(f"Baseline and revised reports evaluate different fields for {method} / {image}.")

            card_key = {"dataset": dataset, "method": method, "ktp_image": image}
            request = request_details(old_card, new_card)
            card_details = []
            for field, old_outcome in old_fields.items():
                new_outcome = new_fields[field]
                verified = old_outcome in VALUE_OUTCOMES
                if verified != (new_outcome in VALUE_OUTCOMES):
                    raise ValueError(f"Expected presence differs for {method} / {image} / {field}.")
                correct_delta = int(new_outcome == "correct") - int(old_outcome == "correct")
                card_details.append({
                    **card_key,
                    "field": field,
                    "expected_presence": "value" if verified else "absent",
                    "baseline_outcome": old_outcome,
                    "revised_outcome": new_outcome,
                    "correct_delta": correct_delta if verified else None,
                    **request,
                })
            cards.append({**card_key, **summarize(card_details), **request})
            details.extend(card_details)

        method_row = {"dataset": dataset, "method": method, "cards": len(before_cards),
                      **summarize(details[method_start:])}
        for stage, stage_cards, report in zip(STAGES, (before_cards, after_cards), (baseline, revised)):
            requests = Counter(card["error"] for card in stage_cards.values())
            method_row.update({
                f"{stage}_complete": report["complete"],
                f"{stage}_successful_requests": requests[None],
                f"{stage}_unreadable_requests": requests["KTP_UNREADABLE"],
                f"{stage}_other_failed_requests": len(stage_cards) - requests[None] - requests["KTP_UNREADABLE"],
            })
        methods.append(method_row)

    methods.sort(key=lambda row: (row["revised_accuracy_pct"] is None, -(row["revised_accuracy_pct"] or 0),
                                  row["method"]))
    return methods, cards, details


def write_csv(path, rows):
    with path.open("w", encoding="utf-8-sig", newline="") as output:
        writer = csv.DictWriter(output, fieldnames=rows[0].keys())
        writer.writeheader()
        for row in rows:
            writer.writerow({key: f"{value:.2f}" if isinstance(value, float) else value
                             for key, value in row.items()})


def field_changes(methods, details):
    labeled = Counter()
    deltas = Counter()
    for row in details:
        if row["correct_delta"] is not None:
            key = row["method"], row["field"]
            labeled[key] += 1
            deltas[key] += row["correct_delta"]

    changes = []
    for field in FIELDS:
        keys = [(row["method"], field) for row in methods]
        changes.append([(accuracy(deltas[key], labeled[key]), labeled[key]) for key in keys])
    return changes


def signed_points(value):
    if value is None:
        return "N/A"
    return f"{value:+.2f}" if value else "0.00"


def chart_heading(figure, title, dataset, baseline, revised):
    incomplete = [stage for stage, report in zip(STAGES, (baseline, revised)) if not report["complete"]]
    subtitle = dataset
    if incomplete:
        subtitle += f" | Incomplete: {' and '.join(incomplete)}"
    figure.suptitle(f"{title}\n{subtitle}", fontsize=15, fontweight="bold")


def plot_accuracy(figure, methods):
    chart, table = figure.subplots(1, 2, sharey=True, gridspec_kw={"width_ratios": [2, 1.65]})
    positions = list(range(len(methods)))
    chart.set_yticks(positions, [row["method"] for row in methods])
    chart.set_ylim(len(methods) - 0.5, -0.5)
    chart.set_xlim(0, 100)
    chart.set_xticks(range(0, 101, 20))
    chart.set_xlabel("Verified field accuracy (%)")
    chart.set_axisbelow(True)
    chart.grid(axis="x", alpha=0.25)
    chart.spines[["top", "right", "left"]].set_visible(False)
    chart.tick_params(axis="y", length=0)
    table.set_axis_off()

    for stage, x, shift, color in zip(STAGES, (0.17, 0.51), (-0.17, 0.17), ("#8195ae", "#086763")):
        scores = [row[f"{stage}_accuracy_pct"] for row in methods]
        chart.barh([position + shift for position in positions], [value or 0 for value in scores],
                   height=0.29, color=color, label=stage.capitalize())
        table.text(x, 1.04, stage.capitalize(), transform=table.transAxes, ha="center", fontweight="bold")
        for position, row, score in zip(positions, methods, scores):
            label = "N/A" if score is None else (
                f"{score:.2f}%\n{row[f'{stage}_correct_fields']}/{row[f'{stage}_labeled_fields']}"
            )
            table.text(x, position, label, ha="center", va="center", linespacing=1.45)

    table.text(0.84, 1.04, "Change (pp)", transform=table.transAxes, ha="center", fontweight="bold")
    for position, row in enumerate(methods):
        table.text(0.84, position, signed_points(row["accuracy_delta_pp"]), ha="center", va="center")
    chart.legend(loc="lower left", bbox_to_anchor=(0, 1.01), frameon=False, ncols=2, borderaxespad=0)


def plot_field_changes(figure, methods, details):
    changes = field_changes(methods, details)
    counts_by_field = [{count for _, count in row} for row in changes]
    labels = [f"{field} (n={next(iter(counts))})" if len(counts) == 1 else field
              for field, counts in zip(FIELDS, counts_by_field)]
    chart = figure.subplots()
    positions = list(range(len(FIELDS)))
    chart.set_yticks(positions, labels)
    chart.tick_params(axis="y", length=0)

    if len(methods) == 1:
        values = [row[0][0] for row in changes]
        chart.barh(positions, [value or 0 for value in values],
                   color=["#b04624" if value is not None and value < 0 else "#12629c" for value in values])
        chart.invert_yaxis()
        chart.set_xlim(-118, 118)
        chart.set_xticks(range(-100, 101, 25))
        chart.set_xlabel("Accuracy change (percentage points)")
        chart.set_title(methods[0]["method"], loc="left")
        chart.set_axisbelow(True)
        chart.grid(axis="x", alpha=0.25)
        chart.axvline(0, linewidth=1, color="#64748b")
        chart.spines[["top", "right", "left"]].set_visible(False)
        for position, value in zip(positions, values):
            anchor = value or 0
            chart.annotate(signed_points(value), (anchor, position), xytext=(-5 if anchor < 0 else 5, 0),
                           textcoords="offset points", ha="right" if anchor < 0 else "left", va="center")
        return

    from matplotlib import colormaps

    values = [[float("nan") if value is None else value for value, _ in row] for row in changes]
    colormap = colormaps["RdBu"].with_extremes(bad="#e8ebef")
    heatmap = chart.imshow(values, aspect="auto", vmin=-100, vmax=100, cmap=colormap)
    chart.set_xticks(range(len(methods)), [row["method"] for row in methods], rotation=25, ha="right")
    chart.tick_params(axis="x", length=0)
    for spine in chart.spines.values():
        spine.set_visible(False)
    for y, row in enumerate(changes):
        for x, (value, count) in enumerate(row):
            label = signed_points(value)
            if len(counts_by_field[y]) > 1:
                label += f"\nn={count}"
            color = "white" if value is not None and abs(value) >= 66 else "#162636"
            chart.text(x, y, label, ha="center", va="center", fontsize=9, color=color)
    figure.colorbar(heatmap, ax=chart, label="Accuracy change (percentage points)", ticks=range(-100, 101, 25))


def export_report(dataset, baseline_path, revised_path, output_dir):
    baseline, revised = read_report(baseline_path), read_report(revised_path)
    methods, cards, details = make_tables(dataset, baseline, revised)
    csv_files = {"method-summary.csv": methods, "card-summary.csv": cards, "field-details.csv": details}
    inputs = {baseline_path.resolve(), revised_path.resolve()}
    filenames = (*csv_files, "accuracy.png", "field-deltas.png")
    for filename in filenames:
        if (output_dir / filename).resolve() in inputs:
            raise ValueError("Choose output paths separate from the input reports.")

    try:
        from matplotlib.figure import Figure
    except ModuleNotFoundError as error:
        raise ValueError("Install Matplotlib with python -m pip install matplotlib.") from error

    output_dir.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=output_dir) as staging:
        staging = Path(staging)
        for filename, rows in csv_files.items():
            write_csv(staging / filename, rows)

        figure = Figure(figsize=(10.5, max(3, 1.9 + 0.68 * len(methods))), layout="constrained")
        chart_heading(figure, "KTP OCR accuracy by method", dataset, baseline, revised)
        plot_accuracy(figure, methods)
        figure.savefig(staging / "accuracy.png", dpi=200)

        figure = Figure(figsize=(max(8.5, 4.2 + 1.5 * len(methods)), 8.3), layout="constrained")
        chart_heading(figure, "KTP OCR accuracy change by field", dataset, baseline, revised)
        plot_field_changes(figure, methods, details)
        figure.savefig(staging / "field-deltas.png", dpi=200)

        for filename in filenames:
            (staging / filename).replace(output_dir / filename)


def main():
    parser = argparse.ArgumentParser(description="Export graphs and detailed CSVs from paired KTP benchmark reports.")
    parser.add_argument("--baseline", required=True, type=Path, help="Baseline benchmark JSON report")
    parser.add_argument("--revised", required=True, type=Path, help="Revised benchmark JSON report")
    parser.add_argument("--dataset", required=True, help="Dataset label for the charts and CSVs")
    parser.add_argument("--output-dir", required=True, type=Path, help="Destination for the five export files")
    args = parser.parse_args()

    try:
        export_report(args.dataset, args.baseline, args.revised, args.output_dir)
    except (OSError, ValueError) as error:
        parser.exit(2, f"Error: {error}\n")
    print(f"Wrote benchmark charts and CSVs to {args.output_dir}")


if __name__ == "__main__":
    main()

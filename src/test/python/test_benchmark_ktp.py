import csv
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
from io import StringIO
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Thread
import unittest
from unittest.mock import call, patch
from urllib.parse import parse_qs, urlsplit


script = Path(__file__).resolve().parents[3] / "samples" / "benchmark_ktp.py"
spec = importlib.util.spec_from_file_location("benchmark_ktp", script)
benchmark_ktp = importlib.util.module_from_spec(spec)
spec.loader.exec_module(benchmark_ktp)


class KtpBenchmarkTest(unittest.TestCase):
    def test_scores_all_methods_and_keeps_failures_in_the_denominator(self):
        calls = []
        fields = dict.fromkeys(benchmark_ktp.FIELDS)
        fields.update(nama="contoh   satu", nik="0000000000000001", rt="1",
                      alamat="JL. CONTOH", agama="ISLAM", berlakuHingga="seumur hidup",
                      tanggalTerbit="1-2-2020")

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                url = urlsplit(self.path)
                method = parse_qs(url.query)["method"][0]
                body = self.rfile.read(int(self.headers["Content-Length"]))
                calls.append((url.path, method, body))
                status, payload = 200, fields
                if method == "v3.1-id-document":
                    status, payload = 422, {"code": "KTP_UNREADABLE"}
                if method == "v4.0-id-document":
                    status, payload = 503, {"code": "AZURE_THROTTLED"}
                self.send_response(status)
                self.end_headers()
                self.wfile.write(json.dumps(payload).encode("ascii"))

            def log_message(self, format, *args):
                pass

        with TemporaryDirectory() as directory, ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
            source = Path(directory)
            answer_key = source / "ground_truth.json"
            json_report = source / "report.json"
            csv_summary = source / "summary.csv"
            labels = {"nama": "CONTOH SATU", "nik": "0000000000000001", "rt": "001",
                      "alamat": "JL CONTOH", "agama": None, "rw": "000", "berlakuHingga": "SEUMUR HIDUP",
                      "tanggalTerbit": "2020-02-01"}
            answer_key.write_text(json.dumps({"ktp (1).png": labels, "ktp (2).jpg": labels}), encoding="utf-8")
            (source / "ktp (1).png").write_bytes(b"SYNTHETIC-PNG")
            (source / "ktp (2).jpg").write_bytes(b"SYNTHETIC-JPEG")
            thread = Thread(target=server.serve_forever)
            thread.start()
            try:
                arguments = [
                    str(script), "--base-url", f"http://127.0.0.1:{server.server_port}",
                    "--ground-truth", str(answer_key),
                    "--report", str(json_report), "--csv", str(csv_summary),
                ]
                with patch("sys.argv", arguments), patch("sys.stdout", new_callable=StringIO) as printed, \
                        patch("sys.stderr", new_callable=StringIO) as progress, \
                        patch.object(benchmark_ktp, "sleep") as wait:
                    self.assertEqual(benchmark_ktp.main(), 1)
                    self.assertEqual(wait.call_args_list, [call(12)] * 9)
                report = json.loads(json_report.read_text(encoding="utf-8"))
                with csv_summary.open(encoding="utf-8", newline="") as output:
                    rows = list(csv.DictReader(output))
            finally:
                server.shutdown()
                thread.join()

        progress_lines = progress.getvalue().splitlines()
        self.assertEqual([line.split()[0] for line in progress_lines if line.startswith("[")],
                         [f"[{number}/10]" for number in range(1, 11)])
        self.assertEqual(progress_lines[:2], ["[1/10] v3.1-document | ktp (1).png | Uploading", "  HTTP 200"])
        self.assertEqual(progress_lines[-2:], [
            "[10/10] v4.0-id-document | ktp (2).jpg | Uploading in 12s",
            "  AZURE_THROTTLED",
        ])

        self.assertEqual([method for _, method, _ in calls],
                         [method for method in benchmark_ktp.METHODS for _ in range(2)])
        for path, _, body in calls[::2]:
            self.assertEqual(path, "/api/v1/ktp/extract")
            self.assertIn(b'name="file"', body)
            self.assertIn(b"SYNTHETIC-PNG", body)
        for _, _, body in calls[1::2]:
            self.assertIn(b"Content-Type: image/jpeg", body)
            self.assertIn(b"SYNTHETIC-JPEG", body)

        methods = report["methods"]
        document = methods["v3.1-document"]
        self.assertEqual((document["correct"], document["labeled"], document["unexpected"]), (6, 14, 2))
        card = document["cards"]["ktp (1).png"]
        self.assertEqual(card["fields"], {"nama": "correct", "nik": "correct", "rt": "wrong",
                                         "alamat": "wrong", "agama": "unexpected", "rw": "missing",
                                         "berlakuHingga": "correct", "tanggalTerbit": "wrong"})
        self.assertEqual(document["fields"]["tempatTerbit"]["labeled"], 0)
        self.assertEqual(methods["v3.1-id-document"]["missing"], 14)
        throttled = methods["v4.0-id-document"]["cards"]["ktp (2).jpg"]
        self.assertEqual(throttled["error"], "AZURE_THROTTLED")
        self.assertEqual(throttled["unobserved_absences"], 1)
        self.assertFalse(report["complete"])
        self.assertNotIn("CONTOH SATU", json.dumps(report))

        ranking = document["field_error_ranking"]
        self.assertEqual([row["field"] for row in ranking], ["alamat", "rt", "rw", "tanggalTerbit"])
        self.assertEqual(ranking[0], {
            "field": "alamat", "errors": 2, "wrong": 2, "missing": 0, "labeled": 2, "error_rate_pct": 100,
        })
        combined = report["field_error_ranking"]
        self.assertEqual([row["field"] for row in combined],
                         ["alamat", "rt", "rw", "tanggalTerbit", "berlakuHingga", "nama", "nik"])
        self.assertEqual(combined[0], {
            "field": "alamat", "errors": 10, "wrong": 6, "missing": 4, "labeled": 10, "error_rate_pct": 100,
        })
        self.assertEqual(combined[-1]["error_rate_pct"], 40)

        sections = printed.getvalue().split("Field errors across methods\n")
        self.assertIn("    alamat  2/2 errors (100.0%, 2 wrong, 0 missing)", sections[0])
        combined_lines = sections[1].splitlines()
        self.assertEqual([line.split()[0] for line in combined_lines[:-1]], [row["field"] for row in combined])
        self.assertIn("nik  4/10 errors (40.0%, 0 wrong, 4 missing)", combined_lines[-2])
        self.assertEqual(combined_lines[-1], "Benchmark incomplete due to request failures.")

        self.assertEqual([row["ktp_image"] for row in rows], ["ktp (1).png", "ktp (2).jpg"])
        for row in rows:
            self.assertEqual(row["labeled_fields"], "7")
            for method in benchmark_ktp.METHODS:
                score = methods[method]["cards"][row["ktp_image"]]
                self.assertEqual(row[f"{method}_correct_fields"], str(score["correct"]))
                self.assertEqual(row[f"{method}_accuracy_pct"], f"{100 * score['correct'] / 7:.1f}")

    def test_method_option_selects_one_method(self):
        with TemporaryDirectory() as directory:
            source = Path(directory)
            answer_key = source / "ground_truth.json"
            json_report = source / "report.json"
            (source / "ktp.png").write_bytes(b"SYNTHETIC-PNG")
            answer_key.write_text('{"ktp.png": {"nama": "CONTOH SATU"}}', encoding="utf-8")
            result = {field: None for field in benchmark_ktp.FIELDS}
            result["nama"] = "CONTOH SATU"
            arguments = [str(script), "--ground-truth", str(answer_key), "--method", "v3.1-document",
                         "--report", str(json_report)]
            with patch("sys.argv", arguments), patch("sys.stdout", new_callable=StringIO) as output, \
                    patch("sys.stderr", new_callable=StringIO), \
                    patch.object(benchmark_ktp, "extract", return_value=(result, 200, None)) as extract:
                self.assertEqual(benchmark_ktp.main(), 0)
                extract.assert_called_once()
                self.assertEqual(extract.call_args.args[1], "v3.1-document")
                self.assertIn("v3.1-document: 1/1", output.getvalue())
                self.assertEqual(output.getvalue().count("No field errors."), 1)
                report = json.loads(json_report.read_text(encoding="utf-8"))
                self.assertEqual(report["field_error_ranking"], [])
                self.assertEqual(report["methods"]["v3.1-document"]["field_error_ranking"], [])

    def test_ranks_by_count_then_rate_then_field_name(self):
        scores = {
            "provinsi": {"wrong": 0, "missing": 3, "labeled": 6},
            "rw": {"wrong": 3, "missing": 0, "labeled": 3},
            "rt": {"wrong": 2, "missing": 1, "labeled": 3},
            "nama": {"wrong": 4, "missing": 1, "labeled": 10},
        }

        ranking = benchmark_ktp.rank_field_errors(scores)

        self.assertEqual([row["field"] for row in ranking], ["nama", "rt", "rw", "provinsi"])
        self.assertEqual([row["error_rate_pct"] for row in ranking], [50, 100, 100, 50])

    @unittest.skipUnless(importlib.util.find_spec("matplotlib"), "Matplotlib is optional")
    def test_graph_option_writes_a_png_for_an_error_free_run(self):
        with TemporaryDirectory() as directory:
            source = Path(directory)
            answer_key = source / "ground_truth.json"
            graph = source / "graph.png"
            (source / "ktp.png").write_bytes(b"SYNTHETIC-PNG")
            answer_key.write_text('{"ktp.png": {"nama": "CONTOH SATU"}}', encoding="utf-8")
            result = {**dict.fromkeys(benchmark_ktp.FIELDS), "nama": "CONTOH SATU"}
            arguments = [str(script), "--ground-truth", str(answer_key), "--method", "v3.1-document",
                         "--graph", str(graph)]
            with patch("sys.argv", arguments), patch("sys.stdout", new_callable=StringIO), \
                    patch("sys.stderr", new_callable=StringIO), \
                    patch.object(benchmark_ktp, "extract", return_value=(result, 200, None)):
                self.assertEqual(benchmark_ktp.main(), 0)
            self.assertTrue(graph.read_bytes().startswith(b"\x89PNG\r\n\x1a\n"))

    def test_rejects_output_paths_that_collide_with_inputs_or_other_outputs(self):
        with TemporaryDirectory() as directory:
            source = Path(directory)
            answer_key = source / "ground_truth.json"
            image = source / "ktp.png"
            report = source / "report.json"
            answer_key.write_text('{"ktp.png": {"nama": "CONTOH SATU"}}', encoding="utf-8")
            image.write_bytes(b"SYNTHETIC-PNG")
            arguments = [str(script), "--ground-truth", str(answer_key), "--report", str(report)]

            for flag, output in (("--csv", answer_key), ("--csv", image), ("--csv", report),
                                 ("--graph", image), ("--graph", report)):
                with self.subTest(flag=flag, output=output), patch("sys.argv", [*arguments, flag, str(output)]), \
                        patch("sys.stderr", new_callable=StringIO), patch.object(benchmark_ktp, "benchmark") as run:
                    self.assertEqual(benchmark_ktp.main(), 2)
                    run.assert_not_called()


if __name__ == "__main__":
    unittest.main()

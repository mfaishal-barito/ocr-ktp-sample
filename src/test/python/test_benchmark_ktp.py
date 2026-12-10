from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Thread
import unittest
from unittest.mock import patch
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
            labels = {"nama": "CONTOH SATU", "nik": "0000000000000001", "rt": "001",
                      "alamat": "JL CONTOH", "agama": None, "rw": "000", "berlakuHingga": "SEUMUR HIDUP",
                      "tanggalTerbit": "2020-02-01"}
            answer_key.write_text(json.dumps({"ktp (1).png": labels, "ktp (2).jpg": labels}), encoding="utf-8")
            (source / "ktp (1).png").write_bytes(b"SYNTHETIC-PNG")
            (source / "ktp (2).jpg").write_bytes(b"SYNTHETIC-JPEG")
            thread = Thread(target=server.serve_forever)
            thread.start()
            try:
                with patch.object(benchmark_ktp, "sleep") as wait:
                    report = benchmark_ktp.benchmark(f"http://127.0.0.1:{server.server_port}",
                                                     benchmark_ktp.read_samples(answer_key), pause_seconds=12)
                    self.assertEqual(wait.call_count, 9)
            finally:
                server.shutdown()
                thread.join()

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


if __name__ == "__main__":
    unittest.main()

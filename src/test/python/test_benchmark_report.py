import unittest

from samples import benchmark_report


METHOD = "v3.1-document"


def report(*cards, complete=True):
    return {"complete": complete, "methods": {METHOD: {"cards": dict(cards)}}}


def card(fields, status=200, error=None):
    return {"fields": fields, "status": status, "error": error}


class BenchmarkReportTest(unittest.TestCase):
    def test_pairs_field_outcomes_and_retains_failed_requests(self):
        baseline = report(
            ("card.png", card({"nik": "missing", "alamat": "correct", "rt": "unexpected"})),
            ("unreadable.png", card({"nik": "missing"}, 422, "KTP_UNREADABLE")),
        )
        revised = report(
            ("unreadable.png", card({"nik": "missing"}, 503, "AZURE_THROTTLED")),
            ("card.png", card({"rt": "absent", "nik": "correct", "alamat": "missing"})),
            complete=False,
        )

        methods, cards, details = benchmark_report.make_tables("Holdout", baseline, revised)

        method = methods[0]
        self.assertEqual(method["baseline_unreadable_requests"], 1)
        self.assertEqual(method["revised_other_failed_requests"], 1)
        self.assertFalse(method["revised_complete"])
        self.assertEqual(method["revised_labeled_fields"], 3)
        self.assertAlmostEqual(method["revised_accuracy_pct"], 100 / 3)
        self.assertEqual((method["fields_gained"], method["fields_lost"], method["accuracy_delta_pp"]), (1, 1, 0))
        self.assertEqual(cards[1]["revised_error_code"], "AZURE_THROTTLED")

        absent = details[2]
        self.assertEqual((absent["baseline_outcome"], absent["revised_outcome"]), ("unexpected", "absent"))
        self.assertEqual(absent["expected_presence"], "absent")
        self.assertIsNone(absent["correct_delta"])
        changes = dict(zip(benchmark_report.FIELDS, benchmark_report.field_changes(methods, details)))
        self.assertEqual(changes["rt"], [(None, 0)])
        self.assertEqual(changes["nik"], [(50, 2)])
        self.assertEqual(changes["alamat"], [(-100, 1)])

    def test_rejects_mismatched_pair_keys_and_expected_presence(self):
        baseline = report(("card.png", card({"nik": "correct"})))
        different_method = {"complete": True, "methods": {"v3.1-layout": baseline["methods"][METHOD]}}
        for revised, message in (
            (different_method, "different methods"),
            (report(("other.png", card({"nik": "correct"}))), "different images"),
            (report(("card.png", card({"nama": "correct"}))), "different fields"),
            (report(("card.png", card({"nik": "absent"}))), "Expected presence differs"),
        ):
            with self.subTest(message=message), self.assertRaisesRegex(ValueError, message):
                benchmark_report.make_tables("Holdout", baseline, revised)

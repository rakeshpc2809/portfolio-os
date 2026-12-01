import os
import tempfile
import unittest
from pathlib import Path

from parsers.broker_csv_parser import BrokerCsvParser


class TestBrokerCsvParser(unittest.TestCase):
    def test_missing_units_raises_value_error(self):
        content = "date,symbol,type,qty,price\n2024-01-15,INF109KC12U0,BUY,,100.0\n"
        with tempfile.NamedTemporaryFile("w+", suffix=".csv", delete=False) as tf:
            tf.write(content)
            tf_path = tf.name

        try:
            parser = BrokerCsvParser(tf_path)
            with self.assertRaises(ValueError) as ctx:
                parser.parse()
            self.assertIn("Missing or unparseable unit quantity", str(ctx.exception))
        finally:
            if os.path.exists(tf_path):
                os.remove(tf_path)

    def test_missing_price_raises_value_error(self):
        content = "date,symbol,type,qty,price\n2024-01-15,INF109KC12U0,BUY,10.0,\n"
        with tempfile.NamedTemporaryFile("w+", suffix=".csv", delete=False) as tf:
            tf.write(content)
            tf_path = tf.name

        try:
            parser = BrokerCsvParser(tf_path)
            with self.assertRaises(ValueError) as ctx:
                parser.parse()
            self.assertIn("Missing or unparseable price/NAV", str(ctx.exception))
        finally:
            if os.path.exists(tf_path):
                os.remove(tf_path)

    def test_missing_date_raises_value_error(self):
        content = "date,symbol,type,qty,price\n,INF109KC12U0,BUY,10.0,100.0\n"
        with tempfile.NamedTemporaryFile("w+", suffix=".csv", delete=False) as tf:
            tf.write(content)
            tf_path = tf.name

        try:
            parser = BrokerCsvParser(tf_path)
            with self.assertRaises(ValueError) as ctx:
                parser.parse()
            self.assertIn("Missing or unparseable transaction date", str(ctx.exception))
        finally:
            if os.path.exists(tf_path):
                os.remove(tf_path)


class TestCasPdfParser(unittest.TestCase):
    def test_cas_parser_non_date_txn_raises_value_error(self):
        from unittest.mock import patch

        from parsers.cas_parser import CasPdfParser

        class MockTxn:
            def __init__(self):
                self.type = "PURCHASE"
                self.date = "INVALID_DATE_STRING"  # Not a date object
                self.units = 10.0
                self.nav = 100.0
                self.amount = 1000.0

        class MockScheme:
            def __init__(self):
                self.isin = "INF109KC12U0"
                self.scheme = "ICICI Prudential Nifty LargeMidcap 250 Index Fund"
                self.close = 10.0
                self.transactions = [MockTxn()]

        class MockFolio:
            def __init__(self):
                self.folio = "123456/78"
                self.schemes = [MockScheme()]

        class MockCasData:
            def __init__(self):
                self.folios = [MockFolio()]

        with patch("casparser.read_cas_pdf", return_value=MockCasData()):
            with self.assertRaises(ValueError) as ctx:
                CasPdfParser("dummy.pdf").parse_events()
        self.assertIn("Unparseable transaction date encountered in scheme", str(ctx.exception))

    def test_cas_parser_fallback_numeric_extraction_right_to_left(self):
        from decimal import Decimal
        from unittest.mock import MagicMock, patch

        from parsers.cas_parser import CasPdfParser

        sample_text = "\n".join(
            [
                "Folio No: 1234567/89",
                "ICICI Prudential Nifty LargeMidcap 250 Index Fund - ISIN: INF109KC12U0",
                "10-Jan-2026 Systematic Investment Nifty 250 Index 10,000.00 656.168 15.24 1,312.336",
                "Closing Unit Balance: 1,312.336",
            ]
        )

        mock_page = MagicMock()
        mock_page.extract_text.return_value = sample_text
        mock_pdf = MagicMock()
        mock_pdf.pages = [mock_page]
        mock_pdf.__enter__.return_value = mock_pdf
        mock_pdf.__exit__.return_value = False

        with (
            patch("casparser.read_cas_pdf", side_effect=RuntimeError("casparser unavailable")),
            patch("pdfplumber.open", return_value=mock_pdf),
        ):
            events = CasPdfParser("dummy.pdf").parse_events()

        self.assertEqual(len(events), 1)
        ev = events[0]
        self.assertEqual(
            ev.gross_amount,
            Decimal("10000.00"),
            "Must extract 10,000.00, ignoring '250' in scheme title",
        )
        self.assertEqual(ev.units, Decimal("656.168"))
        self.assertEqual(ev.price_per_unit, Decimal("15.24"))
        self.assertEqual(ev.declared_closing_units, Decimal("1312.336"))

    def test_cas_parser_fallback_invalid_date_raises_value_error(self):
        from unittest.mock import MagicMock, patch

        from parsers.cas_parser import CasPdfParser

        sample_text = "\n".join(
            [
                "Folio No: 1234567/89",
                "ICICI Prudential Nifty LargeMidcap 250 Index Fund - ISIN: INF109KC12U0",
                "99-XYZ-2024 Purchase - 1000.00 (10.000) 100.00",
            ]
        )

        mock_page = MagicMock()
        mock_page.extract_text.return_value = sample_text
        mock_pdf = MagicMock()
        mock_pdf.pages = [mock_page]
        mock_pdf.__enter__.return_value = mock_pdf
        mock_pdf.__exit__.return_value = False

        with (
            patch("casparser.read_cas_pdf", side_effect=RuntimeError("casparser unavailable")),
            patch("pdfplumber.open", return_value=mock_pdf),
        ):
            with self.assertRaises(ValueError) as ctx:
                CasPdfParser("dummy.pdf").parse_events()
        self.assertIn(
            "CRITICAL: Failed to parse date string '99-XYZ-2024' in CAS fallback parser",
            str(ctx.exception),
        )


class TestParseCliSanitization(unittest.TestCase):
    def test_unsupported_format_does_not_leak_tmp_path(self):
        import subprocess
        import sys
        with tempfile.NamedTemporaryFile(suffix=".xyz") as tf:
            cli = Path(__file__).resolve().parent.parent / "parse_cas.py"
            res = subprocess.run(
                [sys.executable, str(cli), "--file", tf.name],
                capture_output=True,
                text=True,
            )
            self.assertEqual(res.returncode, 1)
            self.assertIn("Unsupported file format", res.stderr)
            self.assertNotIn("/tmp/", res.stderr)

    def test_nonexistent_file_returns_error(self):
        import subprocess
        import sys
        cli = Path(__file__).resolve().parent.parent / "parse_cas.py"
        res = subprocess.run(
            [sys.executable, str(cli), "--file", "nonexistent.pdf"],
            capture_output=True,
            text=True,
        )
        self.assertEqual(res.returncode, 1)
        self.assertIn("does not exist", res.stderr)


if __name__ == "__main__":
    unittest.main()

"""Cross-check H2's lifetime aggregates against the dated rows used by the scorer."""

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))

from bank_context_features import empty_prior_summary, normalize_transaction, validate_prior_summary


def transfer(day, amount=30_000, bank="B"):
    return normalize_transaction({
        "출금계좌일련번호": "sender", "입금계좌일련번호": "recipient",
        "출금금융회사일련번호": "A", "입금금융회사일련번호": bank,
        "거래금액": amount, "거래시간대": 9, "자금구분": "0", "매체구분": "2", "거래일자": day,
    })


class BankPriorSummaryTests(unittest.TestCase):
    current = transfer("20240401")
    yesterday = transfer("20240331")
    earlier = transfer("20240330", 20_000)
    # Independent fixtures: no production feature functions calculate the expected aggregates.
    one = {
        "senderCount": 1, "senderAmountSum": 30_000, "senderAmountMax": 30_000,
        "distinctRecipients": 1, "recipientCount": 1, "recipientBankCount": 1,
        "sameChannelCount": 1, "sameFundCount": 1, "firstDate": "20240331",
        "lastDate": "20240331", "lastRecipientDate": "20240331",
    }
    two = {
        **one, "senderCount": 2, "senderAmountSum": 50_000, "recipientCount": 2,
        "recipientBankCount": 2, "sameChannelCount": 2, "sameFundCount": 2, "firstDate": "20240330",
    }

    def validate(self, summary, rows):
        return validate_prior_summary(self.current, summary, rows, scoped_institutions=True)

    def test_no_history_is_valid_only_when_no_recent_row_is_expected(self):
        self.assertEqual(empty_prior_summary(), self.validate(empty_prior_summary(), []))
        with self.assertRaises(ValueError):
            self.validate(self.one, [])

    def test_day_90_needs_detail_but_day_91_does_not(self):
        for day, required in (("20240102", True), ("20240101", False)):
            summary = dict(self.one, firstDate=day, lastDate=day, lastRecipientDate=day)
            with self.subTest(day=day):
                if required:
                    self.assertEqual(summary, self.validate(summary, [transfer(day)]))
                    with self.assertRaises(ValueError):
                        self.validate(summary, [])
                else:
                    self.assertEqual(summary, self.validate(summary, []))

    def test_older_rows_cannot_explain_a_gap_if_the_first_transfer_is_recent(self):
        with self.assertRaises(ValueError):
            self.validate(self.two, [self.yesterday])

    def test_complete_history_reconciles_extrema_and_dates_regardless_of_row_order(self):
        rows = [self.yesterday, self.earlier]
        self.assertEqual(self.two, self.validate(self.two, rows))
        for field, value in (("senderAmountMax", 31_000), ("firstDate", "20240101"),
                             ("lastRecipientDate", "20240330")):
            with self.subTest(field=field), self.assertRaises(ValueError):
                self.validate({**self.two, field: value}, rows)

    def test_older_history_cannot_move_the_latest_sender_date(self):
        mixed = dict(self.two, firstDate="20240101")
        self.assertEqual(mixed, self.validate(mixed, [self.yesterday]))
        with self.assertRaises(ValueError):
            self.validate(mixed, [self.earlier])

    def test_last_recipient_date_uses_the_bank_and_the_account(self):
        mixed = dict(self.two, firstDate="20240101", lastRecipientDate="20240101",
                     recipientCount=1, recipientBankCount=1, distinctRecipients=2)
        rows = [transfer("20240331", bank="C")]
        self.assertEqual(mixed, self.validate(mixed, rows))
        with self.assertRaises(ValueError):
            self.validate(dict(mixed, lastRecipientDate="20240331"), rows)

    def test_totals_cannot_require_more_older_rows_than_exist(self):
        mixed = dict(self.two, firstDate="20240101", lastRecipientDate="20240101",
                     recipientCount=1, recipientBankCount=1, distinctRecipients=2)
        rows = [transfer("20240331", bank="C")]
        for field, value in (("recipientBankCount", 2), ("senderAmountSum", 61_000),
                             ("senderAmountMax", 40_000)):
            with self.subTest(field=field), self.assertRaises(ValueError):
                self.validate({**mixed, field: value}, rows)

    def test_decimal_ledger_total_and_binary_sum_may_differ_by_one_float_step(self):
        rows = [transfer("20240330", 10_000_000_000.01), transfer("20240331", 10_000_000_000.04)]
        summary = dict(self.two, senderAmountMax=10_000_000_000.04, senderAmountSum=20_000_000_000.05)
        self.assertEqual(summary, self.validate(summary, rows))
        with self.assertRaises(ValueError):
            self.validate(dict(summary, senderAmountSum=20_000_000_000.04), rows)


if __name__ == "__main__":
    unittest.main()

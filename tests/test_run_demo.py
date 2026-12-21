import io
import os
import sys
import unittest
from contextlib import redirect_stderr
from pathlib import Path
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))

import run_demo


class RunDemoTests(unittest.TestCase):
    def setUp(self):
        self.release = self.enterContext(patch.object(run_demo.subprocess, "run"))
        self.spawn = self.enterContext(patch.object(run_demo.subprocess, "Popen"))
        self.spawn.return_value.wait.return_value = 0
        self.spawn.return_value.poll.return_value = None
        self.ready = self.enterContext(patch.object(run_demo, "wait_for_model"))
        self.socket = self.enterContext(patch.object(run_demo.socket, "socket"))
        self.bind = self.socket.return_value.__enter__.return_value.bind
        self.enterContext(patch.object(run_demo, "card_manifest_sha", return_value="reference-sha"))
        self.enterContext(patch.object(run_demo, "PYTHON", Path(sys.executable)))
        self.enterContext(patch("builtins.print"))
        self.verify = self.enterContext(patch.object(run_demo, "verify_assets", return_value={"bank": "v1"}))

    def launch(self, *options):
        with patch.object(sys, "argv", ["run_demo.py", "--skip-install", "--offline", *options]):
            return run_demo.main()

    def assert_rejected(self, *options):
        stderr = io.StringIO()
        with redirect_stderr(stderr), self.assertRaises(SystemExit) as error:
            self.launch(*options)
        self.assertEqual(2, error.exception.code)
        self.verify.assert_not_called()
        self.release.assert_not_called()
        self.spawn.assert_not_called()
        return stderr.getvalue()

    def test_preview_and_card_are_rejected_before_resolving_the_manifest(self):
        for flags in (("--preview", "--card-seed-manifest", "missing.json"),
                      ("--card-seed-manifest", "missing.json", "--preview")):
            with self.subTest(flags=flags):
                message = self.assert_rejected(*flags)
                self.assertIn("--preview", message)
                self.assertIn("--card-seed-manifest", message)

    def test_invalid_and_overlapping_active_ports_fail_before_startup(self):
        for flags in (("--web-port", "0"), ("--model-port", "65536"),
                      ("--model-port", "8080"), ("--card-seed-manifest", __file__, "--card-model-port", "8001")):
            with self.subTest(flags=flags):
                self.assertIn("port", self.assert_rejected(*flags))

    def test_invalid_thresholds_stop_before_preparing_either_model(self):
        cases = ("", " ", "bad", "NaN", "Infinity", "-0.1", "1.2", "0.1_0",
                 "1.000000000000000001", "0.99999999999999999", "1e-999")
        with patch.object(os, "environ", {}):
            for domain in ("card", "bank"):
                flag = f"--{domain}-alert-threshold"
                for value in cases:
                    with self.subTest(domain=domain, value=value):
                        self.assertIn(flag, self.assert_rejected(f"{flag}={value}"))
        self.bind.assert_not_called()

    def test_invalid_inherited_threshold_is_rejected_without_echoing_the_value(self):
        for key in ("FRAUD_ALERT_CARD_THRESHOLD", "FRAUD_ALERT_BANKTHRESHOLD"):
            with self.subTest(key=key), patch.object(os, "environ", {key: "not-a-threshold"}):
                message = self.assert_rejected()
                self.assertIn(key, message)
                self.assertNotIn("not-a-threshold", message)
        self.bind.assert_not_called()

    def test_explicit_thresholds_win_over_inherited_aliases_and_preserve_boundaries(self):
        ambient = {"FRAUD_ALERT_BANK_THRESHOLD": "invalid", "FRAUD_ALERT_BANKTHRESHOLD": "0.9",
                   "FRAUD_ALERT_CARD_THRESHOLD": "0.5", "FRAUD_ALERT_CARDTHRESHOLD": "invalid"}
        for bank, card in (("0.4", "1"), ("0", "4e-1")):
            with self.subTest(bank=bank, card=card), patch.object(os, "environ", ambient.copy()):
                self.assertEqual(0, self.launch("--bank-alert-threshold", bank, "--card-alert-threshold", card))
                server = self.spawn.call_args.kwargs["env"]
                self.assertEqual(bank, server["FRAUD_ALERT_BANK_THRESHOLD"])
                self.assertEqual(card, server["FRAUD_ALERT_CARD_THRESHOLD"])
                self.assertNotIn("FRAUD_ALERT_BANKTHRESHOLD", server)
                self.assertNotIn("FRAUD_ALERT_CARDTHRESHOLD", server)
                self.assertEqual(ambient, os.environ)

    def test_inherited_thresholds_use_canonical_names_and_keep_empty_defaults(self):
        ambient = {"FRAUD_ALERT_BANKTHRESHOLD": " 0.4 ", "FRAUD_ALERT_CARD_THRESHOLD": "  "}
        with patch.object(os, "environ", ambient.copy()):
            self.assertEqual(0, self.launch())
            server = self.spawn.call_args.kwargs["env"]
            self.assertEqual("0.4", server.get("FRAUD_ALERT_BANK_THRESHOLD"))
            self.assertNotIn("FRAUD_ALERT_BANKTHRESHOLD", server)
            self.assertFalse(server.get("FRAUD_ALERT_CARD_THRESHOLD", "").strip())
            self.assertEqual(ambient, os.environ)

    def launch_with_inherited_preview(self, *options, inherited="true"):
        ambient = {
            "FRAUD_DASHBOARD_PREVIEW": inherited,
            "SPRING_DATASOURCE_URL": "jdbc:h2:mem:custom",
            "FRAUD_CARD_FIVECLASS_ENABLED": "true",
            "FRAUD_CARD_CALENDAR_ENABLED": "true",
            "FRAUD_CARD_CALENDAR_SEED_MANIFEST": "ambient.json",
            "FRAUD_CARDCALENDAR_SEEDMANIFEST": "ambient-alias.json",
            "FRAUD_CARDFIVECLASS_ENABLED": "true",
            "FRAUD_CARDCALENDAR_ENABLED": "true",
            "FRAUD_DASHBOARDPREVIEW": inherited,
            "FRAUD_BANK_V2_CANDIDATE_ENABLED": "true",
            "FRAUD_BANKV2CANDIDATEENABLED": "false",
            "FRAUD_MODELURL": "http://127.0.0.1:38001",
            "FRAUD_CARDFIVECLASS_MODELURL": "http://127.0.0.1:38002",
            "SPRING_DATASOURCE_HIKARI_JDBCURL": "jdbc:h2:mem:pool-compact",
            "SPRING_DATASOURCE_HIKARI_JDBC_URL": "jdbc:h2:mem:pool",
            "FRAUD_ALERT_BANK_THRESHOLD": "0.15",
        }
        with patch.object(os, "environ", ambient.copy()):
            self.assertEqual(0, self.launch(*options))
            self.assertEqual(ambient, dict(os.environ))
        self.verify.assert_called_once()
        self.release.assert_called_once()
        self.assertEqual(3 if "--card-seed-manifest" in options else 2, self.spawn.call_count)
        for child in [self.release.call_args, *self.spawn.call_args_list]:
            expected = "true" if "--preview" in options else "false"
            env = child.kwargs["env"]
            self.assertEqual(expected, env["FRAUD_DASHBOARD_PREVIEW"])
            self.assertEqual("false", env["FRAUD_CARD_CALENDAR_ENABLED"])
            self.assertEqual("0.15", env["FRAUD_ALERT_BANK_THRESHOLD"])
            self.assertNotIn("FRAUD_DASHBOARDPREVIEW", env)
            self.assertNotIn("FRAUD_CARDFIVECLASS_ENABLED", env)
            self.assertNotIn("FRAUD_CARDCALENDAR_ENABLED", env)
            self.assertNotIn("FRAUD_CARDCALENDAR_SEEDMANIFEST", env)
        self.assertEqual({"bank": "v1"}, self.ready.call_args_list[0].args[2])
        self.assertEqual("--offline", self.spawn.call_args.args[0][1])
        server = self.spawn.call_args.kwargs["env"]
        self.assertNotIn("FRAUD_BANKV2CANDIDATEENABLED", server)
        self.assertNotIn("FRAUD_MODELURL", server)
        if "--preview" in options or "--card-seed-manifest" in options:
            self.assertNotIn("SPRING_DATASOURCE_HIKARI_JDBCURL", server)
            self.assertNotIn("SPRING_DATASOURCE_HIKARI_JDBC_URL", server)
        return server

    def test_default_launch_disables_inherited_preview_without_replacing_custom_database(self):
        server = self.launch_with_inherited_preview()
        self.assertEqual("jdbc:h2:mem:custom", server["SPRING_DATASOURCE_URL"])
        self.assertEqual("jdbc:h2:mem:pool-compact", server["SPRING_DATASOURCE_HIKARI_JDBCURL"])
        self.assertEqual("jdbc:h2:mem:pool", server["SPRING_DATASOURCE_HIKARI_JDBC_URL"])
        self.assertEqual("false", server["FRAUD_BANK_V2_CANDIDATE_ENABLED"])
        self.assertEqual("false", server["FRAUD_CARD_FIVECLASS_ENABLED"])
        self.assertNotIn("FRAUD_CARD_CALENDAR_SEED_MANIFEST", server)

    def test_experimental_mode_does_not_enable_preview_or_replace_the_custom_ledger(self):
        server = self.launch_with_inherited_preview("--experimental-bank-v2", "--model-port", "18002")
        self.assertEqual("true", server["FRAUD_BANK_V2_CANDIDATE_ENABLED"])
        self.assertEqual("false", server["FRAUD_DASHBOARD_PREVIEW"])
        self.assertEqual("http://127.0.0.1:18002", server["FRAUD_MODEL_URL"])
        self.assertEqual("jdbc:h2:mem:custom", server["SPRING_DATASOURCE_URL"])

    def test_preview_uses_an_isolated_ledger_without_a_card_seed(self):
        server = self.launch_with_inherited_preview("--preview", inherited="false")
        self.assertEqual("jdbc:h2:file:./runtime/dashboard-preview;DB_CLOSE_ON_EXIT=FALSE", server["SPRING_DATASOURCE_URL"])
        self.assertEqual("true", server["FRAUD_BANK_V2_CANDIDATE_ENABLED"])
        self.assertEqual("false", server["FRAUD_CARD_CALENDAR_ENABLED"])
        self.assertEqual("false", server["FRAUD_CARD_FIVECLASS_ENABLED"])
        self.assertNotIn("FRAUD_CARD_CALENDAR_SEED_MANIFEST", server)

    def test_card_launch_uses_only_its_own_ledger_and_explicit_manifest(self):
        server = self.launch_with_inherited_preview("--card-seed-manifest", __file__)
        self.assertEqual("jdbc:h2:file:./runtime/dashboard-integrated;DB_CLOSE_ON_EXIT=FALSE", server["SPRING_DATASOURCE_URL"])
        self.assertEqual("true", server["FRAUD_CARD_FIVECLASS_ENABLED"])
        self.assertNotIn("FRAUD_CARDFIVECLASS_MODELURL", server)
        self.assertEqual("http://127.0.0.1:18081", server["FRAUD_CARD_FIVECLASS_MODEL_URL"])
        self.assertEqual(str(Path(__file__).resolve()), server["FRAUD_CARD_CALENDAR_SEED_MANIFEST"])
        self.assertEqual("reference-sha", self.ready.call_args.args[2])

    def test_existing_listener_blocks_startup_before_any_process_is_created(self):
        self.bind.side_effect = [None, OSError("busy")]
        with self.assertRaisesRegex(RuntimeError, "8001"):
            self.launch()
        self.verify.assert_not_called()
        self.release.assert_not_called()
        self.spawn.assert_not_called()

    def test_port_reused_during_asset_check_blocks_startup(self):
        self.bind.side_effect = [None, None, OSError("busy")]
        with self.assertRaisesRegex(RuntimeError, "8080"):
            self.launch()
        self.release.assert_called_once()
        self.spawn.assert_not_called()

    def test_card_failure_stops_only_the_started_models_without_launching_gradle(self):
        base, card = Mock(), Mock()
        base.poll.return_value = card.poll.return_value = None
        self.spawn.side_effect = [base, card]
        self.ready.side_effect = [None, RuntimeError("card model identity mismatch")]
        with self.assertRaisesRegex(RuntimeError, "identity mismatch"):
            self.launch("--card-seed-manifest", __file__)
        self.assertEqual(2, self.spawn.call_count)
        base.terminate.assert_called_once()
        card.terminate.assert_called_once()


class ModelReadinessTests(unittest.TestCase):
    def setUp(self):
        self.process = Mock()
        self.process.poll.return_value = None
        self.connection = self.enterContext(patch.object(run_demo, "HTTPConnection"))
        self.response = self.connection.return_value.getresponse.return_value
        self.response.status = 200

    def test_readiness_requires_the_exact_packaged_model_set(self):
        self.response.read.return_value = b'{"status":"ok","models":{"bank":"v1"}}'
        run_demo.wait_for_model(self.process, 8001, {"bank": "v1"})
        self.connection.assert_called_once_with("127.0.0.1", 8001, timeout=1)
        self.connection.return_value.request.assert_called_once_with("GET", "/health")
        self.connection.return_value.close.assert_called_once()
        for versions in ({"bank": "v2"}, {"bank": "v1", "bank_closed_window_xgb_preview": "xgb"}, {}):
            with self.subTest(versions=versions), self.assertRaisesRegex(RuntimeError, "identity mismatch"):
                run_demo.wait_for_model(self.process, 8001, versions)

    def test_card_readiness_requires_the_matching_manifest(self):
        self.response.read.return_value = b'{"phase":"ready","manifestSha256":"correct"}'
        run_demo.wait_for_model(self.process, 18081, "correct")
        with self.assertRaisesRegex(RuntimeError, "identity mismatch"):
            run_demo.wait_for_model(self.process, 18081, "stale")

    def test_ready_response_does_not_hide_a_child_exit(self):
        self.process.poll.side_effect = [None, 1]
        self.process.returncode = 1
        self.response.read.return_value = b'{"status":"ok","models":{"bank":"v1"}}'
        with self.assertRaisesRegex(RuntimeError, "exited with code 1"):
            run_demo.wait_for_model(self.process, 8001, {"bank": "v1"})


if __name__ == "__main__":
    unittest.main()

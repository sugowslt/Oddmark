"""27-51: label/date support and feature availability audit; no model execution."""
from __future__ import annotations

import argparse
import csv
import hashlib
import json
import sqlite3
import time
from collections import Counter, defaultdict
from datetime import datetime, timedelta
from pathlib import Path

import bank_context_features as v1
import bank_context_v2 as v2
import bank_window_features as window
import bank_context_v3_features as v3
import bank_window_history_features as v4

ROOT = Path(__file__).resolve().parents[1]
STATE = ROOT / "data/work-state"
DB = ROOT / "data/.bank-context-cache/stage.sqlite"
PLAN = ROOT / "reports/bank_observable_support_protocol.json"
REPORT = ROOT / "reports/bank_observable_support_audit.json"
LEDGER = ROOT / "data/.bank-observable-support-cache/daily-counts.json"
PARENT = STATE / "stage27-xgb-balanced-types-progress-20261012.json"
END = "20231231"
TYPES = ("1.0", "2.0", "3.0", "4.0", "5.0", "7.0")
LABEL_FIELDS = {"이상거래유형", "이상거래여부", "이상거래설명"}


def read(path):
    return json.loads(Path(path).read_text(encoding="utf-8-sig"))


def write(path, value):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_name(path.name + ".tmp")
    temporary.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    temporary.replace(path)


def digest(path):
    result = hashlib.sha256()
    with Path(path).open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            result.update(block)
    return result.hexdigest()


def rel(path):
    return Path(path).relative_to(ROOT).as_posix()


def stopped():
    flag = read(STATE / "stage27-stop-training.json")["stop"]
    if type(flag) is not bool:
        raise ValueError("STOP must be boolean")
    return flag


def check_date(value):
    if not isinstance(value, str) or len(value) != 8 or not value.isascii() or not value.isdigit():
        raise ValueError("Date must be an eight-digit source string")
    datetime.strptime(value, "%Y%m%d")
    if value > END:
        raise ValueError("2024 and later rows are outside this audit")
    return value


def quarter(date):
    check_date(date)
    return f"{date[:4]}Q{(int(date[4:6])-1)//3+1}"


def feature_inventory():
    groups = [
        ("current_transaction", v1.FEATURE_NAMES[:6], "current_event", "bank_context_features.py:feature_snapshot"),
        ("prior_sender_history", v1.FEATURE_NAMES[6:], "strictly_earlier_date", "bank_context_features.py:history_base/feature_snapshot"),
        ("prior_graph", v2.EXTRA_FEATURE_NAMES, "strictly_earlier_bucket", "bank_context_v2.py:GraphState.context/feature_snapshot"),
        ("closed_window", window.EXTRA_FEATURE_NAMES, "completed_current_bucket", "bank_window_features.py:window_vectors"),
        ("prior_distribution", v3.PRIOR_FEATURE_NAMES, "strictly_earlier_date", "bank_context_v3_features.py:PastContextState.snapshot"),
        ("closed_window_distribution", v3.WINDOW_FEATURE_NAMES, "completed_current_bucket", "bank_context_v3_features.py:window_vectors"),
        ("prior_windows_comparison", v4.FEATURE_NAMES, "completed_current_bucket_and_strictly_earlier_windows", "bank_window_history_features.py:WindowHistoryState.snapshot/add"),
    ]
    inventory = [{"index": index, "name": name, "group": group, "availability": timing, "implementation": implementation}
                 for index, (name, group, timing, implementation) in enumerate(
                     (name, group, timing, implementation) for group, names, timing, implementation in groups for name in names)]
    expected = read(ROOT / "reports/bank_window_history_training_protocol.json")["feature_names"]
    if [item["name"] for item in inventory] != expected or len(inventory) != 142 or len(set(expected)) != 142:
        raise ValueError("Current 142 inputs do not match the signed history schema")
    if LABEL_FIELDS & set(expected) or LABEL_FIELDS & v1.SOURCE_FIELDS:
        raise ValueError("A target field entered model observations")
    return inventory


def prepare():
    if PLAN.exists():
        guard(read(PLAN))
        return
    if stopped():
        raise RuntimeError("STOP before protocol freeze")
    parent, preflight = read(PARENT), read(STATE / "stage27-bank-observable-preflight-20261012.json")
    if (not parent["complete"] or parent["research_fits_total"] != 79 or parent["goal_met"]
            or preflight["parent_guard"] != {"signed_count": 1064, "mismatches": []}):
        raise ValueError("Parent or actual preflight differs")
    manifest = read(ROOT / "data/.bank-context-cache/manifest.json")
    sources = []
    for item in manifest:
        year = int(item["file"].split("_데이터_")[1][:4])
        if year >= 2024:
            continue
        path = ROOT / "data" / item["split"] / "전자금융공동망" / item["file"]
        if path.stat().st_size != item["bytes"] or digest(path) != item["sha256"]:
            raise ValueError("Existing source CSV fingerprint differs")
        with path.open(encoding="utf-8-sig", newline="") as stream:
            header = next(csv.reader(stream))
        if set(header) != v1.SOURCE_FIELDS | LABEL_FIELDS or len(header) != 12:
            raise ValueError("Raw source field set differs")
        sources.append({**item, "path": rel(path), "header": header})
    if len(sources) != 20:
        raise ValueError("Expected 20 existing pre2024 source partitions")
    files = [DB, PARENT, ROOT / "data/.bank-context-cache/manifest.json",
             ROOT / "data/.bank-context-cache/source_counts.json", ROOT / "data/source-guides/construction-guide.txt",
             ROOT / "reports/bank_training_protocol.json", ROOT / "reports/bank_hard_context_audit.json",
             ROOT / "reports/bank_window_history_training_protocol.json", ROOT / "reports/bank_context_v3_protocol.json",
             ROOT / "docs/bank-input-contract.md", ROOT / "scripts/train_bank_contextual.py",
             ROOT / "scripts/serve_model.py", Path(__file__), ROOT / "scripts/verify_bank_observable_support.py",
             ROOT / "tests/test_bank_observable_support.py", STATE / "stage27-bank-observable-preflight-20261012.json"]
    files += [ROOT / "scripts" / name for name in ("bank_context_features.py", "bank_context_v2.py", "bank_window_features.py",
                                                    "bank_context_v3_features.py", "bank_window_history_features.py")]
    files += [ROOT / "server/src/main/kotlin/com/sugowslt/oddmark" / name for name in
              ("BankContextualEventController.kt", "BankGraphEventController.kt", "BankClosedWindowController.kt")]
    files += [ROOT / item["path"] for item in sources]
    guide = (ROOT / "data/source-guides/construction-guide.txt").read_text(encoding="utf-8")
    if "동일 시간대 다건 거래" not in guide or "큰 금액 입금 직후 빠른 인출" not in guide:
        raise ValueError("Observed guide meanings differ")
    protocol = {"stage": "27-51_observable_support_protocol_frozen", "parent_progress_sha256": digest(PARENT),
                "initial_guard": preflight["parent_guard"], "files_sha256": {rel(path): digest(path) for path in files},
                "source_paths": sources, "source_fields": sorted(v1.SOURCE_FIELDS), "target_fields_excluded": sorted(LABEL_FIELDS),
                "source_field_roles": {
                    "출금계좌일련번호": "Outgoing account grouping, paired with outgoing institution; not a direct model value",
                    "입금계좌일련번호": "Recipient history, incoming graph and account-pair grouping with recipient institution; not a direct model value",
                    "출금금융회사일련번호": "Scopes outgoing account identity and same-institution boolean; not an institution ID predictor",
                    "입금금융회사일련번호": "Scopes recipient identity, institution-history counts and same-institution boolean; not an institution ID predictor",
                    "거래일자": "Strict past date/bucket boundary, weekday, recency and history intervals; no exact transaction timestamp",
                    "거래시간대": "One of0/3/6/9/12/15/18/21 three-hour intervals; current time, prior-hour behavior and complete-window grouping",
                    "거래금액": "Current log amount and history/window totals, moments, ratios, ranks and concentration",
                    "자금구분": "Nominal category and prior/window frequencies, entropy and surprisal; fit-only category vocabulary",
                    "매체구분": "Nominal category and prior/window frequencies, entropy and surprisal; fit-only category vocabulary"},
                "features": feature_inventory(), "feature_count": 142,
                "past_end": END, "types": list(TYPES), "folds": read(ROOT / "reports/bank_training_protocol.json")["selection_folds"],
                "chronological_support_rule": "A strict calendar-date cut needs >=1 earlier positive and >=1 later positive of EACH of the six types; earliest feasible cut, not a score-selected policy.",
                "queries": {"counts": "SELECT event_date,split,label,anomaly_type,COUNT(*) FROM events WHERE event_date<=? GROUP BY event_date,split,label,anomaly_type ORDER BY event_date,split,label,anomaly_type",
                            "positive_groups": "SELECT event_date,split,anomaly_type,sender_bank,sender,recipient_bank,recipient,hour FROM events WHERE event_date<=? AND label=1 ORDER BY event_date,rowid"},
                "raw_source_aggregation_only": True, "feature_reconstruction": False, "new_research_fits": 0,
                "research_fits_total": 79, "model_predictions": 0, "runtime_model_changed": False,
                "independent_verification": "Original20 pre2024 CSV files, separate counting and exhaustive date-cut enumeration; no SQL reconstruction of142 model inputs.",
                "limits": ["All source periods are previously inspected synthetic development data, not unseen validation.",
                           "Type4 guide describes multiple transactions in the same time band; exact simultaneous requests remain unobservable.",
                           "Type5 rapid order inside one bucket and physical cash withdrawal are not proven by transfer fields.",
                           "Type7 exact generation rule/amount or timing thresholds are not verified in the local guide."]}
    write(PLAN, protocol)
    print(json.dumps({"stage": protocol["stage"], "sources": len(sources), "source_signatures": len(protocol["files_sha256"])}))


def guard(plan):
    if stopped():
        raise RuntimeError("STOP before support audit")
    if plan["past_end"] != END or plan["types"] != list(TYPES) or plan["new_research_fits"] != 0:
        raise ValueError("Frozen scope changed")
    for name, signature in plan["files_sha256"].items():
        if digest(ROOT / name) != signature:
            raise ValueError(f"Frozen source changed: {name}")
    if feature_inventory() != plan["features"]:
        raise ValueError("Frozen feature availability changed")


def population(daily, start="00000000", end=END):
    rows, counts = 0, Counter({kind: 0 for kind in TYPES})
    for date, split, label, kind, count in daily:
        if start <= date <= end:
            rows += count
            if label == 1:
                counts[kind] += count
    return {"rows": rows, "positives": sum(counts.values()), "positive_types": dict(sorted(counts.items()))}


def support(positives):
    result = {}
    for kind in TYPES:
        entries = [row for row in positives if row[2] == kind]
        days, hours = Counter(row[0] for row in entries), Counter(str(row[7]) for row in entries)
        result[kind] = {"rows": len(entries), "first_date": min(days) if days else None, "last_date": max(days) if days else None,
                        "distinct_dates": len(days), "distinct_sender_accounts": len({row[3:5] for row in entries}),
                        "distinct_recipient_accounts": len({row[5:7] for row in entries}),
                        "distinct_account_pairs": len({row[3:7] for row in entries}),
                        "distinct_date_buckets": len({(row[0], row[7]) for row in entries}),
                        "daily_positive_counts": dict(sorted(days.items())), "hour_counts": dict(sorted(hours.items()))}
    return result


def chronological_support(positives):
    stats = support(positives)
    if any(not item["rows"] for item in stats.values()):
        return {"feasible": False, "reason": "A requested type is absent from all observed past data", "earliest_cut": None}
    earliest = (datetime.strptime(max(item["first_date"] for item in stats.values()), "%Y%m%d") + timedelta(days=1)).strftime("%Y%m%d")
    latest = min(item["last_date"] for item in stats.values())
    if earliest > latest:
        return {"feasible": False, "reason": "No strict date cut has all six types on both sides",
                "earliest_cut": None, "required_earliest_start": earliest, "allowed_latest_start": latest}
    groups = {}
    for kind in TYPES:
        before = [row for row in positives if row[2] == kind and row[0] < earliest]
        after = [row for row in positives if row[2] == kind and row[0] >= earliest]
        b, a = {row[3:5] for row in before}, {row[3:5] for row in after}
        groups[kind] = {"fit_positives": len(before), "development_positives": len(after),
                        "fit_sender_accounts": len(b), "development_sender_accounts": len(a),
                        "shared_sender_accounts": len(b & a), "development_new_sender_accounts": len(a-b)}
    return {"feasible": True, "earliest_cut": earliest, "latest_cut": latest, "type_support_at_earliest_cut": groups,
            "not_a_new_validation_set": True, "not_a_performance_estimate": True}


def run():
    started = time.monotonic()
    plan = read(PLAN)
    guard(plan)
    if REPORT.exists():
        old = read(REPORT)
        if old["plan_sha256"] != digest(PLAN) or digest(LEDGER) != old["daily_ledger_sha256"]:
            raise ValueError("Preserve existing audit: signature changed")
        print(json.dumps({"stage": "completed_support_audit_not_repeated"}))
        return
    connection = sqlite3.connect(f"file:{DB.as_posix()}?mode=ro", uri=True)
    connection.execute("PRAGMA query_only=ON")
    try:
        columns = [row[1] for row in connection.execute("PRAGMA table_info(events)")]
        if any(name in columns for name in ("timestamp", "request_id", "sequence", "exact_time")):
            raise ValueError("Source cache schema has extra observable fields; revisit frozen availability")
        daily = [list(row) for row in connection.execute(plan["queries"]["counts"], (END,))]
        if stopped():
            raise RuntimeError("STOP between count and positive group aggregation")
        positives = [tuple(row) for row in connection.execute(plan["queries"]["positive_groups"], (END,))]
    finally:
        connection.close()
    for date, split, label, kind, count in daily:
        check_date(date)
        if split not in ("training", "validation") or label not in (0, 1) or count <= 0 or (label == 1 and kind not in TYPES):
            raise ValueError("Unexpected source target or partition")
    if len(positives) != population(daily)["positives"]:
        raise ValueError("All positive grouping rows not retained")
    grouped = defaultdict(Counter)
    for date, split, label, kind, count in daily:
        grouped[f"{split}/{quarter(date)}"]["rows"] += count
        grouped[f"{split}/{quarter(date)}"]["positives"] += label * count
        if label == 1:
            grouped[f"{split}/{quarter(date)}"][kind] += count
    source_counts = read(ROOT / "data/.bank-context-cache/source_counts.json")
    for key, counts in grouped.items():
        if {name: counts[name] for name in ("rows", "positives")} != source_counts[key]:
            raise ValueError("Quarter/partition counts differ from existing source evidence")
    existing = read(ROOT / "reports/bank_hard_context_audit.json")
    folds = {}
    for fold in plan["folds"]:
        fit, dev = population(daily, end=fold["fit_end"]), population(daily, fold["development_start"], fold["development_end"])
        old = existing["folds"][fold["id"]]
        if fit["rows"] != old["fit_rows"] or dev["rows"] != old["development_rows"]:
            raise ValueError("Existing temporal populations differ")
        if {k: n for k, n in fit["positive_types"].items() if n} != old["fit_positive_types"]:
            raise ValueError("Existing fit type support differs")
        before = [row for row in positives if row[0] <= fold["fit_end"]]
        after = [row for row in positives if fold["development_start"] <= row[0] <= fold["development_end"]]
        sender_support = {}
        for kind in TYPES:
            b, a = {row[3:5] for row in before if row[2] == kind}, {row[3:5] for row in after if row[2] == kind}
            sender_support[kind] = {"fit_accounts": len(b), "development_accounts": len(a), "shared_accounts": len(b & a)}
        folds[fold["id"]] = {"fit": fit, "development": dev, "positive_sender_support": sender_support}
    write(LEDGER, daily)
    value = {"stage": "27-51_observable_support_audit_complete", "plan_sha256": digest(PLAN),
             "daily_ledger_path": rel(LEDGER), "daily_ledger_sha256": digest(LEDGER),
             "source_cache_sha256": digest(DB), "past_end": END, "population": population(daily),
             "quarters_by_partition": {key: dict(sorted(counts.items())) for key, counts in sorted(grouped.items())},
             "positive_type_support": support(positives), "chronological_support": chronological_support(positives), "folds": folds,
             "raw_columns": plan["source_paths"][0]["header"], "cached_columns": columns,
             "feature_availability_counts": dict(Counter(row["availability"] for row in plan["features"])),
             "feature_group_counts": dict(Counter(row["group"] for row in plan["features"])),
             "serving_schemas": {"immediate_v1": len(v1.FEATURE_NAMES), "immediate_prior_bucket_v2": len(v2.FEATURE_NAMES),
                                 "closed_window_v1": len(window.FEATURE_NAMES), "research_closed_window": 142},
             "guide_type4_meaning": "동일 시간대 다건 거래", "guide_type5_meaning": "큰 금액 입금 직후 빠른 인출",
             "type4_coarse_concentration_observable": True, "exact_simultaneity_observable": False,
             "within_bucket_order_observable": False, "physical_cash_withdrawal_verified": False,
             "inflow_aggregation_already_present": [name for name in [item["name"] for item in plan["features"]] if "Inflow" in name or "inflow" in name or "net_flow" in name],
             "new_input_candidate": {"kind": "strictly earlier most-recent incoming bucket timing and size, compared with completed current outflow",
                                     "not_implemented": True, "not_a_performance_claim": True, "exact_sequence_not_inferred": True},
             "new_research_fits": 0, "research_fits_total": 79, "feature_reconstructions": 0, "model_predictions": 0,
             "no_2024_rows_read": True, "raw_accounts_exported": False, "runtime_model_changed": False,
             "operational_release_ready": False, "seconds": round(time.monotonic()-started, 3), "limits": plan["limits"]}
    write(REPORT, value)
    print(json.dumps({"stage": value["stage"], "population": value["population"], "chronological_support": value["chronological_support"], "seconds": value["seconds"]}))


if __name__ == "__main__":
    args = argparse.ArgumentParser()
    args.add_argument("action", choices=("prepare", "run"))
    action = args.parse_args().action
    (prepare if action == "prepare" else run)()

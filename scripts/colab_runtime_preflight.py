"""Bounded, synthetic-only Colab tuning; never starts financial model training."""
from __future__ import annotations

import gc
import hashlib
import importlib.metadata
import json
import os
from pathlib import Path
import random
import shutil
import statistics
import time

import numpy as np
import torch
from tabm import TabM
from catboost import CatBoostClassifier


def digest(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def atomic_json(path, value):
    path = Path(path)
    temporary = path.with_suffix(path.suffix + ".tmp")
    temporary.write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding="utf-8")
    os.replace(temporary, path)


def seed_all(seed):
    random.seed(seed)
    np.random.seed(seed)
    torch.manual_seed(seed)
    torch.cuda.manual_seed_all(seed)


def capture_rng(generator):
    nr = np.random.get_state()
    return {"python": random.getstate(), "numpy": [nr[0], nr[1].tolist(), *nr[2:]],
            "torch": torch.get_rng_state(), "cuda": torch.cuda.get_rng_state_all(),
            "sampler": generator.get_state()}


def restore_rng(state, generator):
    random.setstate(state["python"])
    nr = state["numpy"]
    np.random.set_state((nr[0], np.asarray(nr[1], dtype=np.uint32), *nr[2:]))
    torch.set_rng_state(state["torch"].cpu())
    torch.cuda.set_rng_state_all([s.cpu() for s in state["cuda"]])
    generator.set_state(state["sampler"].cpu())


def save_checkpoint(path, model, optimizer, scaler, scheduler, generator, progress, contract):
    """Call after optimizer/scaler/scheduler steps, at a batch boundary."""
    path = Path(path)
    temporary = path.with_suffix(".tmp")
    torch.save({"model": model.state_dict(), "optimizer": optimizer.state_dict(),
                "scaler": scaler.state_dict(), "scheduler": scheduler.state_dict(),
                "rng": capture_rng(generator), "progress": progress,
                "contract": contract}, temporary)
    os.replace(temporary, path)
    atomic_json(path.with_suffix(".sha256.json"), {"file": path.name, "sha256": digest(path)})


def load_checkpoint(path, model, optimizer, scaler, scheduler, generator, contract):
    path = Path(path)
    manifest = json.loads(path.with_suffix(".sha256.json").read_text(encoding="utf-8"))
    if digest(path) != manifest["sha256"]:
        raise ValueError("Checkpoint checksum mismatch")
    saved = torch.load(path, map_location="cpu", weights_only=True)
    if saved["contract"] != contract:
        raise ValueError("Checkpoint input/config contract mismatch")
    model.load_state_dict(saved["model"])
    optimizer.load_state_dict(saved["optimizer"])
    scaler.load_state_dict(saved["scaler"])
    scheduler.load_state_dict(saved["scheduler"])
    restore_rng(saved["rng"], generator)
    return saved["progress"]


def publish_verified(source, destination):
    """Copy first, verify hash, publish manifest last; never move the source."""
    source, destination = Path(source), Path(destination)
    destination.mkdir(parents=True, exist_ok=True)
    sha = digest(source)
    target = destination / (source.stem + "-" + sha[:16] + source.suffix)
    if target.exists():
        if digest(target) != sha:
            raise ValueError("Existing checkpoint has unexpected content")
    else:
        temporary = target.with_suffix(target.suffix + ".partial")
        shutil.copyfile(source, temporary)
        if digest(temporary) != sha:
            raise ValueError("Checkpoint copy verification failed")
        os.replace(temporary, target)
    manifest = {"file": target.name, "sha256": sha, "bytes": target.stat().st_size}
    atomic_json(destination / "latest.json", manifest)
    return manifest


def train_step(model, optimizer, scaler, x, c, y, dtype):
    optimizer.zero_grad(set_to_none=True)
    with torch.autocast("cuda", dtype=dtype, enabled=dtype is not None):
        logits = model(x, c)
        targets = y[:, None].expand(-1, model.k).reshape(-1)
        loss = torch.nn.functional.cross_entropy(logits.float().reshape(-1, 2), targets)
    scaler.scale(loss).backward()
    scaler.unscale_(optimizer)
    torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0, error_if_nonfinite=True)
    scaler.step(optimizer)
    scaler.update()
    return loss.detach()


def benchmark():
    config = dict(n_num_features=128, cat_cardinalities=[8, 16], d_out=2,
                  k=32, n_blocks=3, d_block=256, dropout=0.1)
    modes = [("fp32", None), ("fp16", torch.float16)]
    if torch.cuda.is_bf16_supported(including_emulation=False):
        modes.append(("bf16", torch.bfloat16))
    results = []
    for label, dtype in modes:
        for batch_size in (512, 1024, 2048):
            seed_all(20261014)
            gc.collect()
            torch.cuda.empty_cache()
            model = optimizer = scaler = x = c = y = losses = None
            try:
                model = TabM.make(**config).cuda()
                optimizer = torch.optim.AdamW(model.parameters(), lr=0.002, weight_decay=0.0003)
                scaler = torch.amp.GradScaler("cuda", enabled=label == "fp16", init_scale=1024.0)
                x = torch.randn(batch_size, 128).pin_memory()
                c = torch.column_stack([torch.randint(8, (batch_size,)),
                                        torch.randint(16, (batch_size,))]).pin_memory()
                y = (x[:, 0] + x[:, 1] > 0).long().pin_memory()
                model.eval()
                with torch.inference_mode():
                    ref = model(x.cuda(), c.cuda()).float().softmax(-1).mean(1)
                    with torch.autocast("cuda", dtype=dtype, enabled=dtype is not None):
                        test = model(x.cuda(), c.cuda()).float().softmax(-1).mean(1)
                score_delta = float((ref - test).abs().max().cpu())
                del ref, test
                model.train()
                losses = []
                for _ in range(4):
                    losses.append(train_step(model, optimizer, scaler, x.cuda(non_blocking=True),
                                             c.cuda(non_blocking=True), y.cuda(non_blocking=True), dtype))
                torch.cuda.synchronize()
                torch.cuda.reset_peak_memory_stats()
                initial_scale = scaler.get_scale()
                rates = []
                for _ in range(3):
                    start = time.perf_counter()
                    for _ in range(8):
                        losses.append(train_step(model, optimizer, scaler, x.cuda(non_blocking=True),
                                                 c.cuda(non_blocking=True), y.cuda(non_blocking=True), dtype))
                    torch.cuda.synchronize()
                    rates.append(batch_size * 8 / (time.perf_counter() - start))
                finite = bool(torch.isfinite(torch.stack(losses)).all().cpu())
                reserved = torch.cuda.max_memory_reserved()
                stable = finite and scaler.get_scale() >= initial_scale and score_delta <= 0.002
                row = {"precision": label, "batch_size": batch_size, "passed": stable,
                       "rows_per_second": statistics.median(rates), "repeat_rates": rates,
                       "peak_allocated_mib": torch.cuda.max_memory_allocated() / 2**20,
                       "peak_reserved_mib": reserved / 2**20,
                       "initial_score_max_abs_delta": score_delta, "all_losses_finite": finite,
                       "scaler_start": initial_scale, "scaler_end": scaler.get_scale(),
                       "within_memory_budget": reserved < torch.cuda.get_device_properties(0).total_memory * 0.6}
            except torch.cuda.OutOfMemoryError as exc:
                row = {"precision": label, "batch_size": batch_size, "passed": False,
                       "reason": "cuda_oom", "message": str(exc)[:300]}
            finally:
                model = optimizer = scaler = x = c = y = losses = None
                gc.collect()
                torch.cuda.empty_cache()
            results.append(row)
            print(json.dumps(row), flush=True)
    eligible = [r for r in results if r["passed"] and r["within_memory_budget"]]
    if not eligible:
        raise RuntimeError("No stable GPU execution profile; do not start training")
    best = max(eligible, key=lambda r: r["rows_per_second"])
    # Prefer the smaller batch if within 5% of the highest measured throughput.
    near = [r for r in eligible if r["rows_per_second"] >= best["rows_per_second"] * 0.95]
    selected = min(near, key=lambda r: (r["batch_size"], -r["rows_per_second"]))
    return {"input": "seeded_random_not_financial_data", "model_config": config,
            "warmup_steps": 4, "timed_steps_per_repeat": 8, "repeats": 3,
            "includes_host_to_device_copy": True, "results": results, "selected": selected,
            "accuracy_validation": False, "real_data_retuning_required": True}


def resume_check(run_dir, precision):
    seed_all(42)
    dtype = {"fp32": None, "fp16": torch.float16, "bf16": torch.bfloat16}[precision]
    config = dict(n_num_features=6, cat_cardinalities=[4, 3], d_out=2,
                  k=4, n_blocks=2, d_block=32, dropout=0.1)
    contract = {"synthetic_only": True, "config": config, "precision": precision,
                "feature_schema": "toy-6num-2cat", "data_hash": "seed42-64rows"}
    x = torch.randn(64, 6, device="cuda")
    c = torch.column_stack([torch.randint(4, (64,), device="cuda"), torch.randint(3, (64,), device="cuda")])
    y = (x[:, 0] > 0).long()

    def fresh():
        model = TabM.make(**config).cuda()
        optimizer = torch.optim.AdamW(model.parameters(), lr=0.001)
        scaler = torch.amp.GradScaler("cuda", enabled=precision == "fp16", init_scale=1024.0)
        scheduler = torch.optim.lr_scheduler.StepLR(optimizer, step_size=2, gamma=0.9)
        generator = torch.Generator().manual_seed(42)
        return model, optimizer, scaler, scheduler, generator

    def step(objects):
        model, optimizer, scaler, scheduler, generator = objects
        idx = torch.randperm(64, generator=generator)[:32].cuda()
        model.train()
        loss = train_step(model, optimizer, scaler, x[idx], c[idx], y[idx], dtype)
        scheduler.step()
        return idx.cpu(), float(loss.cpu()), (random.random(), float(np.random.random()))

    objects = fresh()
    step(objects)
    path = run_dir / "resume-smoke.pt"
    save_checkpoint(path, *objects, {"epoch": 0, "next_batch": 1}, contract)
    expected = step(objects)
    restored = fresh()
    position = load_checkpoint(path, *restored, contract)
    actual = step(restored)
    torch.testing.assert_close(expected[0], actual[0], rtol=0, atol=0)
    assert expected[2] == actual[2] and position == {"epoch": 0, "next_batch": 1}
    max_error = max(float((a - b).abs().max().cpu()) for a, b in
                    zip(objects[0].parameters(), restored[0].parameters()))
    assert max_error <= 1e-6, max_error
    assert objects[2].state_dict() == restored[2].state_dict()
    assert objects[3].state_dict() == restored[3].state_dict()
    manifest = publish_verified(path, run_dir / "copy-check")
    return {"passed": True, "parameter_max_abs_error": max_error,
            "sample_order_equal": True, "python_numpy_rng_equal": True,
            "optimizer_scaler_scheduler_dropout_restored": True,
            "next_batch_restored": True, "verified_copy": manifest,
            "financial_training_resume_tested": False}


def catboost_gpu_check(run_dir):
    rng = np.random.default_rng(42)
    x = rng.normal(size=(512, 8)).astype("float32")
    y = (x[:, 0] > 0).astype(int)
    model = CatBoostClassifier(iterations=10, depth=4, task_type="GPU", devices="0",
                              gpu_ram_part=0.6, thread_count=min(2, os.cpu_count() or 1),
                              random_seed=42, verbose=False, allow_writing_files=False)
    model.fit(x, y)
    path = run_dir / "catboost-gpu-smoke.cbm"
    model.save_model(str(path))
    restored = CatBoostClassifier()
    restored.load_model(str(path))
    error = float(np.max(np.abs(model.predict_proba(x) - restored.predict_proba(x))))
    assert error <= 1e-12
    return {"passed": True, "task_type": "GPU", "tree_iterations": 10,
            "input_rows": 512, "reload_max_abs_error": error, "financial_model_fits": 0}


def main(run_dir):
    run_dir = Path(run_dir)
    run_dir.mkdir(parents=True, exist_ok=False)
    if not torch.cuda.is_available():
        raise RuntimeError("Free GPU unavailable. Stop; do not purchase resources or start CPU training.")
    torch.set_num_threads(min(2, os.cpu_count() or 1))
    torch.set_float32_matmul_precision("highest")
    torch.backends.cudnn.benchmark = False
    environment = {"packages": {n: importlib.metadata.version(n) for n in
                   ("torch", "tabm", "catboost", "rtdl-num-embeddings", "numpy", "scikit-learn")},
                   "gpu": torch.cuda.get_device_name(), "gpu_memory_gib": torch.cuda.get_device_properties(0).total_memory / 2**30,
                   "capability": list(torch.cuda.get_device_capability()), "cpu_count": os.cpu_count(),
                   "cpu_threads": torch.get_num_threads(), "local_disk_free_gib": shutil.disk_usage(run_dir).free / 2**30,
                   "torch_compile": False, "tf32": False}
    print(json.dumps(environment), flush=True)
    bench = benchmark()
    atomic_json(run_dir / "benchmark.json", bench)
    resume = resume_check(run_dir, bench["selected"]["precision"])
    print("Resume check:", json.dumps(resume), flush=True)
    tree = catboost_gpu_check(run_dir)
    profile = {"precision": bench["selected"]["precision"], "batch_size": bench["selected"]["batch_size"],
               "torch_compile": False, "cpu_threads": torch.get_num_threads(), "num_workers": 0,
               "pin_memory": True, "non_blocking_transfer": True, "evaluation_inference_mode": True,
               "local_data_root": "/content/oddmark/data", "checkpoint_interval_seconds": 300,
               "checkpoint_at_epoch_end": True, "checkpoint_before_exit": True,
               "drive_folder": "Oddmark/colab-runs", "requires_persistent_checkpoint_before_training": True,
               "catboost_task_type": "GPU", "catboost_gpu_ram_part": 0.6,
               "paid_services_allowed": False, "paid_fallback": False,
               "real_data_speed_and_accuracy_recheck_required": True}
    atomic_json(run_dir / "runtime-profile.json", profile)
    report = {"environment": environment, "benchmark": bench, "resume": resume, "catboost": tree,
              "profile": profile, "financial_model_fits": 0, "status": "runtime_tuned_synthetic_only"}
    atomic_json(run_dir / "colab-runtime-report.json", report)
    print("PROFILE:", json.dumps(profile), flush=True)
    print("RUNTIME_CHECKS_PASSED; financial_model_fits=0", flush=True)
    return report

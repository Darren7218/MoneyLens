#!/usr/bin/env python3
"""
Phase F Colab GPU Run (never H100; reuses cached Qwen-14B synth from Phase E):
  F1: NotificationGate v5.1 (downweighted synth + balanced income/expense priors, <= 240 KB)
  F2: Foundry v8.1 (moderated v8 weights + 750 OOD cap + s1_drop_rate=0.35, MLCL < 980 KB + MLRR < 1.38 MB)
"""
import argparse
import gzip
import json
import random
import struct
import sys
import time
import traceback
from pathlib import Path

import numpy as np
import torch
import torch.nn.functional as F

sys.path.insert(0, "/content")
import run_phasee_a100 as pe

OUT_DIR = Path("/content/outputs_phasef")
STATUS_PATH = OUT_DIR / "phasef_run_status.json"
SUMMARY_REPORT_PATH = OUT_DIR / "phasef_run_report.json"

NG_SYNTH_PATH = Path("/content/outputs_phasee/phasee_ng_synth.jsonl.gz")
FOUNDRY_SYNTH_PATH = Path("/content/outputs_phasee/phasee_foundry_synth.jsonl.gz")


def update_status(stage: str, **extra):
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    payload = {"stage": stage, "ts": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}
    payload.update(extra)
    STATUS_PATH.write_text(json.dumps(payload, indent=2, ensure_ascii=False), encoding="utf-8")


def run_stage_f1_notif_gate_v5_1():
    import run_track34_notif_gate_v1 as t34
    import run_notif_gate_v2_a100 as ng2
    import run_phased_a100 as pd

    update_status("F1_NOTIF_GATE_V5_1_START")
    t0 = time.perf_counter()
    print("\n=== [F1] NotificationGate v5.1 (Balanced Income/Expense + Guarded Synth) ===", flush=True)

    V5_BUCKETS = 5632
    t34.NUM_BUCKETS = V5_BUCKETS

    blind_excl = ng2.load_blind_exclusion_set()
    seen = set(blind_excl)
    dev_pool = []

    for p, strict_surface in ((Path("/content/track3_dev.json"), False), (Path("/content/track5_adversarial_dev.json"), True)):
        if not p.exists():
            continue
        obj = pe.load_json(p)
        cases = obj.get("cases", []) if isinstance(obj, dict) else obj
        for c in cases:
            if strict_surface and c.get("surface") != "notif_gate":
                continue
            txt = c.get("text") or c.get("raw_text") or ""
            k = pe.norm_key(txt)
            if not txt or k in seen:
                continue
            cap = bool(c.get("expected_captured", c.get("captured", False)))
            raw_k = c.get("expected_kind") or c.get("kind")
            kind = "reject" if (not cap or not raw_k) else str(raw_k)
            if kind not in t34.LABEL_TO_ID:
                continue
            seen.add(k)
            dev_pool.append({
                "text": txt,
                "source": str(c.get("package", c.get("source", "my.com.tngdigital.ewallet"))),
                "source_label": str(c.get("source_label", "TNG eWallet")),
                "lang": str(c.get("lang", "en")),
                "subtype": str(c.get("subtype", "dev")),
                "expected_captured": cap,
                "expected_kind": kind,
                "expected_amount_minor": int(c.get("expected_amount_minor") or 0),
                "is_llm_paraphrase": bool(c.get("is_llm_paraphrase", False)),
                "is_synth": False,
            })

    ng_llm_raw = []
    if NG_SYNTH_PATH.exists():
        with gzip.open(NG_SYNTH_PATH, "rt", encoding="utf-8") as gz:
            for line in gz:
                r = json.loads(line)
                k = pe.norm_key(r["text"])
                if k in blind_excl or k in seen or r.get("expected_kind") not in t34.LABEL_TO_ID:
                    continue
                seen.add(k)
                r["is_synth"] = True
                ng_llm_raw.append(r)

    rng = random.Random(20261205)
    rng.shuffle(ng_llm_raw)
    # Cap synthetic transfer/reload rows so real bank income/expense priors remain strong
    tr_rel_counts = {"transfer": 0, "reload": 0}
    ng_llm = []
    for r in ng_llm_raw:
        kd = r["expected_kind"]
        if kd in tr_rel_counts:
            if tr_rel_counts[kd] >= 350:
                continue
            tr_rel_counts[kd] += 1
        ng_llm.append(r)

    n_llm_dev = min(400, max(160, int(0.12 * len(ng_llm))))
    llm_dev, llm_tr = ng_llm[:n_llm_dev], ng_llm[n_llm_dev:]

    subtypes = [
        ("trap_otp", 0.11),
        ("trap_fail_subtle", 0.19),
        ("trap_fail", 0.08),
        ("trap_bill_promo_pending", 0.12),
        ("real_expense_rail_verbless", 0.13),
        ("real_expense", 0.10),
        ("real_income", 0.09),
        ("real_refund_hard", 0.07),
        ("real_transfer", 0.06),
        ("real_reload_bank", 0.05),
    ]

    def sample_templates(target_n):
        rows = []
        tries = 0
        while len(rows) < target_n and tries < target_n * 8:
            tries += 1
            r = rng.random()
            cum, st = 0.0, subtypes[-1][0]
            for nm, wt in subtypes:
                cum += wt
                if r <= cum:
                    st = nm
                    break
            if st == "real_reload_bank":
                txt, pkg, src_label, lang, cap, kind, amt = pe.gen_v5_reload_bank_case(rng)
            else:
                txt, pkg, src_label, lang, cap, kind, amt = ng2.gen_v2_hard_template_case("train", st, rng)
            k = pe.norm_key(txt)
            if k in seen:
                continue
            seen.add(k)
            rows.append({
                "text": txt, "source": pkg, "source_label": src_label, "lang": lang, "subtype": st,
                "expected_captured": cap, "expected_kind": kind, "expected_amount_minor": amt,
                "is_llm_paraphrase": False, "is_synth": False,
            })
        return rows

    train_rows = llm_tr + sample_templates(max(36000, 42000 - len(llm_tr)))
    rng.shuffle(dev_pool)
    dev_pool_keep = dev_pool[:3600]
    dev_rows = dev_pool_keep + llm_dev + sample_templates(max(600, 4500 - len(dev_pool_keep) - len(llm_dev)))
    rng.shuffle(train_rows)
    rng.shuffle(dev_rows)
    assert {pe.norm_key(r["text"]) for r in train_rows}.isdisjoint(blind_excl)
    assert {pe.norm_key(r["text"]) for r in dev_rows}.isdisjoint(blind_excl)
    print(f"[NG5.1 Data] train={len(train_rows)} llm_tr={len(llm_tr)} (capped {tr_rel_counts}) dev={len(dev_rows)}", flush=True)

    z_bge_tr, z_bge_dv, acc_bge = pd.train_ng_teacher("BAAI/bge-m3", train_rows, dev_rows, prefix="")
    z_e5_tr, z_e5_dv, acc_e5 = pd.train_ng_teacher("intfloat/multilingual-e5-large", train_rows, dev_rows, prefix="query: ")
    assert max(acc_bge, acc_e5) >= 0.95, f"NG5.1 teachers failed sanity gate: bge={acc_bge:.4f}, e5={acc_e5:.4f}"

    z_bge_tr_c = z_bge_tr - z_bge_tr.mean(axis=1, keepdims=True)
    z_e5_tr_c = z_e5_tr - z_e5_tr.mean(axis=1, keepdims=True)
    z_bge_dv_c = z_bge_dv - z_bge_dv.mean(axis=1, keepdims=True)
    z_e5_dv_c = z_e5_dv - z_e5_dv.mean(axis=1, keepdims=True)
    w_bge, w_e5 = (0.55, 0.45) if (acc_bge >= 0.95 and acc_e5 >= 0.95) else ((1.0, 0.0) if acc_bge >= acc_e5 else (0.0, 1.0))
    teacher_z_tr = (w_bge * z_bge_tr_c + w_e5 * z_e5_tr_c).astype(np.float32)
    z_dv_fused = w_bge * z_bge_dv_c + w_e5 * z_e5_dv_c
    dv_y_arr = np.array([t34.LABEL_TO_ID[r["expected_kind"]] for r in dev_rows], dtype=np.int64)
    ens_dev_acc = float(np.mean(np.argmax(z_dv_fused, axis=1) == dv_y_arr))
    print(f"[NG5.1 Teachers] bge={acc_bge:.4f} e5={acc_e5:.4f} fused_dev={ens_dev_acc:.4f}", flush=True)

    tr_sp, tr_sf, tr_y = t34.precompute_features(train_rows)
    dv_sp, dv_sf, dv_y = t34.precompute_features(dev_rows)
    tr_probs_t = np.exp(teacher_z_tr - teacher_z_tr.max(axis=1, keepdims=True))
    tr_probs_t = tr_probs_t / tr_probs_t.sum(axis=1, keepdims=True)
    gold_p = tr_probs_t[np.arange(len(tr_y)), tr_y]
    is_synth_arr = np.array([bool(r.get("is_synth", False)) for r in train_rows], dtype=bool)
    base_diff_w = np.where((np.argmax(teacher_z_tr, axis=1) != tr_y) | (gold_p < 0.72), 1.35, 1.0).astype(np.float32)
    # Downweight LLM synth rows to 0.55 so real bank templates dominate priors
    sample_w = np.where(is_synth_arr, base_diff_w * 0.55, base_diff_w).astype(np.float32)

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    tr_sf_t = torch.from_numpy(tr_sf).to(device)
    tr_y_t = torch.from_numpy(tr_y).to(device)
    tr_tz_t = torch.from_numpy(teacher_z_tr).to(device)
    tr_sw_t = torch.from_numpy(sample_w).to(device)
    dv_sf_t = torch.from_numpy(dv_sf).to(device)
    # Order matches t34.LABELS: reject(0), expense(1), income(2), transfer(3), refund(4), reload(5)
    cw_list = [1.65, 1.08, 1.12, 1.05, 1.05, 1.05]
    cw = torch.tensor(cw_list, device=device)

    inc_id = t34.LABEL_TO_ID["income"]
    exp_id = t34.LABEL_TO_ID["expense"]
    rej_id = t34.LABEL_TO_ID["reject"]

    best_overall_sc, best_overall_sd = -9.0, None
    for seed in (20261205, 20261203, 1337):
        torch.manual_seed(seed)
        nr = np.random.default_rng(seed)
        net = ng2.QatNotifGateNet().to(device)
        opt = torch.optim.AdamW(net.parameters(), lr=3e-3, weight_decay=2e-4)
        epochs = 34
        sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, T_max=epochs, eta_min=1e-4)
        best_sc, best_sd = -9.0, None
        bs = 256
        for ep in range(1, epochs + 1):
            qat = ep > (epochs - 8)
            net.train()
            perm = nr.permutation(len(tr_sp))
            for s in range(0, len(tr_sp), bs):
                idx = perm[s : s + bs]
                bsp = [tr_sp[int(i)] for i in idx]
                opt.zero_grad(set_to_none=True)
                lg = net(bsp, tr_sf_t[idx], qat=qat)
                ce = (F.cross_entropy(lg, tr_y_t[idx], weight=cw, label_smoothing=0.02, reduction="none") * tr_sw_t[idx]).mean()
                kl = F.kl_div(F.log_softmax(lg / 2.0, dim=-1), F.softmax(tr_tz_t[idx] / 2.0, dim=-1), reduction="none").sum(dim=-1)
                kl = (kl * tr_sw_t[idx]).mean() * 4.0
                loss = 0.60 * ce + 0.40 * kl
                loss.backward()
                torch.nn.utils.clip_grad_norm_(net.parameters(), 2.0)
                opt.step()
            sched.step()
            net.eval()
            with torch.no_grad():
                dl = torch.cat([net(dv_sp[s : s + 512], dv_sf_t[s : s + 512], qat=qat).cpu() for s in range(0, len(dv_sp), 512)], dim=0)
                pr = dl.argmax(dim=1).numpy()
                trap_r = float(np.mean(pr[dv_y == rej_id] == rej_id))
                cap_r = float(np.mean(pr[dv_y != rej_id] != rej_id))
                kind_r = float(np.mean(pr[dv_y != rej_id] == dv_y[dv_y != rej_id]))
                inc_r = float(np.mean(pr[dv_y == inc_id] == inc_id))
                exp_r = float(np.mean(pr[dv_y == exp_id] == exp_id))
                sc = 0.45 * trap_r + 0.30 * cap_r + 0.25 * kind_r
                if inc_r < 0.96 or exp_r < 0.94:
                    sc -= 0.50
                if sc > best_sc:
                    best_sc = sc
                    best_sd = {k: v.detach().cpu().clone() for k, v in net.state_dict().items()}
        print(f"[NG5.1 QAT seed={seed}] best_dev_score={best_sc:.4f}", flush=True)
        if best_sc > best_overall_sc:
            best_overall_sc = best_sc
            best_overall_sd = best_sd

    sd = {k: v.numpy() for k, v in best_overall_sd.items()}
    model_q = {
        "emb": t34.quantize_row_int8(sd["emb"]),
        "w1": t34.quantize_row_int8(sd["w1.weight"]),
        "b1": sd["w1.bias"].astype(np.float32),
        "ln1_w": sd["ln1.weight"].astype(np.float32),
        "ln1_b": sd["ln1.bias"].astype(np.float32),
        "w2": t34.quantize_row_int8(sd["w2.weight"]),
        "b2": sd["w2.bias"].astype(np.float32),
    }

    raw_dev_logits = np.stack([t34.dequantize_forward_single(bw, sf, model_q, 1.0)[0] for bw, sf in zip(dv_sp, dv_sf)], axis=0)
    best_temp, best_nll = 1.0, 1e9
    for tc in np.linspace(0.6, 2.2, 33):
        sc_l = raw_dev_logits / tc
        sc_l -= sc_l.max(axis=1, keepdims=True)
        pr_l = np.exp(sc_l) / np.exp(sc_l).sum(axis=1, keepdims=True)
        nll = -float(np.mean(np.log(np.clip(pr_l[np.arange(len(dv_y)), dv_y], 1e-7, 1.0))))
        if nll < best_nll:
            best_nll, best_temp = nll, float(tc)

    sc_l = raw_dev_logits / best_temp
    sc_l -= sc_l.max(axis=1, keepdims=True)
    dev_probs = np.exp(sc_l) / np.exp(sc_l).sum(axis=1, keepdims=True)
    dev_pred = np.argmax(dev_probs, axis=1)

    rej_th, ov_cap_th, ov_rej_th = 0.50, 0.88, 0.90
    buf = bytearray(b"MLNG")
    buf += struct.pack(">iiiiii", 1, V5_BUCKETS, t34.EMB_DIM, t34.STRUCT_DIM, t34.HIDDEN_DIM, t34.NUM_CLASSES)
    buf += struct.pack(">ffff", float(best_temp), rej_th, ov_cap_th, ov_rej_th)

    def pack_qmat(sc_a, q_a):
        r, c = q_a.shape
        return struct.pack(">ii", r, c) + struct.pack(f">{r}f", *sc_a.tolist()) + q_a.astype(np.int8).tobytes()

    buf += pack_qmat(*model_q["emb"])
    buf += pack_qmat(*model_q["w1"])
    buf += struct.pack(f">{len(model_q['b1'])}f", *model_q["b1"].tolist())
    buf += struct.pack(f">{len(model_q['ln1_w'])}f", *model_q["ln1_w"].tolist())
    buf += struct.pack(f">{len(model_q['ln1_b'])}f", *model_q["ln1_b"].tolist())
    buf += pack_qmat(*model_q["w2"])
    buf += struct.pack(f">{len(model_q['b2'])}f", *model_q["b2"].tolist())

    bin_p = OUT_DIR / "moneylens_notif_gate_v5_1.bin.gz"
    with gzip.open(bin_p, "wb", compresslevel=9) as gz:
        gz.write(buf)
    gz_bytes = bin_p.stat().st_size
    assert gz_bytes <= 245_760, f"NG v5.1 too large: {gz_bytes}"

    parity_vecs = []
    for i in range(min(100, len(dev_rows))):
        lg, pr = t34.dequantize_forward_single(dv_sp[i], dv_sf[i], model_q, best_temp)
        parity_vecs.append({
            "id": f"ng51-dev-{i}", "text": dev_rows[i]["text"], "source": dev_rows[i]["source"],
            "expected_kind": dev_rows[i]["expected_kind"],
            "logits": [round(float(x), 6) for x in lg], "probs": [round(float(x), 6) for x in pr],
        })
    (OUT_DIR / "notif_gate_v5_1_parity_vectors.json").write_text(json.dumps(parity_vecs, ensure_ascii=False, indent=2), encoding="utf-8")

    rep = {
        "stage_seconds": round(time.perf_counter() - t0, 1),
        "teachers": {"bge_m3_dev_acc": round(acc_bge, 4), "e5_large_dev_acc": round(acc_e5, 4), "ensemble_dev_acc": round(ens_dev_acc, 4), "weights": [w_bge, w_e5]},
        "train_count": len(train_rows),
        "dev_count": len(dev_rows),
        "num_buckets": V5_BUCKETS,
        "gz_bytes": gz_bytes,
        "temperature": round(best_temp, 4),
        "dev_metrics_int8": {
            "accuracy": round(float(np.mean(dev_pred == dv_y)), 4),
            "trapRejection": round(float(np.mean(dev_pred[dv_y == rej_id] == rej_id)), 4),
            "realCaptureRecall": round(float(np.mean(dev_pred[dv_y != rej_id] != rej_id)), 4),
            "realKindExact": round(float(np.mean(dev_pred[dv_y != rej_id] == dv_y[dv_y != rej_id])), 4),
            "incomeAcc": round(float(np.mean(dev_pred[dv_y == inc_id] == inc_id)), 4),
            "expenseAcc": round(float(np.mean(dev_pred[dv_y == exp_id] == exp_id)), 4),
        },
        "blind_exclusion_verified": True,
    }
    (OUT_DIR / "notif_gate_v5_1_report.json").write_text(json.dumps(rep, indent=2, ensure_ascii=False), encoding="utf-8")
    pe.clear_cuda()
    print(f"[F1 DONE] gz={gz_bytes:,} B | dev={json.dumps(rep['dev_metrics_int8'])}", flush=True)
    return rep


def run_stage_f2_foundry_v8_1():
    import run_foundry_v4 as f4
    import run_foundry_v5 as f5
    import run_foundry_v6_a100 as f6

    update_status("F2_FOUNDRY_V8_1_START")
    t_all = time.perf_counter()
    print("\n=== [F2] Foundry v8.1 (Balanced v6 View Weights + 750 OOD Cap + s1_drop_rate=0.35) ===", flush=True)

    f6.OUT_DIR = OUT_DIR
    f6.STATUS_PATH = OUT_DIR / "foundry_v8_1_status.json"
    f6.V5_DATASET_GZ = Path("/content/dataset_malaysian_v5.jsonl.gz")
    f6.HOLDOUT_V3_PATH = Path("/content/holdout_v3.json")
    f6.HOLDOUT_V4_PATH = Path("/content/holdout_v4.json")
    f6.V5_HARD_TEST_PATH = Path("/content/v5_hard_test.json")
    f6.OOD_MISC_TEST_PATH = Path("/content/ood_misc_test.json")
    f6.TEACHER_CACHE_PATH = OUT_DIR / "teacher_logits_v8_1.npz"
    f6.S1_HOLD_BIN_GZ = OUT_DIR / "moneylens_classifier_v8_1_holdout.bin.gz"
    f6.S1_PROD_BIN_GZ = OUT_DIR / "moneylens_classifier_v8_1.bin.gz"
    f6.S2_HOLD_BIN_GZ = OUT_DIR / "moneylens_reranker_v8_1_holdout.bin.gz"
    f6.S2_PROD_BIN_GZ = OUT_DIR / "moneylens_reranker_v8_1.bin.gz"
    f6.PARITY_PATH = OUT_DIR / "foundry_v8_1_parity_vectors.json"
    f6.REPORT_PATH = OUT_DIR / "foundry_v8_1_report.json"

    v3_h = pe.load_json(f6.HOLDOUT_V3_PATH)
    v4_h = pe.load_json(f6.HOLDOUT_V4_PATH)
    v5_hard_rows = pe.load_json(f6.V5_HARD_TEST_PATH)
    ood_test_rows = pe.load_json(f6.OOD_MISC_TEST_PATH)

    base_samples = f5.read_jsonl_any(f6.V5_DATASET_GZ)
    base_splits = f5.build_v5_splits(base_samples, v3_h, v4_h)
    v6_rows = f5.read_jsonl_any(Path("/content/v6_synth.jsonl.gz")) if Path("/content/v6_synth.jsonl.gz").exists() else []
    v7_rows = f5.read_jsonl_any(Path("/content/v7_synth.jsonl.gz")) if Path("/content/v7_synth.jsonl.gz").exists() else []
    e0_all = f5.read_jsonl_any(FOUNDRY_SYNTH_PATH) if FOUNDRY_SYNTH_PATH.exists() else []
    e0_in = [r for r in e0_all if r.get("edge_case") != "ood_misc"]
    e0_ood = [r for r in e0_all if r.get("edge_case") == "ood_misc"]

    hold_texts = {pe.norm_key(r["raw_text"]) for r in (v3_h + v4_h + v5_hard_rows + ood_test_rows)}
    for r in v6_rows + v7_rows + e0_in + e0_ood:
        assert pe.norm_key(r["raw_text"]) not in hold_texts, "Synthetic row collided with holdout!"

    all_synth = v6_rows + v7_rows + e0_in
    samples = list(base_samples) + all_synth
    splits = dict(base_splits)
    splits["train_idx"] = list(base_splits["train_idx"]) + list(range(len(base_samples), len(samples)))

    base_ood_train, base_ood_cal, _ = f5.build_ood_misc_split(n_train=900, n_cal=120, n_test=200, seed=20261123)
    rng_ood = random.Random(20261205)
    rng_ood.shuffle(e0_ood)
    n_ood_cal_extra = min(120, int(0.10 * len(e0_ood)))
    ood_cal = list(base_ood_cal) + e0_ood[:n_ood_cal_extra]
    ood_train = list(base_ood_train) + e0_ood[n_ood_cal_extra : n_ood_cal_extra + 750]
    print(f"[Foundry v8.1] base={len(base_samples)} v6={len(v6_rows)} v7={len(v7_rows)} v8_in={len(e0_in)} ood_tr={len(ood_train)} ood_cal={len(ood_cal)}", flush=True)

    if f6.TEACHER_CACHE_PATH.exists():
        npz = np.load(f6.TEACHER_CACHE_PATH)
        ens_both, ens_raw = npz["ens_both"], npz["ens_raw"]
        ens_summary = json.loads(npz["ens_summary_json"].item())
    else:
        f5.update_status = f6.update_status
        t1 = f5.train_hf_teacher("BAAI/bge-m3", samples, splits, epochs=3, max_len=176)
        t2 = f5.train_hf_teacher("intfloat/multilingual-e5-large", samples, splits, epochs=3, max_len=176)
        t3 = f6.train_highdim_300k_oof(samples, splits)
        ens_both, ens_raw, ens_summary = f5.blend_teacher_logits(t1, t2, t3, samples, splits)
        np.savez_compressed(f6.TEACHER_CACHE_PATH, ens_both=ens_both, ens_raw=ens_raw, ens_summary_json=json.dumps(ens_summary))
        del t1, t2, t3
        pe.clear_cuda()

    def _build_v8_1_weights(train_rows, clean_rows, ens_both_clean):
        n_clean = len(clean_rows)
        eb = ens_both_clean.astype(np.float32)
        eb_sh = eb - eb.max(axis=1, keepdims=True)
        eb_p = np.exp(eb_sh) / np.exp(eb_sh).sum(axis=1, keepdims=True)
        y_clean = f5._rows_labels_75(clean_rows)
        p_true = eb_p[np.arange(n_clean), y_clean]
        p_max = eb_p.max(axis=1)
        downweight_mask = (p_true < 0.05) & (p_max >= 0.85)
        base_sw = np.array(
            [
                0.55 if r.get("edge_case") == "ood_misc" else (
                    (0.25 if (i < n_clean and downweight_mask[i]) else 1.0)
                    * (1.8 if r["source_type"] == "thermal_receipt" else 1.0)
                    * (1.5 if r.get("edge_case") == "seed_v3" else 1.0)
                    * (1.25 if str(r.get("edge_case", "")).startswith("v6_") else 1.0)
                    * (1.40 if str(r.get("edge_case", "")).startswith("v7_") else 1.0)
                    * (1.30 if str(r.get("edge_case", "")).startswith("v8_") else 1.0)
                )
                for i, r in enumerate(train_rows)
            ],
            dtype=np.float32,
        )
        sw_4x = np.concatenate([base_sw * 1.0, base_sw * 1.0, base_sw * 0.95, base_sw * 0.70])
        return base_sw, sw_4x, int(np.sum(downweight_mask))

    f6._build_stage1_weights = _build_v8_1_weights
    s1_bundle = f6.run_stage1_v6(samples, splits, ens_both, ens_raw, ood_train)

    f5.stage1_predict_rows = lambda exp, vb_arg, rows_mt: f6.mlcl_predict_rows_batch(exp, vb_arg, rows_mt, f6.CLASSES_75)
    f5.RERANKER_HOLDOUT_GZ = f6.S2_HOLD_BIN_GZ
    hold_s2 = f5.train_stage2_reranker(s1_bundle, samples, splits, ens_both, ens_raw, ood_train, ood_cal, s1_drop_rate=0.35)

    update_status("V8_1_TRAINING_FULL_PROD")
    prod_idx = list(splits["train_idx"]) + list(splits["cal_idx"])
    clean_prod_rows = [samples[i] for i in prod_idx]
    prod_rows = clean_prod_rows + list(ood_train) + list(ood_cal)
    base_sw_p, sw_4p, _ = _build_v8_1_weights(prod_rows, clean_prod_rows, ens_both[prod_idx])
    n_ood_p = len(ood_train) + len(ood_cal)
    tz_bp = np.vstack([ens_both[prod_idx], np.zeros((n_ood_p, 75), dtype=np.float16)])
    tz_rp = np.vstack([ens_raw[prod_idx], np.zeros((n_ood_p, 75), dtype=np.float16)])
    vb_p = f4.build_tfidf_vocab_and_matrix(prod_rows, f6.CLASSES_75, f6.CLS2ID_75, teacher_z_both=tz_bp, teacher_z_raw=tz_rp, max_w_feats=16000, max_c_feats=14000)

    wcfg = s1_bundle["winner_cfg"]
    if wcfg["kind"] == "svc":
        from sklearn.svm import LinearSVC
        svc_p = LinearSVC(C=wcfg.get("C", 0.30), dual="auto", class_weight="balanced", max_iter=2500, random_state=42)
        svc_p.fit(vb_p["X"], vb_p["y"], sample_weight=sw_4p)
        Wp, bp = svc_p.coef_.astype(np.float64), svc_p.intercept_.astype(np.float64)
    else:
        Wp, bp = f6._fit_distill_s1(vb_p, sw_4p, len(prod_rows), len(prod_idx), alpha=float(wcfg.get("alpha", 0.50)))

    cal_rows = [samples[i] for i in splits["cal_idx"]]
    y_cal = f5._rows_labels_75(cal_rows)
    prod_s1 = f6.adaptive_mlcl_calibrate(
        Wp, bp, f6.CLASSES_75, vb_p,
        f4.transform_with_vocab([r["raw_text"] for r in cal_rows], vb_p),
        f4.transform_with_vocab([f"{r['expected_merchant']}\n{r['raw_text']}" for r in cal_rows], vb_p),
        y_cal, max_gz_bytes=f6.MAX_MLCL_GZ_BYTES, fixed_temperature=s1_bundle["hold_export"]["temperature"],
    )
    f6.S1_PROD_BIN_GZ.write_bytes(prod_s1["gz_bytes"])
    assert len(prod_s1["gz_bytes"]) < 1_000_000

    full_splits = dict(splits)
    full_splits["train_idx"] = prod_idx
    prod_oof = f6._compute_grouped_oof_s1(prod_rows, vb_p, sw_4p, "distill", 1.0)
    prod_s1_bundle = {
        "winner_name": s1_bundle["winner_name"],
        "winner_cfg": s1_bundle["winner_cfg"],
        "hold_export": prod_s1,
        "vb": vb_p,
        "train_rows": prod_rows,
        "sw_4x": sw_4p,
        "base_sw": base_sw_p,
        "oof_probs": prod_oof,
    }
    f5.RERANKER_HOLDOUT_GZ = OUT_DIR / "_tmp_prod_v8_1_s2.bin.gz"
    prod_s2 = f5.train_stage2_reranker(prod_s1_bundle, samples, full_splits, ens_both, ens_raw, [], ood_cal, s1_drop_rate=0.35)
    final_s2_gz = f5.serialize_reranker_bin_gz(prod_s2["weights"], f6.CLASSES_75, hold_s2["temperature"], hold_s2["ood_misc_threshold"])
    f6.S2_PROD_BIN_GZ.write_bytes(final_s2_gz)
    assert len(final_s2_gz) < f6.MAX_MLRR_GZ_BYTES

    s1_vecs, s2_vecs = [], []
    prod_s1_preds = f6.mlcl_predict_rows_batch(prod_s1, vb_p, [(r["expected_merchant"], r["raw_text"]) for r in cal_rows[:100]], f6.CLASSES_75)
    md_s2 = f5.load_reranker_bin_gz(final_s2_gz)
    s2_raw_l, _ = f5.reranker_int8_predict_batch(md_s2, [(cal_rows[i]["expected_merchant"], cal_rows[i]["raw_text"], prod_s1_preds[i]) for i in range(min(100, len(cal_rows)))])
    for i in range(min(100, len(cal_rows))):
        r = cal_rows[i]
        out_mlcl = f6.mlcl_predict_parity(prod_s1, vb_p, r["expected_merchant"], r["raw_text"], f6.CLASSES_75)
        if out_mlcl is not None:
            lg, pr = out_mlcl
            s1_vecs.append({"merchant": r["expected_merchant"], "text": r["raw_text"], "bestCat": f6.CLASSES_75[int(np.argmax(pr))].split("||")[0], "bestProb": round(float(np.max(pr)), 6), "probs": [round(float(x), 6) for x in pr], "logits": [round(float(x), 6) for x in lg[:10]]})
        s2_vecs.append({"merchant": r["expected_merchant"], "text": r["raw_text"], "s1": {"prob": round(float(prod_s1_preds[i]["prob"]), 6), "margin": round(float(prod_s1_preds[i]["margin"]), 6), "signals": int(prod_s1_preds[i]["signals"]), "probs": [round(float(x), 6) for x in prod_s1_preds[i]["probs"]]}, "raw_logits": [round(float(x), 6) for x in s2_raw_l[i]]})
    f6.PARITY_PATH.write_text(json.dumps({"mlcl": s1_vecs, "mlrr": s2_vecs}, ensure_ascii=False), encoding="utf-8")

    rep = {
        "total_seconds": round(time.perf_counter() - t_all, 1),
        "v6_synth_used": len(v6_rows),
        "v7_synth_used": len(v7_rows),
        "v8_in_kept": len(e0_in),
        "v8_ood_train_used": len(ood_train),
        "ensemble": ens_summary,
        "stage1_prod_gz": len(prod_s1["gz_bytes"]),
        "stage1_prod_features": prod_s1["active_features"],
        "stage1_cal_metrics": prod_s1["cal_metrics"],
        "stage2_prod_gz": len(final_s2_gz),
        "stage2_temp": hold_s2["temperature"],
        "stage2_ood_thresh": hold_s2["ood_misc_threshold"],
        "stage2_best_cal_macro_f1": hold_s2["best_cal_macro_f1"],
        "zero_holdout_leakage": True,
    }
    f6.REPORT_PATH.write_text(json.dumps(rep, indent=2), encoding="utf-8")
    pe.clear_cuda()
    print("[F2 DONE] Foundry v8.1:", json.dumps(rep), flush=True)
    return rep


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--only-f1", action="store_true")
    parser.add_argument("--only-f2", action="store_true")
    args = parser.parse_args()
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    t_all = time.perf_counter()
    summary = {"errors": {}}

    assert NG_SYNTH_PATH.exists(), f"Missing cached synth: {NG_SYNTH_PATH}"
    assert FOUNDRY_SYNTH_PATH.exists(), f"Missing cached synth: {FOUNDRY_SYNTH_PATH}"

    stages = []
    if not args.only_f2:
        stages.append(("stage_f1_notif_gate_v5_1", run_stage_f1_notif_gate_v5_1))
    if not args.only_f1:
        stages.append(("stage_f2_foundry_v8_1", run_stage_f2_foundry_v8_1))

    for key, fn in stages:
        try:
            summary[key] = fn()
        except Exception as exc:
            traceback.print_exc()
            summary["errors"][key] = repr(exc)
        SUMMARY_REPORT_PATH.write_text(json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8")

    summary["total_seconds"] = round(time.perf_counter() - t_all, 1)
    SUMMARY_REPORT_PATH.write_text(json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8")
    if len(summary["errors"]) == len(stages):
        update_status("ERROR", error=json.dumps(summary["errors"]))
        raise RuntimeError(f"Phase F stage(s) failed: {summary['errors']}")
    update_status("DONE", total_seconds=summary["total_seconds"], errors=list(summary["errors"].keys()))
    print(f"\nPHASE F RUN DONE in {summary['total_seconds']}s! errors={list(summary['errors'].keys())}", flush=True)


if __name__ == "__main__":
    main()

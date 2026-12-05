#!/usr/bin/env python3
"""
Phase E Colab A100 Run (never H100):
  E0: Single-load Qwen2.5-14B-Instruct targeted synthesis for Search v6, NotifGate v5, Foundry v8
  E1: SemanticSearch v6 (e5-large 1024-d + enriched bilingual/zero-overlap/reload pairs, < 512 KB, MLSE v1)
  E2: NotificationGate v5 (fixed track5_adversarial_dev parsing + bank->wallet reload + 2-teacher fusion, <= 240 KB, MLNG v1)
  E3: Foundry v8 (3-teacher ensemble + MLCL v1 < 980 KB + QAT MLRR v1 < 1.38 MB with gateway/BM/OOD boost)
"""
import argparse
import gc
import gzip
import json
import math
import random
import re
import shutil
import struct
import sys
import time
import traceback
from pathlib import Path

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

sys.path.insert(0, "/content")

OUT_DIR = Path("/content/outputs_phasee")
STATUS_PATH = OUT_DIR / "phasee_run_status.json"
SUMMARY_REPORT_PATH = OUT_DIR / "phasee_run_report.json"

SEARCH_SYNTH_PATH = OUT_DIR / "phasee_search_synth.json"
NG_SYNTH_PATH = OUT_DIR / "phasee_ng_synth.jsonl.gz"
FOUNDRY_SYNTH_PATH = OUT_DIR / "phasee_foundry_synth.jsonl.gz"

FORBIDDEN_SCRIPT_RE = re.compile(
    r"[\u0400-\u04FF\u0600-\u06FF\u0900-\u097F\u0E00-\u0E7F\u3040-\u30FF\uAC00-\uD7AF\u1100-\u11FF]"
)


def update_status(stage: str, **extra):
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    payload = {"stage": stage, "ts": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}
    payload.update(extra)
    STATUS_PATH.write_text(json.dumps(payload, indent=2, ensure_ascii=False), encoding="utf-8")


def clear_cuda():
    gc.collect()
    try:
        if torch.cuda.is_available():
            torch.cuda.empty_cache()
    except Exception:
        pass


def norm_key(text: str) -> str:
    return re.sub(r"\s+", " ", (text or "").lower()).strip()


def load_json(path: Path):
    return json.loads(path.read_text(encoding="utf-8"))


# ===========================================================================
# Sub-stage E0: Single-Load Qwen2.5-14B-Instruct Targeted Synthesis
# ===========================================================================
def run_stage_e0_qwen_synthesis():
    import run_foundry_v4 as f4
    import run_foundry_v5 as f5
    import run_track4_foundry_v1 as t4
    import run_track34_notif_gate_v1 as t34
    import run_notif_gate_v2_a100 as ng2

    if SEARCH_SYNTH_PATH.exists() and NG_SYNTH_PATH.exists() and FOUNDRY_SYNTH_PATH.exists():
        print("[E0] Reusing cached Phase E synthesis files.", flush=True)
        return {
            "qwen_model": "cached",
            "search_phrases": len(load_json(SEARCH_SYNTH_PATH).get("search_phrases", [])),
            "quick_entries": len(load_json(SEARCH_SYNTH_PATH).get("quick_entries", [])),
            "ng_synth": sum(1 for _ in gzip.open(NG_SYNTH_PATH, "rt", encoding="utf-8")),
            "foundry_synth": sum(1 for _ in gzip.open(FOUNDRY_SYNTH_PATH, "rt", encoding="utf-8")),
        }

    update_status("E0_BUILD_EXCLUSIONS")
    t0 = time.perf_counter()

    # Load ALL blind/holdout sets for strict zero-leakage exclusion
    frozen_sem = load_json(Path("/content/frozen_track4_v1/semantic_search_blind_test.json"))
    frozen_qe = load_json(Path("/content/frozen_track4_v1/quick_entry_blind_test.json"))
    sem_excl = {norm_key(q.get("query", "")) for q in frozen_sem.get("queries", []) + frozen_sem.get("ood_queries", [])}
    qe_excl = {norm_key(c.get("text", "")) for c in frozen_qe.get("cases", [])}

    ng_excl = ng2.load_blind_exclusion_set()
    for p in (Path("/content/track3_dev.json"), Path("/content/track5_adversarial_dev.json")):
        if p.exists():
            obj = load_json(p)
            for c in obj.get("cases", []) if isinstance(obj, dict) else obj:
                for k in ("text", "raw_text"):
                    if c.get(k):
                        ng_excl.add(norm_key(c[k]))

    v3_h = load_json(Path("/content/holdout_v3.json"))
    v4_h = load_json(Path("/content/holdout_v4.json"))
    v5_hard_rows = load_json(Path("/content/v5_hard_test.json"))
    ood_test_rows = load_json(Path("/content/ood_misc_test.json"))
    t5_blind = load_json(Path("/content/track5_adversarial_blind.json"))
    t5_blind_cases = t5_blind.get("cases", []) if isinstance(t5_blind, dict) else t5_blind

    foundry_excl_texts = (
        {norm_key(r["raw_text"]) for r in (v3_h + v4_h + v5_hard_rows + ood_test_rows)}
        | {norm_key(c.get("text") or c.get("raw_text") or "") for c in t5_blind_cases}
    )
    forbidden_merch = f5.build_forbidden_merchant_keys(v3_h, v4_h)
    for r in v5_hard_rows:
        if r.get("expected_merchant"):
            forbidden_merch |= f5.merchant_collision_keys(r["expected_merchant"])
    for r in ood_test_rows:
        if r.get("expected_merchant"):
            forbidden_merch |= f5.merchant_collision_keys(r["expected_merchant"])

    # Load existing v5/v6/v7 texts to avoid duplicates
    for p_str in ("/content/dataset_malaysian_v5.jsonl.gz", "/content/v6_synth.jsonl.gz", "/content/v7_synth.jsonl.gz"):
        p = Path(p_str)
        if p.exists():
            for r in f5.read_jsonl_any(p):
                if r.get("raw_text"):
                    foundry_excl_texts.add(norm_key(r["raw_text"]))

    from transformers import AutoModelForCausalLM, AutoTokenizer

    vram_gb = (torch.cuda.get_device_properties(0).total_memory / 1e9) if torch.cuda.is_available() else 0.0
    cands = ("Qwen/Qwen2.5-14B-Instruct", "Qwen/Qwen2.5-7B-Instruct") if vram_gb >= 36.0 else ("Qwen/Qwen2.5-7B-Instruct", "Qwen/Qwen2.5-3B-Instruct")
    mdl, tok, mdl_id = None, None, "none"
    for cand in cands:
        try:
            update_status("E0_QWEN_LOAD", model=cand, vram_gb=round(vram_gb, 1))
            print(f"[E0] Loading {cand} (VRAM={vram_gb:.1f}GB)...", flush=True)
            tok = AutoTokenizer.from_pretrained(cand, padding_side="left")
            if tok.pad_token is None:
                tok.pad_token = tok.eos_token
            dtype = torch.bfloat16 if (torch.cuda.is_available() and torch.cuda.is_bf16_supported()) else torch.float16
            mdl = AutoModelForCausalLM.from_pretrained(cand, torch_dtype=dtype, device_map="cuda:0" if torch.cuda.is_available() else "auto")
            mdl.eval()
            mdl_id = cand
            break
        except Exception as exc:
            print(f"[E0] Failed loading {cand}: {exc}", flush=True)
            tok, mdl = None, None
            clear_cuda()
    if mdl is None:
        raise RuntimeError("Could not load any Qwen teacher model for E0 synthesis")

    bs = 64 if vram_gb >= 36.0 else 24

    def generate_batch(prompts_list, system_msg, max_new_tokens=240):
        texts_out = []
        for st in range(0, len(prompts_list), bs):
            chunk = prompts_list[st : st + bs]
            chat_prompts = [
                tok.apply_chat_template(
                    [{"role": "system", "content": system_msg}, {"role": "user", "content": p}],
                    tokenize=False, add_generation_prompt=True,
                )
                for p in chunk
            ]
            enc = tok(chat_prompts, return_tensors="pt", padding=True, truncation=True, max_length=320).to(mdl.device)
            with torch.no_grad():
                out = mdl.generate(**enc, max_new_tokens=max_new_tokens, do_sample=True, temperature=0.85, top_p=0.92, pad_token_id=tok.pad_token_id)
            dec = tok.batch_decode(out[:, enc["input_ids"].shape[1] :], skip_special_tokens=True)
            texts_out.extend(dec)
        return texts_out

    rng = random.Random(20261203)

    # ---- 1. SemanticSearch + QuickEntry synth (~1,600 items) ----
    if not SEARCH_SYNTH_PATH.exists():
        update_status("E0_SYNTH_SEARCH", model=mdl_id)
        pairs_chunks = [t4.PAIRS_74[i : i + 4] for i in range(0, len(t4.PAIRS_74), 4)]
        langs_s = [
            ("en", "natural English zero-lexical-overlap concept search phrases (avoid exact category/subcategory words!)"),
            ("bm", "everyday Malaysian Bahasa Melayu search phrases and quick-entry expense notes"),
            ("mg", "Malaysian Manglish casual phrases someone types when searching or logging expenses"),
            ("zh", "concise Simplified Chinese search queries (2-5 words) used by Malaysian Chinese"),
        ]
        s_jobs = []
        for lg_code, lg_desc in langs_s:
            for ch in pairs_chunks:
                items_txt = "\n".join(f"- {c} || {s}" for c, s in ch)
                p_txt = (
                    f"For each Malaysian expense subcategory below, generate 4 DISTINCT {lg_desc}.\n"
                    f"Output strictly one JSON object:\n"
                    f'{{"items":[{{"pair":"Category || Subcategory","queries":["q1","q2","q3","q4"]}}]}}\n'
                    f"Strict rules: NO traditional Chinese, NO Indonesian slang, ONLY English/Bahasa Melayu/Simplified Chinese.\n\n{items_txt}"
                )
                s_jobs.append((lg_code, p_txt))
        # Plus QuickEntry multi-language templates across all categories & bank/wallet aliases
        qe_langs = [("en", "English"), ("bm", "Bahasa Melayu"), ("mg", "Manglish"), ("zh", "Simplified Chinese")]
        qe_accts = ["tng", "mae", "cimb", "gxbank", "cash", "grab", "spay"]
        qe_jobs = []
        for lg_code, lg_desc in qe_langs:
            for cat, sub in t4.PAIRS_74:
                amt = f"{rng.uniform(5.0, 260.0):.2f}"
                acct = rng.choice(qe_accts)
                p_txt = (
                    f"Write 2 short realistic single-line {lg_desc} quick expense log entries for '{cat} || {sub}'.\n"
                    f"Each line MUST include amount RM {amt} (or {amt} ringgit / {amt}块), payment method/account '{acct}', and NO quotes.\n"
                    f"Output format:\n1. <entry 1>\n2. <entry 2>"
                )
                qe_jobs.append((lg_code, cat, sub, int(round(float(amt) * 100)), acct, p_txt))

        s_decs = generate_batch([j[1] for j in s_jobs], "You output clean valid JSON of multilingual Malaysian personal-finance search queries.", max_new_tokens=260)
        new_search = []
        seen_sq = set(sem_excl)
        for (lg_code, _), gen in zip(s_jobs, s_decs):
            if FORBIDDEN_SCRIPT_RE.search(gen) or t4.TRAD_SLANG_ZH_RE.search(gen):
                continue
            m_json = re.search(r"\{[\s\S]*\}", gen)
            if not m_json:
                continue
            try:
                obj = json.loads(m_json.group(0))
            except Exception:
                continue
            for it in obj.get("items", []):
                pair_s = str(it.get("pair", ""))
                if " || " not in pair_s:
                    continue
                cat, sub = pair_s.split(" || ", 1)
                if (cat, sub) not in t4.PAIR_INDEX:
                    continue
                for q in it.get("queries", []):
                    qs = str(q).strip().strip('"').strip("'")
                    nk = norm_key(qs)
                    if len(qs) < 3 or len(qs) > 64 or nk in seen_sq:
                        continue
                    if FORBIDDEN_SCRIPT_RE.search(qs) or t4.TRAD_SLANG_ZH_RE.search(qs):
                        continue
                    seen_sq.add(nk)
                    new_search.append({"query": qs, "lang": lg_code, "cat": cat, "sub": sub, "special": ""})

        rng.shuffle(qe_jobs)
        qe_jobs = qe_jobs[:240]
        qe_decs = generate_batch([j[5] for j in qe_jobs], "You write ultra-concise Malaysian quick expense entries.", max_new_tokens=120)
        new_qe = []
        seen_qe = set(qe_excl)
        for (lg_code, cat, sub, minor, acct, _), gen in zip(qe_jobs, qe_decs):
            if FORBIDDEN_SCRIPT_RE.search(gen):
                continue
            for ln in gen.splitlines():
                txt = re.sub(r"^\s*[12][.)]\s*", "", ln).strip().strip('"').strip("'")
                nk = norm_key(txt)
                if len(txt) < 6 or len(txt) > 96 or nk in seen_qe:
                    continue
                seen_qe.add(nk)
                new_qe.append({
                    "text": txt, "lang": lg_code, "split_role": "train_note", "kind": "expense",
                    "amountMinor": minor, "daysAgo": rng.choice([0, 1, 2, 3]), "merchant": sub.split(" (")[0][:24],
                    "account": acct, "person": "", "splitWays": 1, "paidForFriendOnly": False,
                    "category": cat, "subcategory": sub,
                })
        SEARCH_SYNTH_PATH.write_text(json.dumps({"model": mdl_id, "search_phrases": new_search, "quick_entries": new_qe}, ensure_ascii=False), encoding="utf-8")
        print(f"[E0 Search] kept search_phrases={len(new_search)} quick_entries={len(new_qe)}", flush=True)

    # ---- 2. NotificationGate v5 synth (~5,500 alerts targeting weak blind slices + Bank->Wallet Reload) ----
    if not NG_SYNTH_PATH.exists():
        update_status("E0_SYNTH_NG", model=mdl_id)
        ng_specs = [
            ("transfer", "real_transfer", "completed own-account fund transfer between Malaysian banks (pindahan wang ke akaun sendiri, DuitNow Transfer to own account, 转账至您的账户)", 36),
            ("refund", "real_refund", "completed refund credited back from merchant/e-commerce cancellation (bayaran balik dikembalikan, Order cancelled refund credited, chargeback, 退款到账/已退回)", 38),
            ("reload", "real_reload", "completed e-wallet reload/top-up paid FROM a bank account/debit/credit card INTO Touch 'n Go eWallet, ShopeePay, Boost, GrabPay, BigPay or Setel (tambah nilai, top up, auto-reload, 已为...充值)", 38),
            ("reject", "trap_fail", "Bahasa Melayu/Manglish/ZH declined/rejected/failed/cancelled transaction or insufficient balance where NO money left the account (gagal, ditolak, tidak berjaya, baki tidak mencukupi, tak lepas, kena reject, 扣款失败/余额不足/未扣款)", 42),
            ("expense", "real_expense", "natural Malaysian Manglish/BM/ZH/EN completed merchant purchase push alert (including DuitNow QR, FPX, JomPAY, SPayLater, GXBank, AEON Bank)", 32),
            ("reject", "trap_otp", "OTP/TAC/PAC/3DS/Secure2u authorization request asking to confirm/approve", 16),
            ("reject", "trap_bill", "credit card statement due reminder or plain balance inquiry with no payment", 16),
            ("income", "real_income", "incoming salary, DuitNow money received from friend (masuk akaun / 到账成功), cashback reward credited", 18),
        ]
        ng_jobs = []
        for exp_kind, subtype, desc, reps in ng_specs:
            for _ in range(reps):
                for _b in range(10):
                    if exp_kind == "reload":
                        # Ensure bank/card sources appear often for bank -> TNG reload alerts!
                        pkg, src_label = rng.choice([a for a in t34.TRAIN_APPS if any(x in a[0] for x in ("maybank", "cimb", "rhb", "publicbank", "hongleong", "gxbank", "aeonbank", "rytbank", "tngdigital"))])
                    else:
                        pkg, src_label = rng.choice(t34.TRAIN_APPS)
                    merch = rng.choice(t34.PEOPLE_TRAIN if exp_kind == "income" else ("Touch 'n Go eWallet", "TNG Digital", "ShopeePay", "GrabPay", "Boost eWallet") if exp_kind == "reload" else t34.TRAIN_MERCHANTS)
                    minor = t34.rand_minor(rng)
                    amt = f"RM {minor / 100:.2f}"
                    lang_w = ("Manglish", "Bahasa Melayu", "English", "Simplified Chinese")
                    lang = rng.choices(lang_w, weights=[0.32, 0.30, 0.20, 0.18])[0] if exp_kind != "reload" else rng.choice(lang_w)
                    msg = (
                        f"Write 3 DISTINCT realistic single-line Malaysian push notifications from '{src_label}' in {lang}.\n"
                        f"Scenario: {desc}.\nCounterparty: {merch}. Include exact amount '{amt}'.\n"
                        f"Output strictly 3 numbered lines:\n1. <line 1>\n2. <line 2>\n3. <line 3>"
                    )
                    ng_jobs.append((exp_kind, subtype, pkg, src_label, lang, minor, msg))
        rng.shuffle(ng_jobs)
        ng_jobs = ng_jobs[:2000]
        ng_decs = generate_batch([j[6] for j in ng_jobs], "You synthesize realistic Malaysian bank and e-wallet push notifications.", max_new_tokens=160)
        ng_kept = []
        seen_ng = set(ng_excl)
        for j, gen in zip(ng_jobs, ng_decs):
            exp_kind, subtype, pkg, src_label, lang_name, minor, _ = j
            amt_s = f"{minor / 100:.2f}"
            for raw_line in gen.splitlines():
                line = re.sub(r"^\s*[1-3][.)]\s*", "", raw_line).strip().strip('"').strip("'")
                if len(line) < 12 or len(line) > 220 or FORBIDDEN_SCRIPT_RE.search(line):
                    continue
                nk = norm_key(line)
                if nk in seen_ng or (amt_s not in line and f"{minor / 100:,.2f}" not in line):
                    continue
                low = line.lower()
                if exp_kind == "reject":
                    if subtype == "trap_otp" and not (t34.RE_OTP_WORD.search(low) or t34.RE_OTP_DIGITS.search(low) or any(k in low for k in t34.CJK_OTP_WORDS)):
                        continue
                    if subtype == "trap_fail" and not (t34.RE_FAIL.search(low) or t34.RE_CANCEL.search(low) or any(k in low for k in ("ditolak", "tak lepas", "reject", "gagal", "未扣款", "失败", "即将扣款", "tidak berjaya"))):
                        continue
                    if subtype == "trap_bill" and not (t34.RE_BILL_DUE.search(low) or t34.RE_PENDING.search(low) or "balance" in low or "baki" in low or any(k in low for k in t34.CJK_BILL_DUE_WORDS + t34.CJK_PENDING_WORDS + ("即将", "余额"))):
                        continue
                else:
                    if t34.RE_FAIL.search(low) or "tak lepas" in low or "tidak ditolak" in low or "即将扣款" in line or t34.RE_OTP_DIGITS.search(low) or any(k in low for k in t34.CJK_FAIL_WORDS + t34.CJK_OTP_WORDS):
                        continue
                    if t34.RE_BILL_DUE.search(low) or t34.RE_PROMO.search(low):
                        continue
                    if exp_kind == "refund" and not (t34.RE_REFUND.search(low) or any(k in low for k in t34.CJK_REFUND_WORDS)):
                        continue
                    if exp_kind == "reload" and not any(w in low for w in ("reload", "topup", "top-up", "top up", "tambah nilai", "充值")):
                        continue
                seen_ng.add(nk)
                lang_code = {"English": "en", "Bahasa Melayu": "bm", "Manglish": "manglish", "Simplified Chinese": "zh"}[lang_name]
                ng_kept.append({
                    "text": line, "source": pkg, "source_label": src_label, "lang": lang_code, "subtype": subtype,
                    "expected_captured": exp_kind != "reject", "expected_kind": exp_kind,
                    "expected_amount_minor": 0 if exp_kind == "reject" else minor, "is_llm_paraphrase": True,
                })
        with gzip.open(NG_SYNTH_PATH, "wt", encoding="utf-8") as gz:
            for r in ng_kept:
                gz.write(json.dumps(r, ensure_ascii=False) + "\n")
        print(f"[E0 NotifGate] kept={len(ng_kept)}", flush=True)

    # ---- 3. Foundry v8 synth (~5,500 rows: 40% truncated gateways, 25% BM/CJK/LHDN/FX, 35% hard OOD SMEs) ----
    if not FOUNDRY_SYNTH_PATH.exists():
        update_status("E0_SYNTH_FOUNDRY", model=mdl_id)
        import run_foundry_v6_a100 as f6
        non_misc = [p for p in f6.CLASSES_75 if p != f5.MISC_PAIR]
        f_jobs = []
        # 40% truncated bare gateways across all 74 subcategories
        for _ in range(11):
            for pair in non_misc:
                cat, sub = pair.split("||", 1)
                amt = f"RM {rng.uniform(4.5, 420.0):.2f}"
                prompt = (
                    f"Generate 3 DISTINCT realistic Malaysian terminal gateway push notifications for Category='{cat}', Subcategory='{sub}', amount ~'{amt}'.\n"
                    f"Format STRICTLY as abbreviated 14-26 char card/DuitNow/e-wallet gateway strings like PAY*<ABBR> TRX {amt}, RAZERMS*<ABBR> PJ {amt}, DNQR*<ABBR>-KJ {amt}, MYDEBIT*<ABBR> BNGS {amt}, IPAY88*<ABBR> {amt}, FPX*<ABBR> S/B {amt}, or TNGD*<ABBR> {amt}.\n"
                    f"Output strictly 3 blocks:\nTEXT: <line>\nMERCHANT: <full expanded brand name>"
                )
                f_jobs.append((cat, sub, "v8_truncated_gateway", amt, "payment_notification", prompt))
        # 25% multilingual BM/CJK, LHDN disambiguation, BNPL/FX
        slice_extra = [
            ("v8_multilingual_bm_cjk", 4, "natural Bahasa Melayu, Manglish, or Simplified Chinese DuitNow/bank alert with specific local SME clue"),
            ("v8_disambiguation_lhdn", 3, "crisp Malaysian payment mentioning exact LHDN/tax/education/medical/sports/EV/books/insurance distinction"),
            ("v8_digital_bnpl_fx", 3, "BNPL (SPayLater/Atome/GrabPayLater/PayFlex) or foreign-currency (USD/SGD/JPY/THB) notification converted to MYR"),
        ]
        for ec, w, desc in slice_extra:
            for _ in range(w):
                for pair in non_misc:
                    cat, sub = pair.split("||", 1)
                    amt = f"RM {rng.uniform(8.0, 500.0):.2f}"
                    prompt = (
                        f"Generate 3 DISTINCT realistic Malaysian payment notifications for '{cat} || {sub}', amount ~'{amt}', featuring {desc}.\n"
                        f"Output strictly 3 blocks:\nTEXT: <notification>\nMERCHANT: <merchant>"
                    )
                    f_jobs.append((cat, sub, ec, amt, "payment_notification", prompt))
        # 35% hard OOD Miscellaneous Malaysian SMEs (~700 prompts x 3 = ~1,800 rows)
        ood_styles = [
            "generic Malaysian SDN BHD / Enterprise / Trading / Holdings / Ventures / Solutions / Resources / Services company with NO specific industry clue (e.g. Wawasan Harmoni Enterprise, Koperasi Maju Jaya Bhd, Bintang Timuran Sdn Bhd, Seri Cahaya Trading)",
            "ambiguous bare terminal string like PAY*WHMT-TRX or DNQR*MJT-PJ or FPX*SCHSB S/B corresponding to an uncategorized generic SME",
        ]
        for _ in range(700):
            amt = f"RM {rng.uniform(12.0, 680.0):.2f}"
            st_desc = rng.choice(ood_styles)
            prompt = (
                f"Generate 3 DISTINCT Malaysian DuitNow/bank alerts for uncategorized generic Malaysian SMEs ({st_desc}), amount ~'{amt}'.\n"
                f"CRITICAL: DO NOT include words like kopi, cafe, clinic, pharmacy, petrol, sekolah, tuition, hotel, grab, airline, bookstore, gym, TNB, or Maxis!\n"
                f"Output strictly 3 blocks:\nTEXT: <alert>\nMERCHANT: <generic SME name>"
            )
            f_jobs.append(("Miscellaneous", "Auto-Captured (Uncategorized)", "ood_misc", amt, "payment_notification", prompt))

        rng.shuffle(f_jobs)
        f_jobs = f_jobs[:2100]
        f_decs = generate_batch([j[5] for j in f_jobs], "You synthesize crisp realistic Malaysian transaction notifications and abbreviated terminal strings.", max_new_tokens=240)
        f_rows = []
        seen_f = set(foundry_excl_texts)
        ood_avoid_words = ("kopi", "cafe", "klinik", "clinic", "farmasi", "pharmacy", "petrol", "shell", "petronas", "sekolah", "school", "tuition", "hotel", "grab", "bookstore", "gym", "tenaga", "tnb", "maxis", "celcom", "unifi")
        for j, gen in zip(f_jobs, f_decs):
            cat, sub, ec, amt, src_type, _ = j
            if FORBIDDEN_SCRIPT_RE.search(gen):
                continue
            pairs_found = re.findall(r"TEXT:\s*(.+?)\s*MERCHANT:\s*(.+?)(?=(?:\n\s*TEXT:|\Z))", gen, flags=re.S)
            for raw_body, raw_merch in pairs_found:
                merch = raw_merch.strip().splitlines()[0].strip().strip('"').strip("'")[:60]
                body = " ".join(l.strip() for l in raw_body.splitlines() if l.strip())
                if len(merch) < 3 or len(body) < 10 or len(body) > 250:
                    continue
                low_b = body.lower()
                if "category" in low_b or "subcategory" in low_b:
                    continue
                if ec == "ood_misc" and any(w in low_b or w in merch.lower() for w in ood_avoid_words):
                    continue
                if any(k in forbidden_merch for k in f5.merchant_collision_keys(merch)):
                    continue
                nk = norm_key(body)
                if nk in seen_f:
                    continue
                seen_f.add(nk)
                f_rows.append({
                    "raw_text": body, "expected_merchant": merch, "expected_amount": amt,
                    "category": cat, "subcategory": sub, "source_type": src_type, "edge_case": ec,
                })
        with gzip.open(FOUNDRY_SYNTH_PATH, "wt", encoding="utf-8") as gz:
            for r in f_rows:
                gz.write(json.dumps(r, ensure_ascii=False) + "\n")
        print(f"[E0 Foundry] kept={len(f_rows)} (ood={sum(1 for r in f_rows if r['edge_case'] == 'ood_misc')})", flush=True)

    del mdl, tok
    clear_cuda()
    s_obj = load_json(SEARCH_SYNTH_PATH)
    rep = {
        "stage_seconds": round(time.perf_counter() - t0, 1),
        "qwen_model": mdl_id,
        "search_phrases": len(s_obj.get("search_phrases", [])),
        "quick_entries": len(s_obj.get("quick_entries", [])),
        "ng_synth": sum(1 for _ in gzip.open(NG_SYNTH_PATH, "rt", encoding="utf-8")),
        "foundry_synth": sum(1 for _ in gzip.open(FOUNDRY_SYNTH_PATH, "rt", encoding="utf-8")),
    }
    print(f"[E0 DONE] {json.dumps(rep)}", flush=True)
    return rep


# ===========================================================================
# Sub-stage E1: SemanticSearch v6 (< 512 KB, MLSE v1)
# ===========================================================================
def run_stage_e1_search_v6():
    import run_track4_foundry_v1 as t4
    import run_phased_a100 as pd

    update_status("E1_SEARCH_V6_START")
    t0 = time.perf_counter()
    print("\n=== [E1] SemanticSearch v6 (e5-large 1024-d + Enriched Search/QE Synth, 3 seeds) ===", flush=True)

    frozen_sem = load_json(Path("/content/frozen_track4_v1/semantic_search_blind_test.json"))
    frozen_qe = load_json(Path("/content/frozen_track4_v1/quick_entry_blind_test.json"))
    frozen_q = {norm_key(q.get("query", "")) for q in frozen_sem.get("queries", []) + frozen_sem.get("ood_queries", [])}
    qe_blind_txt = {norm_key(c.get("text", "")) for c in frozen_qe.get("cases", [])}

    base_cache = load_json(Path("/content/track4_llm_synth_cache.json"))
    e0_cache = load_json(SEARCH_SYNTH_PATH)
    merged_sp = list(base_cache.get("search_phrases", [])) + list(e0_cache.get("search_phrases", []))
    merged_qe = list(base_cache.get("quick_entries", [])) + list(e0_cache.get("quick_entries", []))
    merged_cache_path = OUT_DIR / "merged_track4_synth_cache.json"
    merged_cache_path.write_text(json.dumps({"model_id": e0_cache.get("model", base_cache.get("model_id", "qwen")), "search_phrases": merged_sp, "quick_entries": merged_qe}, ensure_ascii=False), encoding="utf-8")

    # Add reload & Malaysian bank/wallet synonym enrichment cleanly onto Phase D EXTRA_SYNONYM_PAIRS
    en_extra = list(pd.EXTRA_SYNONYM_PAIRS) + [
        ("top up touch n go wallet", ("Miscellaneous", "")),
        ("tambah nilai dompet tng", ("Miscellaneous", "")),
        ("reload shopeepay ewallet", ("Miscellaneous", "")),
        ("充值电子钱包", ("Miscellaneous", "")),
        ("tax relief lhdn claimable", ("Taxes & government", "LHDN Income Tax / PCB")),
        ("pelepasan cukai lhdn", ("Taxes & government", "LHDN Income Tax / PCB")),
        ("个税减免申报", ("Taxes & government", "LHDN Income Tax / PCB")),
        ("ev charging gentari", ("Transport", "Petrol & EV Charging")),
        ("caj pengecasan ev", ("Transport", "Petrol & EV Charging")),
        ("klinik pergigian cuci gigi", ("Health & medical", "Dental & Optical")),
        ("yuran pengajian universiti", ("Education", "Higher Education & Tuition")),
    ]

    orig_load_teacher = t4.load_e5_teacher
    orig_build_train = t4.build_training_examples
    orig_eval_ledger = t4.eval_ledger_retrieval
    orig_build_ledgers = t4._build_blind_ledger_and_queries

    e5_cache = {}
    cached_ref = [None, None]

    def cached_e5_loader():
        if cached_ref[0] is None:
            enc_fn, cl_fn = orig_load_teacher()
            def cached_enc(texts, batch_size=96):
                missing = [t for t in texts if t not in e5_cache]
                if missing:
                    vecs = enc_fn(missing, batch_size=batch_size)
                    for txt, v in zip(missing, vecs):
                        e5_cache[txt] = v
                return np.vstack([e5_cache[t] for t in texts]).astype(np.float16) if texts else np.zeros((0, 1024), dtype=np.float16)
            cached_ref[0], cached_ref[1] = cached_enc, cl_fn
        return cached_ref[0], (lambda: None)

    best_run = None
    for seed in [2026, 42, 1337]:
        update_status("E1_SEARCH_SEED", seed=seed)
        stage_tmp = OUT_DIR / f"_tmp_search_seed_{seed}"
        stage_tmp.mkdir(parents=True, exist_ok=True)
        shutil.copy2(merged_cache_path, stage_tmp / "track4_llm_synth_cache.json")

        t4.OUT_DIR = stage_tmp
        t4.STATUS_PATH = stage_tmp / "status.json"
        t4.REPORT_PATH = stage_tmp / "report.json"
        t4.MODEL_BIN_GZ_PATH = stage_tmp / "model.bin.gz"
        t4.SEMANTIC_BLIND_PATH = stage_tmp / "sem_blind.json"
        t4.QUICK_BLIND_PATH = stage_tmp / "qe_blind.json"
        t4.PARITY_VECTORS_PATH = stage_tmp / "parity.json"
        t4.GEN_CACHE_PATH = stage_tmp / "track4_llm_synth_cache.json"
        t4.E5_TEACHER_ID = "intfloat/multilingual-e5-large"
        captured_ledgers = {}

        def capture_ledgers(verified_phrases, val_ents, test_ents):
            res = orig_build_ledgers(verified_phrases, val_ents, test_ents)
            captured_ledgers["val"] = res["val_ledger"]
            captured_ledgers["blind"] = res["blind_ledger"]
            return res

        def augmented_build_train(train_ents, verified_search_phrases, synth_qe, blind_exclude_queries, blind_exclude_qe, seed_inner=20261124):
            ex_q = set(blind_exclude_queries) | frozen_q
            ex_qe = set(blind_exclude_qe) | qe_blind_txt
            res = orig_build_train(train_ents, verified_search_phrases, synth_qe, ex_q, ex_qe, seed=seed)
            docs_by_pair = res["docs_by_pair"]
            pair_pos = list(res["pair_pos"])
            proto_ex = list(res["proto_examples"])
            rng_s = random.Random(seed)
            for syn_q, pair in en_extra:
                if norm_key(syn_q) in ex_q:
                    continue
                pool = docs_by_pair.get(pair)
                pid = t4.PAIR_INDEX.get(pair, -1)
                if not pool or pid < 0:
                    continue
                for d_txt, d_tags in rng_s.sample(pool, min(3, len(pool))):
                    pair_pos.append((syn_q, d_txt, d_tags, pair[0], pair[1], pid, pair, pid))
                proto_ex.append((syn_q, pid))
            res["pair_pos"] = pair_pos
            res["proto_examples"] = proto_ex
            return res

        t4.load_e5_teacher = cached_e5_loader
        t4.build_training_examples = augmented_build_train
        t4._build_blind_ledger_and_queries = capture_ledgers
        random.seed(seed)
        np.random.seed(seed)
        torch.manual_seed(seed)
        if torch.cuda.is_available():
            torch.cuda.manual_seed_all(seed)
        try:
            t4.run_self_test()
            t4.train_and_export()
        finally:
            t4.load_e5_teacher = orig_load_teacher
            t4.build_training_examples = orig_build_train
            t4._build_blind_ledger_and_queries = orig_build_ledgers

        rep_s = load_json(t4.REPORT_PATH)
        val_m = rep_s["val_retrieval"]
        bin_bytes = t4.MODEL_BIN_GZ_PATH.read_bytes()
        md = t4.load_search_bin_gz(bin_bytes)

        if float(val_m.get("ood_fpr", 0.0)) > 0.015 and "val" in captured_ledgers:
            cand_th = max(float(md["sem_th"]), 0.20)
            for sth in np.arange(cand_th, 0.37, 0.01):
                raw_buf = bytearray(gzip.decompress(bin_bytes))
                struct.pack_into(">f", raw_buf, struct.calcsize(">4s5i"), float(round(sth, 3)))
                patched_gz = gzip.compress(bytes(raw_buf), compresslevel=9)
                md_p = t4.load_search_bin_gz(patched_gz)
                m_p = orig_eval_ledger(md_p, captured_ledgers["val"])
                if m_p["ood_fpr"] <= 0.015:
                    rep_s["calibrated_thresholds"]["semanticThreshold"] = float(round(sth, 3))
                    rep_s["val_retrieval"] = m_p
                    rep_s["blind_retrieval"] = orig_eval_ledger(md_p, captured_ledgers["blind"])
                    val_m = m_p
                    t4.MODEL_BIN_GZ_PATH.write_bytes(patched_gz)
                    break

        score = float(val_m["recall_at_5"]) + 0.5 * float(val_m["mrr_at_10"]) - 0.5 * float(val_m["ood_fpr"])
        print(f"[Search v6 seed={seed}] val_score={score:.4f} val_r5={val_m['recall_at_5']:.4f} blind_r5={rep_s['blind_retrieval']['recall_at_5']:.4f} mrr={rep_s['blind_retrieval']['mrr_at_10']:.4f}", flush=True)
        if best_run is None or score > best_run["score"]:
            best_run = {"seed": seed, "score": score, "dir": stage_tmp, "report": rep_s}

    if cached_ref[1] is not None:
        cached_ref[1]()
    e5_cache.clear()
    clear_cuda()

    win_dir = best_run["dir"]
    shutil.copy2(win_dir / "model.bin.gz", OUT_DIR / "moneylens_search_v6.bin.gz")
    shutil.copy2(win_dir / "parity.json", OUT_DIR / "search_v6_parity_vectors.json")
    rep_final = best_run["report"]
    rep_final["winner_seed"] = best_run["seed"]
    rep_final["stage_seconds"] = round(time.perf_counter() - t0, 1)
    rep_final["zero_train_leakage"] = True
    (OUT_DIR / "search_v6_report.json").write_text(json.dumps(rep_final, indent=2, ensure_ascii=False), encoding="utf-8")
    bin_sz = (OUT_DIR / "moneylens_search_v6.bin.gz").stat().st_size
    assert bin_sz < 524_288, f"Search v6 too large: {bin_sz}"
    print(f"[E1 DONE] seed={best_run['seed']} gz={bin_sz:,} B", flush=True)
    return rep_final


# ===========================================================================
# Sub-stage E2: NotificationGate v5 (<= 240 KB, MLNG v1)
# ===========================================================================
def gen_v5_reload_bank_case(rng: random.Random):
    pkg, src_label = rng.choice([
        ("com.maybank2u.life", "MAE by Maybank2u"),
        ("com.cimb2u.octo", "CIMB OCTO MY"),
        ("my.com.publicbank.mypb", "MyPB by Public Bank"),
        ("my.com.rhb.mobilebank", "RHB Mobile Banking"),
        ("my.com.hongleong.connect", "HLB Connect"),
        ("my.com.gxbank.mobile", "GXBank"),
        ("my.com.aeonbank.app", "AEON Bank"),
        ("my.com.rytbank", "Ryt Bank"),
    ])
    wallet = rng.choice(["Touch 'n Go eWallet", "TNG Digital", "TNG eWallet", "ShopeePay", "GrabPay", "Boost eWallet", "BigPay", "Setel"])
    minor = rng.choice([2000, 3000, 5000, 10000, 15000, 20000, rng.randint(1500, 35000)])
    amt = f"RM {minor / 100:.2f}"
    bal = f"RM {rng.randint(25000, 500000) / 100:.2f}"
    lang = rng.choice(["en", "bm", "manglish", "zh"])
    card = rng.choice(["debit card", "credit card", "savings account", "kad debit", "kad kredit", "akaun simpanan"])
    if lang == "en":
        txt = rng.choice([
            f"RM {minor / 100:.2f} deducted from your {src_label} {card} for {wallet} reload. Avail bal: {bal}.",
            f"Transaction of {amt} at {wallet} Auto-Reload approved on your {card}.",
            f"You have topped up {amt} to {wallet} via {src_label} FPX.",
            f"DuitNow top-up of {amt} into {wallet} successful.",
        ])
    elif lang == "bm":
        txt = rng.choice([
            f"Tambah nilai {amt} ke {wallet} berjaya melalui {card} {src_label}. Baki: {bal}.",
            f"Bayaran {amt} kepada {wallet} Reload telah ditolak daripada {card} anda.",
            f"Transaksi {amt} untuk tambah nilai {wallet} berjaya diproses.",
        ])
    elif lang == "manglish":
        txt = rng.choice([
            f"Reload {amt} to {wallet} pakai {src_label} {card} settled! Bal {bal}.",
            f"Auto-reload {wallet} {amt} dah deduct dari {card}.",
        ])
    else:
        txt = rng.choice([
            f"已成功从您的 {src_label} {card} 充值 {amt} 至 {wallet}。余额 {bal}。",
            f"{wallet} 自动充值 {amt} 已完成。",
        ])
    return txt, pkg, src_label, lang, True, "reload", minor


def run_stage_e2_notif_gate_v5():
    import run_track34_notif_gate_v1 as t34
    import run_notif_gate_v2_a100 as ng2
    import run_phased_a100 as pd

    update_status("E2_NOTIF_GATE_V5_START")
    t0 = time.perf_counter()
    print("\n=== [E2] NotificationGate v5 (Fixed Dev Surface Parser + Bank->Wallet Reload + 2-Teacher) ===", flush=True)

    V5_BUCKETS = 5632
    t34.NUM_BUCKETS = V5_BUCKETS

    blind_excl = ng2.load_blind_exclusion_set()
    seen = set(blind_excl)
    dev_pool = []

    # Fixed dev parser: handle track3_dev AND track5_adversarial_dev (surface == "notif_gate", expected_kind == null -> "reject")
    for p, strict_surface in ((Path("/content/track3_dev.json"), False), (Path("/content/track5_adversarial_dev.json"), True)):
        if not p.exists():
            continue
        obj = load_json(p)
        cases = obj.get("cases", []) if isinstance(obj, dict) else obj
        for c in cases:
            if strict_surface and c.get("surface") != "notif_gate":
                continue
            txt = c.get("text") or c.get("raw_text") or ""
            k = norm_key(txt)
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
            })

    # Load E0 synthesized NotificationGate examples
    ng_llm = []
    if NG_SYNTH_PATH.exists():
        with gzip.open(NG_SYNTH_PATH, "rt", encoding="utf-8") as gz:
            for line in gz:
                r = json.loads(line)
                k = norm_key(r["text"])
                if k in blind_excl or k in seen:
                    continue
                if r.get("expected_kind") not in t34.LABEL_TO_ID:
                    continue
                seen.add(k)
                ng_llm.append(r)

    rng = random.Random(20261203)
    rng.shuffle(ng_llm)
    n_llm_dev = min(500, max(200, int(0.12 * len(ng_llm))))
    llm_dev, llm_tr = ng_llm[:n_llm_dev], ng_llm[n_llm_dev:]

    subtypes = [
        ("trap_otp", 0.11),
        ("trap_fail_subtle", 0.19),
        ("trap_fail", 0.08),
        ("trap_bill_promo_pending", 0.12),
        ("real_expense_rail_verbless", 0.13),
        ("real_expense", 0.09),
        ("real_income", 0.07),
        ("real_refund_hard", 0.08),
        ("real_transfer", 0.07),
        ("real_reload_bank", 0.06),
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
                txt, pkg, src_label, lang, cap, kind, amt = gen_v5_reload_bank_case(rng)
            else:
                txt, pkg, src_label, lang, cap, kind, amt = ng2.gen_v2_hard_template_case("train", st, rng)
            k = norm_key(txt)
            if k in seen:
                continue
            seen.add(k)
            rows.append({
                "text": txt, "source": pkg, "source_label": src_label, "lang": lang, "subtype": st,
                "expected_captured": cap, "expected_kind": kind, "expected_amount_minor": amt, "is_llm_paraphrase": False,
            })
        return rows

    train_rows = llm_tr + sample_templates(max(35000, 42000 - len(llm_tr)))
    rng.shuffle(dev_pool)
    dev_pool_keep = dev_pool[:3600]
    dev_rows = dev_pool_keep + llm_dev + sample_templates(max(600, 4500 - len(dev_pool_keep) - len(llm_dev)))
    rng.shuffle(train_rows)
    rng.shuffle(dev_rows)
    assert {norm_key(r["text"]) for r in train_rows}.isdisjoint(blind_excl)
    assert {norm_key(r["text"]) for r in dev_rows}.isdisjoint(blind_excl)
    print(f"[NG5 Data] train={len(train_rows)} dev={len(dev_rows)} dev_rejects={sum(1 for r in dev_rows if r['expected_kind'] == 'reject')}", flush=True)

    z_bge_tr, z_bge_dv, acc_bge = pd.train_ng_teacher("BAAI/bge-m3", train_rows, dev_rows, prefix="")
    z_e5_tr, z_e5_dv, acc_e5 = pd.train_ng_teacher("intfloat/multilingual-e5-large", train_rows, dev_rows, prefix="query: ")

    # Strict teacher sanity gate (>= 0.95 required for fusion; otherwise use stronger passing teacher)
    assert max(acc_bge, acc_e5) >= 0.95, f"NotificationGate teachers failed sanity gate: bge={acc_bge:.4f}, e5={acc_e5:.4f}"
    z_bge_tr_c = z_bge_tr - z_bge_tr.mean(axis=1, keepdims=True)
    z_e5_tr_c = z_e5_tr - z_e5_tr.mean(axis=1, keepdims=True)
    z_bge_dv_c = z_bge_dv - z_bge_dv.mean(axis=1, keepdims=True)
    z_e5_dv_c = z_e5_dv - z_e5_dv.mean(axis=1, keepdims=True)

    if acc_bge >= 0.95 and acc_e5 >= 0.95:
        w_bge, w_e5 = 0.55, 0.45
    elif acc_bge >= acc_e5:
        w_bge, w_e5 = 1.0, 0.0
    else:
        w_bge, w_e5 = 0.0, 1.0
    teacher_z_tr = (w_bge * z_bge_tr_c + w_e5 * z_e5_tr_c).astype(np.float32)
    z_dv_fused = w_bge * z_bge_dv_c + w_e5 * z_e5_dv_c
    dv_y_arr = np.array([t34.LABEL_TO_ID[r["expected_kind"]] for r in dev_rows], dtype=np.int64)
    ens_dev_acc = float(np.mean(np.argmax(z_dv_fused, axis=1) == dv_y_arr))
    print(f"[NG5 Teacher Ensemble] bge={acc_bge:.4f} e5={acc_e5:.4f} weights=({w_bge},{w_e5}) fused_dev={ens_dev_acc:.4f}", flush=True)

    tr_sp, tr_sf, tr_y = t34.precompute_features(train_rows)
    dv_sp, dv_sf, dv_y = t34.precompute_features(dev_rows)
    tr_probs_t = np.exp(teacher_z_tr - teacher_z_tr.max(axis=1, keepdims=True))
    tr_probs_t = tr_probs_t / tr_probs_t.sum(axis=1, keepdims=True)
    gold_p = tr_probs_t[np.arange(len(tr_y)), tr_y]
    sample_w = np.where((np.argmax(teacher_z_tr, axis=1) != tr_y) | (gold_p < 0.72), 1.45, 1.0).astype(np.float32)

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    tr_sf_t = torch.from_numpy(tr_sf).to(device)
    tr_y_t = torch.from_numpy(tr_y).to(device)
    tr_tz_t = torch.from_numpy(teacher_z_tr).to(device)
    tr_sw_t = torch.from_numpy(sample_w).to(device)
    dv_sf_t = torch.from_numpy(dv_sf).to(device)
    cw = torch.tensor([1.50, 1.0, 1.0, 1.12, 1.12, 1.08], device=device)

    best_overall_sc, best_overall_sd = -1.0, None
    for seed in (20261203, 1337):
        torch.manual_seed(seed)
        nr = np.random.default_rng(seed)
        net = ng2.QatNotifGateNet().to(device)
        opt = torch.optim.AdamW(net.parameters(), lr=3e-3, weight_decay=2e-4)
        epochs = 34
        sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, T_max=epochs, eta_min=1e-4)
        best_sc, best_sd = -1.0, None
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
                trap_r = float(np.mean(pr[dv_y == 0] == 0))
                cap_r = float(np.mean(pr[dv_y > 0] > 0))
                kind_r = float(np.mean(pr[dv_y > 0] == dv_y[dv_y > 0]))
                sc = 0.40 * trap_r + 0.35 * cap_r + 0.25 * kind_r
                if sc > best_sc:
                    best_sc = sc
                    best_sd = {k: v.detach().cpu().clone() for k, v in net.state_dict().items()}
        print(f"[NG5 QAT seed={seed}] best_dev_score={best_sc:.4f}", flush=True)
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

    bin_p = OUT_DIR / "moneylens_notif_gate_v5.bin.gz"
    with gzip.open(bin_p, "wb", compresslevel=9) as gz:
        gz.write(buf)
    gz_bytes = bin_p.stat().st_size
    assert gz_bytes <= 245_760, f"NG v5 too large: {gz_bytes}"

    parity_vecs = []
    for i in range(min(100, len(dev_rows))):
        lg, pr = t34.dequantize_forward_single(dv_sp[i], dv_sf[i], model_q, best_temp)
        parity_vecs.append({
            "id": f"ng5-dev-{i}", "text": dev_rows[i]["text"], "source": dev_rows[i]["source"],
            "expected_kind": dev_rows[i]["expected_kind"],
            "logits": [round(float(x), 6) for x in lg], "probs": [round(float(x), 6) for x in pr],
        })
    (OUT_DIR / "notif_gate_v5_parity_vectors.json").write_text(json.dumps(parity_vecs, ensure_ascii=False, indent=2), encoding="utf-8")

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
            "trapRejection": round(float(np.mean(dev_pred[dv_y == 0] == 0)), 4),
            "realCaptureRecall": round(float(np.mean(dev_pred[dv_y > 0] > 0)), 4),
            "realKindExact": round(float(np.mean(dev_pred[dv_y > 0] == dv_y[dv_y > 0])), 4),
        },
        "blind_exclusion_verified": True,
    }
    (OUT_DIR / "notif_gate_v5_report.json").write_text(json.dumps(rep, indent=2, ensure_ascii=False), encoding="utf-8")
    clear_cuda()
    print(f"[E2 DONE] gz={gz_bytes:,} B | dev={json.dumps(rep['dev_metrics_int8'])}", flush=True)
    return rep


# ===========================================================================
# Sub-stage E3: Foundry v8 (MLCL v1 < 980 KB + QAT MLRR v1 < 1.38 MB)
# ===========================================================================
def run_stage_e3_foundry_v8():
    import run_foundry_v4 as f4
    import run_foundry_v5 as f5
    import run_foundry_v6_a100 as f6

    update_status("E3_FOUNDRY_V8_START")
    t_all = time.perf_counter()
    print("\n=== [E3] Foundry v8 (Targeted Gateway/BM/OOD SME Boost) ===", flush=True)

    f6.OUT_DIR = OUT_DIR
    f6.STATUS_PATH = OUT_DIR / "foundry_v8_status.json"
    f6.V5_DATASET_GZ = Path("/content/dataset_malaysian_v5.jsonl.gz")
    f6.HOLDOUT_V3_PATH = Path("/content/holdout_v3.json")
    f6.HOLDOUT_V4_PATH = Path("/content/holdout_v4.json")
    f6.V5_HARD_TEST_PATH = Path("/content/v5_hard_test.json")
    f6.OOD_MISC_TEST_PATH = Path("/content/ood_misc_test.json")
    f6.TEACHER_CACHE_PATH = OUT_DIR / "teacher_logits_v8.npz"
    f6.S1_HOLD_BIN_GZ = OUT_DIR / "moneylens_classifier_v8_holdout.bin.gz"
    f6.S1_PROD_BIN_GZ = OUT_DIR / "moneylens_classifier_v8.bin.gz"
    f6.S2_HOLD_BIN_GZ = OUT_DIR / "moneylens_reranker_v8_holdout.bin.gz"
    f6.S2_PROD_BIN_GZ = OUT_DIR / "moneylens_reranker_v8.bin.gz"
    f6.PARITY_PATH = OUT_DIR / "foundry_v8_parity_vectors.json"
    f6.REPORT_PATH = OUT_DIR / "foundry_v8_report.json"

    v3_h = load_json(f6.HOLDOUT_V3_PATH)
    v4_h = load_json(f6.HOLDOUT_V4_PATH)
    v5_hard_rows = load_json(f6.V5_HARD_TEST_PATH)
    ood_test_rows = load_json(f6.OOD_MISC_TEST_PATH)

    base_samples = f5.read_jsonl_any(f6.V5_DATASET_GZ)
    base_splits = f5.build_v5_splits(base_samples, v3_h, v4_h)
    v6_rows = f5.read_jsonl_any(Path("/content/v6_synth.jsonl.gz")) if Path("/content/v6_synth.jsonl.gz").exists() else []
    v7_rows = f5.read_jsonl_any(Path("/content/v7_synth.jsonl.gz")) if Path("/content/v7_synth.jsonl.gz").exists() else []
    e0_all = f5.read_jsonl_any(FOUNDRY_SYNTH_PATH) if FOUNDRY_SYNTH_PATH.exists() else []
    e0_in = [r for r in e0_all if r.get("edge_case") != "ood_misc"]
    e0_ood = [r for r in e0_all if r.get("edge_case") == "ood_misc"]

    hold_texts = {norm_key(r["raw_text"]) for r in (v3_h + v4_h + v5_hard_rows + ood_test_rows)}
    for r in v6_rows + v7_rows + e0_in + e0_ood:
        assert norm_key(r["raw_text"]) not in hold_texts, "Synthetic row collided with holdout!"

    all_synth = v6_rows + v7_rows + e0_in
    samples = list(base_samples) + all_synth
    splits = dict(base_splits)
    splits["train_idx"] = list(base_splits["train_idx"]) + list(range(len(base_samples), len(samples)))

    base_ood_train, base_ood_cal, _ = f5.build_ood_misc_split(n_train=900, n_cal=120, n_test=200, seed=20261123)
    rng_ood = random.Random(20261203)
    rng_ood.shuffle(e0_ood)
    n_ood_cal_extra = min(120, int(0.10 * len(e0_ood)))
    ood_cal = list(base_ood_cal) + e0_ood[:n_ood_cal_extra]
    ood_train = list(base_ood_train) + e0_ood[n_ood_cal_extra:]
    print(f"[Foundry v8] base={len(base_samples)} v6={len(v6_rows)} v7={len(v7_rows)} v8_in={len(e0_in)} train={len(splits['train_idx'])} ood_tr={len(ood_train)} ood_cal={len(ood_cal)}", flush=True)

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
        clear_cuda()

    def _build_v8_weights(train_rows, clean_rows, ens_both_clean):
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
                0.75 if r.get("edge_case") == "ood_misc" else (
                    (0.25 if (i < n_clean and downweight_mask[i]) else 1.0)
                    * (1.8 if r["source_type"] == "thermal_receipt" else 1.0)
                    * (1.5 if r.get("edge_case") == "seed_v3" else 1.0)
                    * (1.25 if str(r.get("edge_case", "")).startswith("v6_") else 1.0)
                    * (1.8 if str(r.get("edge_case", "")).startswith("v7_") else 1.0)
                    * (2.1 if str(r.get("edge_case", "")).startswith("v8_") else 1.0)
                )
                for i, r in enumerate(train_rows)
            ],
            dtype=np.float32,
        )
        # Boost raw-only and surface views compared to clean merchant (since real notifications & v5_hard_test lack clean catalog names)
        sw_4x = np.concatenate([base_sw * 0.90, base_sw * 1.15, base_sw * 0.95, base_sw * 0.70])
        return base_sw, sw_4x, int(np.sum(downweight_mask))

    f6._build_stage1_weights = _build_v8_weights
    s1_bundle = f6.run_stage1_v6(samples, splits, ens_both, ens_raw, ood_train)

    f5.stage1_predict_rows = lambda exp, vb_arg, rows_mt: f6.mlcl_predict_rows_batch(exp, vb_arg, rows_mt, f6.CLASSES_75)
    f5.RERANKER_HOLDOUT_GZ = f6.S2_HOLD_BIN_GZ
    hold_s2 = f5.train_stage2_reranker(s1_bundle, samples, splits, ens_both, ens_raw, ood_train, ood_cal, s1_drop_rate=0.45)

    update_status("V8_TRAINING_FULL_PROD")
    prod_idx = list(splits["train_idx"]) + list(splits["cal_idx"])
    clean_prod_rows = [samples[i] for i in prod_idx]
    prod_rows = clean_prod_rows + list(ood_train) + list(ood_cal)
    base_sw_p, sw_4p, _ = _build_v8_weights(prod_rows, clean_prod_rows, ens_both[prod_idx])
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
    f5.RERANKER_HOLDOUT_GZ = OUT_DIR / "_tmp_prod_v8_s2.bin.gz"
    prod_s2 = f5.train_stage2_reranker(prod_s1_bundle, samples, full_splits, ens_both, ens_raw, [], ood_cal, s1_drop_rate=0.45)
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
        "v8_ood_kept": len(e0_ood),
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
    clear_cuda()
    print("[E3 DONE] Foundry v8:", json.dumps(rep), flush=True)
    return rep


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--only-e3", action="store_true")
    args = parser.parse_args()
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    t_all = time.perf_counter()
    summary = {"errors": {}}

    if args.only_e3:
        assert FOUNDRY_SYNTH_PATH.exists(), f"Missing cached synthesis file: {FOUNDRY_SYNTH_PATH}"
        stages = (("stage_e3_foundry_v8", run_stage_e3_foundry_v8),)
    else:
        try:
            summary["stage_e0_synth"] = run_stage_e0_qwen_synthesis()
        except Exception as exc:
            traceback.print_exc()
            summary["errors"]["stage_e0"] = repr(exc)
            SUMMARY_REPORT_PATH.write_text(json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8")
            update_status("ERROR", error=f"E0 failed: {exc}")
            raise
        stages = (
            ("stage_e1_search_v6", run_stage_e1_search_v6),
            ("stage_e2_notif_gate_v5", run_stage_e2_notif_gate_v5),
            ("stage_e3_foundry_v8", run_stage_e3_foundry_v8),
        )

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
        raise RuntimeError(f"Phase E stage(s) failed: {summary['errors']}")
    update_status("DONE", total_seconds=summary["total_seconds"], errors=list(summary["errors"].keys()))
    print(f"\nPHASE E RUN DONE in {summary['total_seconds']}s! errors={list(summary['errors'].keys())}", flush=True)


if __name__ == "__main__":
    main()

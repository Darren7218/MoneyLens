#!/usr/bin/env python3
"""
Dev-only threshold calibrator for SemanticSearch v6 (MLSS v2 header offsets 24..40).
Never reads blind test files for calibration; evaluates strictly on dev/val ledgers & dev quick-entry phrases,
with zero-leakage assertions against blind queries.
"""
import argparse
import gzip
import json
import random
import shutil
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

COLAB_DIR = Path(__file__).resolve().parent
REPO_ROOT = COLAB_DIR.parent
sys.path.insert(0, str(COLAB_DIR))
import eval_phasee_java as ep
import run_track4_foundry_v1 as t4


def build_dev_benchmarks(seed: int = 20261205):
    blind_sem = json.loads((COLAB_DIR / "outputs_track4_v1/semantic_search_blind_test.json").read_text(encoding="utf-8"))
    blind_qe = json.loads((COLAB_DIR / "outputs_track4_v1/quick_entry_blind_test.json").read_text(encoding="utf-8"))
    blind_q_set = {q["query"].strip().lower() for q in blind_sem["queries"] + blind_sem["ood_queries"]}
    blind_qe_set = {c["text"].strip().lower() for c in blind_qe["cases"]}

    synth_cache = json.loads((COLAB_DIR / "outputs_track4_v1/track4_llm_synth_cache.json").read_text(encoding="utf-8"))
    _, val_ents, test_ents = t4._pick_entity_banks()
    ledgers = t4._build_blind_ledger_and_queries(synth_cache.get("search_phrases", []), val_ents, test_ents)
    val_ledger = ledgers["val_ledger"]
    val_queries = [q for q in val_ledger["queries"] if q["query"].strip().lower() not in blind_q_set]

    # Dev OOD stress queries (weather, coding, recipes, sports, generic chitchat; disjoint from blind_q_set)
    dev_ood_pool = [
        "what is the weather forecast in kuala lumpur tomorrow",
        "how to bake chocolate chip cookies without butter",
        "python pandas dataframe merge left join syntax",
        "fifa world cup 2026 stadium list schedule",
        "cuaca hujan di pulau pinang hujung minggu ini",
        "cara masak nasi lemak sambal sedap mudah",
        "jadual waktu berbuka puasa selangor 2026",
        "harga emas 916 hari ini kedai emas",
        "best hiking trails near bukit kiara morning",
        "how many calories in one plate char kway teow",
        "android recyclerview diffutil example java",
        "minggu depan ada cuti umum malaysia ke",
        "resipi ayam masak merah kenduri kahwin",
        "cara kira bmi berat badan ideal dewasa",
        "siapa menang perlawanan badminton semalam",
        "今天吉隆坡会下雨吗 天气预报",
        "Python 如何读取 gzip 压缩文件",
        "槟城哪里有好玩的景点推荐",
        "怎么煮正宗肉骨茶 药材配方",
        "苹果手机怎么截屏 快捷键",
        "macam mana nak tukar password wifi rumah",
        "tolong bagi lirik lagu negaraku penuh",
        "distance from kuala lumpur to ipoh by car",
        "check public holiday selangor 2026 calendar",
        "cara tanam pokok cili dalam pasu",
        "java hashmap vs concurrenthashmap performance",
        "what time does klia ekspres last train depart",
        "best gaming laptop under 5000 specs",
        "症状 发烧 喉咙痛 吃什么药比较好",
        "terjemah perkataan ini ke bahasa inggeris",
    ]
    dev_oods = [q for q in dev_ood_pool if q.strip().lower() not in blind_q_set] + [
        x["query"] for x in val_ledger.get("ood_queries", []) if x["query"].strip().lower() not in blind_q_set
    ]

    # Dev quick-entry cases from val_ents & CONCEPT_SEED_BANK (strictly disjoint from blind_qe_set)
    rng = random.Random(seed)
    qe_dev = []
    for (cat, sub), lg_map in t4.CONCEPT_SEED_BANK.items():
        if cat in ("Salary", "Other income", "Transfers & top-up"):
            continue
        for lg in ("en", "bm", "mg", "zh"):
            for phr in lg_map.get(lg, []):
                amt = rng.choice(["8.50", "15", "24.90", "45", "68.00", "120"])
                txt = f"{phr} {amt} tng" if lg != "zh" else f"{phr} {amt}块"
                if txt.strip().lower() in blind_qe_set:
                    continue
                qe_dev.append({"text": txt, "expected_category": cat})
    for (cat, sub), ents in val_ents.items():
        if not ents or cat in ("Salary", "Other income", "Transfers & top-up"):
            continue
        for ent in ents[:2]:
            txt = f"{ent} RM 25.00 mae"
            if txt.strip().lower() not in blind_qe_set:
                qe_dev.append({"text": txt, "expected_category": cat})

    return val_ledger, val_queries, dev_oods, qe_dev


def patch_mlss_header(raw_bytes: bytes, sem_th: float, sem_mg: float, cls_th: float, cls_mg: float) -> bytes:
    buf = bytearray(raw_bytes)
    struct.pack_into(">ffff", buf, 24, float(sem_th), float(sem_mg), float(cls_th), float(cls_mg))
    return gzip.compress(bytes(buf), compresslevel=9)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--in-bin", default=str(COLAB_DIR / "outputs_phasee/moneylens_search_v6.bin.gz"))
    parser.add_argument("--out-bin", default=str(COLAB_DIR / "outputs_phasef/moneylens_search_v6_cal.bin.gz"))
    args = parser.parse_args()

    raw = gzip.decompress(Path(args.in_bin).read_bytes())
    magic, ver, nb, ed, hd, np_, sem0, mg0, cls0, cmg0 = struct.unpack_from(">4siiiiiffff", raw, 0)
    assert magic == b"MLSS" and ver == 2, f"Unexpected MLSS header: {magic} v{ver}"
    print(f"Loaded {args.in_bin}: semTh={sem0:.4f} semMg={mg0:.4f} clsTh={cls0:.4f} clsMg={cmg0:.4f}")

    val_ledger, val_queries, dev_oods, qe_dev = build_dev_benchmarks()
    print(f"Dev split: val_queries={len(val_queries)}, dev_oods={len(dev_oods)}, qe_dev={len(qe_dev)}")

    java_src = r"""
import app.moneylens.*;
import org.json.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.*;

public class CalibEval {
  public static void main(String[] args) throws Exception {
    Path assets = Paths.get(args[0]);
    MlClassifier.loadFromPath(assets.resolve("moneylens_classifier.bin.gz"));
    MlNeuralReranker.loadFromPath(assets.resolve("moneylens_reranker.bin.gz"));
    MerchantCanonicalizer.loadFromPath(assets.resolve("moneylens_merchant_canon.bin.gz"));
    JSONObject data = new JSONObject(Files.readString(Paths.get(args[1]), StandardCharsets.UTF_8));
    LocalDate today = LocalDate.parse(data.getString("today"));
    JSONObject state = Ledger.initial()
        .put("accounts", data.getJSONArray("accounts"))
        .put("transactions", data.getJSONArray("transactions"));
    JSONArray queries = data.getJSONArray("queries");
    JSONArray oods = data.getJSONArray("oods");
    JSONArray qes = data.getJSONArray("qe");

    String mode = args[2];
    for (int a = 3; a < args.length; a++) {
      SemanticSearch.loadFromPath(Paths.get(args[a]));
      if ("search".equals(mode)) {
        int hit5 = 0, hit10 = 0, oodFp = 0;
        double mrr = 0.0;
        for (int i = 0; i < queries.length(); i++) {
          JSONObject q = queries.getJSONObject(i);
          Set<String> gold = new HashSet<>();
          JSONArray g = q.getJSONArray("relevant_ids");
          for (int j = 0; j < g.length(); j++) gold.add(g.getString(j));
          JSONArray ids = Finance.searchTransactions(state, q.getString("query"), "all", null, today).getJSONArray("ids");
          int rank = -1;
          for (int k = 0; k < Math.min(10, ids.length()); k++) {
            if (gold.contains(ids.getString(k))) { rank = k + 1; break; }
          }
          if (rank > 0) {
            hit10++;
            if (rank <= 5) hit5++;
            mrr += 1.0 / rank;
          }
        }
        for (int i = 0; i < oods.length(); i++) {
          JSONArray ids = Finance.searchTransactions(state, oods.getString(i), "all", null, today).getJSONArray("ids");
          if (ids.length() > 0) oodFp++;
        }
        System.out.printf("%s|%.4f|%.4f|%.4f|%.4f|%d%n",
            Paths.get(args[a]).getFileName(), hit5 / (double) queries.length(), hit10 / (double) queries.length(),
            mrr / queries.length(), oodFp / (double) oods.length(), oodFp);
      } else {
        int qeOk = 0;
        for (int i = 0; i < qes.length(); i++) {
          JSONObject qc = qes.getJSONObject(i);
          JSONObject parsed = Extras.parseQuickEntry(state, qc.getString("text"), today);
          if (parsed != null && qc.getString("expected_category").equals(parsed.optString("category", ""))) qeOk++;
        }
        System.out.printf("%s|%.4f%n", Paths.get(args[a]).getFileName(), qeOk / (double) qes.length());
      }
    }
  }
}
"""
    with tempfile.TemporaryDirectory() as td:
        tdp = Path(td)
        dev_json = tdp / "dev_bench.json"
        dev_json.write_text(json.dumps({
            "today": val_ledger["today"],
            "accounts": val_ledger["accounts"],
            "transactions": val_ledger["transactions"],
            "queries": val_queries,
            "oods": dev_oods,
            "qe": qe_dev,
        }, ensure_ascii=False), encoding="utf-8")
        (tdp / "CalibEval.java").write_text(java_src, encoding="utf-8")
        jar = ep.find_json_jar()
        sources = [str(p) for p in (REPO_ROOT / "app/src/main/java/app/moneylens").glob("*.java") if p.stem in {
            "Ledger", "Finance", "Extras", "PaymentParser", "ReceiptParser", "ReceiptFieldTagger",
            "MlClassifier", "MlNeuralReranker", "MerchantCanonicalizer", "NotificationGate",
            "SemanticSearch", "PersonalAdapter", "Crypto", "BackupArchive", "CsvImport", "WidgetModel"
        }] + [str(tdp / "CalibEval.java")]
        subprocess.run(["javac", "-encoding", "UTF-8", "-cp", str(jar), "-d", str(tdp), *sources], check=True)

        # 1. Sweep semTh on dev retrieval + dev OOD
        sem_cands = []
        for sth in [0.188, 0.225, 0.235, 0.245, 0.250, 0.255, 0.265]:
            p = tdp / f"sem_{int(round(sth*1000))}.bin.gz"
            p.write_bytes(patch_mlss_header(raw, sth, mg0, cls0, cmg0))
            sem_cands.append((sth, str(p)))

        res_s = subprocess.run(
            ["java", "-cp", f"{tdp};{jar}", "CalibEval", str(REPO_ROOT / "app/src/main/assets"), str(dev_json), "search", *[c[1] for c in sem_cands]],
            capture_output=True, text=True,
        )
        if res_s.returncode != 0:
            raise RuntimeError(f"Search sweep failed:\n{res_s.stdout}\n{res_s.stderr}")
        best_sem = None
        for ln, (sth, _) in zip(res_s.stdout.strip().splitlines(), sem_cands):
            _, r5, r10, mrr, ood_fpr, ood_n = ln.split("|")
            r5, r10, mrr, ood_fpr, ood_n = float(r5), float(r10), float(mrr), float(ood_fpr), int(ood_n)
            print(f"  [sem] th={sth:.3f} -> val_r5={r5:.4f} r10={r10:.4f} mrr={mrr:.4f} dev_ood={ood_fpr:.4f}({ood_n})")
            sc = -2.0 * ood_fpr + 1.0 * r5 + 0.5 * r10 + 0.3 * mrr - (0.04 if sth < 0.245 else 0.0)
            # On exact tie, prefer balanced 0.250 over aggressive 0.265
            tie = -abs(sth - 0.250)
            row = (sc, tie, sth, r5, r10, mrr, ood_fpr, ood_n)
            if best_sem is None or row > best_sem:
                best_sem = row

        # 2. Sweep clsTh / clsMg on dev quick entry (tied accuracy prefers higher clsTh to delegate uncertain cases to Foundry v6)
        qe_cands = []
        for cth, cmg in [(0.24, 0.02), (0.36, 0.05), (0.42, 0.06), (0.50, 0.08), (0.56, 0.08), (0.62, 0.10), (0.75, 0.15)]:
            p = tdp / f"qe_{int(round(cth*100))}_{int(round(cmg*100))}.bin.gz"
            p.write_bytes(patch_mlss_header(raw, best_sem[2], mg0, cth, cmg))
            qe_cands.append((cth, cmg, str(p)))

        res_q = subprocess.run(
            ["java", "-cp", f"{tdp};{jar}", "CalibEval", str(REPO_ROOT / "app/src/main/assets"), str(dev_json), "qe", *[c[2] for c in qe_cands]],
            capture_output=True, text=True,
        )
        if res_q.returncode != 0:
            raise RuntimeError(f"QE sweep failed:\n{res_q.stdout}\n{res_q.stderr}")
        best_qe = None
        for ln, (cth, cmg, _) in zip(res_q.stdout.strip().splitlines(), qe_cands):
            _, qe_acc = ln.split("|")
            qe_acc = float(qe_acc)
            print(f"  [qe] cls={cth:.2f} mg={cmg:.2f} -> qe_dev={qe_acc:.4f}")
            row = (qe_acc, cth, cmg)
            if best_qe is None or row > best_qe:
                best_qe = row

        _, _, sth, r5, r10, mrr, ood_fpr, ood_n = best_sem
        qe_acc, cth, cmg = best_qe
        out_p = Path(args.out_bin)
        out_p.parent.mkdir(parents=True, exist_ok=True)
        out_p.write_bytes(patch_mlss_header(raw, sth, mg0, cth, cmg))
        print(f"\nSELECTED DEV WINNER: semTh={sth:.3f} clsTh={cth:.2f} clsMg={cmg:.2f} -> val_r5={r5:.4f} r10={r10:.4f} mrr={mrr:.4f} dev_ood={ood_fpr:.4f}({ood_n}) qe_dev={qe_acc:.4f}")
        print(f"Wrote {out_p} ({out_p.stat().st_size:,} B)")


if __name__ == "__main__":
    main()

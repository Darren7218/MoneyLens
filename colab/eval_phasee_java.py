#!/usr/bin/env python3
"""Self-contained Pure-Java Blind Benchmark & Parity Evaluator for Phase E Asset Promotion."""
import argparse
import json
import os
import subprocess
import sys
import tempfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
COLAB_DIR = REPO_ROOT / "colab"
ASSETS_DIR = REPO_ROOT / "app" / "src" / "main" / "assets"

JAVA_SRC = r"""
package app.moneylens;

import org.json.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.*;

public final class PhaseEJavaEval {
  private static void loadAssets(Path assets) throws Exception {
    Path pCl = Files.exists(assets.resolve("moneylens_classifier.bin.gz"))
        ? assets.resolve("moneylens_classifier.bin.gz")
        : assets.resolve("moneylens_classifier.json.gz");
    MlClassifier.loadFromPath(pCl);
    MlNeuralReranker.loadFromPath(assets.resolve("moneylens_reranker.bin.gz"));
    MerchantCanonicalizer.loadFromPath(assets.resolve("moneylens_merchant_canon.bin.gz"));
    NotificationGate.loadFromPath(assets.resolve("moneylens_notif_gate.bin.gz"));
    ReceiptFieldTagger.loadFromPath(assets.resolve("moneylens_receipt_tagger.json.gz"));
    SemanticSearch.loadFromPath(assets.resolve("moneylens_search.bin.gz"));
  }

  private static String norm(String s) {
    return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
  }

  private static boolean merchMatches(String exp, String got) {
    String a = norm(exp), b = norm(got);
    if (a.isEmpty() || b.isEmpty()) return false;
    if (a.equals(b) || a.contains(b) || b.contains(a)) return true;
    String[] ta = a.split("\\s+"), tb = b.split("\\s+");
    Set<String> sa = new HashSet<>(Arrays.asList(ta));
    int hit = 0;
    for (String w : tb) if (w.length() >= 3 && sa.contains(w)) hit++;
    return hit >= Math.max(1, Math.min(ta.length, tb.length) / 2 + 1);
  }

  private static long myrToMinor(String s) {
    if (s == null || s.trim().isEmpty()) return 0L;
    try { return Ledger.minor(s.trim().replace(",", "")); } catch (Exception e) { return 0L; }
  }

  private static JSONObject evalClassifierDataset(Path path, boolean isHoldoutFormat) throws Exception {
    JSONArray arr = new JSONArray(Files.readString(path, StandardCharsets.UTF_8));
    int n = arr.length(), parsed = 0;
    int bothCat = 0, bothSub = 0, rawCat = 0, rawSub = 0;
    Map<String, int[]> byEdge = new LinkedHashMap<>();
    for (int i = 0; i < n; i++) {
      JSONObject r = arr.getJSONObject(i);
      String raw = r.optString("raw_text", "");
      String merch = r.optString("expected_merchant", "");
      String tCat = isHoldoutFormat ? r.optString("true_category", "") : r.optString("category", "");
      String tSub = isHoldoutFormat ? r.optString("true_subcategory", "") : r.optString("subcategory", "");
      String ec = r.optString("edge_case", "unknown");
      JSONObject p = PaymentParser.parse(raw, "bank_notification");
      if (p != null) parsed++;
      String[] cBoth = PaymentParser.classify(merch, "", raw);
      String[] cRaw = PaymentParser.classify("", "", raw);
      boolean okCatB = tCat.equals(cBoth[0]);
      boolean okSubB = okCatB && (tSub.isEmpty() || tSub.equals(cBoth[1]));
      boolean okCatR = tCat.equals(cRaw[0]);
      boolean okSubR = okCatR && (tSub.isEmpty() || tSub.equals(cRaw[1]));
      if (okCatB) bothCat++;
      if (okSubB) bothSub++;
      if (okCatR) rawCat++;
      if (okSubR) rawSub++;
      int[] eb = byEdge.computeIfAbsent(ec, _k -> new int[3]);
      eb[0]++;
      if (okCatB) eb[1]++;
      if (okCatR) eb[2]++;
    }
    JSONObject edges = new JSONObject();
    for (Map.Entry<String, int[]> e : byEdge.entrySet()) {
      int[] v = e.getValue();
      edges.put(e.getKey(), new JSONObject()
          .put("n", v[0])
          .put("with_merch_cat_acc", Math.round(10000.0 * v[1] / Math.max(1, v[0])) / 10000.0)
          .put("raw_only_cat_acc", Math.round(10000.0 * v[2] / Math.max(1, v[0])) / 10000.0));
    }
    return new JSONObject()
        .put("n", n)
        .put("parsed_rate", Math.round(10000.0 * parsed / Math.max(1, n)) / 10000.0)
        .put("with_merch_cat_acc", Math.round(10000.0 * bothCat / Math.max(1, n)) / 10000.0)
        .put("with_merch_subcat_acc", Math.round(10000.0 * bothSub / Math.max(1, n)) / 10000.0)
        .put("raw_only_cat_acc", Math.round(10000.0 * rawCat / Math.max(1, n)) / 10000.0)
        .put("raw_only_subcat_acc", Math.round(10000.0 * rawSub / Math.max(1, n)) / 10000.0)
        .put("by_edge_case", edges);
  }

  private static JSONObject evalOodMisc(Path path) throws Exception {
    JSONArray arr = new JSONArray(Files.readString(path, StandardCharsets.UTF_8));
    int n = arr.length(), absBoth = 0, absRaw = 0;
    for (int i = 0; i < n; i++) {
      JSONObject r = arr.getJSONObject(i);
      String raw = r.optString("raw_text", "");
      String merch = r.optString("expected_merchant", "");
      if ("Miscellaneous".equals(PaymentParser.classify(merch, "", raw)[0])) absBoth++;
      if ("Miscellaneous".equals(PaymentParser.classify("", "", raw)[0])) absRaw++;
    }
    return new JSONObject()
        .put("n", n)
        .put("abstention_with_merch", Math.round(10000.0 * absBoth / Math.max(1, n)) / 10000.0)
        .put("abstention_raw_only", Math.round(10000.0 * absRaw / Math.max(1, n)) / 10000.0);
  }

  private static JSONObject evalTrack3Blind(Path path) throws Exception {
    JSONArray cases = new JSONObject(Files.readString(path, StandardCharsets.UTF_8)).getJSONArray("cases");
    int trapN = 0, trapOk = 0, realN = 0, realCap = 0, realKind = 0, realAmt = 0, falseCap = 0;
    Map<String, int[]> bySub = new LinkedHashMap<>();
    Map<String, int[]> byLang = new LinkedHashMap<>();
    for (int i = 0; i < cases.length(); i++) {
      JSONObject c = cases.getJSONObject(i);
      String txt = c.getString("text");
      String src = c.optString("source", "");
      String sub = c.optString("subtype", "unknown");
      String lang = c.optString("lang", "unknown");
      boolean expCap = c.getBoolean("expected_captured");
      String expKind = c.optString("expected_kind", "reject");
      long expAmt = c.optLong("expected_amount_minor", 0L);

      JSONObject d = PaymentParser.parse(txt, src);
      boolean gotCap = d != null;
      String gotKind = gotCap ? d.optString("kind", "expense") : "reject";
      long gotAmt = gotCap ? d.optLong("primaryAmount", d.optLong("amount", 0L)) : 0L;

      boolean strictOk = expCap ? (gotCap && expKind.equals(gotKind)) : !gotCap;
      boolean capRejOk = expCap ? gotCap : !gotCap;

      if (!expCap) {
        trapN++;
        if (!gotCap) trapOk++;
        else falseCap++;
      } else {
        realN++;
        if (gotCap) {
          realCap++;
          if (expKind.equals(gotKind)) realKind++;
          if (expAmt > 0 && gotAmt == expAmt) realAmt++;
        }
      }
      int[] sb = bySub.computeIfAbsent(sub, _k -> new int[3]);
      sb[0]++; if (strictOk) sb[1]++; if (capRejOk) sb[2]++;
      String lk = lang + ":" + (expCap ? "real" : "trap");
      int[] lb = byLang.computeIfAbsent(lk, _k -> new int[3]);
      lb[0]++; if (strictOk) lb[1]++; if (capRejOk) lb[2]++;
    }
    JSONObject subs = new JSONObject();
    for (Map.Entry<String, int[]> e : bySub.entrySet()) {
      int[] v = e.getValue();
      subs.put(e.getKey(), new JSONObject()
          .put("n", v[0])
          .put("strictRate", Math.round(10000.0 * v[1] / Math.max(1, v[0])) / 10000.0)
          .put("capOrRejRate", Math.round(10000.0 * v[2] / Math.max(1, v[0])) / 10000.0));
    }
    JSONObject langs = new JSONObject();
    for (Map.Entry<String, int[]> e : byLang.entrySet()) {
      int[] v = e.getValue();
      langs.put(e.getKey(), new JSONObject()
          .put("n", v[0])
          .put("strictRate", Math.round(10000.0 * v[1] / Math.max(1, v[0])) / 10000.0)
          .put("capOrRejRate", Math.round(10000.0 * v[2] / Math.max(1, v[0])) / 10000.0));
    }
    double precision = (realCap + falseCap) > 0 ? 1.0 * realCap / (realCap + falseCap) : 1.0;
    return new JSONObject()
        .put("trapCount", trapN)
        .put("realCount", realN)
        .put("trapRejection", Math.round(10000.0 * trapOk / Math.max(1, trapN)) / 10000.0)
        .put("realCaptureRecall", Math.round(10000.0 * realCap / Math.max(1, realN)) / 10000.0)
        .put("capturePrecision", Math.round(10000.0 * precision) / 10000.0)
        .put("realKindExact", Math.round(10000.0 * realKind / Math.max(1, realN)) / 10000.0)
        .put("realAmountExact", Math.round(10000.0 * realAmt / Math.max(1, realN)) / 10000.0)
        .put("bySubtype", subs)
        .put("byLang", langs);
  }

  private static JSONObject evalTrack5Blind(Path path) throws Exception {
    JSONArray cases = new JSONObject(Files.readString(path, StandardCharsets.UTF_8)).getJSONArray("cases");
    int ngTrapN = 0, ngTrapOk = 0, ngRealN = 0, ngCapOk = 0, ngKindOk = 0, ngAmtOk = 0;
    int prOodN = 0, prOodOk = 0, prMultiN = 0, prMultiOk = 0, prRcptN = 0, prRcptOk = 0;
    int taxClaimN = 0, taxClaimOk = 0, taxNonN = 0, taxNonOk = 0;
    int qsQeN = 0, qsAmtOk = 0, qsKindOk = 0, qsAcctOk = 0, qsOodN = 0, qsOodFp = 0;
    int tdTrueN = 0, tdTrueOk = 0, tdNonN = 0, tdNonOk = 0;

    JSONObject emptyS = Ledger.initial();
    emptyS.put("accounts", new JSONArray()
        .put(new JSONObject().put("id", "cash").put("name", "Cash").put("type", "cash"))
        .put(new JSONObject().put("id", "tng").put("name", "Touch 'n Go eWallet").put("type", "wallet"))
        .put(new JSONObject().put("id", "mae").put("name", "MAE by Maybank2u").put("type", "bank"))
        .put(new JSONObject().put("id", "cimb").put("name", "CIMB OCTO").put("type", "bank"))
        .put(new JSONObject().put("id", "gxbank").put("name", "GXBank").put("type", "bank"))
        .put(new JSONObject().put("id", "shopeepay").put("name", "ShopeePay").put("type", "wallet")));
    Ledger.migrate(emptyS);

    for (int i = 0; i < cases.length(); i++) {
      JSONObject c = cases.getJSONObject(i);
      String surf = c.getString("surface");
      String sub = c.optString("subtype", "");
      if ("notif_gate".equals(surf)) {
        boolean expCap = c.getBoolean("expected_captured");
        String src = c.optString("package", c.optString("source", ""));
        JSONObject d = PaymentParser.parse(c.getString("text"), src);
        if (!expCap) {
          ngTrapN++;
          if (d == null) ngTrapOk++;
        } else {
          ngRealN++;
          if (d != null) {
            ngCapOk++;
            String ek = c.optString("expected_kind", "expense");
            if (ek.isEmpty() || ek.equals(d.optString("kind", ""))) ngKindOk++;
            long ea = c.optLong("expected_amount_minor", 0L);
            if (ea == 0L || d.optLong("primaryAmount", d.optLong("amount", 0L)) == ea) ngAmtOk++;
          }
        }
      } else if ("parser_receipt".equals(surf)) {
        if ("ood_misc".equals(sub)) {
          prOodN++;
          String[] cs = PaymentParser.classify(c.optString("merchant", ""), "", c.optString("text", ""));
          if ("Miscellaneous".equals(cs[0])) prOodOk++;
        } else if ("multi_amount".equals(sub)) {
          prMultiN++;
          JSONObject d = PaymentParser.parse(c.getString("text"), c.optString("source", "CIMB"));
          if (d != null && d.optLong("primaryAmount", d.optLong("amount", 0L)) == c.getLong("expected_amount_minor")) prMultiOk++;
        } else if ("receipt_ocr".equals(sub)) {
          prRcptN++;
          JSONObject r = ReceiptParser.parse(c.getString("text"));
          if (r != null && r.optLong("amount", 0L) == c.getLong("expected_amount_minor")) prRcptOk++;
        }
      } else if ("lhdn_tax".equals(surf)) {
        boolean exp = c.getBoolean("expected_claimable");
        String bkt = Finance.taxReliefBucket(c.getJSONObject("tx"));
        if (exp) { taxClaimN++; if (!bkt.isEmpty()) taxClaimOk++; }
        else { taxNonN++; if (bkt.isEmpty()) taxNonOk++; }
      } else if ("quick_search".equals(surf)) {
        if (sub.startsWith("search_ood")) {
          qsOodN++;
          JSONObject res = Finance.searchTransactions(emptyS, c.optString("query", c.optString("text", "")), "all", new JSONObject(), LocalDate.parse(c.optString("today", "2026-11-25")));
          if (res.getJSONArray("ids").length() > 0) qsOodFp++;
        } else {
          qsQeN++;
          JSONObject q = Extras.parseQuickEntry(emptyS, c.getString("text"), LocalDate.parse(c.optString("today", "2026-11-25")));
          if (q != null) {
            if (q.optLong("amountMinor", 0L) == c.optLong("expected_amount_minor", -1L)) qsAmtOk++;
            if (c.optString("expected_kind", "").equals(q.optString("kind", ""))) qsKindOk++;
            String ea = c.optString("expected_account", "");
            if (ea.isEmpty() || q.optString("accountHint", q.optString("account", "")).toLowerCase(Locale.ROOT).contains(ea.toLowerCase(Locale.ROOT))) qsAcctOk++;
          }
        }
      } else if ("twin_dedup".equals(surf)) {
        boolean expM = c.getBoolean("expected_merged");
        JSONObject st = Ledger.initial();
        st.getJSONObject("settings").put("autoRecord", c.optBoolean("auto_record", true));
        Ledger.apply(st, "account", new JSONObject().put("name", "TNG eWallet").put("type", "wallet").put("opening", "1000"));
        Ledger.apply(st, "account", new JSONObject().put("name", "MAE").put("type", "bank").put("opening", "5000"));
        JSONObject a = c.getJSONObject("alert_a"), b = c.getJSONObject("alert_b");
        JSONObject ra = Extras.captureState(st, a.getString("pkg"), a.getString("source"), "td-a-" + i, a.getString("text"), a.getLong("post_ms"));
        JSONObject rb = Extras.captureState(st, b.getString("pkg"), b.getString("source"), "td-b-" + i, b.getString("text"), b.getLong("post_ms"));
        boolean merged = ra != null && rb != null && !rb.optString("duplicateOf", "").isEmpty();
        if (expM) { tdTrueN++; if (merged) tdTrueOk++; }
        else { tdNonN++; if (!merged) tdNonOk++; }
      }
    }
    return new JSONObject()
        .put("notif_gate", new JSONObject()
            .put("trapCount", ngTrapN).put("realCount", ngRealN)
            .put("trapRejection", Math.round(10000.0 * ngTrapOk / Math.max(1, ngTrapN)) / 10000.0)
            .put("realCaptureRecall", Math.round(10000.0 * ngCapOk / Math.max(1, ngRealN)) / 10000.0)
            .put("realKindExact", Math.round(10000.0 * ngKindOk / Math.max(1, ngRealN)) / 10000.0)
            .put("realAmountExact", Math.round(10000.0 * ngAmtOk / Math.max(1, ngRealN)) / 10000.0))
        .put("parser_receipt", new JSONObject()
            .put("oodCount", prOodN).put("oodMiscSafety", Math.round(10000.0 * prOodOk / Math.max(1, prOodN)) / 10000.0)
            .put("multiCount", prMultiN).put("multiAmountExact", Math.round(10000.0 * prMultiOk / Math.max(1, prMultiN)) / 10000.0)
            .put("receiptCount", prRcptN).put("receiptTotalExact", Math.round(10000.0 * prRcptOk / Math.max(1, prRcptN)) / 10000.0))
        .put("lhdn_tax", new JSONObject()
            .put("claimableRecall", Math.round(10000.0 * taxClaimOk / Math.max(1, taxClaimN)) / 10000.0)
            .put("nonClaimableRejection", Math.round(10000.0 * taxNonOk / Math.max(1, taxNonN)) / 10000.0))
        .put("quick_search", new JSONObject()
            .put("quickAmountExact", Math.round(10000.0 * qsAmtOk / Math.max(1, qsQeN)) / 10000.0)
            .put("quickKindExact", Math.round(10000.0 * qsKindOk / Math.max(1, qsQeN)) / 10000.0)
            .put("quickAccountExact", Math.round(10000.0 * qsAcctOk / Math.max(1, qsQeN)) / 10000.0)
            .put("searchOodFpr", Math.round(10000.0 * qsOodFp / Math.max(1, qsOodN)) / 10000.0))
        .put("twin_dedup", new JSONObject()
            .put("trueTwinRecall", Math.round(10000.0 * tdTrueOk / Math.max(1, tdTrueN)) / 10000.0)
            .put("nonDupPrecision", Math.round(10000.0 * tdNonOk / Math.max(1, tdNonN)) / 10000.0));
  }

  private static JSONObject evalSearchAndQuickEntry(Path semPath, Path qePath) throws Exception {
    JSONObject sem = new JSONObject(Files.readString(semPath, StandardCharsets.UTF_8));
    LocalDate today = LocalDate.parse(sem.getString("today"));
    JSONObject s = Ledger.initial();
    s.put("accounts", sem.getJSONArray("accounts"));
    s.put("transactions", sem.getJSONArray("transactions"));
    Ledger.migrate(s);

    JSONArray qs = sem.getJSONArray("queries");
    int r5 = 0, r10 = 0; double mrrSum = 0.0;
    Map<String, int[]> byLang = new LinkedHashMap<>();
    Map<String, int[]> bySlice = new LinkedHashMap<>();
    for (int i = 0; i < qs.length(); i++) {
      JSONObject q = qs.getJSONObject(i);
      JSONArray relArr = q.getJSONArray("relevant_ids");
      Set<String> rel = new HashSet<>();
      for (int k = 0; k < relArr.length(); k++) rel.add(relArr.getString(k));
      JSONObject res = Finance.searchTransactions(s, q.getString("query"), "all", new JSONObject(), today);
      JSONArray m = res.getJSONArray("ids");
      int hitRank = -1;
      for (int k = 0; k < Math.min(10, m.length()); k++) {
        String id = m.getString(k);
        if (rel.contains(id)) { hitRank = k + 1; break; }
      }
      boolean hit5 = hitRank > 0 && hitRank <= 5;
      if (hit5) r5++;
      if (hitRank > 0) { r10++; mrrSum += 1.0 / hitRank; }
      int[] lb = byLang.computeIfAbsent(q.optString("lang", "unknown"), _k -> new int[2]);
      lb[0]++; if (hit5) lb[1]++;
      int[] sb = bySlice.computeIfAbsent(q.optString("slice", "unknown"), _k -> new int[2]);
      sb[0]++; if (hit5) sb[1]++;
    }
    JSONArray oodArr = sem.getJSONArray("ood_queries");
    int oodFp = 0;
    for (int i = 0; i < oodArr.length(); i++) {
      String oq = oodArr.getJSONObject(i).getString("query");
      JSONObject res = Finance.searchTransactions(s, oq, "all", new JSONObject(), today);
      if (res.getJSONArray("ids").length() > 0) oodFp++;
    }

    // 1k tx warm benchmark
    JSONObject s1k = Ledger.initial();
    s1k.put("accounts", sem.getJSONArray("accounts"));
    JSONArray txBase = sem.getJSONArray("transactions");
    JSONArray tx1k = new JSONArray();
    for (int i = 0; i < 1000; i++) {
      JSONObject copy = new JSONObject(txBase.getJSONObject(i % txBase.length()).toString());
      copy.put("id", "tx-b-" + i);
      tx1k.put(copy);
    }
    s1k.put("transactions", tx1k);
    Finance.searchTransactions(s1k, "warm up", "all", new JSONObject(), today);
    long t0 = System.nanoTime();
    Finance.searchTransactions(s1k, "doctor clinic checkup", "all", new JSONObject(), today);
    double warmMs = (System.nanoTime() - t0) / 1_000_000.0;

    // Quick Entry blind test (800)
    JSONObject qe = new JSONObject(Files.readString(qePath, StandardCharsets.UTF_8));
    LocalDate qeToday = LocalDate.parse(qe.getString("today"));
    JSONArray qeCases = qe.getJSONArray("cases");
    int qeN = qeCases.length(), amtOk = 0, kindOk = 0, acctOk = 0, dateOk = 0, catN = 0, catOk = 0;
    Map<String, int[]> catByLang = new LinkedHashMap<>();
    for (int i = 0; i < qeN; i++) {
      JSONObject c = qeCases.getJSONObject(i);
      JSONObject exp = c.getJSONObject("expected");
      String lang = c.optString("lang", "unknown");
      JSONObject got = Extras.parseQuickEntry(s, c.getString("text"), qeToday);
      if (got != null) {
        if (got.optLong("amountMinor", 0L) == exp.getLong("amountMinor")) amtOk++;
        if (exp.getString("kind").equals(got.optString("kind", ""))) kindOk++;
        String expAcct = exp.optString("account", "");
        if (expAcct.isEmpty() || expAcct.equalsIgnoreCase(got.optString("account", ""))) acctOk++;
        String expDate = qeToday.minusDays(exp.optInt("daysAgo", 0)).toString();
        if (expDate.equals(got.optString("date", ""))) dateOk++;
        if (exp.optBoolean("checkCategory", false)) {
          catN++;
          boolean cHit = exp.getString("category").equals(got.optString("category", ""));
          if (cHit) catOk++;
          int[] cb = catByLang.computeIfAbsent(lang, _k -> new int[2]);
          cb[0]++; if (cHit) cb[1]++;
        }
      } else if (exp.optBoolean("checkCategory", false)) {
        catN++;
        catByLang.computeIfAbsent(lang, _k -> new int[2])[0]++;
      }
    }

    JSONObject lOut = new JSONObject(), sOut = new JSONObject(), qeLangOut = new JSONObject();
    for (Map.Entry<String, int[]> e : byLang.entrySet()) lOut.put(e.getKey(), Math.round(10000.0 * e.getValue()[1] / Math.max(1, e.getValue()[0])) / 10000.0);
    for (Map.Entry<String, int[]> e : bySlice.entrySet()) sOut.put(e.getKey(), Math.round(10000.0 * e.getValue()[1] / Math.max(1, e.getValue()[0])) / 10000.0);
    for (Map.Entry<String, int[]> e : catByLang.entrySet()) qeLangOut.put(e.getKey(), Math.round(10000.0 * e.getValue()[1] / Math.max(1, e.getValue()[0])) / 10000.0);

    return new JSONObject()
        .put("search", new JSONObject()
            .put("n", qs.length())
            .put("recallAt5", Math.round(10000.0 * r5 / Math.max(1, qs.length())) / 10000.0)
            .put("recallAt10", Math.round(10000.0 * r10 / Math.max(1, qs.length())) / 10000.0)
            .put("mrrAt10", Math.round(10000.0 * mrrSum / Math.max(1, qs.length())) / 10000.0)
            .put("oodFpr", Math.round(10000.0 * oodFp / Math.max(1, oodArr.length())) / 10000.0)
            .put("recallAt5ByLang", lOut)
            .put("recallAt5BySlice", sOut)
            .put("bench1kWarmMs", Math.round(warmMs * 100.0) / 100.0))
        .put("quickEntry", new JSONObject()
            .put("n", qeN)
            .put("amountExact", Math.round(10000.0 * amtOk / Math.max(1, qeN)) / 10000.0)
            .put("kindExact", Math.round(10000.0 * kindOk / Math.max(1, qeN)) / 10000.0)
            .put("accountExact", Math.round(10000.0 * acctOk / Math.max(1, qeN)) / 10000.0)
            .put("dateExact", Math.round(10000.0 * dateOk / Math.max(1, qeN)) / 10000.0)
            .put("categoryAcc", Math.round(10000.0 * catOk / Math.max(1, catN)) / 10000.0)
            .put("categoryByLang", qeLangOut));
  }

  private static JSONObject evalReceipts(Path path) throws Exception {
    JSONArray arr = new JSONArray(Files.readString(path, StandardCharsets.UTF_8));
    int n = arr.length(), mHit = 0, aHit = 0, dHit = 0, tinN = 0, tinHit = 0, sstN = 0, sstHit = 0, itemsHit = 0, catHit = 0, subHit = 0;
    for (int i = 0; i < n; i++) {
      JSONObject r = arr.getJSONObject(i);
      String raw = r.getString("raw_text");
      JSONObject got = ReceiptParser.parse(raw);
      if (got != null) {
        if (merchMatches(r.optString("expected_merchant", ""), got.optString("merchant", ""))) mHit++;
        if (got.optLong("amount", -1L) == myrToMinor(r.optString("expected_total_myr", ""))) aHit++;
        if (r.optString("expected_date_iso", "").equals(got.optString("date", ""))) dHit++;
        String expTin = r.optString("lhdn_tin", "");
        if (!expTin.isEmpty()) { tinN++; if (expTin.equalsIgnoreCase(got.optString("lhdnTin", ""))) tinHit++; }
        long expSst = myrToMinor(r.optString("sst_myr", ""));
        if (expSst > 0L) { sstN++; if (got.optLong("sstMinor", 0L) == expSst) sstHit++; }
        if (got.has("items") && got.getJSONArray("items").length() > 0) itemsHit++;
        String[] cls = PaymentParser.classify(got.optString("merchant", ""), "", raw);
        String expCat = r.optString("category", "");
        String expSub = r.optString("subcategory", "");
        if (expCat.equals(cls[0])) catHit++;
        if (expCat.equals(cls[0]) && (expSub.isEmpty() || expSub.equals(cls[1]))) subHit++;
      }
    }
    return new JSONObject()
        .put("n", n)
        .put("merchant_match", Math.round(10000.0 * mHit / Math.max(1, n)) / 10000.0)
        .put("amount_exact", Math.round(10000.0 * aHit / Math.max(1, n)) / 10000.0)
        .put("date_exact", Math.round(10000.0 * dHit / Math.max(1, n)) / 10000.0)
        .put("lhdn_tin_exact", Math.round(10000.0 * tinHit / Math.max(1, tinN)) / 10000.0)
        .put("sst_exact", Math.round(10000.0 * sstHit / Math.max(1, sstN)) / 10000.0)
        .put("items_extracted_rate", Math.round(10000.0 * itemsHit / Math.max(1, n)) / 10000.0)
        .put("cat_acc", Math.round(10000.0 * catHit / Math.max(1, n)) / 10000.0)
        .put("subcat_acc", Math.round(10000.0 * subHit / Math.max(1, n)) / 10000.0);
  }

  private static JSONObject checkParity(Path parityDir) throws Exception {
    JSONObject out = new JSONObject();
    Path ngP = parityDir.resolve("notif_gate_v5_parity_vectors.json");
    if (Files.exists(ngP)) {
      JSONArray vecs = new JSONArray(Files.readString(ngP, StandardCharsets.UTF_8));
      double maxDiff = 0.0;
      for (int i = 0; i < vecs.length(); i++) {
        JSONObject v = vecs.getJSONObject(i);
        NotificationGate.Prediction pr = NotificationGate.score(v.getString("text"), v.getString("source"));
        JSONArray pl = v.getJSONArray("logits");
        for (int j = 0; j < Math.min(pl.length(), pr.logits.length); j++) {
          maxDiff = Math.max(maxDiff, Math.abs(pl.getDouble(j) - pr.logits[j]));
        }
      }
      out.put("notif_gate_max_logit_diff", Math.round(maxDiff * 1000000.0) / 1000000.0);
    }
    Path semP = Files.exists(parityDir.resolve("search_v6_parity_vectors.json"))
        ? parityDir.resolve("search_v6_parity_vectors.json")
        : parityDir.resolve("search_v5_parity_vectors.json");
    if (Files.exists(semP)) {
      JSONArray vecs = new JSONArray(Files.readString(semP, StandardCharsets.UTF_8));
      double maxDiff = 0.0;
      for (int i = 0; i < Math.min(100, vecs.length()); i++) {
        JSONObject v = vecs.getJSONObject(i);
        float[] emb = SemanticSearch.encodeQuery(v.getString("query"));
        JSONArray pe = v.getJSONArray("query_emb");
        for (int j = 0; j < Math.min(pe.length(), emb.length); j++) {
          maxDiff = Math.max(maxDiff, Math.abs(pe.getDouble(j) - emb[j]));
        }
      }
      out.put("search_max_emb_diff", Math.round(maxDiff * 1000000.0) / 1000000.0);
    }
    Path fdP = parityDir.resolve("foundry_v8_parity_vectors.json");
    if (Files.exists(fdP)) {
      JSONObject fd = new JSONObject(Files.readString(fdP, StandardCharsets.UTF_8));
      JSONArray m1 = fd.optJSONArray("mlcl");
      double maxS1 = 0.0;
      for (int i = 0; m1 != null && i < m1.length(); i++) {
        JSONObject v = m1.getJSONObject(i);
        MlClassifier.Prediction pr = MlClassifier.predict(v.getString("merchant"), v.getString("text"));
        if (pr != null) maxS1 = Math.max(maxS1, Math.abs(v.getDouble("bestProb") - pr.probability));
      }
      JSONArray m2 = fd.optJSONArray("mlrr");
      double maxS2 = 0.0;
      for (int i = 0; m2 != null && i < m2.length(); i++) {
        JSONObject v = m2.getJSONObject(i);
        MlClassifier.Prediction s1p = MlClassifier.predict(v.getString("merchant"), v.getString("text"));
        MlNeuralReranker.Prediction pr = MlNeuralReranker.predict(v.getString("merchant"), v.getString("text"), s1p);
        if (pr != null && pr.rawLogits != null) {
          JSONArray rl = v.getJSONArray("raw_logits");
          for (int j = 0; j < Math.min(10, rl.length()); j++) {
            maxS2 = Math.max(maxS2, Math.abs(rl.getDouble(j) - pr.rawLogits[j]));
          }
        }
      }
      out.put("mlcl_max_prob_diff", Math.round(maxS1 * 1000000.0) / 1000000.0);
      out.put("mlrr_max_logit_diff", Math.round(maxS2 * 1000000.0) / 1000000.0);
    }
    return out;
  }

  public static void main(String[] args) throws Exception {
    Path assets = Paths.get(args[0]);
    Path colab = Paths.get(args[1]);
    loadAssets(assets);

    JSONObject rep = new JSONObject();
    rep.put("assetsDir", assets.toString());
    rep.put("v3_holdout", evalClassifierDataset(colab.resolve("outputs_v3/holdout_v3_details.json"), true));
    rep.put("v4_test", evalClassifierDataset(colab.resolve("outputs_v4/holdout_v4_details.json"), true));
    rep.put("v5_hard_test", evalClassifierDataset(colab.resolve("outputs_v5/v5_hard_test.json"), false));
    rep.put("ood_misc_test", evalOodMisc(colab.resolve("outputs_v5/ood_misc_test.json")));
    rep.put("track3_hard_blind", evalTrack3Blind(colab.resolve("outputs_track34_v1/track3_hard_blind.json")));
    rep.put("track5_adversarial_blind", evalTrack5Blind(colab.resolve("outputs_track5_v1/track5_adversarial_blind.json")));
    rep.put("track4", evalSearchAndQuickEntry(
        colab.resolve("outputs_track4_v1/semantic_search_blind_test.json"),
        colab.resolve("outputs_track4_v1/quick_entry_blind_test.json")));
    rep.put("receipt_holdout_real_ocr", evalReceipts(colab.resolve("outputs_receipt_v1/receipt_holdout_real_ocr.json")));
    if (args.length > 2 && !args[2].isEmpty()) {
      rep.put("parity", checkParity(Paths.get(args[2])));
    }
    System.out.println("PHASEE_JAVA_EVAL:" + rep.toString());
  }
}
"""


def find_json_jar() -> Path:
    for cand in (REPO_ROOT / "tests" / "lib").glob("json-*.jar"):
        return cand
    gradle_cache = Path.home() / ".gradle" / "caches" / "modules-2" / "files-2.1" / "org.json" / "json"
    if gradle_cache.exists():
        for cand in gradle_cache.rglob("json-*.jar"):
            if "sources" not in cand.name and "javadoc" not in cand.name:
                return cand
    raise FileNotFoundError("org.json jar not found")


def compile_eval(tmp_dir: Path, jar: Path) -> Path:
    cls_out = tmp_dir / "classes"
    cls_out.mkdir(parents=True, exist_ok=True)
    eval_src = tmp_dir / "PhaseEJavaEval.java"
    eval_src.write_text(JAVA_SRC, encoding="utf-8")
    sources = [eval_src]
    for p in sorted((REPO_ROOT / "app" / "src" / "main" / "java" / "app" / "moneylens").glob("*.java")):
        txt = p.read_text(encoding="utf-8", errors="ignore")
        if not any(ln.lstrip().startswith("import android") for ln in txt.splitlines()[:30]):
            sources.append(p)
    java_home = os.environ.get("JAVA_HOME") or str(Path.home() / ".jdks" / "jbr-21.0.11")
    javac = str(Path(java_home) / "bin" / "javac.exe") if (Path(java_home) / "bin" / "javac.exe").exists() else "javac"
    cmd = [javac, "-encoding", "UTF-8", "-cp", str(jar), "-d", str(cls_out), *[str(s) for s in sources]]
    res = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if res.returncode != 0:
        raise RuntimeError(f"javac failed:\n{res.stdout}\n{res.stderr}")
    return cls_out


def run_eval(assets_dir: Path, parity_dir: str = "", json_out: Path | None = None) -> dict:
    jar = find_json_jar()
    java_home = os.environ.get("JAVA_HOME") or str(Path.home() / ".jdks" / "jbr-21.0.11")
    java_bin = str(Path(java_home) / "bin" / "java.exe") if (Path(java_home) / "bin" / "java.exe").exists() else "java"
    with tempfile.TemporaryDirectory() as td:
        cls_out = compile_eval(Path(td), jar)
        cmd = [java_bin, "-ea", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-cp", f"{cls_out};{jar}", "app.moneylens.PhaseEJavaEval", str(assets_dir), str(COLAB_DIR)]
        if parity_dir:
            cmd.append(parity_dir)
        res = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace")
        if res.returncode != 0:
            raise RuntimeError(f"PhaseEJavaEval failed:\n{res.stdout}\n{res.stderr}")
        for line in res.stdout.splitlines():
            if line.startswith("PHASEE_JAVA_EVAL:"):
                data = json.loads(line[len("PHASEE_JAVA_EVAL:"):])
                if json_out is not None:
                    json_out.parent.mkdir(parents=True, exist_ok=True)
                    json_out.write_text(json.dumps(data, indent=2, ensure_ascii=False), encoding="utf-8")
                return data
    raise RuntimeError(f"Missing PHASEE_JAVA_EVAL output:\n{res.stdout}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--assets", default=str(ASSETS_DIR), help="Directory containing moneylens_*.bin.gz assets")
    parser.add_argument("--parity-dir", default="", help="Optional directory containing *_parity_vectors.json")
    parser.add_argument("--out", default="", help="Optional path to save evaluation JSON")
    args = parser.parse_args()
    rep = run_eval(Path(args.assets), args.parity_dir, Path(args.out) if args.out else None)
    print(json.dumps(rep, indent=2, ensure_ascii=False))


if __name__ == "__main__":
    main()

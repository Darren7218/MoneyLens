package app.moneylens;
import org.json.*;
import java.time.*;
import java.util.*;
import java.io.*;
import java.util.zip.*;
import java.security.MessageDigest;
import static app.moneylens.CoreTests.*;
public final class ExtendedTests {
 static JSONObject bill(String date,String frequency)throws Exception{return new JSONObject().put("id","bill").put("name","Phone").put("amount","20").put("account","cash").put("date",date).put("frequency",frequency);}
 static JSONObject imported()throws Exception{return new JSONObject().put("amount",1).put("date",0).put("merchant",2).put("account","cash");}
 public static void main(String[] args)throws Exception{
  test("Schema 1 migration preserves transactions",()->{JSONObject s=Ledger.initial();Ledger.apply(s,"transaction",tx("expense","1.25"));s.put("schema",1);for(String k:new String[]{"rules","favorites","receipts","imports"})s.remove(k);Ledger.migrate(s);Ledger.validate(s);eq(s.getInt("schema"),2);eq(spending(s),125);});
  test("Split expense and split refund match exact sen",()->{JSONObject s=Ledger.initial();JSONArray splits=new JSONArray().put(new JSONObject().put("category","Food & drinks").put("amount","1.01")).put(new JSONObject().put("category","Other").put("amount","2.02"));Ledger.apply(s,"transaction",tx("expense","3.03").put("splits",splits));eq(Finance.spend(s,"Other",LocalDate.now(),LocalDate.now().plusDays(1)),202);Ledger.apply(s,"transaction",tx("refund","3.03").put("splits",splits));eq(spending(s),0);});
  test("Unbalanced split rejected",()->rejects(()->Ledger.apply(Ledger.initial(),"transaction",tx("expense","10").put("splits",new JSONArray().put(new JSONObject().put("category","Other").put("amount","9.99"))))));
  test("Shared payment only spends own share; repayment is not income",()->{JSONObject s=Ledger.initial();Ledger.apply(s,"transaction",tx("shared","100").put("ownAmount","40").put("person","Alex"));String id=s.getJSONArray("transactions").getJSONObject(0).getString("id");eq(spending(s),4000);eq(Finance.report(s,LocalDate.now()).getLong("owed"),6000);Ledger.apply(s,"transaction",tx("reimbursement","25").put("reimbursementFor",id));eq(balance(s,"cash"),-7500);eq(spending(s),4000);eq(balance(s,"receivable:"+id),3500);rejects(()->Ledger.apply(s,"transaction",tx("reimbursement","35.01").put("reimbursementFor",id)));});
  test("Cannot remove shared purchase while repayment exists",()->{JSONObject s=Ledger.initial();Ledger.apply(s,"transaction",tx("shared","100").put("ownAmount","0").put("person","Alex"));String id=s.getJSONArray("transactions").getJSONObject(0).getString("id");Ledger.apply(s,"transaction",tx("reimbursement","10").put("reimbursementFor",id));rejects(()->Ledger.apply(s,"void",new JSONObject().put("id",id)));});
  test("Installments distribute remainder without double expense",()->{JSONObject s=Ledger.initial();JSONObject a=new JSONObject().put("key","install").put("name","Laptop").put("account","cash").put("amount","100").put("fee","0.00").put("months",3).put("date","2026-01-31");Ledger.apply(s,"installment",a);eq(spending(s),10000);JSONArray bills=s.getJSONArray("bills");eq(bills.getJSONObject(0).getLong("amount"),3334);eq(bills.getJSONObject(2).getLong("amount"),3333);yes(bills.getJSONObject(1).getString("date").equals("2026-02-28"));yes(bills.getJSONObject(2).getString("date").equals("2026-03-31"));JSONObject b=bills.getJSONObject(0);Ledger.apply(s,"transaction",tx("transfer","33.34").put("to",b.getString("to")).put("billId",b.getString("id")).put("billDate",b.getString("date")));eq(spending(s),10000);Ledger.apply(s,"installment",a);eq(s.getJSONArray("installments").length(),1);});
  test("Salary cycle handles day 31 and leap years",()->{yes(Finance.start(LocalDate.of(2024,2,28),31).equals(LocalDate.of(2024,1,31)));yes(Finance.start(LocalDate.of(2024,2,29),31).equals(LocalDate.of(2024,2,29)));yes(Finance.next(LocalDate.of(2024,2,29),31).equals(LocalDate.of(2024,3,31)));});
  test("Budget rollover preserves previous limits",()->{JSONObject s=Ledger.initial();s.getJSONArray("budgets").put(new JSONObject().put("id","b").put("category","Food & drinks").put("limit",20000).put("rollover",true).put("createdDate","2026-01-01").put("history",new JSONArray().put(new JSONObject().put("start","2026-01-01").put("limit",10000).put("rollover",true)).put(new JSONObject().put("start","2026-02-01").put("limit",20000).put("rollover",true))));Ledger.apply(s,"transaction",tx("expense","25").put("date","2026-01-10"));JSONObject b=Finance.budget(s,s.getJSONArray("budgets").getJSONObject(0),LocalDate.of(2026,2,10));eq(b.getLong("carry"),7500);eq(b.getLong("available"),27500);});
  test("Monthly and yearly calendar schedules",()->{yes(Finance.advance(LocalDate.of(2024,2,29),"yearly",29).equals(LocalDate.of(2025,2,28)));yes(Finance.advance(LocalDate.of(2026,1,28),"weekly",28).equals(LocalDate.of(2026,2,4)));});
  test("Match existing bill without posting again",()->{JSONObject s=Ledger.initial();Ledger.apply(s,"bill",bill("2026-01-31","monthly"));Ledger.apply(s,"transaction",tx("expense","21"));String id=s.getJSONArray("transactions").getJSONObject(0).getString("id");Ledger.apply(s,"matchBill",new JSONObject().put("id","bill").put("transactionId",id));eq(s.getJSONArray("transactions").length(),1);yes(s.getJSONArray("bills").getJSONObject(0).getString("date").equals("2026-02-28"));rejects(()->Ledger.apply(s,"matchBill",new JSONObject().put("id","bill").put("transactionId",id)));});
  test("Edit bill payment without advancing schedule twice",()->{JSONObject s=Ledger.initial();Ledger.apply(s,"bill",bill("2026-01-31","monthly"));Ledger.apply(s,"transaction",tx("expense","20").put("billId","bill").put("billDate","2026-01-31"));String id=s.getJSONArray("transactions").getJSONObject(0).getString("id");Ledger.apply(s,"transaction",tx("expense","21").put("editId",id).put("billId","bill").put("billDate","2026-01-31"));eq(spending(s),2100);yes(s.getJSONArray("bills").getJSONObject(0).getString("date").equals("2026-02-28"));});
  test("Reconciliation uses equity, not income",()->{JSONObject s=Ledger.initial();Ledger.apply(s,"reconcile",new JSONObject().put("account","cash").put("date",LocalDate.now().toString()).put("actual","150.01").put("adjust",true));eq(balance(s,"cash"),15001);eq(spending(s),0);yes(s.getJSONArray("reconciliations").getJSONObject(0).getBoolean("adjusted"));});
  test("Rule priority and source constraint",()->{JSONObject s=Ledger.initial();Ledger.apply(s,"rule",new JSONObject().put("match","cafe").put("category","Other").put("priority",1));Ledger.apply(s,"rule",new JSONObject().put("match","cafe").put("category","Food & drinks").put("priority",20).put("source","bank"));JSONObject d=new JSONObject().put("merchant","ABC Cafe").put("package","bank");Finance.suggest(s,d);yes(d.getString("category").equals("Food & drinks"));});
  test("Stale draft revision rejected",()->{JSONObject s=Ledger.initial();Ledger.apply(s,"draft",new JSONObject().put("id","draft").put("merchant","Cafe").put("amount",100));rejects(()->Ledger.apply(s,"transaction",tx("expense","1").put("draftId","draft").put("draftRevision",2)));});
  test("CSV quoted delimiters, newline and escaped quote",()->{List<List<String>> rows=CsvImport.parse("date,amount,merchant\r\n2026-10-01,12.50,\"Cafe, \"\"A\"\"\nBranch\"\r\n");yes(rows.get(1).get(2).equals("Cafe, \"A\"\nBranch"));});
  test("CSV preview exact amount and invalid row",()->{JSONArray rows=CsvImport.preview("Date,Amount,Merchant\n2026-10-01,12.50,Cafe\n2026-02-30,2,Cafe",imported(),Ledger.initial());yes(rows.getJSONObject(0).getString("amount").equals("12.50"));yes(rows.getJSONObject(1).has("error"));});
  test("CSV strong dedup and import undo preserve corrected record",()->{JSONObject s=Ledger.initial();String file="Date,Amount,Merchant\n2026-10-01,12.50,Cafe\n2026-10-02,9.20,Shop";JSONArray rows=CsvImport.preview(file,imported(),s);Ledger.apply(s,"importCommit",new JSONObject().put("batch","batch").put("rows",rows));JSONArray preview=CsvImport.preview(file,imported(),s);yes(preview.getJSONObject(0).getBoolean("duplicate"));String id=s.getJSONArray("transactions").getJSONObject(0).getString("id");Ledger.apply(s,"transaction",tx("expense","13").put("editId",id));Ledger.apply(s,"undoImport",new JSONObject().put("id","batch"));eq(spending(s),1300);});
  test("Equal amount from different CSV is a suggestion, not a hard duplicate",()->{JSONObject s=Ledger.initial();Ledger.apply(s,"transaction",tx("expense","12.50").put("date","2026-10-01"));JSONObject row=CsvImport.preview("Date,Amount,Merchant\n2026-10-01,12.50,Cafe",imported(),s).getJSONObject(0);yes(row.getBoolean("possibleDuplicate"));yes(!row.optBoolean("duplicate"));});
  test("OCR total beats subtotal and change; zero ignored",()->{JSONObject d=ReceiptParser.parse("ABC Cafe\n08/10/2026\nSubtotal RM18.00\nGrand Total RM19.08\nChange RM0.00");eq(d.getLong("amount"),1908);yes(d.getString("date").equals("2026-10-08"));});
  test("OCR ambiguous totals require review",()->eq(ReceiptParser.parse("Cafe\nTotal 10.00\nTotal 12.00").getLong("amount"),0));
  test("OCR Chinese total and empty image",()->{eq(ReceiptParser.parse("餐厅\n合计 RM20.50").getLong("amount"),2050);eq(ReceiptParser.parse("").getLong("amount"),0);});
  test("Encrypted archive includes receipt, rules and schema migration",()->{JSONObject s=Ledger.initial();byte[] receipt=new byte[]{1,2,3,4};String id=BackupArchive.hex(MessageDigest.getInstance("SHA-256").digest(receipt));s.getJSONArray("receipts").put(new JSONObject().put("id",id));Ledger.apply(s,"transaction",tx("expense","1").put("receiptId",id));Map<String,byte[]> files=new LinkedHashMap<>();files.put(id,receipt);byte[] archive=BackupArchive.pack(s,files);byte[] encrypted=Crypto.backup(archive,"test password 123".toCharArray());BackupArchive.Contents c=BackupArchive.unpack(Crypto.restore(encrypted,"test password 123".toCharArray()));eq(c.state.getJSONArray("transactions").length(),1);yes(Arrays.equals(receipt,c.receipts.get(id)));});
  test("Archive rejects traversal and missing referenced receipt",()->{ByteArrayOutputStream out=new ByteArrayOutputStream();try(ZipOutputStream zip=new ZipOutputStream(out)){zip.putNextEntry(new ZipEntry("../state.json"));zip.write("{}".getBytes());zip.closeEntry();}rejects(()->BackupArchive.unpack(out.toByteArray()));JSONObject s=Ledger.initial();s.getJSONArray("receipts").put(new JSONObject().put("id","missing"));rejects(()->BackupArchive.unpack(BackupArchive.pack(s,new HashMap<>())));});
  test("Scheduled backup key format restores with original password",()->{char[] p="my scheduled password".toCharArray();byte[] salt=Crypto.random(16),plain="archive content".getBytes();byte[] blob=Crypto.backupWithKey(plain,salt,Crypto.derive(p,salt).getEncoded());yes(Arrays.equals(plain,Crypto.restore(blob,p)));});
  test("Available estimate reserves debt once",()->{JSONObject s=Ledger.initial();Ledger.apply(s,"account",new JSONObject().put("name","Bank").put("opening","1000").put("type","bank"));String bank=s.getJSONArray("accounts").getJSONObject(1).getString("id");Ledger.apply(s,"account",new JSONObject().put("name","Card").put("opening","100").put("type","card"));String card=s.getJSONArray("accounts").getJSONObject(2).getString("id");Ledger.apply(s,"bill",bill(LocalDate.now().toString(),"once").put("account",bank).put("kind","transfer").put("to",card).put("amount","100"));eq(Finance.report(s,LocalDate.now()).getLong("availableToSpend"),90000);});
  test("Subscription suggestion requires three matching regular payments",()->{JSONObject s=Ledger.initial();for(String date:new String[]{"2026-01-01","2026-02-01","2026-03-01"})Ledger.apply(s,"transaction",tx("expense","9.99").put("date",date).put("merchant","Stream"));JSONArray sub=Finance.subscriptions(s);eq(sub.length(),1);yes(sub.getJSONObject(0).getString("date").equals("2026-04-01"));});
  test("Void and undo latest bill payment reopen and close occurrence",()->{JSONObject s=Ledger.initial();Ledger.apply(s,"bill",bill("2026-01-31","monthly"));Ledger.apply(s,"transaction",tx("expense","20").put("billId","bill").put("billDate","2026-01-31"));String id=s.getJSONArray("transactions").getJSONObject(0).getString("id");Ledger.apply(s,"void",new JSONObject().put("id",id));yes(s.getJSONArray("bills").getJSONObject(0).getString("date").equals("2026-01-31"));Ledger.apply(s,"void",new JSONObject().put("id",id).put("restore",true));yes(s.getJSONArray("bills").getJSONObject(0).getString("date").equals("2026-02-28"));});
  test("Rule changes can be undone",()->{JSONObject s=Ledger.initial();Ledger.apply(s,"rule",new JSONObject().put("match","Cafe").put("category","Other"));eq(s.getJSONArray("rules").length(),1);Ledger.apply(s,"undoRule",new JSONObject());eq(s.getJSONArray("rules").length(),0);});
  test("Foreign fee has a separate expense posting and decimal rate",()->{JSONObject s=Ledger.initial();Ledger.apply(s,"transaction",tx("expense","45").put("originalCurrency","USD").put("originalAmount","10").put("foreignFee","1"));eq(spending(s),4500);eq(Finance.spend(s,"Fees & charges",LocalDate.now(),LocalDate.now().plusDays(1)),100);yes(s.getJSONArray("transactions").getJSONObject(0).getString("exchangeRate").equals("4.40000000"));});
  test("TNG format and toll notifications parse merchant, amount, category and subcategory",()->{JSONObject d1=PaymentParser.parse("You have paid RM12.50 at RESTORAN ABC (PJ).","my.com.tngdigital.ewallet");eq(d1.getLong("amount"),1250);yes(d1.getString("merchant").equals("RESTORAN ABC (PJ)"));yes(d1.getString("category").equals("Food & drinks"));yes(d1.getString("subcategory").equals("Restaurant & Cafe"));JSONObject d2=PaymentParser.parse("PayDirect: RM2.50 deducted at LDP TOLL PLAZA","my.com.tngdigital.ewallet");eq(d2.getLong("amount"),250);yes(d2.getString("merchant").equals("LDP TOLL PLAZA"));yes(d2.getString("category").equals("Transport"));yes(d2.getString("subcategory").equals("Toll (TNG / RFID / PayDirect)"));});
  test("Security footers, verb-less notifications, BNPL and PTPTN parse and classify accurately",()->{JSONObject tng=PaymentParser.parse("You have paid RM2.50 at DUKE TOLL. Never share your OTP/TAC with anyone.","my.com.tngdigital.ewallet");yes(tng!=null);eq(tng.getLong("amount"),250);yes(tng.getString("merchant").equals("DUKE TOLL"));yes(tng.getString("category").equals("Transport"));yes(tng.getString("subcategory").equals("Toll (TNG / RFID / PayDirect)"));JSONObject mae=PaymentParser.parse("RM 15.50 at RESTORAN PELITA","com.maybank2u.life");yes(mae!=null);eq(mae.getLong("amount"),1550);yes(mae.getString("merchant").equals("RESTORAN PELITA"));JSONObject c=PaymentParser.parse("You have authorised a payment of MYR 32.00 to GRABPAY. Available balance: RM 300.00","com.cimb.octomy");eq(c.getLong("amount"),3200);eq(c.getLong("primaryAmount"),3200);yes(c.getString("merchant").equals("GRABPAY"));JSONObject sp=PaymentParser.parse("SPayLater: Payment of RM45.00 at SHOPEE MY. Remaining credit limit: RM1,200.00. Cashback earned: RM0.50","com.shopee.my");yes(sp!=null);eq(sp.getLong("amount"),4500);yes(sp.getString("category").equals("Loans, BNPL & Credit"));yes(sp.getString("subcategory").equals("BNPL (SPayLater / GrabPayLater / Atome)"));JSONObject pt=PaymentParser.parse("RM 150.00 - PTPTN BAYARAN BALIK PINJAMAN. Do not share your TAC.","com.cimb.octomy");yes(pt!=null);eq(pt.getLong("amount"),15000);yes(pt.getString("category").equals("Loans, BNPL & Credit"));yes(pt.getString("subcategory").equals("PTPTN Study Loan"));});
  test("Auto-record unseen merchant into Miscellaneous and repeat toll with history",()->{JSONObject s=Ledger.initial();Ledger.apply(s,"account",new JSONObject().put("name","TNG eWallet").put("type","wallet").put("opening","100"));String tng=s.getJSONArray("accounts").getJSONObject(1).getString("id");JSONObject r0=Extras.captureState(s,"my.com.tngdigital.ewallet","TNG eWallet","k0","You have paid RM9.90 at ZXY ENTERPRISE 88",50000L);yes(r0!=null&&r0.optBoolean("autoRecorded"));JSONObject t0=Ledger.find(s.getJSONArray("transactions"),r0.getString("transactionId"));yes(t0.getString("category").equals("Miscellaneous"));yes(t0.getString("subcategory").equals("Auto-Captured (Uncategorized)"));JSONObject r1=Extras.captureState(s,"my.com.tngdigital.ewallet","TNG eWallet","k1","You have paid RM2.50 at DUKE TOLL",100000L);yes(r1!=null&&r1.optBoolean("autoRecorded"));JSONObject t1=Ledger.find(s.getJSONArray("transactions"),r1.getString("transactionId"));yes(t1.getString("category").equals("Transport"));yes(t1.getString("subcategory").equals("Toll (TNG / RFID / PayDirect)"));yes(t1.getString("account").equals(tng));yes(t1.optBoolean("needsNote"));Ledger.apply(s,"quickNote",new JSONObject().put("id",t1.getString("id")).put("note","Morning commute toll").put("category","Transport").put("subcategory","Toll (TNG / RFID / PayDirect)").put("applyHistory",true));yes(t1.getString("category").equals("Transport"));eq(Finance.spend(s,"Transport",LocalDate.now(),LocalDate.now().plusDays(1)),250);JSONObject r2=Extras.captureState(s,"my.com.tngdigital.ewallet","TNG eWallet","k1","You have paid RM2.50 at DUKE TOLL",170000L);yes(r2!=null&&r2.optBoolean("autoRecorded"));JSONObject t2=Ledger.find(s.getJSONArray("transactions"),r2.getString("transactionId"));yes(t2.getString("category").equals("Transport"));yes(t2.getString("note").equals("Morning commute toll"));yes(!t2.optBoolean("needsNote"));JSONObject r3=Extras.captureState(s,"my.com.tngdigital.ewallet","TNG eWallet","k1","You have paid RM3.80 at DUKE TOLL",240000L);yes(r3!=null&&r3.optBoolean("autoRecorded"));JSONObject t3=Ledger.find(s.getJSONArray("transactions"),r3.getString("transactionId"));yes(t3.getString("category").equals("Transport"));yes(t3.optBoolean("needsNote"));});
  test("Retroactive merchant history update updates all previous transactions and postings",()->{JSONObject s=Ledger.initial();Ledger.apply(s,"transaction",tx("expense","8.50").put("category","Miscellaneous").put("merchant","FAMILYMART MY"));Ledger.apply(s,"transaction",tx("expense","14.20").put("category","Miscellaneous").put("merchant","FAMILYMART MY"));String secondId=s.getJSONArray("transactions").getJSONObject(1).getString("id");Ledger.apply(s,"quickNote",new JSONObject().put("id",secondId).put("note","Snacks").put("category","Food & drinks").put("subcategory","Groceries & Convenience Store").put("applyHistory",true));eq(Finance.spend(s,"Food & drinks",LocalDate.now(),LocalDate.now().plusDays(1)),2270);eq(Finance.spend(s,"Miscellaneous",LocalDate.now(),LocalDate.now().plusDays(1)),0);eq(s.getJSONArray("rules").length(),1);Ledger.validate(s);});
  test("Categories and subcategories can be added and removed with 1 tap",()->{JSONObject s=Ledger.initial();Ledger.apply(s,"category",new JSONObject().put("name","Pets & Vet").put("icon","heart").put("color","peach"));eq(s.getJSONArray("customCategories").length(),1);Ledger.apply(s,"addSubcategory",new JSONObject().put("category","Pets & Vet").put("subcategory","Cat Food"));yes(s.getJSONObject("settings").getJSONObject("customSubcategories").getJSONArray("Pets & Vet").getString(0).equals("Cat Food"));Ledger.apply(s,"removeSubcategory",new JSONObject().put("category","Pets & Vet").put("subcategory","Cat Food"));eq(s.getJSONObject("settings").getJSONObject("customSubcategories").getJSONArray("Pets & Vet").length(),0);yes(s.getJSONObject("settings").getJSONObject("hiddenSubcategories").getJSONArray("Pets & Vet").getString(0).equals("Cat Food"));Ledger.apply(s,"removeCategory",new JSONObject().put("name","Pets & Vet"));eq(s.getJSONArray("customCategories").length(),0);yes(s.getJSONObject("settings").getJSONArray("hiddenCategories").getString(0).equals("Pets & Vet"));});
  test("Malaysia LHDN progressive tax estimator calculates reliefs, rebates and PCB balance",()->{JSONObject s=Ledger.initial();int yr=LocalDate.now().getYear();Ledger.apply(s,"transaction",tx("expense","800.00").put("date",yr+"-03-15").put("category","Health & medical").put("subcategory","Full Medical Checkup (LHDN)").put("merchant","KPJ Hospital"));Ledger.apply(s,"transaction",tx("expense","200.00").put("date",yr+"-04-10").put("category","Family & gifts").put("subcategory","Zakat & Fitrah").put("merchant","PPZ Zakat"));Ledger.apply(s,"taxProfile",new JSONObject().put("monthlyBaseSalary","6000").put("annualBonus","6000").put("epfRate","11").put("monthlyPcb","200").put("lifestyle","2000"));JSONObject est=Finance.calculateTax(s,null,yr);eq(est.getLong("annualGross"),78000_00L);eq(est.getJSONObject("ledgerDetected").getLong("medical"),800_00L);eq(est.getJSONObject("ledgerDetected").getLong("zakat"),200_00L);yes(est.getLong("chargeableIncome")>0&&est.getLong("netTaxPayable")>0);eq(est.getLong("zakatRebate"),200_00L);eq(est.getLong("annualPcbPaid"),2400_00L);});
  test("BNPL and PTPTN reminders support custom everyXDays interval, timeslots and advance warning",()->{JSONObject s=Ledger.initial();Ledger.apply(s,"bill",new JSONObject().put("id","spay").put("name","SPayLater").put("amount","120.50").put("account","cash").put("date","2026-10-01").put("category","Loans, BNPL & Credit").put("subcategory","BNPL (SPayLater / GrabPayLater / Atome)").put("frequency","everyXDays").put("intervalDays",15).put("remindDaysBefore",3).put("remindTime","09:30").put("reminderType","bnpl"));JSONObject b=s.getJSONArray("bills").getJSONObject(0);eq(b.getInt("remindDaysBefore"),3);yes(b.getString("remindTime").equals("09:30"));yes(b.getString("reminderType").equals("bnpl"));Ledger.apply(s,"snoozeBill",new JSONObject().put("id","spay").put("durationMs",3600_000L));yes(b.getLong("snoozeUntil")>System.currentTimeMillis());Ledger.apply(s,"dismissBillCycle",new JSONObject().put("id","spay"));yes(b.getString("dismissedCycle").equals("2026-10-01"));Ledger.apply(s,"transaction",tx("expense","120.50").put("billId","spay").put("billDate","2026-10-01"));yes(b.getString("date").equals("2026-10-16"));});
  test("DuitNow QR, FPX, JomPAY and GXBank notifications parse merchant and category",()->{JSONObject dn=PaymentParser.parse("DuitNow QR payment of RM 14.50 to GERAI NASI LEMAK ANTARABANGSA was successful.","com.maybank2u.life");yes(dn!=null);eq(dn.getLong("amount"),1450);yes(dn.getString("kind").equals("expense"));yes(dn.getString("merchant").equals("GERAI NASI LEMAK ANTARABANGSA"));yes(dn.getString("category").equals("Food & drinks"));JSONObject jom=PaymentParser.parse("JomPAY payment of RM 185.20 to TENAGA NASIONAL (Biller Code: 5454) is successful.","com.cimb.octomy");yes(jom!=null);eq(jom.getLong("amount"),18520);yes(jom.getString("merchant").equals("TENAGA NASIONAL"));yes(jom.getString("category").equals("Bills & utilities"));yes(jom.getString("subcategory").equals("Electricity (TNB)"));JSONObject fpx=PaymentParser.parse("FPX payment of MYR 89.00. Seller: POPULAR BOOK CO. Never share your OTP.","com.rhbgroup.rhbmobilebanking");yes(fpx!=null);eq(fpx.getLong("amount"),8900);yes(fpx.getString("merchant").equals("POPULAR BOOK CO"));yes(fpx.getString("category").equals("Education"));});
  test("Auto-captured payment auto-matches scheduled PTPTN or BNPL bill and advances due date",()->{JSONObject s=Ledger.initial();Ledger.apply(s,"account",new JSONObject().put("name","Maybank").put("type","bank").put("opening","2000"));String mbbId=s.getJSONArray("accounts").getJSONObject(1).getString("id");String dueToday=LocalDate.now().toString();Ledger.apply(s,"bill",new JSONObject().put("id","ptptn-bill").put("name","PTPTN Study Loan Repayment").put("amount","150.00").put("account",mbbId).put("date",dueToday).put("category","Loans, BNPL & Credit").put("subcategory","PTPTN Study Loan").put("frequency","monthly").put("reminderType","ptptn"));JSONObject cap=Extras.captureState(s,"com.maybank2u.life","Maybank MAE","k-ptptn","You have paid RM 150.00 to PTPTN BAYARAN BALIK PINJAMAN.",50000L);yes(cap!=null&&cap.optBoolean("autoRecorded"));yes(cap.optString("matchedBillId").equals("ptptn-bill"));JSONObject txRow=Ledger.find(s.getJSONArray("transactions"),cap.getString("transactionId"));yes(txRow.getString("account").equals(mbbId));yes(txRow.getString("billId").equals("ptptn-bill"));JSONObject updatedBill=Ledger.find(s.getJSONArray("bills"),"ptptn-bill");yes(!updatedBill.getString("date").equals(dueToday));});
  test("1-tap payBillAuto and LHDN monthly paycheck + claimable audit list",()->{JSONObject s=Ledger.initial();String due=LocalDate.now().toString();Ledger.apply(s,"bill",new JSONObject().put("id","b-spay").put("name","SPayLater").put("amount","75.00").put("account","cash").put("date",due).put("category","Loans, BNPL & Credit").put("subcategory","BNPL (SPayLater / GrabPayLater / Atome)").put("frequency","everyXDays").put("intervalDays",30));Ledger.apply(s,"payBillAuto",new JSONObject().put("id","b-spay"));JSONObject b=Ledger.find(s.getJSONArray("bills"),"b-spay");yes(b.getString("date").equals(LocalDate.now().plusDays(30).toString()));int yr=LocalDate.now().getYear();Ledger.apply(s,"transaction",tx("expense","199.00").put("date",yr+"-05-10").put("category","Health & medical").put("subcategory","Gym, Sports & Fitness").put("merchant","DECATHLON MY"));Ledger.apply(s,"taxProfile",new JSONObject().put("monthlyBaseSalary","5000").put("epfRate","11").put("monthlyPcb","100"));JSONObject est=Finance.calculateTax(s,null,yr);eq(est.getJSONObject("monthlyPaycheck").getLong("grossMonthly"),5000_00L);eq(est.getJSONObject("monthlyPaycheck").getLong("epfMonthly"),550_00L);yes(est.getJSONObject("monthlyPaycheck").getLong("netTakeHomeMonthly")>4000_00L);yes(est.getJSONArray("claimableItems").length()>=1);});
  test("Cross-source twin alerts are merged once; Not a duplicate records it",()->{JSONObject s=Ledger.initial();JSONObject a=Extras.captureState(s,"my.com.tngdigital.ewallet","TNG eWallet","k-a","You have paid RM23.40 at MYNEWS KLCC",1_000_000L);yes(a!=null&&a.optBoolean("autoRecorded"));JSONObject b=Extras.captureState(s,"com.maybank2u.life","Maybank MAE","k-b","Card transaction RM23.40 at TNG DIGITAL approved",1_090_000L);yes(b!=null);yes(b.optString("duplicateOf").equals(a.getString("transactionId")));yes(!b.optBoolean("autoRecorded"));eq(spending(s),2340);JSONObject c=Extras.captureState(s,"com.cimb.octomy","CIMB","k-c","You have paid RM23.40 at MYNEWS KLCC",1_500_000L);yes(c!=null&&c.optBoolean("autoRecorded"));eq(spending(s),4680);JSONObject d=Extras.captureState(s,"com.rhbgroup.rhbmobilebanking","RHB","k-d","Card transaction RM23.40 at MYNEWS KLCC approved",1_520_000L);yes(d!=null&&d.optString("duplicateOf").equals(c.getString("transactionId")));Ledger.apply(s,"unmergeDuplicate",new JSONObject().put("id",b.getString("id")));eq(spending(s),4680);yes("reload".equals(Ledger.find(s.getJSONArray("transactions"),b.getString("transactionId")).getString("kind")));Ledger.apply(s,"unmergeDuplicate",new JSONObject().put("id",d.getString("id")));eq(spending(s),7020);Ledger.validate(s);});
  test("Bill auto-match requires matching amount unless variable; unlinkBill restores due date",()->{JSONObject s=Ledger.initial();String due=LocalDate.now().toString();Ledger.apply(s,"bill",new JSONObject().put("id","tnb").put("name","TNB").put("amount","120.00").put("account","cash").put("date",due).put("category","Bills & utilities").put("subcategory","Electricity (TNB)").put("frequency","monthly"));JSONObject miss=Extras.captureState(s,"com.maybank2u.life","Maybank","k1","JomPAY payment of RM 15.00 to TENAGA NASIONAL is successful.",10_000L);yes(!miss.has("matchedBillId"));JSONObject hit=Extras.captureState(s,"com.maybank2u.life","Maybank","k2","JomPAY payment of RM 120.00 to TENAGA NASIONAL is successful.",900_000L);yes(hit.optString("matchedBillId").equals("tnb"));JSONObject bill=Ledger.find(s.getJSONArray("bills"),"tnb");yes(!bill.getString("date").equals(due));Ledger.apply(s,"unlinkBill",new JSONObject().put("id",hit.getString("transactionId")));yes(bill.getString("date").equals(due));yes(!Ledger.find(s.getJSONArray("transactions"),hit.getString("transactionId")).has("billId"));eq(spending(s),13500);});
  test("TNG reload from bank is a transfer, not spending, and both alerts fold into one record",()->{JSONObject s=Ledger.initial();Ledger.apply(s,"account",new JSONObject().put("name","Maybank").put("type","bank").put("opening","500"));Ledger.apply(s,"account",new JSONObject().put("name","TNG eWallet").put("type","wallet").put("opening","10"));String mbb=s.getJSONArray("accounts").getJSONObject(1).getString("id"),tng=s.getJSONArray("accounts").getJSONObject(2).getString("id");JSONObject w=Extras.captureState(s,"my.com.tngdigital.ewallet","TNG eWallet","r1","Reload of RM50.00 is successful.",2_000_000L);yes(w!=null&&!w.optBoolean("autoRecorded"));yes(w.getString("state").equals("review"));JSONObject b=Extras.captureState(s,"com.maybank2u.life","Maybank MAE","r2","You have transferred RM50.00 to TNG eWallet.",2_060_000L);yes(b!=null&&b.optBoolean("autoRecorded"));JSONObject t=Ledger.find(s.getJSONArray("transactions"),b.getString("transactionId"));yes(t.getString("kind").equals("transfer"));yes(t.getString("account").equals(mbb));yes(t.getString("to").equals(tng));eq(spending(s),0);eq(Finance.balance(s,tng,"9999-12-31"),6000);yes(Ledger.find(s.getJSONArray("drafts"),w.getString("id")).getString("state").equals("linked"));});
  test("Debt planner compares Avalanche vs Snowball for BNPL, flat PTPTN Ujrah and card, and syncs reminder",()->{JSONObject s=Ledger.initial();Ledger.apply(s,"debt",new JSONObject().put("id","bnpl").put("name","SPayLater").put("type","bnpl").put("balance","600.00").put("minPayment","100.00").put("apr","0").put("rateType","reducing").put("dueDay",10));Ledger.apply(s,"debt",new JSONObject().put("id","card").put("name","Credit Card").put("type","credit").put("balance","2000.00").put("minPayment","100.00").put("apr","18").put("rateType","reducing").put("dueDay",15));Ledger.apply(s,"debt",new JSONObject().put("id","ptptn").put("name","PTPTN Ujrah").put("type","ptptn").put("balance","1200.00").put("principal","1200.00").put("minPayment","100.00").put("apr","1.00").put("rateType","flat").put("dueDay",25));Ledger.apply(s,"debtExtra",new JSONObject().put("extraMonthly","300.00"));JSONObject dp=Finance.debtPlan(s,LocalDate.of(2026,1,1));eq(dp.getLong("totalBalance"),3800_00L);eq(dp.getLong("monthlyBudget"),600_00L);JSONObject av=dp.getJSONObject("avalanche"),sb=dp.getJSONObject("snowball");yes(av.getLong("totalInterest")<sb.getLong("totalInterest"));yes(dp.getLong("interestSavedByAvalanche")>0);yes(av.getJSONArray("order").getJSONObject(0).getString("id").equals("card"));yes(sb.getJSONArray("order").getJSONObject(0).getString("id").equals("bnpl"));Ledger.apply(s,"syncDebtReminder",new JSONObject().put("id","ptptn"));JSONObject pt=Ledger.find(s.getJSONArray("debts"),"ptptn");yes(pt.has("billId"));JSONObject bill=Ledger.find(s.getJSONArray("bills"),pt.getString("billId"));yes(bill.getString("reminderType").equals("ptptn"));Ledger.apply(s,"deletePlan",new JSONObject().put("table","debts").put("id","bnpl"));eq(s.getJSONArray("debts").length(),2);});
  test("Recurring income detection sets payday + cycleDay and 30-day forecast warns on shortfall before payday",()->{JSONObject s=Ledger.initial();Ledger.apply(s,"account",new JSONObject().put("name","Maybank").put("type","bank").put("opening","400"));String mbb=s.getJSONArray("accounts").getJSONObject(1).getString("id");for(String dt:new String[]{"2026-01-25","2026-02-25","2026-03-25"})Ledger.apply(s,"transaction",new JSONObject().put("key",Ledger.id()).put("kind","income").put("amount","5000.00").put("account",mbb).put("category","Salary").put("merchant","ACME SDN BHD").put("date",dt));Ledger.apply(s,"transaction",new JSONObject().put("key",Ledger.id()).put("kind","expense").put("amount","14800.00").put("account",mbb).put("category","Housing & property").put("merchant","Prior spend").put("date","2026-03-30"));JSONArray inc=Finance.recurringIncome(s,LocalDate.of(2026,4,1));eq(inc.length(),1);JSONObject cand=inc.getJSONObject(0);eq(cand.getInt("dayOfMonth"),25);Ledger.apply(s,"setPayday",new JSONObject().put("name",cand.getString("name")).put("amountMinor",cand.getLong("amount")).put("account",cand.getString("account")).put("frequency",cand.getString("frequency")).put("dayOfMonth",cand.getInt("dayOfMonth")).put("nextDate","2026-04-25"));eq(s.getJSONObject("settings").getInt("cycleDay"),25);Ledger.apply(s,"bill",new JSONObject().put("name","Rent").put("amount","1200.00").put("account",mbb).put("date","2026-04-10").put("frequency","monthly"));JSONObject fc=Finance.forecast(s,LocalDate.of(2026,4,1),30);eq(fc.getLong("startingBalance"),200_00L);yes(fc.getBoolean("hasNegativeWarning"));yes(fc.getString("firstNegativeDate").equals("2026-04-10"));eq(fc.getLong("lowestBalance"),-1000_00L);eq(fc.getLong("endingBalance"),4000_00L);eq(fc.getLong("totalInflows"),5000_00L);eq(fc.getLong("totalOutflows"),1200_00L);eq(fc.getJSONArray("daily").length(),31);});
  test("Subcategory budgets isolate spend, track elapsed pace and generate weekly nudge",()->{JSONObject s=Ledger.initial();LocalDate on=LocalDate.of(2026,5,5);Ledger.apply(s,"budget",new JSONObject().put("id","b-all").put("category","Food & drinks").put("amount","500.00"));Ledger.apply(s,"budget",new JSONObject().put("id","b-sub").put("category","Food & drinks").put("subcategory","Hawker & Mamak").put("amount","100.00"));Ledger.apply(s,"transaction",tx("expense","60.00").put("category","Food & drinks").put("subcategory","Hawker & Mamak").put("date","2026-05-03"));Ledger.apply(s,"transaction",tx("expense","40.00").put("category","Food & drinks").put("subcategory","Restaurant & Cafe").put("date","2026-05-04"));JSONObject rSub=Finance.budget(s,Ledger.find(s.getJSONArray("budgets"),"b-sub"),on);eq(rSub.getLong("spent"),60_00L);eq(rSub.getLong("remaining"),40_00L);eq(rSub.getInt("spentPct"),60);yes(rSub.getString("paceStatus").equals("fast"));JSONObject rAll=Finance.budget(s,Ledger.find(s.getJSONArray("budgets"),"b-all"),on);eq(rAll.getLong("spent"),100_00L);JSONObject rep=Finance.report(s,on);eq(rep.getLong("dailyAllowance"),400_00L/java.time.temporal.ChronoUnit.DAYS.between(on,LocalDate.of(2026,6,1)));JSONObject nudge=Finance.weeklyBudgetNudge(s,on);yes(nudge!=null&&nudge.getString("subcategory").equals("Hawker & Mamak"));yes(nudge.getString("body").contains("ahead of pace"));});
  test("Cycle recap summarizes savings rate, top categories, top merchants and LHDN claimables",()->{JSONObject s=Ledger.initial();Ledger.apply(s,"transaction",new JSONObject().put("key",Ledger.id()).put("kind","income").put("amount","5000.00").put("account","cash").put("category","Salary").put("merchant","Employer").put("date","2026-06-05"));Ledger.apply(s,"transaction",tx("expense","1200.00").put("category","Food & drinks").put("merchant","Village Grocer").put("date","2026-06-08"));Ledger.apply(s,"transaction",tx("expense","300.00").put("category","Health & medical").put("subcategory","Pharmacy & Medicine").put("merchant","Watsons").put("date","2026-06-12"));JSONObject rc=Finance.cycleRecap(s,LocalDate.of(2026,6,15));eq(rc.getLong("totalIncome"),5000_00L);eq(rc.getLong("totalSpent"),1500_00L);eq(rc.getLong("netSaved"),3500_00L);eq(rc.getInt("savingsRatePct"),70);yes(rc.getJSONArray("topCategories").getJSONObject(0).getString("category").equals("Food & drinks"));yes(rc.getJSONArray("topMerchants").getJSONObject(0).getString("merchant").equals("Village Grocer"));yes(rc.getInt("claimableCount")>=1);});
  test("Bahasa Melayu setting localizes weekly budget nudge and rejects unsupported language",()->{JSONObject s=Ledger.initial();yes(s.getJSONObject("settings").getString("lang").equals("en"));rejects(()->Ledger.apply(s,"settings",new JSONObject().put("lang","fr")));Ledger.apply(s,"settings",new JSONObject().put("lang","ms"));yes(s.getJSONObject("settings").getString("lang").equals("ms"));LocalDate on=LocalDate.of(2026,5,5);Ledger.apply(s,"budget",new JSONObject().put("id","b-ms").put("category","Food & drinks").put("amount","100.00"));Ledger.apply(s,"transaction",tx("expense","60.00").put("category","Food & drinks").put("date","2026-05-03"));JSONObject nudge=Finance.weeklyBudgetNudge(s,on);yes(nudge!=null&&nudge.getString("title").equals("Semakan kadar bajet mingguan")&&nudge.getString("body").contains("lebih cepat daripada kadar"));});
  test("OCR header noise filtering, split-line amount, 5-sen rounding and item classification",()->{
   JSONObject r1=ReceiptParser.parse("SIMPLIFIED TAX INVOICE\nLOT 12 JALAN MERU\n41050 KLANG SELANGOR\nTEL: 03-3362 6863\n99 SPEEDMART SDN BHD (519537-X)\n15 Oct 2026\nSubtotal RM 12.48\nTOTAL RM 12.48\nRounding Adj +0.02\nTOTAL AFTER ROUNDING RM 12.50\nCash RM 50.00\nChange RM 37.50");
   yes(r1.getString("merchant").equals("99 SPEEDMART"));
   eq(r1.getLong("amount"),1250);
   yes(r1.getString("date").equals("2026-10-15"));
   yes(r1.getString("category").equals("Groceries"));
   yes(r1.getString("subcategory").equals("Convenience Store (99 Speedmart / 7-Eleven / FamilyMart)"));
   JSONObject r2=ReceiptParser.parse("TAX INVOICE\nSYARIKAT PERNIAGAAN CAHAYA SDN BHD\nDate: 20/10/2026\nPANADOL ACTIFAST 20S  15.90\nVITAMIN C 30.00\nTOTAL PAYABLE (RM)\n45.90");
   yes(r2.getString("merchant").equals("SYARIKAT PERNIAGAAN CAHAYA"));
   eq(r2.getLong("amount"),4590);
   yes(r2.getString("date").equals("2026-10-20"));
   yes(r2.getString("category").equals("Health & medical"));
   yes(r2.getString("subcategory").equals("Pharmacy & Medicine"));
   JSONObject r3=ReceiptParser.parse("Kopi Kiosk\nTotal RM12.48\nRounding Adj 0.02\nTotal RM12.50");
   eq(r3.getLong("amount"),1250);
  });
  test("PaymentParser gateway stripping, SSM normalization and Malaysian taxonomy",()->{
   JSONObject tnb=PaymentParser.parse("Paid RM88.00 to FPX*TENAGA NASIONAL BERHAD (419026-U) via DuitNow","Bank");
   yes(tnb.getString("merchant").equals("TENAGA NASIONAL"));
   yes(tnb.getString("category").equals("Bills & utilities")&&tnb.getString("subcategory").equals("Electricity (TNB)"));
   JSONObject kopi=PaymentParser.parse("Payment of RM15.90 at IPAY88 * ORIENTAL KOPI SDN BHD successful","Wallet");
   yes(kopi.getString("merchant").equals("ORIENTAL KOPI"));
   yes(kopi.getString("category").equals("Food & drinks")&&kopi.getString("subcategory").equals("Hawker & Mamak"));
   JSONObject diy=PaymentParser.parse("You have paid RM32.50 at MR. DIY (M) SDN BHD","TNG");
   yes(diy.getString("merchant").equals("MR. DIY (M)"));
   yes(diy.getString("category").equals("Shopping")&&diy.getString("subcategory").equals("Home & Living"));
   JSONObject mac=PaymentParser.parse("Paid RM2999.00 at MACHINES SDN BHD","Bank");
   yes(mac.getString("category").equals("Shopping")&&mac.getString("subcategory").equals("Electronics & Gadgets"));
   JSONObject lab=PaymentParser.parse("Paid RM180.00 at PATHLAB HEALTH","Bank");
   yes(lab.getString("category").equals("Health & medical")&&lab.getString("subcategory").equals("Full Medical Checkup (LHDN)"));
   JSONObject ev=PaymentParser.parse("Paid RM24.00 at JOMCHARGE EV","Wallet");
   yes(ev.getString("category").equals("Transport")&&ev.getString("subcategory").equals("Petrol & EV Charging"));
  });
  test("CsvImport auto-classifies uncategorized rows via rules, ledger history and PaymentParser",()->{
   JSONObject s=Ledger.initial();
   Ledger.apply(s,"transaction",tx("expense","42.00").put("merchant","Special Bistro").put("category","Entertainment & travel").put("subcategory","Movies, Concerts & Events"));
   Ledger.apply(s,"rule",new JSONObject().put("match","grabfood").put("category","Family & gifts").put("subcategory","Childcare & Family Support").put("priority",25));
   JSONObject map=imported().put("note",3);
   String csv="Date,Amount,Merchant,Note\n2026-10-01,42.00,Special Bistro,\n2026-10-02,19.50,GrabFood Malaysia,\n2026-10-03,14.80,FPX*99 SPEEDMART,\n2026-10-04,129.00,Unknown Corner Stall,Unifi bill payment";
   JSONArray rows=CsvImport.preview(csv,map,s);
   yes(rows.getJSONObject(0).getString("category").equals("Entertainment & travel"));
   yes(rows.getJSONObject(1).getString("category").equals("Family & gifts")&&rows.getJSONObject(1).getString("subcategory").equals("Childcare & Family Support"));
   yes(rows.getJSONObject(2).getString("category").equals("Groceries")&&rows.getJSONObject(2).getString("subcategory").equals("Convenience Store (99 Speedmart / 7-Eleven / FamilyMart)"));
   yes(rows.getJSONObject(3).getString("category").equals("Bills & utilities")&&rows.getJSONObject(3).getString("subcategory").equals("Home Internet & WiFi (Unifi / Time)"));
  });
  test("LHDN relief detection covers Machines, BookXcess, Pathlab, Al-Ikhsan and Gentari EV charging",()->{
   JSONObject s=Ledger.initial();int yr=LocalDate.now().getYear();
   Ledger.apply(s,"transaction",tx("expense","3000.00").put("date",yr+"-02-01").put("category","Shopping").put("subcategory","Electronics & Gadgets").put("merchant","Machines"));
   Ledger.apply(s,"transaction",tx("expense","120.00").put("date",yr+"-02-05").put("category","Education").put("subcategory","Books & Stationery").put("merchant","BookXcess"));
   Ledger.apply(s,"transaction",tx("expense","250.00").put("date",yr+"-02-10").put("category","Health & medical").put("subcategory","Full Medical Checkup (LHDN)").put("merchant","Pathlab"));
   Ledger.apply(s,"transaction",tx("expense","180.00").put("date",yr+"-02-15").put("category","Health & medical").put("subcategory","Gym, Sports & Fitness").put("merchant","Al-Ikhsan"));
   Ledger.apply(s,"transaction",tx("expense","45.00").put("date",yr+"-02-20").put("category","Transport").put("subcategory","Petrol & EV Charging").put("merchant","Gentari"));
   JSONObject det=Finance.calculateTax(s,null,yr).getJSONObject("ledgerDetected");
   eq(det.getLong("lifestyle"),3120_00L);
   eq(det.getLong("medical"),250_00L);
   eq(det.getLong("sports"),180_00L);
   eq(det.getLong("sspnPrs"),45_00L);
  });
  test("Receipt Net Amount extraction, header cleanup and purchase confirmation expense guard",()->{
   JSONObject r1=ReceiptParser.parse("Yi Fang Tea Co\nDate: 02/02/2026\nSubtotal: RM 10.50\nService Tax: RM 0.105\nNet Amount: RM 10.61");
   eq(r1.getLong("amount"),1061);
   yes(r1.getString("merchant").equals("Yi Fang Tea Co"));
   yes(r1.getString("date").equals("2026-02-02"));
   JSONObject r2=ReceiptParser.parse("Nota: Telekom Malaysia\nDate: 11/03/2026\nAmount Due: RM 53.10");
   yes(r2.getString("merchant").equals("Telekom Malaysia"));
   eq(r2.getLong("amount"),5310);
   JSONObject p1=PaymentParser.parse("Payment received from Boost for your purchase at Jaya Grocer\nReference: TXN-20260707\nPaid Amount: RM 15.00","Boost");
   yes(p1!=null);
   yes(p1.getString("kind").equals("expense"));
   yes(p1.getString("merchant").equals("Jaya Grocer"));
   eq(p1.getLong("amount"),1500);
   yes(p1.getString("category").equals("Groceries"));
   JSONObject inc=PaymentParser.parse("DuitNow transfer of RM 250.00 received from Ahmad","Maybank");
   yes(inc!=null&&inc.getString("kind").equals("income")&&inc.getLong("amount")==25000);
  });
  test("MlClassifier sparse TF-IDF fallback classifies unseen SMEs safely and respects confidence threshold",()->{
   String mockModel="{\"version\":1,\"classes\":[\"Transport||Vehicle Maintenance & Service\",\"Education||Books & Stationery\"],\"intercepts\":[0.0,0.0],\"features\":{\"w:tukar\":[2.0,0,[[0,2.5]]],\"w:minyak\":[2.0,0,[[0,2.5]]],\"w:servis\":[2.0,0,[[0,2.5]]],\"c: servis \":[2.0,1,[[0,2.0]]],\"w:buku\":[2.0,0,[[1,2.5]]],\"w:latihan\":[2.0,0,[[1,2.5]]]}}";
   yes(MlClassifier.loadFromStream(new ByteArrayInputStream(mockModel.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
   try{
    MlClassifier.Prediction p=MlClassifier.predict("Syarikat Kejuruteraan Jaya","Tukar minyak enjin dan servis penuh kereta RM180.00");
    yes(p!=null&&p.category.equals("Transport")&&p.subcategory.equals("Vehicle Maintenance & Service")&&p.probability>0.7);
    String[] cls=PaymentParser.classify("Syarikat Kejuruteraan Jaya","Receipt scan","Tukar minyak enjin dan servis penuh kereta RM180.00");
    yes(cls[0].equals("Transport")&&cls[1].equals("Vehicle Maintenance & Service"));
    String[] unk=PaymentParser.classify("KEDAI SERBANEKA XYZ","TNG","paid rm9.90 at kedai serbaneka xyz");
    yes(unk[0].equals("Miscellaneous"));
   }finally{
    MlClassifier.clear();
   }
  });
  test("Malaysian integer RM receipts, Tunai-Baki fallback, BM multi-line notifications and address filtering",()->{
   JSONObject intRm=ReceiptParser.parse("KEDAI RIAH\nLot 8, Jalan Cheras\n22 Jun 2026\nAngpao Raya: RM 100\nCukai Perkhidmatan: RM 10\nJumlah Perlu Dibayar: RM 110\nBayaran Berjaya");
   eq(intRm.getLong("amount"),11000);
   JSONObject bayaran=ReceiptParser.parse("Kedai Pembiayaan Tunai\n20 NOVEMBER 2026\nBayaran RM 1200.00\nTunai: RM 1250.00\nBaki Kembali: RM 50.00");
   eq(bayaran.getLong("amount"),120000);
   JSONObject cashDiff=ReceiptParser.parse("Bengkel AutoZone Sdn Bhd\nNo. 10, Jalan Setia\n10/01/2026\nAngsuran Kenderaan\nTunai: RM 2,300.00\nBaki: RM 0.00");
   eq(cashDiff.getLong("amount"),230000);
   JSONObject sari=ReceiptParser.parse("Sari Garden, Cheras\n4/10/2026\nProduk Kecantikan: RM 40.50\nTunai: RM 50.00\nBaki: RM 9.50");
   eq(sari.getLong("amount"),4050);
   JSONObject addrGuard=ReceiptParser.parse("Electricity Power Sdn Bhd\nNo. 12, Jalan LRT\n47500 Petaling Jaya\n19/08/2026\nElectricity Bill RM 450.00\nGrand Total RM 450.00");
   yes(addrGuard.getString("category").equals("Bills & utilities")&&addrGuard.getString("subcategory").equals("Electricity (TNB)"));
   JSONObject bmMulti=PaymentParser.parse("Bayaran Berjaya: RM 26.50\nPejabat Pasar Sentral\nKod Transaksi: 123","Bank");
   yes(bmMulti!=null&&bmMulti.getString("merchant").equals("Pejabat Pasar Sentral"));
   JSONObject bmLabel=PaymentParser.parse("Bayaran Berjaya\nTarikh: 04 Okt 2026\nBayaran kepada: Salon Anisa, Cheras\nCukai Perkhidmatan: RM 10.00","Bank");
   yes(bmLabel!=null&&bmLabel.getString("merchant").equals("Salon Anisa, Cheras")&&bmLabel.getLong("amount")==1000);
   JSONObject lotSkip=PaymentParser.parse("You have paid RM125.50 to Lot 12, Jalan Pinang, George Town for your purchase at Sinar Cafe.","Bank");
   yes(lotSkip!=null&&lotSkip.getString("merchant").equals("Sinar Cafe"));
   JSONObject set=new JSONObject().put("digest",false);
   JSONObject dr=new JSONObject().put("id","d1");
   yes(Extras.shouldPromptDraft(false,set,dr,true));
   yes(!Extras.shouldPromptDraft(true,set,dr,true));
   yes(!Extras.shouldPromptDraft(false,set,dr,false));
    yes(!Extras.shouldPromptDraft(false,set,new JSONObject().put("id","d2").put("duplicateOf","tx1"),true));
  });
  test("Hierarchical ML, BM receipt dates, Malay alerts, live debt paydown, goal deltas and MY CSV presets",()->{
   JSONObject bmOct=ReceiptParser.parse("KEDAI RUNCIT BAHAGIA\nNo 18, Jalan Bukit\n8 Oktober 2026\nTotal: RM 24.50");
   yes(bmOct.getString("date").equals("2026-10-08"));yes(bmOct.getString("merchant").equals("KEDAI RUNCIT BAHAGIA"));eq(bmOct.getLong("amount"),2450);
   JSONObject bmOgos=ReceiptParser.parse("CAFE KITA\n23 Ogos 2026\nTotal RM 12.00");
   yes(bmOgos.getString("date").equals("2026-08-23"));
   JSONObject spDate=ReceiptParser.parse("Kedai Emas Murni\n24 02 2026\nJumlah: RM 300.00");
   yes(spDate.getString("date").equals("2026-02-24"));
   JSONObject mdDate=ReceiptParser.parse("KLINIK PRIMA\nMay 01, 2026\nAmount Due: RM 65.00");
   yes(mdDate.getString("date").equals("2026-05-01"));
   JSONObject bmNotif=PaymentParser.parse("Notifikasi Pembayaran\nBayaran kepada: Kedai Buku Ilmu\nJumlah: RM 45.00","Bank");
   yes(bmNotif!=null&&bmNotif.getString("merchant").equals("Kedai Buku Ilmu")&&bmNotif.getLong("amount")==4500&&bmNotif.getString("category").equals("Education"));
   JSONObject bmRef=PaymentParser.parse("Nota Pembayaran: #67889\nAnda telah membayar RM 35.00 kepada Kafe Santai pada 05 Oct 2026","Bank");
   yes(bmRef!=null&&bmRef.getString("merchant").equals("Kafe Santai")&&bmRef.getLong("amount")==3500);
   java.nio.file.Path modelPath=java.nio.file.Paths.get("app/src/main/assets/moneylens_classifier.bin.gz");
   if(java.nio.file.Files.exists(modelPath)){
    try{
     MlClassifier.loadFromPath(modelPath);
     MlClassifier.Prediction pred=MlClassifier.predict("Klinik Pergigian Harapan","scaling");
     yes(pred.categoryProbability>=pred.probability&&pred.categoryProbability<=1.0001);
    }finally{MlClassifier.clear();}
   }

   JSONObject s=Ledger.initial();
   String acctId=s.getJSONArray("accounts").getJSONObject(0).getString("id");
   Ledger.apply(s,"transaction",new JSONObject().put("key","op1").put("kind","income").put("amount","5000.00").put("account",acctId).put("category","Salary").put("date",LocalDate.now().toString()));
   Extras.apply(s,"debt",new JSONObject().put("id","d_auto").put("name","Auto Pay Loan").put("type","loan").put("balance","1000.00").put("minPayment","200.00").put("apr","12").put("rateType","reducing").put("dueDay",15).put("account",acctId).put("createReminder",true));
   String billId=Ledger.find(s.getJSONArray("debts"),"d_auto").getString("billId");
   Extras.apply(s,"payBillAuto",new JSONObject().put("id",billId));
   eq(Ledger.find(s.getJSONArray("debts"),"d_auto").getLong("balance"),81000L);
   JSONObject paidTx=null;JSONArray txs=s.getJSONArray("transactions");
   for(int i=0;i<txs.length();i++){JSONObject t=txs.getJSONObject(i);if(billId.equals(t.optString("billId"))&&!t.optBoolean("voided"))paidTx=t;}
   yes(paidTx!=null&&paidTx.getLong("debtPrincipalApplied")==19000L);
   String txId=paidTx.getString("id");
   Ledger.apply(s,"void",new JSONObject().put("id",txId));
   eq(Ledger.find(s.getJSONArray("debts"),"d_auto").getLong("balance"),100000L);
   Ledger.apply(s,"void",new JSONObject().put("id",txId).put("restore",true));
   eq(Ledger.find(s.getJSONArray("debts"),"d_auto").getLong("balance"),81000L);
   Extras.apply(s,"unlinkBill",new JSONObject().put("id",txId));
   eq(Ledger.find(s.getJSONArray("debts"),"d_auto").getLong("balance"),100000L);
   Extras.apply(s,"matchBill",new JSONObject().put("id",billId).put("transactionId",txId));
   eq(Ledger.find(s.getJSONArray("debts"),"d_auto").getLong("balance"),81000L);

   Ledger.apply(s,"goal",new JSONObject().put("id","g_pc").put("name","PC Build").put("target","3000.00").put("saved","200.00").put("targetDate",LocalDate.now().plusMonths(3).toString()));
   Extras.apply(s,"adjustGoal",new JSONObject().put("id","g_pc").put("delta",5000L));
   eq(Ledger.find(s.getJSONArray("goals"),"g_pc").getLong("saved"),25000L);
   Extras.apply(s,"adjustGoal",new JSONObject().put("id","g_pc").put("delta",-999999L));
   eq(Ledger.find(s.getJSONArray("goals"),"g_pc").getLong("saved"),0L);

   String mbCsv="Transaction Date,Description,Debit,Credit,Balance\n14/11/2026,JAYA GROCER,85.40,,914.60\n15/11/2026,ACME PAYROLL,,4500.00,5414.60\n";
   JSONObject insp=CsvImport.inspect(mbCsv);
   JSONObject am=insp.getJSONObject("autoMap");
   yes(am.getString("preset").equals("Maybank2u / MAE"));
   eq(am.getInt("debit"),2);eq(am.getInt("credit"),3);yes(am.getString("dateFormat").equals("dmy"));
   JSONArray prev=CsvImport.preview(mbCsv,new JSONObject(am.toString()).put("account",acctId),s);
   yes(prev.getJSONObject(0).getString("kind").equals("expense"));yes(prev.getJSONObject(0).getString("amount").equals("85.40"));yes(prev.getJSONObject(0).getString("date").equals("2026-11-14"));
   yes(prev.getJSONObject(1).getString("kind").equals("income"));yes(prev.getJSONObject(1).getString("amount").equals("4500.00"));

   String cimbCsv="Date,Transaction Details,Money Out,Money In\n14 Nov 2026,TNG RELOAD,50.00,\n";
   JSONObject inspCimb=CsvImport.inspect(cimbCsv);
   yes(inspCimb.getJSONObject("autoMap").getString("preset").equals("CIMB Octo"));
   yes(inspCimb.getJSONObject("autoMap").getString("dateFormat").equals("dmmmy"));
   JSONArray prevCimb=CsvImport.preview(cimbCsv,new JSONObject(inspCimb.getJSONObject("autoMap").toString()).put("account",acctId),s);
   yes(prevCimb.getJSONObject(0).getString("date").equals("2026-11-14"));yes(prevCimb.getJSONObject(0).getString("kind").equals("expense"));
  });
  test("phase6 biometric lockTimeoutSec and parser precision v2.2",()->{
   JSONObject s=Ledger.initial();
   yes(s.getJSONObject("settings").getInt("lockTimeoutSec")==0);
   for(int valid:new int[]{0,60,300,900}){
    Ledger.apply(s,"settings",new JSONObject().put("appLock",true).put("lockTimeoutSec",valid));
    yes(s.getJSONObject("settings").getBoolean("appLock"));
    yes(s.getJSONObject("settings").getInt("lockTimeoutSec")==valid);
   }
   boolean rejected=false;
   try{
    Ledger.apply(s,"settings",new JSONObject().put("lockTimeoutSec",45));
   }catch(IllegalArgumentException e){rejected=true;}
   yes(rejected);

   String rotiNotif="Pembayaran telah berjaya!\n\n-\nRM 15.00\n-\nKopi O\n-\nRM 3.00\n-\nCukai Perkhidmatan (6%)\n-\nRM 1.08\nTotal: RM 19.08\n\nPeniaga:\nKedai Roti Canai";
   JSONObject pRoti=PaymentParser.parse(rotiNotif,"com.touchngo.ewallet");
   yes(pRoti!=null&&pRoti.getLong("amount")==1908&&pRoti.getString("merchant").equals("Kedai Roti Canai")&&pRoti.getString("category").equals("Food & drinks"));

   String prsNotif="Bayaran berjaya kepada Klinik Simpanan Persaraan PRS, Seremban 70300 sebanyak RM 250.00";
   JSONObject pPrs=PaymentParser.parse(prsNotif,"my.com.maybank2u.m2umobile");
   yes(pPrs!=null&&pPrs.getString("merchant").equals("Klinik Simpanan Persaraan PRS")&&pPrs.getString("category").equals("Investments & savings")&&pPrs.getString("subcategory").equals("PRS (Private Retirement Scheme)"));

   JSONObject pSpeed=PaymentParser.parse("You paid RM 14.90 to 99 Spe3dmart","com.touchngo.ewallet");
   yes(pSpeed!=null&&pSpeed.getString("category").equals("Groceries"));

   String postTaxReceipt="Rcv:R78901 12 Oct 2026\nNASI KANDAR PELITA\nJumlah Perlu Dibayar RM 22.00\nCukai Perkhidmatan (6%) RM 1.32\nTunai RM 30.00\nBaki RM 6.68";
   JSONObject rPost=ReceiptParser.parse(postTaxReceipt);
   yes(rPost.getString("merchant").equals("NASI KANDAR PELITA")&&rPost.getLong("amount")==2332);
  });
  test("phase7 priceHikes, LHDN reliefOptimizer, foreign FX auto-tag and parser v2.3",()->{
   JSONObject s=Ledger.initial();
   String acct=s.getJSONArray("accounts").getJSONObject(0).getString("id");
   Ledger.apply(s,"bill",new JSONObject().put("name","Unifi Home Fibre").put("amount","129.00").put("account",acct).put("category","Bills & utilities").put("date","2026-11-20").put("frequency","monthly"));
   String billId=s.getJSONArray("bills").getJSONObject(0).getString("id");
   Ledger.apply(s,"transaction",new JSONObject().put("key","u1").put("kind","expense").put("amount","129.00").put("account",acct).put("category","Bills & utilities").put("merchant","Unifi Home Fibre").put("date","2026-09-15"));
   Ledger.apply(s,"transaction",new JSONObject().put("key","u2").put("kind","expense").put("amount","129.00").put("account",acct).put("category","Bills & utilities").put("merchant","Unifi Home Fibre").put("date","2026-10-15"));
   Ledger.apply(s,"transaction",new JSONObject().put("key","u3").put("kind","expense").put("amount","149.00").put("account",acct).put("category","Bills & utilities").put("merchant","Unifi Home Fibre").put("date","2026-11-14"));
   JSONArray hikes=Finance.priceHikes(s);
   yes(hikes.length()==1);
   JSONObject h=hikes.getJSONObject(0);
   yes(h.getString("merchant").equals("Unifi Home Fibre")&&h.getLong("previousAvg")==12900&&h.getLong("latestAmount")==14900&&h.getLong("deltaAmount")==2000&&h.getString("billId").equals(billId));
   Extras.apply(s,"updateBillAmount",new JSONObject().put("id",billId).put("amountMinor",14900L));
   yes(s.getJSONArray("bills").getJSONObject(0).getLong("amount")==14900L);

   Extras.apply(s,"taxProfile",new JSONObject().put("monthlyBaseSalary","8000").put("epfRate","11").put("lifestyle","500"));
   JSONObject tax=Finance.calculateTax(s,null,2026);
   yes(tax.getLong("marginalRate")>0&&tax.getLong("maxAdditionalTaxSavings")>0);
   JSONArray opt=tax.getJSONArray("reliefOptimizer");
   yes(opt.length()>=5);
   JSONObject lifeOpt=opt.getJSONObject(0);
   yes(lifeOpt.getString("key").equals("lifestyle")&&lifeOpt.getLong("unused")==2000_00L&&lifeOpt.getLong("potentialTaxSaved")>0);

   JSONObject fxNotif=PaymentParser.parse("You spent SGD 25.00 (RM 82.50) at Changi Airport Jewel","my.com.maybank2u.m2umobile");
   yes(fxNotif!=null&&fxNotif.getLong("amount")==8250&&fxNotif.getString("originalCurrency").equals("SGD")&&fxNotif.getString("originalAmount").equals("25.00")&&fxNotif.getString("exchangeRate").startsWith("3.3"));

   String maju="Bayaran Berjaya\nKedai Elektronik Maju\n25 May 2026\n\nBarang: Television LED 43-inch\nJumlah: RM 1499.00\nCukai Perkhidmatan: RM 119.92\n\nJumlah Dibayar: RM 1618.92\nPembayaran Tunai Berjaya";
   JSONObject pMaju=PaymentParser.parse(maju,"com.touchngo.ewallet");
   yes(pMaju!=null&&pMaju.getString("merchant").equals("Kedai Elektronik Maju")&&pMaju.getLong("amount")==161892);

   JSONObject rNoisy=ReceiptParser.parse("HDRLH6 JB TYPX HOTTLS\nTVEEL APYBL (RM)\n200.50\nSUBTOTAL: RM 195.00\n15 AUG 2026");
   yes(rNoisy.getLong("amount")==20050&&rNoisy.getString("date").equals("2026-08-15"));
  });
  test("phase8 eco notification prefilter, cached rules, ml lazy trim and ecoCapture setting",()->{
   JSONObject s=Ledger.initial();
   yes(s.getJSONObject("settings").getBoolean("ecoCapture"));
   Ledger.apply(s,"settings",new JSONObject().put("ecoCapture",false));
   yes(!s.getJSONObject("settings").getBoolean("ecoCapture"));

   yes(PaymentParser.isLikelyPayment("You paid RM 14.90 to 99 Speedmart"));
   yes(PaymentParser.isLikelyPayment("You spent SGD 25.00 (RM 82.50) at Changi Airport"));
   yes(PaymentParser.isLikelyPayment("Bayaran berjaya 15.00 ke Restoran Pelita"));
   yes(!PaymentParser.isLikelyPayment(null));
   yes(!PaymentParser.isLikelyPayment("abc"));
   yes(!PaymentParser.isLikelyPayment("Downloading 45% (12 MB / 30 MB)"));
   yes(!PaymentParser.isLikelyPayment("Your Maybank2u TAC is 482910"));
   yes(!PaymentParser.isLikelyPayment("Login OTP: 918273"));
   yes(!PaymentParser.isLikelyPayment("3 new messages from Ali"));
   yes(!PaymentParser.isLikelyPayment("Battery 15% remaining"));

   MlClassifier.Prediction p1=MlClassifier.predict("Klinik Kesihatan","Rawatan");
   yes(p1!=null&&MlClassifier.isLoaded());
   MlClassifier.trim();
   yes(!MlClassifier.isLoaded());
   MlClassifier.Prediction p2=MlClassifier.predict("Klinik Kesihatan","Rawatan");
   yes(p2!=null&&MlClassifier.isLoaded()&&p1.category.equals(p2.category)&&Math.abs(p1.probability-p2.probability)<1e-9);

   // Phase 9: 2025/2026 Malaysian & global digital merchant regression tests
   JSONObject rZus=PaymentParser.parse("GX Card spend RM13.90 at ZUS COFFEE DAMANSARA PERDANA via GXBank.","GXBank");
   yes(rZus!=null&&rZus.getString("category").equals("Food & drinks")&&rZus.getString("subcategory").equals("Coffee, Tea & Drinks"));
   JSONObject rChagee=PaymentParser.parse("You have paid RM 16.90 at CHAGEE PAVILION KL. Wallet balance: RM 88.10.","TNG eWallet");
   yes(rChagee!=null&&rChagee.getString("category").equals("Food & drinks")&&rChagee.getString("subcategory").equals("Coffee, Tea & Drinks"));
   JSONObject rGentari=PaymentParser.parse("Setel payment of RM 48.50 completed at Gentari EV Charging Sunway Pyramid.","Setel");
   yes(rGentari!=null&&rGentari.getString("category").equals("Transport")&&rGentari.getString("subcategory").equals("Petrol & EV Charging"));
   JSONObject rCu=PaymentParser.parse("AEON Bank Debit Card-i transaction RM 11.40 at CU Mart Mont Kiara.","AEON Bank");
   yes(rCu!=null&&rCu.getString("category").equals("Groceries")&&rCu.getString("subcategory").contains("Convenience Store"));
   JSONObject rGpt=PaymentParser.parse("You spent USD 20.00 (RM 89.00) at ChatGPT OpenAI San Francisco.","Maybank MAE");
   yes(rGpt!=null&&rGpt.getString("category").equals("Bills & utilities")&&rGpt.getString("subcategory").equals("Streaming & App Subscriptions")&&rGpt.optString("originalCurrency").equals("USD"));
   JSONObject rMoomoo=PaymentParser.parse("FPX payment of RM 500.00 to Moomoo MY completed.","RHB Mobile");
   yes(rMoomoo!=null&&rMoomoo.getString("category").equals("Investments & savings")&&rMoomoo.getString("subcategory").equals("Stocks, ETF & Crypto"));
   JSONObject rPop=PaymentParser.parse("Payment of RM 49.90 at Pop Mart TRX via ShopeePay completed.","ShopeePay");
   yes(rPop!=null&&rPop.getString("category").equals("Entertainment & travel")&&rPop.getString("subcategory").equals("Games & Hobbies"));
   JSONObject rFx=PaymentParser.parse("Foreign currency fee RM 3.50 charged for purchase at Asian Food Emporium.","Maybank");
   yes(rFx!=null&&rFx.getString("category").equals("Fees & charges")&&rFx.getString("subcategory").equals("Foreign Currency Fee"));
   JSONObject rBolt=PaymentParser.parse("You have paid RM 18.00 at Bolt Ride KL via TNG eWallet.","TNG eWallet");
   yes(rBolt!=null&&rBolt.getString("category").equals("Transport")&&rBolt.getString("subcategory").equals("E-Hailing (Grab / AirAsia Ride)"));
  });
  test("Phase 10 MY BNPL, ShopeePay, hawkers, 2-pass account matching & auto-record",()->{
   yes(PaymentParser.KNOWN_APPS.length>=25);
   yes(PaymentParser.knownAppLabel("com.shopee.pay.my").equals("ShopeePay MY"));
   yes(PaymentParser.knownAppLabel("com.atome.my").equals("Atome BNPL"));
   yes(PaymentParser.knownAppLabel("my.com.rytbank").equals("Ryt Bank"));

   JSONObject spHawker=PaymentParser.parse("ShopeePay Payment Successful: You have paid RM 8.50 at Nasi Lemak Wanjo Kampung Baru.","ShopeePay MY");
   yes(spHawker!=null&&spHawker.getString("merchant").equals("Nasi Lemak Wanjo Kampung Baru")&&spHawker.getString("category").equals("Food & drinks")&&spHawker.getString("subcategory").equals("Hawker & Mamak"));

   JSONObject spayHawker=PaymentParser.parse("Your SPayLater payment of RM 12.00 for your recent order at Ayam Penyet Bangsar Hawker has been processed.","Shopee (SPayLater / ShopeePay)");
   yes(spayHawker!=null&&spayHawker.getString("merchant").equals("Ayam Penyet Bangsar Hawker")&&spayHawker.getString("category").equals("Food & drinks")&&spayHawker.getString("subcategory").equals("Hawker & Mamak"));

   JSONObject spayRepay=PaymentParser.parse("Payment of RM 49.90 for SPayLater installment completed. Available credit limit: RM 1,500.00.","Shopee SPayLater");
   yes(spayRepay!=null&&spayRepay.getString("category").equals("Loans, BNPL & Credit")&&spayRepay.getString("subcategory").equals("BNPL (SPayLater / GrabPayLater / Atome)"));

   JSONObject atomeCoffee=PaymentParser.parse("Your Atome payment of RM 16.90 at Zus Coffee has succeeded. 1/3 instalment settled.","Atome BNPL");
   yes(atomeCoffee!=null&&atomeCoffee.getString("merchant").equals("Zus Coffee")&&atomeCoffee.getString("category").equals("Food & drinks")&&atomeCoffee.getString("subcategory").equals("Coffee, Tea & Drinks"));

   JSONObject payflexWarung=PaymentParser.parse("You have paid RM 12.00 to Warung Pak Mat using PayFlex.","Boost / Boost PayFlex");
   yes(payflexWarung!=null&&payflexWarung.getString("merchant").equals("Warung Pak Mat")&&payflexWarung.getString("category").equals("Food & drinks")&&payflexWarung.getString("subcategory").equals("Hawker & Mamak"));

   JSONObject lazBnpl=PaymentParser.parse("LazPayLater payment of RM 89.00 at LAZADA MY completed.","Lazada (LazPayLater)");
   yes(lazBnpl!=null&&lazBnpl.getString("category").equals("Loans, BNPL & Credit")&&lazBnpl.getString("subcategory").equals("BNPL (SPayLater / GrabPayLater / Atome)"));

   JSONObject setelPark=PaymentParser.parse("Setel Parking payment of RM 4.00 at KLCC Parking.","Setel");
   yes(setelPark!=null&&setelPark.getString("category").equals("Transport")&&setelPark.getString("subcategory").equals("Parking"));

   JSONObject easyMrt=PaymentParser.parse("Payment of RM 5.00 at EasyMRT via PayFlex succeeded.","Boost / Boost PayFlex");
   yes(easyMrt!=null&&easyMrt.getString("category").equals("Transport")&&easyMrt.getString("subcategory").equals("Public Transit (MRT / LRT / Bus)"));

   JSONObject s=Ledger.initial();
   Ledger.apply(s,"account",new JSONObject().put("name","Maybank2u").put("type","bank").put("opening","1000.00"));
   Ledger.apply(s,"account",new JSONObject().put("name","ShopeePay").put("type","wallet").put("opening","20.00"));
   Ledger.apply(s,"account",new JSONObject().put("name","SPayLater").put("type","card").put("opening","0"));
   JSONArray accts=s.getJSONArray("accounts");
   String spId=Finance.matchAccountByName(accts,"ShopeePay MY","com.shopee.pay.my");
   String bnplId=Finance.matchAccountByName(accts,"Shopee SPayLater","com.shopee.my");
   String mbbId=Finance.matchAccountByName(accts,"Maybank2u","com.maybank2u.life");
   yes(!spId.isEmpty()&&!bnplId.isEmpty()&&!spId.equals(bnplId));

   long now=System.currentTimeMillis();
   JSONObject reloadDraft=Extras.captureState(s,"com.shopee.pay.my","ShopeePay MY","k-reload","Top up RM 50.00 from Maybank2u successful.",now,now);
   yes(reloadDraft!=null&&reloadDraft.optBoolean("autoRecorded")&&"transfer".equals(reloadDraft.optString("kind"))&&mbbId.equals(reloadDraft.optString("account"))&&spId.equals(reloadDraft.optString("to")));

   JSONObject atomeDraft=Extras.captureState(s,"com.atome.my","com.atome.my","k-atome","Your Atome payment of RM 16.90 at Nasi Kandar Line Clear has succeeded.",now+1000,now+1000);
   yes(atomeDraft!=null&&atomeDraft.optBoolean("autoRecorded")&&atomeDraft.getString("category").equals("Food & drinks")&&atomeDraft.getString("subcategory").equals("Hawker & Mamak"));
  });
  test("Phase 11 expanded category notification rules & real-time category budget alerts",()->{
   JSONObject rent=PaymentParser.parse("You transferred RM 1,250.00 for Monthly Rent October.","MAE by Maybank2u");
   yes(rent!=null&&rent.getString("category").equals("Housing & property")&&rent.getString("subcategory").equals("Rent"));

   JSONObject pipe=PaymentParser.parse("Paid RM 180.00 to Tukang Paip Plumbing Works.","TNG eWallet");
   yes(pipe!=null&&pipe.getString("category").equals("Housing & property")&&pipe.getString("subcategory").equals("Home Repair & Maintenance"));

   JSONObject dobi=PaymentParser.parse("Paid RM 14.00 at dobiQueen Self Service Laundry.","TNG eWallet");
   yes(dobi!=null&&dobi.getString("category").equals("Groceries")&&dobi.getString("subcategory").equals("Household & Cleaning Supplies"));

   JSONObject wash=PaymentParser.parse("Paid RM 20.00 at Auto Spa Car Wash.","TNG eWallet");
   yes(wash!=null&&wash.getString("category").equals("Transport")&&wash.getString("subcategory").equals("Vehicle Maintenance & Service"));

   JSONObject allowance=PaymentParser.parse("RM 300.00 transferred for Parents Allowance via DuitNow.","MAE");
   yes(allowance!=null&&allowance.getString("category").equals("Family & gifts")&&allowance.getString("subcategory").equals("Parents Allowance"));

   JSONObject gift=PaymentParser.parse("Paid RM 120.00 to BloomThis Gift Hamper.","ShopeePay");
   yes(gift!=null&&gift.getString("category").equals("Family & gifts")&&gift.getString("subcategory").equals("Festive (Angpao / Duit Raya) & Gifts"));

   JSONObject insMed=PaymentParser.parse("RM 220.00 debited for Prudential PruBSN Medical Card policy.","CIMB OCTO");
   yes(insMed!=null&&insMed.getString("category").equals("Insurance & Takaful")&&insMed.getString("subcategory").equals("Medical & Health Card"));

   JSONObject insPa=PaymentParser.parse("Allianz Personal Accident Plan payment of RM 65.00 completed.","Maybank2u");
   yes(insPa!=null&&insPa.getString("category").equals("Insurance & Takaful")&&insPa.getString("subcategory").equals("Personal Accident"));

   JSONObject insEdu=PaymentParser.parse("Great Eastern Child Education Plan RM 150.00 deducted.","Maybank2u");
   yes(insEdu!=null&&insEdu.getString("category").equals("Insurance & Takaful")&&insEdu.getString("subcategory").equals("Education Insurance"));

   JSONObject insLife=PaymentParser.parse("Auto-debit of RM 110.00 for Takaful Ikhlas completed.","BIMB");
   yes(insLife!=null&&insLife.getString("category").equals("Insurance & Takaful")&&insLife.getString("subcategory").equals("Life Insurance / Takaful"));

   JSONObject outlets=PaymentParser.parse("Paid RM 45.00 at Pet Corner Outlets.","TNG eWallet");
   yes(outlets!=null&&!outlets.getString("category").equals("Transport"));

   // Category budget summary + threshold alerts (warn @ 80% & over @ >100%) + blur-safe formatting
   JSONObject s=Ledger.initial();
   Ledger.apply(s,"budget",new JSONObject().put("category","Food & drinks").put("amount","100.00"));
   long now=System.currentTimeMillis();
   JSONObject d1=Extras.captureState(s,"com.maybank2u.life","MAE","k-cat1","RM 85.00 at RESTORAN PELITA",now,now);
   yes(d1!=null&&d1.optBoolean("autoRecorded")&&d1.optBoolean("catHasBudget")&&d1.optInt("catBudgetPct")==85&&d1.optLong("catBudgetRemaining")==1500);
   JSONArray a1=Finance.evaluateCategoryAlerts(s,LocalDate.now(),"Food & drinks");
   yes(a1.length()==1&&"warn".equals(a1.getJSONObject(0).getString("level"))&&a1.getJSONObject(0).getString("title").contains("Food & drinks (85%)")&&a1.getJSONObject(0).getString("title").contains("🍲"));

   JSONObject d2=Extras.captureState(s,"com.maybank2u.life","MAE","k-cat2","RM 30.00 at ZUS COFFEE",now+2000,now+2000);
   yes(d2!=null&&d2.optBoolean("autoRecorded")&&d2.optInt("catBudgetPct")==115&&d2.optLong("catBudgetRemaining")==-1500);
   JSONArray a2=Finance.evaluateCategoryAlerts(s,LocalDate.now(),"Food & drinks");
   yes(a2.length()==1&&"over".equals(a2.getJSONObject(0).getString("level"))&&a2.getJSONObject(0).getString("title").contains("Budget exceeded")&&!a2.getJSONObject(0).getString("key").equals(a1.getJSONObject(0).getString("key")));

   JSONObject prefs=s.getJSONObject("settings");
   String tClear=Extras.formatRecordedTitle(d2,prefs,false,false),bClear=Extras.formatRecordedBody(d2,prefs,false,false);
   yes(tClear.contains("🍲")&&tClear.contains("RM 30.00")&&bClear.contains("115% budget (RM 15.00 over)"));
   String tBlur=Extras.formatRecordedTitle(d2,prefs,false,true),bBlur=Extras.formatRecordedBody(d2,prefs,false,true);
   yes(tBlur.contains("🍲")&&!tBlur.contains("30.00")&&!bBlur.contains("15.00")&&!bBlur.contains("115%"));

   Ledger.apply(s,"settings",new JSONObject().put("lang","ms"));
   JSONArray aMs=Finance.evaluateCategoryAlerts(s,LocalDate.now(),"Food & drinks");
   yes(aMs.length()==1&&aMs.getJSONObject(0).getString("title").contains("Makanan & minuman")&&aMs.getJSONObject(0).getString("title").contains("Melebihi bajet"));
  });
  test("Phase 12 smart refund detection and full/partial auto-matcher adjust category spend",()->{
   JSONObject s=Ledger.initial();
   Ledger.apply(s,"account",new JSONObject().put("name","Touch 'n Go eWallet").put("type","wallet").put("opening","500.00"));
   String tngId=s.getJSONArray("accounts").getJSONObject(1).getString("id");
   String buyDt=LocalDate.now().minusDays(4).toString(),refDt=LocalDate.now().toString();
   Ledger.post(s,new JSONObject().put("key","p12-orig").put("kind","expense").put("amount","100.00").put("account",tngId).put("category","Shopping").put("subcategory","Clothing, Bags & Footwear").put("merchant","UNIQLO Malaysia").put("date",buyDt));
   JSONArray txArr=s.getJSONArray("transactions");
   String origId=txArr.getJSONObject(txArr.length()-1).getString("id");

   // Reject refund policy/request promos and keep non-refundable deposits as expense
   yes(PaymentParser.parse("Your refund request from Shopee for RM 50.00 has been submitted","Shopee")==null);
   JSONObject nonRef=PaymentParser.parse("Non-refundable deposit RM 50.00 paid to Studio KL","MAE by Maybank2u");
   yes(nonRef!=null);
   yes("expense".equals(nonRef.getString("kind")));

   // Partial EN refund
   JSONObject d1=PaymentParser.parse("Refund of RM 40.00 from UNIQLO Malaysia credited to your TNG eWallet","Touch 'n Go eWallet");
   yes(d1!=null);
   yes("refund".equals(d1.getString("kind")));
   d1.put("id","p12-d1").put("autoCapture",true).put("package","my.com.tngdigital.ewallet").put("account",tngId).put("date",refDt);
   Extras.apply(s,"draft",d1);
   JSONObject tx1=txArr.getJSONObject(txArr.length()-1);
   yes(origId.equals(tx1.getString("originalId")));
   yes("Shopping".equals(tx1.getString("category")));
   yes("Clothing, Bags & Footwear".equals(tx1.getString("subcategory")));
   eq(Finance.spend(s,"Shopping",LocalDate.now().minusDays(10),LocalDate.now().plusDays(1)),6000L);

   // Remaining BM full refund
   JSONObject d2=PaymentParser.parse("Bayaran balik RM 60.00 daripada UNIQLO Malaysia telah dikreditkan ke dompet anda","Touch 'n Go eWallet");
   yes(d2!=null);
   yes("refund".equals(d2.getString("kind")));
   d2.put("id","p12-d2").put("autoCapture",true).put("package","my.com.tngdigital.ewallet").put("account",tngId).put("date",refDt);
   Extras.apply(s,"draft",d2);
   JSONObject savedD2=s.getJSONArray("drafts").getJSONObject(s.getJSONArray("drafts").length()-1);
   JSONObject tx2=txArr.getJSONObject(txArr.length()-1);
   yes(origId.equals(tx2.getString("originalId")));
   eq(Finance.spend(s,"Shopping",LocalDate.now().minusDays(10),LocalDate.now().plusDays(1)),0L);
   yes(Extras.formatRecordedTitle(savedD2,s.getJSONObject("settings"),false,false).contains("Refund RM 60.00"));
   yes(Extras.formatRecordedBody(savedD2,s.getJSONObject("settings"),false,false).contains("Matched to UNIQLO Malaysia"));
  });

  test("Phase 12 LHDN tax relief deducts linked and unlinked refunds properly",()->{
   JSONObject s=Ledger.initial();
   Ledger.apply(s,"account",new JSONObject().put("name","MAE").put("type","bank").put("opening","2000.00"));
   String maeId=s.getJSONArray("accounts").getJSONObject(1).getString("id");
   int yr=LocalDate.now().getYear();
   String d1=yr+"-06-10",d2=yr+"-06-13",d3=yr+"-09-20";
   Ledger.post(s,new JSONObject().put("key","p12-tax1").put("kind","expense").put("amount","500.00").put("account",maeId).put("category","Education").put("subcategory","Books & Stationery").put("merchant","POPULAR Bookstore").put("date",d1));
   JSONArray txTax=s.getJSONArray("transactions");
   String bookTxId=txTax.getJSONObject(txTax.length()-1).getString("id");
   eq(Finance.calculateTax(s,null,yr).getJSONObject("ledgerDetected").getLong("lifestyle"),50000L);
   // Partial refund linked to the bookstore tx
   Extras.apply(s,"draft",new JSONObject().put("id","p12-tref1").put("kind","refund").put("amount",20000L).put("account",maeId).put("merchant","POPULAR Bookstore").put("date",d2).put("autoCapture",true));
   String firstRefundId=txTax.getJSONObject(txTax.length()-1).optString("originalId","");
   JSONObject taxMid=Finance.calculateTax(s,null,yr);
   eq(taxMid.getJSONObject("ledgerDetected").getLong("lifestyle"),30000L);
   eq(taxMid.getJSONArray("claimableItems").length(),1);
   eq(taxMid.getJSONArray("claimableItems").getJSONObject(0).getLong("amount"),30000L);
   eq(taxMid.getJSONArray("claimableItems").getJSONObject(0).getLong("refundedAmount"),20000L);
   // Remaining RM 300 refund wipes out the claimable item
   Extras.apply(s,"draft",new JSONObject().put("id","p12-tref2").put("kind","refund").put("amount",30000L).put("account",maeId).put("merchant","POPULAR Bookstore").put("date",d2).put("autoCapture",true));
   JSONObject taxEnd=Finance.calculateTax(s,null,yr);
   eq(taxEnd.getJSONObject("ledgerDetected").getLong("lifestyle"),0L);
   eq(taxEnd.getJSONArray("claimableItems").length(),0);
   // Unlinked medical refund >60 days later still reduces year's medical relief
   Ledger.post(s,new JSONObject().put("key","p12-med1").put("kind","expense").put("amount","100.00").put("account",maeId).put("category","Health & medical").put("merchant","Klinik Mediviron").put("date",d1));
   Ledger.post(s,new JSONObject().put("key","p12-med-ref").put("kind","refund").put("amount","40.00").put("account",maeId).put("category","Health & medical").put("merchant","Klinik Mediviron").put("date",d3));
   eq(Finance.calculateTax(s,null,yr).getJSONObject("ledgerDetected").getLong("medical"),6000L);
   yes(bookTxId.equals(firstRefundId));
  });

  test("Phase 12 spend anomaly guard flags >= RM 50 and >= 2.5x median with blur-safe alerts and dismiss",()->{
   JSONObject s=Ledger.initial();
   Ledger.apply(s,"account",new JSONObject().put("name","MAE").put("type","bank").put("opening","2000.00"));
   String maeId=s.getJSONArray("accounts").getJSONObject(1).getString("id");
   String today=LocalDate.now().toString();
   Ledger.post(s,new JSONObject().put("key","p12-z1").put("kind","expense").put("amount","12.00").put("account",maeId).put("category","Food & drinks").put("merchant","Zus Coffee").put("date",LocalDate.now().minusDays(9).toString()));
   Ledger.post(s,new JSONObject().put("key","p12-z2").put("kind","expense").put("amount","14.00").put("account",maeId).put("category","Food & drinks").put("merchant","Zus Coffee #04").put("date",LocalDate.now().minusDays(6).toString()));
   Ledger.post(s,new JSONObject().put("key","p12-z3").put("kind","expense").put("amount","16.00").put("account",maeId).put("category","Food & drinks").put("merchant","Zus Coffee").put("date",LocalDate.now().minusDays(3).toString()));
   // Below RM 50 floor is not flagged even if >= 2.5x median RM 14
   yes(!Finance.detectSpendAnomaly(s,"Zus Coffee","Food & drinks",4200L,LocalDate.now(),"").getBoolean("isAnomaly"));
   // RM 70 (5.0x median RM 14.00) triggers anomaly guard
   JSONObject dHigh=PaymentParser.parse("You have paid RM 70.00 at Zus Coffee via DuitNow QR.","MAE by Maybank2u");
   yes(dHigh!=null);
   dHigh.put("id","p12-high").put("autoCapture",true).put("package","com.maybank2u.life").put("account",maeId).put("date",today);
   Extras.apply(s,"draft",dHigh);
   JSONObject savedHigh=s.getJSONArray("drafts").getJSONObject(s.getJSONArray("drafts").length()-1);
   yes(savedHigh.optBoolean("anomaly"));
   eq(savedHigh.getLong("anomalyMedian"),1400L);
   yes("5.0x".equals(savedHigh.getString("anomalyRatio")));
   JSONArray txAnom=s.getJSONArray("transactions");
   JSONObject anomTx=txAnom.getJSONObject(txAnom.length()-1);
   yes(anomTx.getBoolean("anomaly")&&anomTx.getBoolean("needsNote"));
   String clearBody=Extras.formatRecordedBody(savedHigh,s.getJSONObject("settings"),false,false);
   String blurBody=Extras.formatRecordedBody(savedHigh,s.getJSONObject("settings"),false,true);
   yes(clearBody.contains("5.0x usual")&&clearBody.contains("14.00"));
   yes(blurBody.contains("Unusual amount")&&!blurBody.contains("14.00")&&!blurBody.contains("70.00"));
   Extras.apply(s,"dismissAnomaly",new JSONObject().put("id",anomTx.getString("id")));
   yes(!anomTx.getBoolean("anomaly")&&anomTx.getBoolean("anomalyDismissed")&&!anomTx.getBoolean("needsNote"));
   // Disabling anomalyGuard skips flagging subsequent high transactions
   Ledger.apply(s,"settings",new JSONObject().put("anomalyGuard",false));
   yes(!Finance.detectSpendAnomaly(s,"Zus Coffee","Food & drinks",9000L,LocalDate.now(),"").getBoolean("isAnomaly"));
  });

  test("Phase 13 diffStates, BackupArchive roundtrip & vaultHealthCheck compute accurate deltas and scores",()->{
   JSONObject cur=Ledger.initial();
   Ledger.apply(cur,"account",new JSONObject().put("name","MAE").put("type","bank").put("opening","1000.00"));
   String maeId=cur.getJSONArray("accounts").getJSONObject(1).getString("id");
   Ledger.post(cur,new JSONObject().put("key","p13-t1").put("kind","expense").put("amount","45.00").put("account",maeId).put("category","Food & drinks").put("merchant","Nasi Lemak").put("date",LocalDate.now().toString()));
   Ledger.apply(cur,"budget",new JSONObject().put("category","Food & drinks").put("amount","400.00"));

   JSONObject candFewer=Ledger.initial();
   JSONObject diffLoss=Finance.diffStates(cur,candFewer);
   yes(diffLoss.getBoolean("wouldLoseData"));
   yes(diffLoss.getInt("txDelta")<0&&diffLoss.getLong("netBalanceDelta")<0);

   String fakeReceiptId=Extras.hex(java.security.MessageDigest.getInstance("SHA-256").digest(new byte[]{1,2,3,4}));
   cur.getJSONArray("receipts").put(new JSONObject().put("id",fakeReceiptId).put("mime","image/jpeg").put("size",4));
   byte[] packed=BackupArchive.pack(cur,Collections.singletonMap(fakeReceiptId,new byte[]{1,2,3,4}));
   BackupArchive.Contents unpacked=BackupArchive.unpack(packed);
   eq(unpacked.receipts.size(),1);
   eq(Finance.diffStates(candFewer,unpacked.state).getInt("txDelta"),diffLoss.getInt("txDelta")*-1);

   JSONObject hLow=Finance.vaultHealthCheck(Ledger.initial(),new JSONObject().put("backupSuccess",0L));
   yes(hLow.getInt("score")<70&&!"healthy".equals(hLow.getString("status")));

   Ledger.apply(cur,"settings",new JSONObject().put("appLock",true));
   cur.getJSONArray("accounts").getJSONObject(0).put("balanceVerified",true);
   JSONObject hHigh=Finance.vaultHealthCheck(cur,new JSONObject().put("backupSuccess",System.currentTimeMillis()));
   yes(hHigh.getInt("score")>=95&&"healthy".equals(hHigh.getString("status")));
  });

  test("Phase 14 incoming P2P DuitNow notification auto-reconciles shared expense without inflating income",()->{
   JSONObject s=Ledger.initial();
   Ledger.apply(s,"account",new JSONObject().put("name","MAE").put("type","bank").put("opening","500.00"));
   String maeId=s.getJSONArray("accounts").getJSONObject(1).getString("id");
   String today=LocalDate.now().toString();
   Ledger.post(s,new JSONObject().put("key","p14-sh1").put("kind","shared").put("amount","80.00").put("ownAmount","40.00").put("person","Ali bin Ahmad").put("account",maeId).put("category","Food & drinks").put("merchant","Banana Leaf").put("date",today));
   eq(Finance.balance(s,"receivable:"+s.getJSONArray("transactions").getJSONObject(1).getString("id"),"9999-12-31"),4000L);

   JSONObject d=PaymentParser.parse("You received RM 40.00 from Ali via DuitNow to your MAE account.","MAE by Maybank2u");
   yes(d!=null&&"income".equals(d.getString("kind"))&&"Ali".equals(d.getString("merchant")));
   d.put("id","p14-in1").put("autoCapture",true).put("package","com.maybank2u.life").put("account",maeId).put("date",today);
   Extras.apply(s,"draft",d);

   JSONObject savedDraft=s.getJSONArray("drafts").getJSONObject(s.getJSONArray("drafts").length()-1);
   yes("reimbursement".equals(savedDraft.getString("kind")));
   yes(savedDraft.optBoolean("autoReconciledSplit"));
   eq(Finance.balance(s,"receivable:"+s.getJSONArray("transactions").getJSONObject(1).getString("id"),"9999-12-31"),0L);
   eq(Finance.balance(s,maeId,"9999-12-31"),46000L);
   eq(Finance.report(s,LocalDate.now()).getJSONObject("sharedSummary").getLong("totalOwed"),0L);
   eq(Finance.income(s,LocalDate.now().withDayOfMonth(1),LocalDate.now().plusDays(1)),0L);
   yes(Extras.formatRecordedTitle(savedDraft,s.getJSONObject("settings"),false,false).contains("Split settled RM 40.00"));
   yes(Extras.formatRecordedBody(savedDraft,s.getJSONObject("settings"),true,false).contains("Dilangsaikan automatik"));
   yes(PaymentParser.isLikelyPayment("You received RM 40.00 from Ali via DuitNow to your MAE account."));
   yes(PaymentParser.isLikelyPayment("Anda menerima 40.00 daripada Ali melalui DuitNow"));
   yes(PaymentParser.isLikelyPayment("Akaun anda dikreditkan RM 40.00 daripada Ali"));
   JSONObject bmIn=PaymentParser.parse("Akaun anda dikreditkan RM 40.00 daripada Ali ke akaun MAE anda.","MAE by Maybank2u");
   yes(bmIn!=null&&"income".equals(bmIn.optString("kind"))&&bmIn.getLong("amount")==4000L&&"Ali".equalsIgnoreCase(bmIn.optString("merchant")));
   JSONObject bmIn2=PaymentParser.parse("Anda menerima RM 40.00 daripada Ali melalui DuitNow.","MAE by Maybank2u");
   yes(bmIn2!=null&&"income".equals(bmIn2.optString("kind"))&&bmIn2.getLong("amount")==4000L&&"Ali".equalsIgnoreCase(bmIn2.optString("merchant")));
  });

  test("Phase 14 sharedSummary groups friends and settlePerson FIFO-settles multiple bills",()->{
   JSONObject s=Ledger.initial();
   Ledger.apply(s,"account",new JSONObject().put("name","MAE").put("type","bank").put("opening","1000.00"));
   String maeId=s.getJSONArray("accounts").getJSONObject(1).getString("id");
   String d1=LocalDate.now().minusDays(5).toString(),d2=LocalDate.now().minusDays(2).toString();
   Ledger.post(s,new JSONObject().put("key","p14-s1").put("kind","shared").put("amount","25.00").put("ownAmount","0").put("person","Sarah Lee").put("account",maeId).put("category","Food & drinks").put("merchant","Zus Coffee").put("date",d1));
   Ledger.post(s,new JSONObject().put("key","p14-s2").put("kind","shared").put("amount","35.00").put("ownAmount","0").put("person","Sarah Lee").put("account",maeId).put("category","Transport").put("merchant","GrabCar").put("date",d2));
   Ledger.post(s,new JSONObject().put("key","p14-s3").put("kind","shared").put("amount","18.00").put("ownAmount","0").put("person","Dan").put("account",maeId).put("category","Food & drinks").put("merchant","Mamak").put("date",d2));

   JSONObject sum1=Finance.sharedSummary(s,LocalDate.now());
   eq(sum1.getLong("totalOwed"),7800L);
   eq(sum1.getInt("friendCount"),2);
   eq(sum1.getInt("openCount"),3);
   JSONObject top=sum1.getJSONArray("friends").getJSONObject(0);
   yes("Sarah Lee".equals(top.getString("person"))&&top.getLong("totalOwed")==6000L);
   yes(top.getString("shareMessage").contains("RM 60.00")&&top.getString("shareMessage").contains("DuitNow"));

   Extras.apply(s,"settlePerson",new JSONObject().put("person","sarah lee").put("account",maeId).put("amount","40.00").put("note","DuitNow partial"));
   JSONObject sum2=Finance.sharedSummary(s,LocalDate.now());
   eq(sum2.getLong("totalOwed"),3800L); // RM 20.00 left on Sarah (25+35-40) + RM 18.00 on Dan
   eq(sum2.getInt("openCount"),2);
   String firstSarahId=s.getJSONArray("transactions").getJSONObject(1).getString("id");
   String secondSarahId=s.getJSONArray("transactions").getJSONObject(2).getString("id");
   eq(Finance.balance(s,"receivable:"+firstSarahId,"9999-12-31"),0L);
   eq(Finance.balance(s,"receivable:"+secondSarahId,"9999-12-31"),2000L);
   Ledger.validate(s);
  });

  test("Phase 15 dailyPacing computes safe daily burn, 14-day series & category deltas",()->{
   JSONObject s=Ledger.initial();
   Ledger.apply(s,"account",new JSONObject().put("name","MAE").put("type","bank").put("opening","1000.00"));
   String maeId=s.getJSONArray("accounts").getJSONObject(1).getString("id");
   LocalDate on=LocalDate.now();
   LocalDate cycleStart=Finance.start(on,1),prevCycleDay=cycleStart.minusDays(5);
   Ledger.post(s,new JSONObject().put("key","p15-prev").put("kind","expense").put("amount","50.00").put("account",maeId).put("category","Food & drinks").put("merchant","Kopitiam").put("date",prevCycleDay.toString()));
   Ledger.post(s,new JSONObject().put("key","p15-cur1").put("kind","expense").put("amount","30.00").put("account",maeId).put("category","Food & drinks").put("merchant","Nasi Kandar").put("date",on.toString()));
   if(!on.equals(cycleStart)){
    Ledger.post(s,new JSONObject().put("key","p15-cur2").put("kind","expense").put("amount","45.00").put("account",maeId).put("category","Food & drinks").put("merchant","Mamak").put("date",cycleStart.toString()));
   }
   JSONObject rep=Finance.report(s,on);
   JSONObject dp=rep.getJSONObject("dailyPacing");
   eq(dp.getLong("todaySpent"),3000L);
   yes(dp.getLong("safeDaily")>0L&&dp.getLong("daysInCycle")>=28);
   JSONArray ser=dp.getJSONArray("dailySeries");
   eq(ser.length(),14);
   JSONObject lastBar=ser.getJSONObject(13);
   yes(lastBar.getBoolean("isToday")&&lastBar.getLong("spent")==3000L);
   JSONArray deltas=dp.getJSONArray("categoryDeltas");
   yes(deltas.length()>=1&&"Food & drinks".equals(deltas.getJSONObject(0).getString("category")));
   eq(deltas.getJSONObject(0).getLong("previous"),5000L);
  });

  test("Phase 15 parseQuickEntry parses EN/BM shortcuts, split-bills and account aliases",()->{
   JSONObject s=Ledger.initial();
   Ledger.apply(s,"account",new JSONObject().put("name","MAE").put("type","bank").put("opening","500.00"));
   Ledger.apply(s,"account",new JSONObject().put("name","Touch 'n Go eWallet").put("type","wallet").put("opening","100.00"));
   String maeId=s.getJSONArray("accounts").getJSONObject(1).getString("id");
   String tngId=s.getJSONArray("accounts").getJSONObject(2).getString("id");
   LocalDate on=LocalDate.now();
   JSONObject q1=Extras.parseQuickEntry(s,"Nasi Lemak 12.50 cash",on);
   yes(q1!=null&&"expense".equals(q1.getString("kind"))&&"12.50".equals(q1.getString("amount"))&&"cash".equals(q1.getString("account"))&&"Food & drinks".equals(q1.getString("category")));
   JSONObject q2=Extras.parseQuickEntry(s,"Grab to KL Sentral RM 18 tng",on);
   yes(q2!=null&&"expense".equals(q2.getString("kind"))&&"18.00".equals(q2.getString("amount"))&&tngId.equals(q2.getString("account"))&&"Transport".equals(q2.getString("category")));
   JSONObject q3=Extras.parseQuickEntry(s,"Dinner 60 split with Sarah",on);
   yes(q3!=null&&"shared".equals(q3.getString("kind"))&&"60.00".equals(q3.getString("amount"))&&"30.00".equals(q3.getString("ownAmount"))&&"Sarah".equals(q3.getString("person")));
   JSONObject q4=Extras.parseQuickEntry(s,"Received RM 45 from Ali duitnow mae",on);
   yes(q4!=null&&"income".equals(q4.getString("kind"))&&"45.00".equals(q4.getString("amount"))&&maeId.equals(q4.getString("account"))&&"Ali".equalsIgnoreCase(q4.getString("merchant")));
   yes(Extras.parseQuickEntry(s,"no amount mentioned",on)==null);
  });

  test("Phase 16C cross-source dedup handles review drafts, expense-transfer pairs, manual entries, merchant conflicts and postTime",()->{
   // 1. Review-state dedup (autoRecord = false): two apps stay collapsed into one Inbox review item, confirming preserves link
   JSONObject s1=Ledger.initial();
   Ledger.apply(s1,"settings",new JSONObject().put("autoRecord",false));
   JSONObject r1=Extras.captureState(s1,"my.com.tngdigital.ewallet","TNG eWallet","rv1","You have paid RM 24.50 at ZUS COFFEE",1_000_000L,1_000_000L);
   JSONObject r2=Extras.captureState(s1,"com.maybank2u.life","Maybank MAE","rv2","Card transaction RM 24.50 at TNG DIGITAL approved",1_040_000L,1_040_000L);
   yes(r1!=null&&"review".equals(r1.getString("state")));
   yes(r2!=null&&"linked".equals(r2.getString("state"))&&r1.getString("id").equals(r2.optString("duplicateOf")));
   yes(r1.optString("alsoSeenFrom","").contains("Maybank MAE"));
   Ledger.apply(s1,"transaction",new JSONObject().put("key","confirm-rv1").put("draftId",r1.getString("id")).put("kind","expense").put("amount","24.50").put("account","cash").put("category","Food & drinks").put("merchant","ZUS COFFEE").put("date",LocalDate.now().toString()));
   JSONObject confirmedTx=Ledger.find(s1.getJSONArray("transactions"),r1.getString("transactionId"));
   yes(confirmedTx.optString("alsoSeenFrom","").contains("Maybank MAE"));
   yes(r2.getString("duplicateOf").equals(confirmedTx.getString("id")));

   // 2. Expense <-> Transfer gateway dedup vs true Reload+Spend separation
   JSONObject s2=Ledger.initial();
   Ledger.apply(s2,"account",new JSONObject().put("name","Maybank").put("type","bank").put("opening","500"));
   Ledger.apply(s2,"account",new JSONObject().put("name","ShopeePay").put("type","wallet").put("opening","100"));
   String spId=s2.getJSONArray("accounts").getJSONObject(2).getString("id");
   JSONObject spExp=Extras.captureState(s2,"com.shopee.pay.my","ShopeePay","sp1","You have paid RM 35.00 at UNIQLO",2_000_000L,2_000_000L);
   JSONObject maeTr=Extras.captureState(s2,"com.maybank2u.life","Maybank MAE","mb1","DuitNow transfer of RM 35.00 to UNIQLO successful.",2_050_000L,2_050_000L);
   yes(spExp!=null&&spExp.optBoolean("autoRecorded"));
   yes(maeTr!=null&&!maeTr.optBoolean("autoRecorded")&&spExp.getString("transactionId").equals(maeTr.optString("duplicateOf")));
   eq(spending(s2),3500);
   // Real Bank -> ShopeePay reload transfer followed by ShopeePay -> Expense must NOT merge (two real events)
   JSONObject realReload=Extras.captureState(s2,"com.maybank2u.life","Maybank MAE","rel1","You have transferred RM 50.00 to ShopeePay.",3_000_000L,3_000_000L);
   yes(realReload!=null&&realReload.optBoolean("autoRecorded")&&"transfer".equals(realReload.getString("kind")));
   JSONObject postReloadBuy=Extras.captureState(s2,"com.shopee.pay.my","ShopeePay","buy1","You have paid RM 50.00 at WATSONS",3_030_000L,3_030_000L);
   yes(postReloadBuy!=null&&postReloadBuy.optBoolean("autoRecorded")&&!postReloadBuy.has("duplicateOf"));
   yes(Ledger.find(s2.getJSONArray("transactions"),postReloadBuy.getString("transactionId")).getString("account").equals(spId));
   eq(spending(s2),8500);

   // 3. Manual / Quick Entry followed by delayed bank alert
   JSONObject s3=Ledger.initial();
   long realNow=System.currentTimeMillis();
   Ledger.apply(s3,"transaction",tx("expense","18.50").put("merchant","Nasi Lemak Corner"));
   JSONObject bankLate=Extras.captureState(s3,"com.maybank2u.life","Maybank MAE","man1","Card transaction RM 18.50 at NASI LEMAK CORNER approved",realNow+60_000L,realNow+60_000L);
   yes(bankLate!=null&&!bankLate.optBoolean("autoRecorded")&&bankLate.has("duplicateOf"));
   eq(spending(s3),1850);

   // 4. Conflicting real merchants stay separate even within 60s; same brand up to 5 min merges
   JSONObject s4=Ledger.initial();
   JSONObject park=Extras.captureState(s4,"my.com.myboost","Boost","p1","You have paid RM 5.00 at PARKING SUNWAY PYRAMID",4_000_000L,4_000_000L);
   JSONObject tea=Extras.captureState(s4,"my.com.tngdigital.ewallet","TNG eWallet","p2","You have paid RM 5.00 at TEALIVE SUNWAY",4_040_000L,4_040_000L);
   yes(park!=null&&park.optBoolean("autoRecorded")&&tea!=null&&tea.optBoolean("autoRecorded")&&!tea.has("duplicateOf"));
   eq(spending(s4),1000);
   JSONObject w1=Extras.captureState(s4,"com.shopee.pay.my","ShopeePay","w1","You have paid RM 42.00 at WATSONS OFFICIAL",5_000_000L,5_000_000L);
   JSONObject w2=Extras.captureState(s4,"com.maybank2u.life","Maybank MAE","w2","Card transaction RM 42.00 at WATSONS PERSONAL CARE approved",5_240_000L,5_240_000L);
   yes(w2!=null&&w1.getString("transactionId").equals(w2.optString("duplicateOf")));

   // 5. Notification postTime accuracy: Doze-delayed callback still merges on postTime; stale replay is NOT merged
   JSONObject s5=Ledger.initial();
   JSONObject live=Extras.captureState(s5,"my.com.tngdigital.ewallet","TNG eWallet","d1","You have paid RM 14.00 at FAMILYMART",6_000_000L,6_000_000L);
   JSONObject dozeDelayed=Extras.captureState(s5,"com.maybank2u.life","Maybank MAE","d2","Card transaction RM 14.00 at TNG DIGITAL approved",6_045_000L,6_450_000L);
   yes(dozeDelayed!=null&&live.getString("transactionId").equals(dozeDelayed.optString("duplicateOf")));
   JSONObject staleReplay=Extras.captureState(s5,"com.cimb.octomy","CIMB","d3","You have paid RM 14.00 at FAMILYMART",5_200_000L,6_020_000L);
   yes(staleReplay!=null&&staleReplay.optBoolean("autoRecorded")&&!staleReplay.has("duplicateOf"));
   eq(spending(s5),2800);
   Ledger.validate(s1);Ledger.validate(s2);Ledger.validate(s3);Ledger.validate(s4);Ledger.validate(s5);
  });

  test("Phase 16B WidgetModel selects responsive size tiers and builds privacy-safe 7-day & budget metrics",()->{
   yes("compact".equals(WidgetModel.selectSizeTier(120,48)));
   yes("compact".equals(WidgetModel.selectSizeTier(260,56)));
   yes("medium".equals(WidgetModel.selectSizeTier(170,120)));
   yes("wide".equals(WidgetModel.selectSizeTier(260,110)));
   yes("wide".equals(WidgetModel.selectSizeTier(260,150)));
   yes("large".equals(WidgetModel.selectSizeTier(260,180)));
   yes("large".equals(WidgetModel.selectSizeTier(260,240)));

   JSONObject s=Ledger.initial();
   Ledger.apply(s,"account",new JSONObject().put("name","MAE").put("type","bank").put("opening","900.00"));
   String maeId=s.getJSONArray("accounts").getJSONObject(1).getString("id");
   LocalDate on=LocalDate.now();
   Ledger.apply(s,"budget",new JSONObject().put("category","Food & drinks").put("amount","200.00"));
   Ledger.post(s,new JSONObject().put("key","w-1").put("kind","expense").put("amount","80.00").put("account",maeId).put("category","Food & drinks").put("merchant","Zus Coffee").put("date",on.toString()));
   Ledger.post(s,new JSONObject().put("key","w-2").put("kind","expense").put("amount","30.00").put("account",maeId).put("category","Transport").put("merchant","Grab").put("date",on.minusDays(1).toString()));

   JSONObject wm=WidgetModel.build(s,on);
   yes(wm.getBoolean("showAmounts")&&!wm.getBoolean("locked"));
   yes(wm.getString("primaryMetric").startsWith("RM "));
   yes(wm.getString("statusLine").contains("Avail ")&&wm.getString("statusLine").contains("Spent "));
   eq(wm.getJSONArray("bars7").length(),7);
   yes(wm.getJSONArray("bars7").getInt(6)>6); // today non-zero bar
   eq(wm.getInt("budgetPct"),40);
   yes(wm.getString("budgetLabel").contains("Food & drinks")&&wm.getString("budgetLabel").contains("40%"));
   eq(wm.getJSONArray("recentTx").length(),2);
   yes(wm.getJSONArray("recentTx").getString(0).contains("Zus Coffee"));

   // Privacy blur masks amounts but preserves structure
   Ledger.apply(s,"settings",new JSONObject().put("privacyBlur",true));
   JSONObject blurred=WidgetModel.build(s,on);
   yes(!blurred.getBoolean("showAmounts")&&"RM ••••".equals(blurred.getString("primaryMetric")));
   yes(blurred.getJSONArray("recentTx").getString(0).contains("•••"));

   // App lock hides all balances and recent tx
   Ledger.apply(s,"settings",new JSONObject().put("appLock",true));
   JSONObject locked=WidgetModel.build(s,on);
   yes(locked.getBoolean("locked")&&"Locked".equals(locked.getString("primaryMetric"))&&locked.getJSONArray("recentTx").length()==0);
  });

  test("Phase 17 ScreenRouter prevents resume reset to home & Smart Quick Entry benchmark",()->{
   yes("".equals(ScreenRouter.resolveExtraScreen(null)));
   yes("".equals(ScreenRouter.resolveExtraScreen("")));
   yes("".equals(ScreenRouter.resolveExtraScreen("unknown_screen")));
   yes("quick".equals(ScreenRouter.resolveExtraScreen("quick")));
   yes("home".equals(ScreenRouter.resolveExtraScreen("home")));
   yes("review".equals(ScreenRouter.resolveExtraScreen("review")));
   yes("".equals(ScreenRouter.consumePendingScreen()));

   // EN/BM Smart Quick Entry precision sweep
   JSONObject s=Ledger.initial();
   Ledger.apply(s,"account",new JSONObject().put("name","TNG eWallet").put("type","wallet").put("opening","100"));
   Ledger.apply(s,"account",new JSONObject().put("name","MAE").put("type","bank").put("opening","500"));
   LocalDate on=LocalDate.now();
   String[][] cases={
     {"Kopi O RM 3.50 tunai","expense","Food & drinks"},
     {"Bayar bil TNB 145.20 mae","expense","Bills & utilities"},
     {"Klinik Mediviron RM 55 tng","expense","Health & medical"},
     {"Makan malam 80 kongsi dengan Ali","shared","Food & drinks"},
     {"Terima RM 120 daripada Siti duitnow mae","income","Other income"},
     {"Transfer 100 mae to tng","transfer","Miscellaneous"}
   };
   for(String[] c:cases){
    JSONObject q=Extras.parseQuickEntry(s,c[0],on);
    yes(q!=null&&c[1].equals(q.getString("kind")));
    if(!"transfer".equals(c[1]))yes(c[2].equals(q.getString("category")));
   }
  });

  test("Phase 18 quickPost RemoteInput engine, Cycle Review metrics & 20-tx Backup Nudge",()->{
   JSONObject s=Ledger.initial();
   Ledger.apply(s,"account",new JSONObject().put("name","Cash").put("type","cash").put("opening","300"));
   Ledger.apply(s,"account",new JSONObject().put("name","TNG eWallet").put("type","wallet").put("opening","200"));
   Ledger.apply(s,"account",new JSONObject().put("name","MAE").put("type","bank").put("opening","1000"));
   LocalDate on=LocalDate.now();

   JSONObject tx1=Extras.postQuickEntry(s,"Nasi Lemak 12.50 cash",on,"shade:1");
   yes(tx1.getLong("amount")==1250L&&"Food & drinks".equals(tx1.getString("category"))&&"Quick Log".equals(tx1.getString("source")));

   JSONObject tx2=Extras.postQuickEntry(s,"Dinner 60 split Sarah tng",on,"shade:2");
   yes("shared".equals(tx2.getString("kind"))&&tx2.getLong("amount")==6000L&&"Sarah".equals(tx2.getString("person")));

   JSONObject tx3=Extras.postQuickEntry(s,"Transfer 100 mae to tng",on,"shade:3");
   yes("transfer".equals(tx3.getString("kind"))&&tx3.getLong("amount")==10000L&&!tx3.getString("account").equals(tx3.getString("to")));

   boolean threwBad=false;
   try{Extras.postQuickEntry(s,"Just coffee without number",on,"shade:bad");}catch(IllegalArgumentException ex){threwBad=true;}
   yes(threwBad);

   // Cycle review metrics
   JSONObject recap=Finance.cycleRecap(s,on);
   yes(recap.has("isCycleEndWindow")&&recap.has("daysLeft")&&recap.has("previousIncome")&&recap.getInt("txCount")>=3);

   // Backup nudge below threshold (<20 active non-opening tx)
   long now=System.currentTimeMillis();
   JSONObject bnLow=Finance.backupNudge(s,new JSONObject(),now);
   yes(!bnLow.getBoolean("shouldShow")&&bnLow.getInt("threshold")==20);

   // Reach >=20 active transactions -> nudge turns ON when no recent backup
   for(int i=0;i<18;i++){
    Extras.postQuickEntry(s,"Teh tarik 2.50 cash",on,"shade:fill:"+i);
   }
   JSONObject bnHigh=Finance.backupNudge(s,new JSONObject(),now);
   yes(bnHigh.getBoolean("shouldShow")&&bnHigh.getInt("activeTxCount")>=20);

   // Fresh backup or local snapshot suppresses nudge
   yes(!Finance.backupNudge(s,new JSONObject().put("lastSnapshotAt",now-3600000L),now).getBoolean("shouldShow"));
   // Backup older than 14 days turns stale nudge back ON
   yes(Finance.backupNudge(s,new JSONObject().put("backupSuccess",now-16L*86400000L),now).getBoolean("shouldShow"));

   // Snooze & dismiss settings persistence
   Ledger.apply(s,"settings",new JSONObject().put("backupNudgeSnoozeUntil",now+7L*86400000L));
   yes(!Finance.backupNudge(s,new JSONObject(),now).getBoolean("shouldShow"));
   Ledger.apply(s,"settings",new JSONObject().put("backupNudgeSnoozeUntil",0L).put("backupNudgeDismissed",true));
   yes(!Finance.backupNudge(s,new JSONObject(),now).getBoolean("shouldShow"));
   Ledger.apply(s,"settings",new JSONObject().put("backupNudgeDismissed",false).put("backupNudgeNotify",true));
   yes(Finance.backupNudge(s,new JSONObject(),now).getBoolean("shouldShow"));
   yes(s.getJSONObject("settings").getBoolean("backupNudgeNotify"));
  });

  test("Phase 19B large-ledger report cache & single-pass tax, Phase 20 budget suggestions, Phase 21 widget favorites",()->{
   JSONObject s=Ledger.initial();
   Ledger.apply(s,"account",new JSONObject().put("name","Cash").put("type","cash").put("opening","20000"));
   LocalDate on=LocalDate.now();
   for(int i=0;i<1000;i++){
    String dt=on.minusDays(i%45).toString();
    Ledger.post(s,new JSONObject()
      .put("key","perf:"+i)
      .put("kind","expense")
      .put("amount","5.00")
      .put("account","cash")
      .put("category",(i%3==0)?"Food & drinks":(i%3==1)?"Groceries":"Transport")
      .put("merchant","Merchant "+i)
      .put("date",dt));
   }
   long t0=System.nanoTime();
   JSONObject rCold=Finance.report(s,on);
   long coldMs=(System.nanoTime()-t0)/1_000_000L;
   long t1=System.nanoTime();
   JSONObject rWarm=Finance.report(s,on);
   long warmMs=(System.nanoTime()-t1)/1_000_000L;
   System.out.println("  Benchmark 1k tx: cold="+coldMs+"ms warm="+warmMs+"ms");
   yes(rCold.getLong("spent")==rWarm.getLong("spent")&&rCold.getJSONObject("taxEstimate").getLong("netTaxPayable")==rWarm.getJSONObject("taxEstimate").getLong("netTaxPayable"));

   // Mutating ledger invalidates report cache immediately
   Ledger.post(s,new JSONObject().put("key","perf:extra").put("kind","expense").put("amount","100.00").put("account","cash").put("category","Food & drinks").put("merchant","Extra").put("date",on.toString()));
   JSONObject rAfter=Finance.report(s,on);
   yes(rAfter.getLong("spent")==rCold.getLong("spent")+10000L);

   // Phase 20 suggestBudgets & applyBudgetSuggestions
   JSONArray sug=Finance.suggestBudgets(s,on);
   yes(sug.length()>=3&&sug.getJSONObject(0).getLong("suggestedLimit")>=5000L);
   Ledger.apply(s,"applyBudgetSuggestions",new JSONObject());
   yes(s.getJSONArray("budgets").length()>=3);
   yes(Finance.suggestBudgets(s,on).length()==0);

   // Phase 21 WidgetModel favoriteLabel unlocked vs locked/blur
   Extras.apply(s,"favorite",new JSONObject().put("name","Kopi O").put("amount","3.50").put("account","cash").put("category","Food & drinks"));
   JSONObject wOpen=WidgetModel.build(s,on);
   yes(wOpen.getString("favoriteLabel").contains("Kopi O")&&wOpen.getString("favoriteLabel").contains("RM 3.50"));
   Ledger.apply(s,"settings",new JSONObject().put("privacyBlur",true));
   yes(WidgetModel.build(s,on).getString("favoriteLabel").contains("•••"));
   Ledger.apply(s,"settings",new JSONObject().put("privacyBlur",false).put("appLock",true));
   yes("".equals(WidgetModel.build(s,on).getString("favoriteLabel")));
  });

  test("Foundry v4 calibrated asset, truncated merchants, FX conversions, split-bill P2P, LHDN & OOD safety",()->{
   java.nio.file.Path asset=java.nio.file.Paths.get("app/src/main/assets/moneylens_classifier.bin.gz");
   yes(java.nio.file.Files.exists(asset)&&java.nio.file.Files.size(asset)<2_097_152L);
   MlClassifier.clear();
   long mt0=System.nanoTime();
   yes(MlClassifier.loadFromPath(asset));
   long loadMs=(System.nanoTime()-mt0)/1_000_000L;
   yes(loadMs<2000L&&MlClassifier.isLoaded());
   MlClassifier.Prediction vp1=MlClassifier.predict("Klinik Kesihatan","Bayaran rawatan RM50.00");
   yes(vp1!=null&&vp1.probability>0.0&&vp1.probability<=1.0&&vp1.categoryProbability>=vp1.probability&&vp1.categoryProbability<=1.0001);
   MlClassifier.trim();
   yes(!MlClassifier.isLoaded());
   MlClassifier.Prediction vp2=MlClassifier.predict("Klinik Kesihatan","Bayaran rawatan RM50.00");
   yes(vp2!=null&&MlClassifier.isLoaded()&&vp1.category.equals(vp2.category)&&Math.abs(vp1.probability-vp2.probability)<1e-9);

   // Truncated merchant & gateway prefix alerts
   JSONObject tm1=PaymentParser.parse("Maybank MAE: Paid RM12.50 to RESTORAN NASI LEMAK WA","com.maybank2u.life");
   yes(tm1!=null);eq(tm1.getLong("amount"),1250L);yes(tm1.getString("category").equals("Food & drinks"));
   JSONObject tm2=PaymentParser.parse("CIMB: Payment of RM45.00 at DNQR*KLINIK MEDIVIR","com.cimb.octomy");
   yes(tm2!=null);eq(tm2.getLong("amount"),4500L);yes(tm2.getString("category").equals("Health & medical"));
   JSONObject tm3=PaymentParser.parse("Paid RM18.40 at 99 SPEEDMART SDN BH","Bank");
   yes(tm3!=null);eq(tm3.getLong("amount"),1840L);yes(tm3.getString("category").equals("Groceries"));
   JSONObject tm4=PaymentParser.parse("Paid RM89.90 at SHOPEEPAY*UNIQLO MY","com.shopee.my");
   yes(tm4!=null);eq(tm4.getLong("amount"),8990L);yes(tm4.getString("category").equals("Shopping"));
   JSONObject tm5=PaymentParser.parse("MYDEBIT*RECOMN PLMBR TRX, RM400.00","Bank");
   yes(tm5!=null);eq(tm5.getLong("amount"),40000L);yes(tm5.getString("category").equals("Housing & property"));

   // Foreign currency conversion & FX fee alerts
   JSONObject fx1=PaymentParser.parse("CIMB OCTO: AUD 60.00 (RM 48.10) at SYDNEY COFFEE ROASTERS approved.","com.cimb.octomy");
   yes(fx1!=null&&fx1.getString("kind").equals("expense"));eq(fx1.getLong("amount"),4810L);
   JSONObject fx2=PaymentParser.parse("Maybank MAE: HKD 320.00 = RM 40.50 processed at UNIQLO HK.","com.maybank2u.life");
   yes(fx2!=null&&fx2.getString("category").equals("Shopping"));eq(fx2.getLong("amount"),4050L);
   JSONObject fx3=PaymentParser.parse("GXBank: USD 12.00 (RM 54.60) spent at OPENAI CHATGPT PLUS. FX rate 4.55.","GXBank");
   yes(fx3!=null&&fx3.getString("category").equals("Bills & utilities"));eq(fx3.getLong("amount"),5460L);
   JSONObject fx4=PaymentParser.parse("BigPay: Foreign currency fee of RM 2.40 charged on SGD transaction.","BigPay");
   yes(fx4!=null&&fx4.getString("category").equals("Fees & charges")&&fx4.getString("subcategory").equals("Foreign Currency Fee"));eq(fx4.getLong("amount"),240L);

   // Split-bill P2P DuitNow alerts
   JSONObject p2p1=PaymentParser.parse("DuitNow transfer of RM28.50 to Ahmad Farhan. Ref: Share HaiDiLao TRX","Bank");
   yes(p2p1!=null&&p2p1.getString("kind").equals("transfer")&&p2p1.getString("category").equals("Food & drinks"));eq(p2p1.getLong("amount"),2850L);
   JSONObject p2p2=PaymentParser.parse("MAE transfer RM110.00 to Siti Aishah - Note: Unifi + TNB split","com.maybank2u.life");
   yes(p2p2!=null&&p2p2.getString("kind").equals("transfer")&&p2p2.getString("category").equals("Bills & utilities"));eq(p2p2.getLong("amount"),11000L);
   JSONObject p2pPaid=PaymentParser.parse("Paid RM28.50 to Ahmad Farhan via DuitNow. Ref: Share HaiDiLao TRX","Bank");
   yes(p2pPaid!=null&&p2pPaid.getString("kind").equals("expense")&&p2pPaid.getString("category").equals("Food & drinks"));eq(p2pPaid.getLong("amount"),2850L);
   JSONObject p2p3=PaymentParser.parse("DuitNow transfer of RM35.00 received from Jason Lim. Ref: Badminton court split","Bank");
   yes(p2p3!=null&&p2p3.getString("kind").equals("income"));eq(p2p3.getLong("amount"),3500L);

   // LHDN-eligible & outgoing-received notifications
   JSONObject lh1=PaymentParser.parse("You have donated RM100.00 to Teach For Malaysia. Eligible for LHDN tax relief.","Bank");
   yes(lh1!=null&&lh1.getString("kind").equals("expense")&&lh1.getString("category").equals("Family & gifts")&&lh1.getString("subcategory").equals("Charity & Donations"));eq(lh1.getLong("amount"),10000L);
   JSONObject lh2=PaymentParser.parse("Universiti Malaya has received RM250.00 from your account for tuition fee.","Bank");
   yes(lh2!=null&&lh2.getString("kind").equals("expense")&&lh2.getString("category").equals("Education"));eq(lh2.getLong("amount"),25000L);

   // OOD unseen-merchant safety
   for(String msg:new String[]{
     "You have paid RM9.90 at ZXY ENTERPRISE 88",
     "You have paid RM9.90 at QQQ999",
     "You have paid RM24.00 at BORGEX 42"
   }){
    JSONObject ood=PaymentParser.parse(msg,"my.com.tngdigital.ewallet");
    yes(ood!=null&&ood.getString("category").equals("Miscellaneous")&&ood.getString("subcategory").equals("Auto-Captured (Uncategorized)"));
   }
  });

  test("Track 1 ReceiptFieldTagger CRF asset, OCR-typo receipts, flat LHDN MyInvois, items & TIN metadata",()->{
   java.nio.file.Path taggerAsset=java.nio.file.Paths.get("app/src/main/assets/moneylens_receipt_tagger.json.gz");
   yes(java.nio.file.Files.exists(taggerAsset)&&java.nio.file.Files.size(taggerAsset)<512_000L);
   ReceiptFieldTagger.clear();
   long rt0=System.nanoTime();
   yes(ReceiptFieldTagger.loadFromPath(taggerAsset));
   long rLoadMs=(System.nanoTime()-rt0)/1_000_000L;
   yes(rLoadMs<500L&&ReceiptFieldTagger.isLoaded());

   String[] sampleLines=ReceiptFieldTagger.normalizeLines("99 SPEEDMART\n15/10/2026\nMilo UHT 11.90\nTOTAL RM 11.90");
   ReceiptFieldTagger.TaggedLines tg1=ReceiptFieldTagger.tag(sampleLines);
   yes(tg1!=null&&tg1.labelIds.length==sampleLines.length);
   ReceiptFieldTagger.trim();
   yes(!ReceiptFieldTagger.isLoaded());
   ReceiptFieldTagger.TaggedLines tg2=ReceiptFieldTagger.tag(sampleLines);
   yes(tg2!=null&&ReceiptFieldTagger.isLoaded()&&Arrays.equals(tg1.labelIds,tg2.labelIds)&&Math.abs(tg1.sequenceScore-tg2.sequenceScore)<1e-6);

   // OCR-typo & rotated-merge receipts
   JSONObject rTypo=ReceiptParser.parse("TAX INVOICE\nKEDAI BUKU BESTARI\n0ct 09,202611:26\nSPM Reference Book  40.00\nSUBT0TAL RM 40.00\nSST 6% RM 2.40\nNET AM0UNT RN1 42.40\nTHANK YOU");
   eq(rTypo.getLong("amount"),4240L);
   yes(rTypo.getString("date").equals("2026-10-09"));
   yes(rTypo.getString("merchant").toLowerCase(Locale.ROOT).contains("kedai buku bestari"));
   yes(rTypo.has("items")&&rTypo.getJSONArray("items").length()>=1);
   eq(rTypo.optLong("sstMinor",0L),240L);

   JSONObject rMerged=ReceiptParser.parse("OFFICIAL RECEIPT\nKedai Farmasi Sihat\n14/05/2026\nPanadol Actifast  15.90\nTOTAL AFTER ROUNDING  Tunai RM 100.00  Rm 98.60\nBaki Kembali RM 1.40");
   eq(rMerged.getLong("amount"),9860L);
   yes(rMerged.getString("date").equals("2026-05-14"));

   // Flat LHDN MyInvois receipts
   JSONObject rEv=ReceiptParser.parse("EV CONNECTION   TIN: C456789012345   202401031248   09-02-2026   80mm Thermal Receipt  Item: Electric Vehicle Charging  Amount: RM 52.70  SST 6%: RM 3.16  Total: RM 55.86  Final Amount (Rounded): RM 55.90  Invoice: INV-20260299");
   eq(rEv.getLong("amount"),5590L);
   yes(rEv.getString("merchant").equals("EV CONNECTION"));
   yes(rEv.getString("date").equals("2026-02-09"));
   yes(rEv.optString("lhdnTin","").equals("C456789012345"));
   yes(rEv.optString("lhdnInvoiceRef","").equals("INV-20260299"));
   eq(rEv.optLong("sstMinor",0L),316L);

   JSONObject rLab=ReceiptParser.parse("Gribbles Pathology | 202401031245 | TIN: 789456123098 | Date: 14/09/2026 | Items: Full Medical Checkup | Price: MYR 991.20 | SST 6%: MYR 59.47 | Total: MYR 1,050.67 | Rounding: -MYR 0.07 | Final Total: MYR 991.20");
   eq(rLab.getLong("amount"),99120L);
   yes(rLab.getString("merchant").equals("Gribbles Pathology"));
   yes(rLab.getString("date").equals("2026-09-14"));
   yes(rLab.optString("lhdnTin","").equals("789456123098"));

   // Flat noisy thermal receipt with '...' delimiters & DuitNow QR
   JSONObject rFlat=ReceiptParser.parse("PASAR PAGI PUCHONG 2026-07-21... LETTUCE 3.20... SUBTOTAL RM 12.65... SST 0.00... 5 SEN ROUNDING -0.05... TOTAL RM 27.45... DuitNow QR 27.45");
   eq(rFlat.getLong("amount"),2745L);
   yes(rFlat.getString("date").equals("2026-07-21"));
   yes(rFlat.getString("merchant").toLowerCase(Locale.ROOT).contains("pasar pagi puchong"));

   // Ambiguous receipt total guard must remain strict
   eq(ReceiptParser.parse("Cafe\nTotal 10.00\nTotal 12.00").getLong("amount"),0L);
  });

  test("Track 2 Foundry v5 INT8 MlNeuralReranker cascade, consonant-skeleton alerts, BM/CJK, LHDN disambiguation & OOD safety",()->{
   java.nio.file.Path clsAsset=java.nio.file.Paths.get("app/src/main/assets/moneylens_classifier.bin.gz");
   java.nio.file.Path nnAsset=java.nio.file.Paths.get("app/src/main/assets/moneylens_reranker.bin.gz");
   yes(java.nio.file.Files.exists(clsAsset)&&java.nio.file.Files.size(clsAsset)<2_097_152L);
   yes(java.nio.file.Files.exists(nnAsset)&&java.nio.file.Files.size(nnAsset)<2_097_152L);

   MlClassifier.clear();
   MlNeuralReranker.clear();
   yes(MlClassifier.loadFromPath(clsAsset));
   long nt0=System.nanoTime();
   yes(MlNeuralReranker.loadFromPath(nnAsset));
   long nnLoadMs=(System.nanoTime()-nt0)/1_000_000L;
   yes(nnLoadMs<200L&&MlNeuralReranker.isLoaded());

   // Trim frees RAM and lazy-reloads with identical logits
   MlClassifier.Prediction s1Base=MlClassifier.predict("","PAY*KLR KRTSVSRVC 55.90 BNGK");
   MlNeuralReranker.Prediction nn1=MlNeuralReranker.predict("","PAY*KLR KRTSVSRVC 55.90 BNGK",s1Base);
   yes(nn1!=null&&nn1.category.equals("Transport"));
   MlNeuralReranker.trim();
   yes(!MlNeuralReranker.isLoaded());
   MlNeuralReranker.Prediction nn2=MlNeuralReranker.predict("","PAY*KLR KRTSVSRVC 55.90 BNGK",s1Base);
   yes(nn2!=null&&MlNeuralReranker.isLoaded()&&nn1.category.equals(nn2.category)&&nn1.subcategory.equals(nn2.subcategory)&&Math.abs(nn1.probability-nn2.probability)<1e-6);

   // Vowel-dropped / truncated gateway alerts
   String[] tr1=PaymentParser.classify("","Bank","PAY*KLR KRTSVSRVC 55.90 BNGK");
   yes(tr1[0].equals("Transport")&&tr1[1].equals("Vehicle Maintenance & Service"));
   String[] tr2=PaymentParser.classify("","Bank","TNGD*KUMON TUITN BNGS RM 110.00");
   yes(tr2[0].equals("Education"));
   String[] tr3=PaymentParser.classify("","Bank","TNGD*SUSHICFMY BNGS RM 60.00");
   yes(tr3[0].equals("Food & drinks"));
   String[] tr4=PaymentParser.classify("","Bank","IPAY88*LZDOLN 15.50 MYR BNGK");
   yes(tr4[0].equals("Shopping")&&tr4[1].equals("Online Marketplace (Shopee / Lazada / TikTok)"));

   // Verify Stage-2 INT8 standalone also works when Stage-1 is disabled
   MlClassifier.setDisabled(true);
   try{
    String[] nnOnly=PaymentParser.classify("","Bank","PAY*KLR KRTSVSRVC 55.90 BNGK");
    yes(nnOnly[0].equals("Transport"));
   }finally{
    MlClassifier.setDisabled(false);
   }

   // Multilingual BM & CJK alerts
   String[] bm1=PaymentParser.classify("","Bank","Pembayaran DuitNow QR berjaya sebanyak RM 18.50 kepada Klinik Kesihatan Sentosa");
   yes(bm1[0].equals("Health & medical")&&bm1[1].equals("Clinic & GP"));
   String[] cjk1=PaymentParser.classify("","Bank","Am PM医药 DuitNow RM88.50 已支付成功，感谢惠顾！");
   yes(cjk1[0].equals("Health & medical"));
   String[] cjk2=PaymentParser.classify("","Bank","Haji Kafe 哈吉咖啡 RM25.70 于 2026-06-01 在 Shah Alam, Selangor 成功完成支付");
   yes(cjk2[0].equals("Food & drinks"));

   // LHDN SSPN vs PTPTN Loan disambiguation
   String[] sspn=PaymentParser.classify("Simpan SSPN Prime","Bank","myPTPTN Simpanan SSPN deposit RM 300.00 ref LHDN tax relief");
   yes(sspn[0].equals("Investments & savings")&&sspn[1].equals("SSPN Savings"));
   String[] ptptn=PaymentParser.classify("PTPTN Study Loan","Bank","myPTPTN bayaran balik pinjaman PTPTN RM 250.00");
   yes(ptptn[0].equals("Loans, BNPL & Credit")&&ptptn[1].equals("PTPTN Study Loan"));

   // Strict OOD Misc safety
   for(String[] oodCase:new String[][]{
     {"XYZ 123","You have paid RM 15.00 at XYZ 123"},
     {"ABC Enterprise","You have paid RM 50.00 at ABC Enterprise"},
     {"Perniagaan Maju 88","You have paid RM 99.00 at Perniagaan Maju 88"}
   }){
    String[] oodRes=PaymentParser.classify(oodCase[0],"Bank",oodCase[1]);
    yes(oodRes[0].equals("Miscellaneous")&&oodRes[1].equals("Auto-Captured (Uncategorized)"));
   }
  });

  test("Track 3 INT8 MerchantCanonicalizer, zero-shot SME entity resolution, anomaly/refund/twin wiring, suffix MYR & CJK alerts",()->{
   java.nio.file.Path canonAsset=java.nio.file.Paths.get("app/src/main/assets/moneylens_merchant_canon.bin.gz");
   yes(java.nio.file.Files.exists(canonAsset)&&java.nio.file.Files.size(canonAsset)<512_000L);
   MerchantCanonicalizer.clear();
   long ct0=System.nanoTime();
   yes(MerchantCanonicalizer.loadFromPath(canonAsset));
   long cLoadMs=(System.nanoTime()-ct0)/1_000_000L;
   yes(cLoadMs<100L&&MerchantCanonicalizer.isLoaded());

   float[] embPre=MerchantCanonicalizer.encode("PAY*CRNGPHARM-TRX");
   MerchantCanonicalizer.trim();
   yes(!MerchantCanonicalizer.isLoaded());
   float[] embPost=MerchantCanonicalizer.encode("PAY*CRNGPHARM-TRX");
   yes(MerchantCanonicalizer.isLoaded()&&embPre!=null&&embPost!=null&&embPre.length==embPost.length);
   double maxTrimDiff=0.0;
   for(int i=0;i<embPre.length;i++)maxTrimDiff=Math.max(maxTrimDiff,Math.abs(embPre[i]-embPost[i]));
   yes(maxTrimDiff<1e-6);

   // Noisy truncated alerts upgrade to clean catalog canonical names + metadata
   String[][] canonCases={
     {"You have paid RM 48.90 at PAY*CRNGPHARM-TRX","CARiNG Pharmacy","Health & medical"},
     {"DuitNow QR RM 18.50 paid to DNQR*99SPDM-KJ","99 Speedmart","Groceries"},
     {"Payment of RM 32.00 at TNGD*GRDNPHARM-TRX approved","Guardian Pharmacy","Health & medical"},
     {"RM 41.20 charged at MYDEBIT*WSNSPHARM-TRX","Watsons Pharmacy","Health & medical"},
     {"Payment of RM 320.90 at IPAY88*TRPCOM FLT confirmed","Trip.com Flights","Entertainment & travel"},
     {"You have paid RM 45.00 at TNGD*EZBKXPRSS","Easybook Express","Entertainment & travel"}
   };
   for(String[] tc:canonCases){
    JSONObject p=PaymentParser.parse(tc[0],"Bank / eWallet");
    yes(p!=null&&tc[1].equals(p.getString("merchant")));
    yes(tc[1].equals(p.optString("canonicalMerchant",""))&&p.optDouble("canonicalScore",0.0)>=0.62);
    yes(tc[2].equals(p.getString("category")));
   }

   // Clean uppercase names stay intact
   String[][] cleanCases={
     {"Card approved RM 52.00 at POPULAR BOOK CO","POPULAR BOOK CO"},
     {"Payment of RM 120.00 at TENAGA NASIONAL successful","TENAGA NASIONAL"},
     {"Paid RM 16.50 at RESTORAN PELITA","RESTORAN PELITA"},
     {"RM 2.30 deducted at DUKE TOLL","DUKE TOLL"},
     {"Touch 'n Go deducted RM 3.10 at LDP TOLL PLAZA","LDP TOLL PLAZA"}
   };
   for(String[] cc:cleanCases){
    JSONObject p=PaymentParser.parse(cc[0],"Bank / eWallet");
    yes(p!=null&&cc[1].equals(p.getString("merchant")));
   }

   // Zero-shot unseen SME pairwise entity resolution & hard-negative conflict rejection
   yes(MerchantCanonicalizer.sameEntity("Klinik Pergigian Harmoni","PAY*KLNKPRGGN HRMN-PJ"));
   yes(!MerchantCanonicalizer.sameEntity("Klinik Pergigian Harmoni","Klinik Pergigian Sentosa"));
   yes(!MerchantCanonicalizer.sameEntity("Dooki Kitchen","PERTIWI Soup Kitchen"));

   // Downstream Finance.detectSpendAnomaly & Extras.findMatchingRefund across truncated vs clean names
   JSONObject s=Ledger.initial();
   Ledger.apply(s,"account",new JSONObject().put("name","MAE").put("type","bank").put("opening","2000.00"));
   String maeId=s.getJSONArray("accounts").getJSONObject(1).getString("id");
   String today=LocalDate.now().toString();
   for(int i=1;i<=3;i++){
    Ledger.post(s,new JSONObject().put("key","t3-anom-"+i).put("kind","expense").put("amount","15.00").put("account",maeId).put("category","Health & medical").put("merchant","CARiNG Pharmacy").put("date",LocalDate.now().minusDays(i*2).toString()));
   }
   JSONObject anom=Finance.detectSpendAnomaly(s,"PAY*CRNGPHARM-TRX","Health & medical",8000L,LocalDate.now(),"");
   yes(anom.getBoolean("isAnomaly")&&anom.getLong("median")==1500L);

   Ledger.post(s,new JSONObject().put("key","t3-99").put("kind","expense").put("amount","18.50").put("account",maeId).put("category","Groceries").put("merchant","99 Speedmart").put("date",today));
   JSONArray txArr=s.getJSONArray("transactions");
   String orig99Id=txArr.getJSONObject(txArr.length()-1).getString("id");
   Extras.apply(s,"draft",new JSONObject().put("id","t3-ref-99").put("kind","refund").put("amount",1850L).put("account",maeId).put("merchant","DNQR*99SPDM-KJ").put("date",today).put("autoCapture",true));
   yes(orig99Id.equals(txArr.getJSONObject(txArr.length()-1).optString("originalId","")));

   // Cross-source twin dedup merges truncated vs clean twin, rejects distinct SMEs sharing trade word
   JSONObject st=Ledger.initial();
   JSONObject tw1=Extras.captureState(st,"my.com.tngdigital.ewallet","TNG eWallet","t3-tw1","You have paid RM 48.90 at CARiNG Pharmacy",5_000_000L);
   JSONObject tw2=Extras.captureState(st,"com.maybank2u.life","Maybank MAE","t3-tw2","Card transaction RM 48.90 at PAY*CRNGPHARM-TRX approved",5_060_000L);
   yes(tw1!=null&&tw1.optBoolean("autoRecorded")&&tw2!=null&&tw1.getString("transactionId").equals(tw2.optString("duplicateOf")));
   JSONObject hd1=Extras.captureState(st,"my.com.tngdigital.ewallet","TNG eWallet","t3-hd1","You have paid RM 65.00 at Klinik Pergigian Harmoni",6_000_000L);
   JSONObject hd2=Extras.captureState(st,"com.maybank2u.life","Maybank MAE","t3-hd2","You have paid RM 65.00 at Klinik Pergigian Sentosa",6_060_000L);
   yes(hd1!=null&&hd1.optBoolean("autoRecorded")&&hd2!=null&&hd2.optBoolean("autoRecorded")&&!hd2.has("duplicateOf"));

   // Suffix MYR, SHOPEEP*/CIMBL* gateway prefixes, and CJK payment alerts
   JSONObject sfx1=PaymentParser.parse("Payment of 82.30 RM at CARiNG Pharmacy successful","Bank");
   yes(sfx1!=null&&sfx1.getLong("amount")==8230L);
   JSONObject sfx2=PaymentParser.parse("Paid 150.80 MYR to POPULAR BOOK CO","Bank");
   yes(sfx2!=null&&sfx2.getLong("amount")==15080L);
   JSONObject gw1=PaymentParser.parse("You have paid RM 18.50 at SHOPEEP*99SPDM-KJ","ShopeePay");
   yes(gw1!=null&&"99 Speedmart".equals(gw1.getString("merchant")));
   JSONObject gw2=PaymentParser.parse("Payment RM 24.00 at CIMBL*CRNGPHARM-TRX approved","CIMB");
   yes(gw2!=null&&"CARiNG Pharmacy".equals(gw2.getString("merchant")));
   String cjkMsg1="微信支付已支付 RM 28.50 亚坤咖椰吐司";
   String cjkMsg2="付款成功 35.00 RM 余仁生药材店";
   yes(PaymentParser.isLikelyPayment(cjkMsg1)&&PaymentParser.isLikelyPayment(cjkMsg2));
   JSONObject cjkP1=PaymentParser.parse(cjkMsg1,"Wallet");
   JSONObject cjkP2=PaymentParser.parse(cjkMsg2,"Wallet");
   yes(cjkP1!=null&&cjkP1.getLong("amount")==2850L);
   yes(cjkP2!=null&&cjkP2.getLong("amount")==3500L);
   Ledger.validate(s);
   Ledger.validate(st);
  });

  test("Track 4 INT8 SemanticSearch, hybrid EN/BM/ZH retrieval, structured filters & multilingual QuickEntry",()->{
   java.nio.file.Path searchAsset=java.nio.file.Paths.get("app/src/main/assets/moneylens_search.bin.gz");
   yes(java.nio.file.Files.exists(searchAsset)&&java.nio.file.Files.size(searchAsset)<524_288L);
   SemanticSearch.clear();
   long st0=System.nanoTime();
   yes(SemanticSearch.loadFromPath(searchAsset));
   long sLoadMs=(System.nanoTime()-st0)/1_000_000L;
   yes(sLoadMs<100L&&SemanticSearch.isLoaded());

   float[] qPre=SemanticSearch.encodeQuery("咖啡");
   SemanticSearch.trim();
   yes(!SemanticSearch.isLoaded());
   float[] qPost=SemanticSearch.encodeQuery("咖啡");
   yes(SemanticSearch.isLoaded()&&qPre!=null&&qPost!=null&&qPre.length==qPost.length);
   double maxTrimDiff=0.0;
   for(int i=0;i<qPre.length;i++)maxTrimDiff=Math.max(maxTrimDiff,Math.abs(qPre[i]-qPost[i]));
   yes(maxTrimDiff<1e-6);

   // Build offline ledger for multilingual hybrid search + structured constraint verification
   JSONObject s=Ledger.initial();
   Ledger.apply(s,"account",new JSONObject().put("name","Touch 'n Go eWallet").put("type","wallet").put("opening","500.00"));
   Ledger.apply(s,"account",new JSONObject().put("name","MAE").put("type","bank").put("opening","2000.00"));
   String tngId=s.getJSONArray("accounts").getJSONObject(1).getString("id");
   String maeId=s.getJSONArray("accounts").getJSONObject(2).getString("id");
   LocalDate on=LocalDate.of(2026,11,24);
   String today=on.toString();
   String lastMonth=on.minusMonths(1).withDayOfMonth(15).toString();

   Ledger.post(s,new JSONObject().put("key","t4-cafe").put("kind","expense").put("amount","14.50").put("account",tngId).put("category","Food & drinks").put("subcategory","Coffee, Tea & Drinks").put("merchant","Kopitiam Ah Seng").put("date",today));
   Ledger.post(s,new JSONObject().put("key","t4-fuel").put("kind","expense").put("amount","68.00").put("account",tngId).put("category","Transport").put("subcategory","Petrol & EV Charging").put("merchant","Stesen Minyak Maju").put("date",today));
   Ledger.post(s,new JSONObject().put("key","t4-med").put("kind","expense").put("amount","120.00").put("account",maeId).put("category","Health & medical").put("subcategory","Full Medical Checkup (LHDN)").put("merchant","PathLab Screening").put("date",lastMonth));
   Ledger.post(s,new JSONObject().put("key","t4-book").put("kind","expense").put("amount","55.00").put("account",tngId).put("category","Education").put("subcategory","Books & Stationery").put("merchant","Kedai Buku Ilmu").put("date",lastMonth));
   Ledger.post(s,new JSONObject().put("key","t4-grocery").put("kind","expense").put("amount","32.00").put("account",tngId).put("category","Groceries").put("subcategory","Convenience Store (99 Speedmart / 7-Eleven / FamilyMart)").put("merchant","Kedai Mini Cahaya").put("date",today));

   JSONArray txArr=s.getJSONArray("transactions");
   int baseTx=txArr.length()-5;
   String cafeId=txArr.getJSONObject(baseTx).getString("id");
   String fuelId=txArr.getJSONObject(baseTx+1).getString("id");
   String medId=txArr.getJSONObject(baseTx+2).getString("id");
   String bookId=txArr.getJSONObject(baseTx+3).getString("id");

   JSONObject rKopi=Finance.searchTransactions(s,"咖啡","all",null,on);
   yes(rKopi.getBoolean("semanticUsed")&&rKopi.getJSONArray("ids").toString().contains(cafeId));
   JSONObject rFuel=Finance.searchTransactions(s,"打油","all",null,on);
   yes(rFuel.getJSONArray("ids").toString().contains(fuelId));
   JSONObject rLhdnBm=Finance.searchTransactions(s,"pelepasan cukai","all",null,on);
   yes(rLhdnBm.getJSONArray("ids").toString().contains(medId)&&rLhdnBm.getJSONArray("ids").toString().contains(bookId));
   JSONObject rLhdnZh=Finance.searchTransactions(s,"报税","all",null,on);
   yes(rLhdnZh.getJSONArray("ids").toString().contains(medId));
   JSONObject rStruct=Finance.searchTransactions(s,">50 via tng","all",null,on);
   String structIds=rStruct.getJSONArray("ids").toString();
   yes(structIds.contains(fuelId)&&structIds.contains(bookId)&&!structIds.contains(cafeId)&&!structIds.contains(medId));
   JSONObject rLastMo=Finance.searchTransactions(s,"last month","all",null,on);
   String lmIds=rLastMo.getJSONArray("ids").toString();
   yes(lmIds.contains(medId)&&lmIds.contains(bookId)&&!lmIds.contains(fuelId));
   JSONObject rOod=Finance.searchTransactions(s,"quantum computing shor algorithm","all",null,on);
   eq(rOod.getJSONArray("ids").length(),0);

   // Multilingual Quick-Entry: brand-number traps, commas, relative dates, splits/pad, transfers, refunds & ZH classification
   JSONObject trap711=Extras.parseQuickEntry(s,"7-Eleven RM 8.90 cash",on);
   yes(trap711!=null&&890L==trap711.getLong("amountMinor")&&"Groceries".equals(trap711.getString("category")));
   JSONObject trap99=Extras.parseQuickEntry(s,"99 Speedmart 24.50 tng",on);
   yes(trap99!=null&&2450L==trap99.getLong("amountMinor")&&tngId.equals(trap99.getString("account")));
   JSONObject trap4f=Extras.parseQuickEntry(s,"4 Fingers crispy chicken 28.90 mae",on);
   yes(trap4f!=null&&2890L==trap4f.getLong("amountMinor")&&maeId.equals(trap4f.getString("account")));
   JSONObject commaRent=Extras.parseQuickEntry(s,"上个月房租 1,600元 MAE昨天",on);
   yes(commaRent!=null&&160000L==commaRent.getLong("amountMinor")&&maeId.equals(commaRent.getString("account"))&&on.minusDays(1).toString().equals(commaRent.getString("date"))&&"Housing & property".equals(commaRent.getString("category")));

   JSONObject qKelmarin=Extras.parseQuickEntry(s,"kopi RM 6.50 cash kelmarin",on);
   yes(qKelmarin!=null&&on.minusDays(2).toString().equals(qKelmarin.getString("date")));
   JSONObject qQiantian=Extras.parseQuickEntry(s,"前天吃面 12块 tng",on);
   yes(qQiantian!=null&&on.minusDays(2).toString().equals(qQiantian.getString("date"))&&"Food & drinks".equals(qQiantian.getString("category")));
   JSONObject qAgo=Extras.parseQuickEntry(s,"Lunch 18 cash 3 days ago",on);
   yes(qAgo!=null&&on.minusDays(3).toString().equals(qAgo.getString("date")));

   JSONObject qSplit3=Extras.parseQuickEntry(s,"Lunch RM 90 split 3 ways with Ali mae yesterday",on);
   yes(qSplit3!=null&&"shared".equals(qSplit3.getString("kind"))&&"30.00".equals(qSplit3.getString("ownAmount"))&&"Ali".equals(qSplit3.getString("person"))&&maeId.equals(qSplit3.getString("account")));
   JSONObject qPad=Extras.parseQuickEntry(s,"帮Ali垫付奶茶 18块 TNG 昨天",on);
   yes(qPad!=null&&"shared".equals(qPad.getString("kind"))&&"0.00".equals(qPad.getString("ownAmount"))&&"Ali".equals(qPad.getString("person"))&&tngId.equals(qPad.getString("account"))&&"Food & drinks".equals(qPad.getString("category")));
   JSONObject postedPad=Extras.postQuickEntry(s,"帮Ali垫付奶茶 18块 TNG 昨天",on,"t4-qe-pad");
   eq(postedPad.getLong("amount"),1800L);

   JSONObject qRef=Extras.parseQuickEntry(s,"Shopee退款 42.50块 到TNG 昨天",on);
   yes(qRef!=null&&"refund".equals(qRef.getString("kind"))&&4250L==qRef.getLong("amountMinor")&&tngId.equals(qRef.getString("account")));
   JSONObject qInc=Extras.parseQuickEntry(s,"收到Mei转账 50块 TNG 刚才",on);
   yes(qInc!=null&&"income".equals(qInc.getString("kind"))&&"Other income".equals(qInc.getString("category")));
   JSONObject qDirTr=Extras.parseQuickEntry(s,"从MAE充值 100块到TNG",on);
   yes(qDirTr!=null&&"transfer".equals(qDirTr.getString("kind"))&&maeId.equals(qDirTr.getString("account"))&&tngId.equals(qDirTr.optString("to")));
   JSONObject qData=Extras.parseQuickEntry(s,"昨天 流量充值 30元 TNG",on);
   yes(qData!=null&&"expense".equals(qData.getString("kind"))&&"Bills & utilities".equals(qData.getString("category")));
   JSONObject qOil=Extras.parseQuickEntry(s,"昨天打油65块TNG",on);
   yes(qOil!=null&&"expense".equals(qOil.getString("kind"))&&6500L==qOil.getLong("amountMinor")&&"Transport".equals(qOil.getString("category"))&&tngId.equals(qOil.getString("account")));
   JSONObject qLatte=Extras.parseQuickEntry(s,"喝咖啡 12.50 cash",on);
   yes(qLatte!=null&&"Food & drinks".equals(qLatte.getString("category")));

   Ledger.validate(s);
  });

  test("Track 5 adversarial stress defenses and confirmBatch review hardening",()->{
   // 1. Notification gate EN/BM/ZH traps rejected, real CJK merchant & non-refundable guard pass
   String[] traps={
    "Promosi hebat! Belanja RM 113.68 di ZUS Coffee KLCC Cheras untuk dapatkan rebat RM 8.00.",
    "Baucar RM 2.50 menanti anda untuk pembelian min spend RM 222.18 di Kedai Kopi Ah Seng Cheras!",
    "OTP 369730 for payment of RM 18.51 at Tenaga Nasional PJ. Never share this code.",
    "{\"message\": \"SMS 3DS 175769 untuk pengesahan pembayaran RM 437.65 kepada Restoran Serai Damansara.\", \"type\": \"3DS\"}",
    "Transaksi RM 429.78 di POPULAR Book Co Subang tidak berjaya kerana baki tidak mencukupi.",
    "交易已取消：RM 31.52（Klinik Keluarga Impian PJ）未扣款。",
    "Pegangan sementara RM 401.62 di 99 Speedmart PJ sedang diproses.",
    "Your monthly statement from Unifi Fibre PJ is ready. Minimum payment: RM 47.28, due 2026-11-28."
   };
   for(String t:traps)yes(PaymentParser.parse(t,"Bank")==null);

   JSONObject cjkReal=PaymentParser.parse("已支付 RM 38.50 Shell LDP","TNG eWallet");
   yes(cjkReal!=null&&3850L==cjkReal.getLong("amount")&&"expense".equals(cjkReal.getString("kind"))&&"Shell LDP".equals(cjkReal.getString("merchant")));
   JSONObject nonRef=PaymentParser.parse("Paid RM 380.00 for non-refundable ticket at AirAsia completed","MAE");
   yes(nonRef!=null&&"expense".equals(nonRef.getString("kind")));
   JSONObject nonRefZh=PaymentParser.parse("已支付 RM 380.00 不可退款机票","MAE");
   yes(nonRefZh!=null&&"expense".equals(nonRefZh.getString("kind")));

   // 2. Twin dedup: FX drift spread, 210s delayed rail, truncated gateway (MR DIY), distinct SME conflict separation
   JSONObject sTwin=Ledger.initial();
   Ledger.apply(sTwin,"account",new JSONObject().put("name","ShopeePay").put("type","wallet").put("opening","500.00"));
   Ledger.apply(sTwin,"account",new JSONObject().put("name","MAE").put("type","bank").put("opening","2000.00"));
   JSONObject fxA=Extras.captureState(sTwin,"com.shopee.pay.my","ShopeePay MY","fx-a","Paid USD 28.76 (RM 127.69) at Watsons Malaysia completed.",10_000_000L,10_000_000L);
   JSONObject fxB=Extras.captureState(sTwin,"my.com.rhb.mobilebank","RHB Mobile Banking","fx-b","Card charged USD 28.76 (RM 129.71) at Watsons Malaysia approved.",10_090_000L,10_090_000L);
   yes(fxA!=null&&fxB!=null&&fxB.has("duplicateOf"));

   JSONObject dlyA=Extras.captureState(sTwin,"com.grabtaxi.passenger","GrabPay","dly-a","已支付 RM 65.00 Kedai Kopi Ah Seng",20_000_000L,20_000_000L);
   JSONObject dlyB=Extras.captureState(sTwin,"com.maybank2u.life","MAE by Maybank2u","dly-b","Card payment of RM 65.00 at GrabPay approved.",20_210_000L,20_210_000L);
   yes(dlyA!=null&&dlyB!=null&&dlyB.has("duplicateOf"));

   JSONObject mrA=Extras.captureState(sTwin,"my.com.tngdigital.ewallet","Touch 'n Go eWallet","mr-a","You have paid RM 49.60 at MR DIY",30_000_000L,30_000_000L);
   JSONObject mrB=Extras.captureState(sTwin,"com.maybank2u.life","MAE by Maybank2u","mr-b","Card payment of RM 49.60 at PAY*MRDY-SLNGR approved.",30_045_000L,30_045_000L);
   yes(mrA!=null&&mrB!=null&&mrB.has("duplicateOf"));

   JSONObject smA=Extras.captureState(sTwin,"my.com.setel.mobile","Setel","sm-a","You have paid RM 32.00 at Restoran Maju Jaya",40_000_000L,40_000_000L);
   JSONObject smB=Extras.captureState(sTwin,"my.com.gxbank.mobile","GXBank","sm-b","Card payment RM 32.00 at Restoran Maju Setia approved.",40_045_000L,40_045_000L);
   yes(smA!=null&&smB!=null&&!smB.has("duplicateOf"));
   JSONObject bkA=Extras.captureState(sTwin,"my.com.setel.mobile","Setel","bk-a","You have paid RM 18.50 at Kedai Buku Ceria",50_000_000L,50_000_000L);
   JSONObject bkB=Extras.captureState(sTwin,"my.com.gxbank.mobile","GXBank","bk-b","Card payment RM 18.50 at Kedai Buku Cahaya approved.",50_045_000L,50_045_000L);
   yes(bkA!=null&&bkB!=null&&!bkB.has("duplicateOf"));

   // 3. LHDN YA 2025/2026 relief disambiguation & non-claimable trap rejection
   yes("Medical & Edu Insurance".equals(Finance.taxReliefBucket(new JSONObject().put("merchant","Prudential BSN").put("category","Insurance & Takaful").put("subcategory","Medical & Health Card").put("note","Annual medical card"))));
   yes("Lifestyle (Tech / Books / WiFi)".equals(Finance.taxReliefBucket(new JSONObject().put("merchant","POPULAR Bookstore").put("category","Education").put("subcategory","Books & Stationery").put("note","Reference books"))));
   String[][] taxTraps={
    {"Sports Toto 4D Outlet","Entertainment & travel","Games & Hobbies","4D lottery ticket"},
    {"Kedai Sport Rim Klang","Transport","Vehicle Maintenance & Service","Car alloy rim"},
    {"Klinik Haiwan Vet PJ","Shopping","Home & Living","Dog vaccination at animal clinic"},
    {"Beaute Aesthetic Clinic","Shopping","Beauty, Skincare & Grooming","Botox & cosmetic facial spa"},
    {"Watsons Sunway","Health & medical","Pharmacy & Medicine","Lipstick, shampoo & sunscreen cosmetics"},
    {"Senheng Mid Valley","Shopping","Electronics & Gadgets","Washing machine & inverter fridge"},
    {"Etiqa Motor Insurance","Transport","Road Tax & Motor Insurance","Car insurance & roadtax"},
    {"Zurich Home Fire Insurance","Housing & property","Home Repair & Maintenance","House fire insurance policy"},
    {"Allianz Travel Care","Insurance & Takaful","Personal Accident","Overseas travel insurance"},
    {"Saujana Golf Course","Entertainment & travel","Games & Hobbies","Weekend golf course green fee"},
    {"Bistro Harmoni","Food & drinks","Restaurant & Cafe","3-course dinner tasting menu"},
    {"Tadika Bintang Kecil","Education","School & Childcare Fees","Preschool monthly fee"},
    {"MPH Plaza Parking","Transport","Parking","Hourly mall parking"},
    {"Popular Cafe Damansara","Food & drinks","Restaurant & Cafe","Popular Hainam kopitiam toast"},
    {"Shell Petrol Station","Transport","Petrol & EV Charging","RON95 fuel pump"},
    {"PTPTN SSPN Prime","Investments & savings","SSPN Savings","SSPN withdrawal pengeluaran"}
   };
   for(String[] tt:taxTraps)yes("".equals(Finance.taxReliefBucket(new JSONObject().put("merchant",tt[0]).put("category",tt[1]).put("subcategory",tt[2]).put("note",tt[3]))));

   // 4. OOD SME Misc safety + QuickEntry traps + Search OOD trivia guard
   yes("Miscellaneous".equals(PaymentParser.classify("Permata Angkasa Sdn Bhd Hub","Bank","Payment RM 66.56 to Permata Angkasa Sdn Bhd Hub successful")[0]));
   yes("Miscellaneous".equals(PaymentParser.classify("Indah Permai Supply Corp","Bank","Payment RM 74.95 to Indah Permai Supply Corp successful")[0]));

   JSONObject qeState=Ledger.initial();
   Ledger.apply(qeState,"account",new JSONObject().put("name","Touch 'n Go eWallet").put("type","wallet").put("opening","500.00"));
   Ledger.apply(qeState,"account",new JSONObject().put("name","MAE").put("type","bank").put("opening","1000.00"));
   LocalDate td=LocalDate.of(2026,11,25);
   JSONObject q1=Extras.parseQuickEntry(qeState,"iPhone 16 Pro 4899 tng",td);
   yes(q1!=null&&489900L==q1.getLong("amountMinor"));
   JSONObject q2=Extras.parseQuickEntry(qeState,"2x nasi lemak 16 tng yesterday",td);
   yes(q2!=null&&1600L==q2.getLong("amountMinor")&&"2026-11-24".equals(q2.getString("date")));
   JSONObject q3=Extras.parseQuickEntry(qeState,"2 packs coffee pods 45.90 mae",td);
   yes(q3!=null&&4590L==q3.getLong("amountMinor"));
   JSONObject q4=Extras.parseQuickEntry(qeState,"不可退款机票 RM 380 MAE",td);
   yes(q4!=null&&38000L==q4.getLong("amountMinor")&&"expense".equals(q4.getString("kind")));

   JSONObject srOod=Finance.searchTransactions(qeState,"{\"question\": \"How does an individual initiate the process of e-filing their income tax return in Malaysia?\", \"language\": \"ms\"}","all",null,td);
   eq(srOod.getJSONArray("ids").length(),0);

   // 5. confirmBatch review hardening ("Review selected payments" bug fix)
   JSONObject sb=Ledger.initial();
   Ledger.apply(sb,"settings",new JSONObject().put("autoRecord",false));
   Ledger.apply(sb,"account",new JSONObject().put("name","MAE").put("type","bank").put("opening","1000.00"));
   Ledger.apply(sb,"account",new JSONObject().put("name","TNG eWallet").put("type","wallet").put("opening","100.00"));
   String maeId=sb.getJSONArray("accounts").getJSONObject(1).getString("id");
   String tngId=sb.getJSONArray("accounts").getJSONObject(2).getString("id");

   JSONObject dExp=Extras.captureState(sb,"com.shopee.pay.my","ShopeePay","cb-1","You have paid RM 25.50 at ZUS Coffee",60_000_000L,60_000_000L);
   JSONObject dTr=Extras.captureState(sb,"com.maybank2u.life","MAE","cb-2","You have transferred RM 50.00 to TNG eWallet",60_010_000L,60_010_000L);
   JSONObject dUnresTr=Extras.captureState(sb,"com.maybank2u.life","MAE","cb-3","You have transferred RM 40.00 to Unknown Bank",60_020_000L,60_020_000L);
   yes(dExp!=null&&dTr!=null&&dUnresTr!=null);

   JSONArray goodRows=new JSONArray()
    .put(new JSONObject().put("draftId",dExp.getString("id")).put("draftRevision",dExp.getInt("revision")).put("kind","expense").put("amount","25.50").put("account",maeId).put("merchant","ZUS Coffee").put("key","draft:"+dExp.getString("id")))
    .put(new JSONObject().put("draftId",dTr.getString("id")).put("draftRevision",dTr.getInt("revision")).put("kind","transfer").put("amount","50.00").put("account",maeId).put("transferHint","TNG").put("merchant","TNG eWallet").put("key","draft:"+dTr.getString("id")));
   yes(Extras.apply(sb,"confirmBatch",new JSONObject().put("rows",goodRows)));
   eq(balance(sb,maeId),92450L);
   eq(balance(sb,tngId),15000L);

   JSONArray badRows=new JSONArray()
    .put(new JSONObject().put("draftId",dUnresTr.getString("id")).put("draftRevision",dUnresTr.getInt("revision")).put("kind","transfer").put("amount","40.00").put("account",maeId).put("merchant","Unknown Bank").put("key","draft:"+dUnresTr.getString("id")));
   rejects(()->Extras.apply(sb,"confirmBatch",new JSONObject().put("rows",badRows)));
   eq(balance(sb,maeId),92450L);
   Ledger.validate(sTwin);
   Ledger.validate(sb);
  });

  test("Track A cycleMode monthly pins cycleDay to 1 across setPayday and reverts cleanly in custom mode",()->{
   JSONObject s=Ledger.initial();
   Ledger.apply(s,"settings",new JSONObject().put("cycleMode","monthly").put("cycleDay",25));
   yes(s.getJSONObject("settings").getString("cycleMode").equals("monthly"));
   eq(s.getJSONObject("settings").getInt("cycleDay"),1);
   Extras.apply(s,"setPayday",new JSONObject().put("name","Employer").put("amountMinor",450000L).put("account","cash").put("frequency","monthly").put("dayOfMonth",25).put("nextDate","2026-05-25"));
   eq(s.getJSONObject("settings").getInt("cycleDay"),1);
   eq(s.getJSONObject("settings").getJSONObject("payday").getInt("dayOfMonth"),25);
   Ledger.apply(s,"settings",new JSONObject().put("cycleMode","custom").put("cycleDay",25));
   yes(s.getJSONObject("settings").getString("cycleMode").equals("custom"));
   eq(s.getJSONObject("settings").getInt("cycleDay"),25);
   Ledger.validate(s);
  });

  test("Track B reload is 0 expense, 0 income, preserves balance when same-account, and captures 1-account reload",()->{
   JSONObject s=Ledger.initial();
   Ledger.apply(s,"account",new JSONObject().put("name","MAE").put("type","bank").put("opening","1000"));
   Ledger.apply(s,"account",new JSONObject().put("name","TNG eWallet").put("type","wallet").put("opening","100"));
   String mae=s.getJSONArray("accounts").getJSONObject(1).getString("id");
   String tng=s.getJSONArray("accounts").getJSONObject(2).getString("id");

   Ledger.apply(s,"transaction",new JSONObject().put("key",Ledger.id()).put("kind","reload").put("amount","100.00").put("account",mae).put("to",mae).put("category","Transfers & top-up").put("merchant","MAE Own Reload").put("date",LocalDate.now().toString()));
   eq(balance(s,mae),100000L);
   eq(spending(s),0L);
   eq(Finance.cycleRecap(s,LocalDate.now()).getLong("totalIncome"),0L);
   eq(Finance.cycleRecap(s,LocalDate.now()).getLong("totalSpent"),0L);

   Ledger.apply(s,"transaction",new JSONObject().put("key",Ledger.id()).put("kind","reload").put("amount","50.00").put("account",mae).put("to",tng).put("category","Transfers & top-up").put("merchant","Topup TNG").put("date",LocalDate.now().toString()));
   eq(balance(s,mae),95000L);
   eq(balance(s,tng),15000L);
   eq(spending(s),0L);

   JSONObject s1=Ledger.initial();
   Extras.apply(s1,"quickPost",new JSONObject().put("text","reload cash 50"));
   eq(s1.getJSONArray("transactions").length(),1);
   yes(s1.getJSONArray("transactions").getJSONObject(0).getString("kind").equals("reload"));
   eq(balance(s1,"cash"),0L);
   eq(spending(s1),0L);

   JSONObject sSingle=new JSONObject(Ledger.initial().toString());
   JSONObject cap1=Extras.captureState(sSingle,"my.com.tngdigital.ewallet","TNG eWallet","rl-1","Reload of RM50.00 is successful.",50_000_000L);
   yes(cap1!=null&&cap1.optBoolean("autoRecorded"));
   yes(Ledger.find(sSingle.getJSONArray("transactions"),cap1.getString("transactionId")).getString("kind").equals("reload"));
   eq(spending(sSingle),0L);
   Ledger.validate(s);
   Ledger.validate(s1);
   Ledger.validate(sSingle);
  });

  test("Track 1 ~60 regex edge-case probes (cancelled refunds, statement payments, passive 3DS/TAC/Secure2u, trade twins)",()->{
   String[][] probes={
    // Cancelled-order refunds -> MUST capture as refund
    {"Refund for cancelled order RM 45.00 at ShopeePay credited","com.shopee.my","refund","4500"},
    {"Bayaran balik untuk pesanan dibatalkan RM 32.00 ke MAE berjaya","com.maybank2u.life","refund","3200"},
    {"已取消订单退款 RM 50.00 已退款到账","my.com.tngdigital.ewallet","refund","5000"},
    {"GrabFood refund RM 18.90 credited for cancelled order","com.grabtaxi.passenger","refund","1890"},
    {"Cancelled booking refund of RM 120.00 returned to card","com.cimb.octomy","refund","12000"},
    // Cancelled UNPAID orders without refund/credit -> MUST reject
    {"Your GrabFood order RM 35.00 has been cancelled","com.grabtaxi.passenger","","0"},
    {"Order cancelled - RM 45.00 not charged","com.shopee.my","","0"},
    {"Pesanan Shopee RM 28.00 telah dibatalkan","com.shopee.my","","0"},
    {"已取消订单 RM 66.00，未扣款","my.com.tngdigital.ewallet","","0"},
    {"Failed transaction RM 90.00 at MR DIY due to insufficient balance","com.maybank2u.life","","0"},
    // Completed statement / card / bill payments -> MUST capture
    {"Statement payment of RM 500.00 to Maybank Visa received","com.maybank2u.life","*","50000"},
    {"Minimum payment of RM 150.00 paid to CIMB Mastercard","com.cimb.octomy","*","15000"},
    {"Bayaran bil TNB RM 120.00 berjaya","com.maybank2u.life","expense","12000"},
    {"Credit card payment RM 800.00 credited to card account","com.rhbgroup.rhbmobilebanking","*","80000"},
    {"Bill payment RM 65.50 to Unifi is successful","my.com.tngdigital.ewallet","expense","6550"},
    // Bill reminders / due notices -> MUST reject
    {"Statement balance RM 500.00 due on 15 Nov","com.maybank2u.life","","0"},
    {"Minimum payment RM 150.00 due soon for your card","com.cimb.octomy","","0"},
    {"Bil TNB RM 120.00 akan tamat tempoh tidak lama lagi","com.maybank2u.life","","0"},
    {"Payment reminder: RM 88.00 Maxis bill due tomorrow","my.com.tngdigital.ewallet","","0"},
    {"Pay RM 120.00 before 25 Nov to avoid late fee","com.rhbgroup.rhbmobilebanking","","0"},
    // Completed payments with passive 3DS / TAC / Secure2u note -> MUST capture
    {"You have paid RM 88.00 at Uniqlo approved via 3DS","com.maybank2u.life","expense","8800"},
    {"Paid RM 45.00 at TNG Digital - TAC verified","com.cimb.octomy","expense","4500"},
    {"RM 250.00 deducted from MAE approved via Secure2u","com.maybank2u.life","expense","25000"},
    {"Card purchase of RM 199.00 at Harvey Norman authorised via 3D Secure","com.pbebank.pbengage","expense","19900"},
    {"DuitNow payment RM 14.50 at Gerai Nasi Lemak completed via Secure2u","com.maybank2u.life","expense","1450"},
    // Active OTP / 3DS / TAC code prompts -> MUST reject
    {"Your TAC is 482910 for RM 88.00 at Uniqlo","com.maybank2u.life","","0"},
    {"Enter OTP 123456 to approve RM 45.00 3DS challenge","com.cimb.octomy","","0"},
    {"Approve Secure2u request for RM 250.00 at Harvey Norman before expiry","com.maybank2u.life","","0"},
    {"One-Time Password 654321 for payment RM 199.00","com.pbebank.pbengage","","0"},
    {"Kod TAC anda ialah 998811 untuk RM 55.00","com.rhbgroup.rhbmobilebanking","","0"},
    // Promo / cashback / balance-only traps -> MUST reject
    {"Get RM 10.00 cashback voucher on your next ride!","com.grabtaxi.passenger","","0"},
    {"Dapatkan baucar RM 15.00 apabila belanja RM 50.00","my.com.tngdigital.ewallet","","0"},
    {"Available balance in MAE is RM 2,450.00","com.maybank2u.life","","0"},
    {"Spend RM 100.00 to win RM 500.00 DuitNow bonus","com.cimb.octomy","","0"},
    {"Credit limit increase up to RM 15,000.00 offered","com.hsbc.hsbcmalaysia","","0"},
    // Real EN/BM/ZH/FX/Income/BNPL notifications -> MUST capture
    {"Payment of RM 16.80 at MIXUE SUNWAY is successful","my.com.tngdigital.ewallet","expense","1680"},
    {"Anda telah membayar RM 24.90 kepada WATSONS MALAYSIA","com.maybank2u.life","expense","2490"},
    {"您已支付 RM 33.50 给 VILLAGE GROCER","my.com.tngdigital.ewallet","expense","3350"},
    {"Salary of RM 5,200.00 credited into your Savings account","com.maybank2u.life","income","520000"},
    {"Received DuitNow transfer RM 120.00 from ALI BIN ABU","com.cimb.octomy","income","12000"},
    {"Pembayaran SPayLater RM 75.00 kepada SHOPEE MY berjaya","com.shopee.my","expense","7500"},
    {"Atome instalment RM 99.00 paid for ZALORA MY","com.atome.app","expense","9900"},
    {"Paid USD 10.00 (RM 44.50) at OPENAI CHATGPT","com.gxbank.my","expense","4450"},
    {"RM 6.20 paid at FAMILYMART KL SENTRAL","my.com.tngdigital.ewallet","expense","620"},
    {"DuitNow transfer of RM 50.00 from JOHN DOE received","com.maybank2u.life","income","5000"}
   };
   yes(probes.length>=45);
   for(String[] p:probes){
    JSONObject d=PaymentParser.parse(p[0],p[1]);
    long wantAmt=Long.parseLong(p[3]);
    if(wantAmt==0){
     if(d!=null)throw new AssertionError("Expected rejection for: "+p[0]+" got="+d);
    }else{
     if(d==null)throw new AssertionError("Expected capture for: "+p[0]);
     eq(d.getLong("amount"),wantAmt);
     if(!"*".equals(p[2])&&!d.getString("kind").equals(p[2]))throw new AssertionError("Kind mismatch for "+p[0]+": want "+p[2]+" got "+d.getString("kind"));
    }
   }

   // Trade-synonym merchant twins
   JSONObject sTwin2=Ledger.initial();
   JSONObject ta=Extras.captureState(sTwin2,"my.com.tngdigital.ewallet","TNG eWallet","tw-a","You have paid RM11.50 at Ah Seng Kopitiam",10_000_000L);
   JSONObject tb=Extras.captureState(sTwin2,"com.maybank2u.life","MAE","tw-b","Card transaction RM11.50 at Kedai Kopi Ah Seng Sdn Bhd approved",10_060_000L);
   yes(ta!=null&&ta.optBoolean("autoRecorded"));
   yes(tb!=null&&tb.optString("duplicateOf").equals(ta.getString("transactionId")));

   JSONObject tc=Extras.captureState(sTwin2,"my.com.tngdigital.ewallet","TNG eWallet","tw-c","You have paid RM22.00 at Kedai Buku Ceria",20_000_000L);
   JSONObject td=Extras.captureState(sTwin2,"com.maybank2u.life","MAE","tw-d","You have paid RM22.00 at Kedai Buku Cahaya",20_060_000L);
   yes(tc!=null&&tc.optBoolean("autoRecorded"));
   yes(td!=null&&td.optBoolean("autoRecorded"));
   yes(td.optString("duplicateOf").isEmpty());
   Ledger.validate(sTwin2);
  });

  test("Track 2 precompiled PaymentParser sustains < 0.30 ms/alert over 10,000 notifications",()->{
   String[] samples={
    "You have paid RM12.50 at ZUS COFFEE SS15",
    "DuitNow QR payment of RM18.90 to GERAI NASI LEMAK successful",
    "Your TAC is 482910 for RM88.00 at Uniqlo",
    "Get RM10.00 cashback voucher when you spend RM50.00!",
    "Failed transaction RM95.00 at MR DIY",
    "Paid USD 10.00 (RM44.50) at OPENAI",
    "Refund for cancelled order RM45.00 at ShopeePay credited",
    "You have paid RM88.00 at Uniqlo approved via 3DS",
    "Anda telah membayar RM24.90 kepada WATSONS MALAYSIA",
    "Statement balance RM500.00 due on 15 Nov"
   };
   String[] pkgs={
    "my.com.tngdigital.ewallet","com.maybank2u.life","com.cimb.octomy",
    "com.grabtaxi.passenger","com.rhbgroup.rhbmobilebanking"
   };
   for(int i=0;i<500;i++)PaymentParser.parse(samples[i%samples.length],pkgs[i%pkgs.length]);
   long t0=System.nanoTime();
   int parsed=0;
   for(int i=0;i<10000;i++){
    if(PaymentParser.parse(samples[i%samples.length],pkgs[i%pkgs.length])!=null)parsed++;
   }
   double totalMs=(System.nanoTime()-t0)/1_000_000.0;
   double avgMs=totalMs/10000.0;
   System.out.println(String.format(Locale.ROOT,"BENCH PaymentParser 10k: totalMs=%.2f avgMs=%.4f captured=%d",totalMs,avgMs,parsed));
   yes(parsed==6000);
   yes(avgMs<0.30);
  });

  test("Track 5 confirmBatch partial mode saves valid rows and keeps invalid rows with batchError",()->{
   JSONObject sb=Ledger.initial();
   Ledger.apply(sb,"account",new JSONObject().put("name","MAE").put("type","bank").put("opening","1000"));
   String maeId=sb.getJSONArray("accounts").getJSONObject(1).getString("id");
   sb.getJSONObject("settings").put("autoRecord",false);
   JSONObject d1=Extras.captureState(sb,"com.maybank2u.life","MAE","pb-1","You have paid RM25.50 at ZUS COFFEE",70_000_000L);
   JSONObject dBad=Extras.captureState(sb,"com.maybank2u.life","MAE","pb-2","You have transferred RM40.00 to Unknown Bank",70_010_000L);
   JSONObject d2=Extras.captureState(sb,"com.maybank2u.life","MAE","pb-3","You have paid RM15.00 at MYNEWS",70_020_000L);
   yes(d1!=null&&dBad!=null&&d2!=null);

   JSONArray rows=new JSONArray()
    .put(new JSONObject().put("draftId",d1.getString("id")).put("draftRevision",d1.getInt("revision")).put("kind","expense").put("amount","25.50").put("account",maeId).put("category","Food & drinks").put("merchant","ZUS COFFEE").put("key","draft:"+d1.getString("id")))
    .put(new JSONObject().put("draftId",dBad.getString("id")).put("draftRevision",dBad.getInt("revision")).put("kind","transfer").put("amount","40.00").put("account",maeId).put("to","").put("merchant","Unknown Bank").put("key","draft:"+dBad.getString("id")))
    .put(new JSONObject().put("draftId",d2.getString("id")).put("draftRevision",d2.getInt("revision")).put("kind","expense").put("amount","15.00").put("account",maeId).put("category","Food & drinks").put("merchant","MYNEWS").put("key","draft:"+d2.getString("id")));
   yes(Extras.apply(sb,"confirmBatch",new JSONObject().put("partial",true).put("rows",rows)));

   JSONObject res=sb.getJSONObject("lastBatchResult");
   eq(res.getInt("saved"),2);
   eq(res.getJSONArray("failed").length(),1);
   eq(balance(sb,maeId),95950L);
   yes(Ledger.find(sb.getJSONArray("drafts"),dBad.getString("id")).getString("state").equals("review"));
   yes(!Ledger.find(sb.getJSONArray("drafts"),dBad.getString("id")).optString("batchError","").isEmpty());
   Ledger.validate(sb);
  });

  test("Track 4 NotificationGate INT8 loads, classifies EN/BM/Manglish/ZH alerts, and respects trim/disabled",()->{
   NotificationGate.Prediction gReal=NotificationGate.score("Done bayar RM 18.50 kat Kedai Kopi Ah Seng, balance left RM 100.00","my.com.tngdigital.ewallet");
   yes(NotificationGate.isLoaded());
   yes(gReal!=null&&gReal.captureProb>=0.80f&&!"reject".equals(gReal.bestKind));
   NotificationGate.Prediction gTrap=NotificationGate.score("Kod TAC anda ialah 482910 untuk bayaran RM 88.00 di Uniqlo.","com.maybank2u.life");
   yes(gTrap!=null&&gTrap.rejectProb>=0.85f&&"reject".equals(gTrap.bestKind));
   NotificationGate.Prediction gZh=NotificationGate.score("充值成功：已为 GXBank 充值 RM 50.00。","my.com.gxbank.mobile");
   yes(gZh!=null&&"reload".equals(gZh.bestNonRejectKind)&&gZh.captureProb>=0.85f);

   JSONObject rescued=PaymentParser.parse("Tambah nilai RM 75.00 ke ShopeePay MY berjaya.","com.shopee.pay.my");
   yes(rescued!=null&&rescued.getLong("amount")==7500&&rescued.optBoolean("reload"));

   NotificationGate.setDisabled(true);
   yes(NotificationGate.score("You have paid RM 10.00 at Shop","com.maybank2u.life")==null);
   NotificationGate.setDisabled(false);
   yes(NotificationGate.score("You have paid RM 10.00 at Shop","com.maybank2u.life")!=null);
  });

  test("Track 6 opt-in correctionLog stays off by default, omits notes, caps at 500 FIFO, survives encrypted backup, and clears",()->{
   JSONObject sOff=Ledger.initial();
   yes(!sOff.getJSONObject("settings").optBoolean("correctionLogOptIn",false));
   eq(sOff.getJSONArray("correctionLog").length(),0);
   Ledger.apply(sOff,"transaction",tx("expense","12.50").put("category","Miscellaneous").put("merchant","ZUS Coffee").put("note","Private sensitive note"));
   String offId=sOff.getJSONArray("transactions").getJSONObject(0).getString("id");
   Extras.apply(sOff,"quickNote",new JSONObject().put("id",offId).put("note","Private sensitive note").put("category","Food & drinks"));
   eq(sOff.getJSONArray("correctionLog").length(),0);

   JSONObject sOn=Ledger.initial();
   Ledger.apply(sOn,"settings",new JSONObject().put("correctionLogOptIn",true));
   Ledger.apply(sOn,"transaction",tx("expense","15.00").put("category","Miscellaneous").put("merchant","Watsons").put("note","Private sensitive note"));
   String id1=sOn.getJSONArray("transactions").getJSONObject(0).getString("id");
   Ledger.apply(sOn,"quickNote",new JSONObject().put("id",id1).put("note","Private sensitive note").put("category","Health & medical").put("subcategory","Pharmacy & Medicine"));
   Ledger.apply(sOn,"transaction",tx("expense","18.00").put("editId",id1).put("category","Shopping").put("merchant","Watsons").put("note","Private sensitive note"));
   Ledger.apply(sOn,"draft",new JSONObject().put("id","d-trk6-1").put("merchant","Promo Trap").put("amount",1000).put("source","PromoApp"));
   Ledger.apply(sOn,"ignore",new JSONObject().put("id","d-trk6-1"));
   Ledger.apply(sOn,"draft",new JSONObject().put("id","d-trk6-2").put("kind","expense").put("category","Miscellaneous").put("merchant","Unknown Kedai XYZ").put("amount",950).put("source","TNG"));
   Ledger.apply(sOn,"transaction",new JSONObject().put("key","k-trk6-2").put("draftId","d-trk6-2").put("kind","expense").put("amount","9.50").put("account","cash").put("category","Shopping").put("merchant","Unknown Kedai XYZ").put("date",LocalDate.now().toString()).put("note","Private sensitive note"));
   eq(sOn.getJSONArray("correctionLog").length(),4);
   String dumpedLog=sOn.getJSONArray("correctionLog").toString();
   yes(!dumpedLog.contains("Private sensitive note"));

   byte[] enc=Crypto.backup(BackupArchive.pack(sOn,new HashMap<>()),"track6-backup-pw".toCharArray());
   BackupArchive.Contents dec=BackupArchive.unpack(Crypto.restore(enc,"track6-backup-pw".toCharArray()));
   eq(dec.state.getJSONArray("correctionLog").length(),4);

   for(int i=0;i<510;i++){
    Ledger.recordCorrection(sOn,"quickNote","MAE","com.maybank2u.life",
      new JSONObject().put("category","Miscellaneous"),new JSONObject().put("category","Food & drinks"));
   }
   eq(sOn.getJSONArray("correctionLog").length(),500);
   Ledger.validate(sOn);

   Extras.apply(sOn,"clearCorrectionLog",new JSONObject());
   eq(sOn.getJSONArray("correctionLog").length(),0);
   Ledger.validate(sOn);
  });

  test("Phase A Foundry v6 binary MLCL v1 cold load & NotificationGate v2 BM/JomPAY traps",()->{
   java.nio.file.Path mlclAsset=java.nio.file.Paths.get("app/src/main/assets/moneylens_classifier.bin.gz");
   java.nio.file.Path ngAsset=java.nio.file.Paths.get("app/src/main/assets/moneylens_notif_gate.bin.gz");
   yes(java.nio.file.Files.exists(mlclAsset)&&java.nio.file.Files.size(mlclAsset)<1_000_000L);
   yes(java.nio.file.Files.exists(ngAsset)&&java.nio.file.Files.size(ngAsset)<230_000L);

   MlClassifier.clear();
   long t0=System.nanoTime();
   yes(MlClassifier.loadFromPath(mlclAsset));
   long mlclMs=(System.nanoTime()-t0)/1_000_000L;
   yes(mlclMs<200L&&MlClassifier.isLoaded());
   MlClassifier.Prediction clinic=MlClassifier.predict("Klinik Kesihatan","Bayaran rawatan klinik RM 45.00");
   yes(clinic!=null&&"Health & medical".equals(clinic.category));
   MlClassifier.Prediction mart=MlClassifier.predict("99 Speedmart","Resit pembelian barangan runcit RM 32.10");
   yes(mart!=null&&"Groceries".equals(mart.category));

   NotificationGate.clear();
   yes(NotificationGate.loadFromPath(ngAsset));
   NotificationGate.Prediction bmFail=NotificationGate.score("Pembayaran RM 85.00 di ZUS Coffee ditolak oleh bank.","com.maybank2u.life");
   yes(bmFail!=null&&bmFail.bestClass==0&&bmFail.rejectProb>=bmFail.overrideRejectThreshold);

   NotificationGate.Prediction bmDebited=NotificationGate.score("Bayaran RM 85.00 kepada ZUS Coffee telah ditolak dari akaun MAE.","com.maybank2u.life");
   yes(bmDebited!=null&&bmDebited.bestClass==1);
   JSONObject pBm=PaymentParser.parse("Bayaran RM 85.00 kepada ZUS Coffee telah ditolak dari akaun MAE.","com.maybank2u.life");
   yes(pBm!=null&&"expense".equals(pBm.optString("kind"))&&pBm.getLong("amount")==8500L);

   NotificationGate.Prediction jompay=NotificationGate.score("JomPAY payment of RM 120.00 to Tenaga Nasional (Biller Code: 5454) is successful.","com.cimb2u.octo");
   yes(jompay!=null&&jompay.bestClass==1);
   JSONObject pJp=PaymentParser.parse("JomPAY payment of RM 120.00 to Tenaga Nasional (Biller Code: 5454) is successful.","com.cimb2u.octo");
   yes(pJp!=null&&"expense".equals(pJp.optString("kind"))&&pJp.getLong("amount")==12000L);
  });

  test("Track 5 PersonalAdapter opt-in learning & reload-aware O(N+M) CSV import",()->{
   // 1. PersonalAdapter learns recency-weighted corrections only when correctionLogOptIn=true & yields to explicit rules
   JSONObject st=Ledger.initial();
   String acct=st.getJSONArray("accounts").getJSONObject(0).getString("id");
   Ledger.apply(st,"settings",new JSONObject().put("correctionLogOptIn",true));
   Ledger.apply(st,"transaction",tx("expense","10.00").put("category","Miscellaneous").put("merchant","Syarikat Maju Teraju 88"));
   String txId=st.getJSONArray("transactions").getJSONObject(0).getString("id");
   Ledger.apply(st,"quickNote",new JSONObject().put("id",txId).put("note","kursus").put("category","Education").put("subcategory","Upskilling & Certification"));
   Ledger.apply(st,"void",new JSONObject().put("id",txId));

   Ledger.apply(st,"settings",new JSONObject().put("correctionLogOptIn",false));
   JSONObject dOff=new JSONObject().put("merchant","SYARIKAT MAJU TERAJU 88").put("amount",750L).put("account",acct);
   Finance.suggest(st,dOff);
   yes(!"Education".equals(dOff.optString("category")));
   yes(!"personal".equals(dOff.optString("historyMatch")));

   Ledger.apply(st,"settings",new JSONObject().put("correctionLogOptIn",true));
   JSONObject dOn=new JSONObject().put("merchant","SYARIKAT MAJU TERAJU 88").put("amount",650L).put("account",acct);
   Finance.suggest(st,dOn);
   yes("Education".equals(dOn.getString("category")));
   yes("Upskilling & Certification".equals(dOn.getString("subcategory")));
   yes("personal".equals(dOn.getString("historyMatch")));

   Ledger.apply(st,"rule",new JSONObject().put("id","r-pakmat").put("match","maju teraju").put("category","Groceries").put("subcategory","Fresh Produce & Market").put("priority",99));
   JSONObject dRule=new JSONObject().put("merchant","Syarikat Maju Teraju 88").put("amount",650L).put("account",acct);
   Finance.suggest(st,dRule);
   yes("Groceries".equals(dRule.getString("category")));
   yes("rule".equals(dRule.getString("historyMatch")));

   Extras.apply(st,"clearCorrectionLog",new JSONObject());
   yes(PersonalAdapter.predict(st,"Syarikat Maju Teraju 88","")==null);

   // 2. Reload-aware CSV import & O(N+M) scaling
   JSONObject csvState=Ledger.initial();
   Ledger.apply(csvState,"account",new JSONObject().put("name","TNG Wallet").put("type","wallet").put("opening","500.00"));
   String wAcct=csvState.getJSONArray("accounts").getJSONObject(1).getString("id");
   long balBefore=Finance.balance(csvState,wAcct,"9999-12-31");
   String csvText="Date,Merchant,Amount,Note\n"
     +"2026-11-10,TNG eWallet Reload,100.00,Topup\n"
     +"2026-11-11,GrabPay Top-Up,50.00,\n"
     +"2026-11-12,ShopeePay Tambah Nilai,30.00,\n"
     +"2026-11-13,Hotlink Prepaid Reload,30.00,Airtime\n";
   JSONObject map=new JSONObject().put("account",wAcct).put("date",0).put("merchant",1).put("amount",2).put("note",3).put("dateFormat","iso");
   JSONArray prev=CsvImport.preview(csvText,map,csvState);
   eq(prev.length(),4);
   yes("reload".equals(prev.getJSONObject(0).getString("kind")));
   yes(prev.getJSONObject(0).optBoolean("reload"));
   yes("reload".equals(prev.getJSONObject(1).getString("kind")));
   yes("reload".equals(prev.getJSONObject(2).getString("kind")));
   yes("expense".equals(prev.getJSONObject(3).getString("kind")));
   Extras.apply(csvState,"importCommit",new JSONObject().put("batch","b-rel-1").put("name","Reload Test").put("rows",prev));
   Ledger.validate(csvState);
   eq(Finance.balance(csvState,wAcct,"9999-12-31"),balBefore-3000L);
   JSONObject rep=Finance.cycleRecap(csvState,LocalDate.of(2026,11,20));
   eq(rep.getLong("totalSpent"),3000L);
   eq(rep.getLong("totalIncome"),0L);

   // 500-row CSV preview vs 2,000-tx ledger completes well under 500 ms
   JSONObject perfState=Ledger.initial();
   String pAcct=perfState.getJSONArray("accounts").getJSONObject(0).getString("id");
   JSONArray pTx=perfState.getJSONArray("transactions");
   for(int i=0;i<2000;i++){
    pTx.put(new JSONObject().put("id","ptx-"+i).put("kind","expense").put("amount",1200L+i).put("account",pAcct).put("date","2026-11-05").put("merchant","Merchant "+i).put("category","Shopping"));
   }
   StringBuilder bigCsv=new StringBuilder("Date,Merchant,Amount,Category,Note\n");
   for(int i=0;i<500;i++){
    bigCsv.append("2026-11-15,ZUS Coffee Outlet ").append(i).append(",12.50,Food & drinks,ok\n");
   }
   long pt0=System.nanoTime();
   JSONArray bigPrev=CsvImport.preview(bigCsv.toString(),new JSONObject().put("account",pAcct).put("date",0).put("merchant",1).put("amount",2).put("category",3).put("note",4).put("dateFormat","iso"),perfState);
   long csvMs=(System.nanoTime()-pt0)/1_000_000L;
   eq(bigPrev.length(),500);
   yes(csvMs<500L);
  });

  test("Phase C Track C2/C4/C5 Receipt arithmetic & item-first, QuickEntry item-topup, PaymentParser CJK/PTPTN guards & PersonalAdapter forgetKey",()->{
   // 1. PersonalAdapter summarize + forgetKey
   JSONObject ps=Ledger.initial();
   ps.getJSONObject("settings").put("correctionLogOptIn",true);
   ps.put("correctionLog",new JSONArray()
     .put(new JSONObject().put("ts",10L).put("action","quickNote").put("after",new JSONObject().put("merchant","Kedai Kopi Maju").put("category","Food & drinks").put("subcategory","Coffee, Tea & Drinks")))
     .put(new JSONObject().put("ts",20L).put("action","edit").put("after",new JSONObject().put("merchant","Kedai Kopi Maju").put("category","Food & drinks").put("subcategory","Coffee, Tea & Drinks")))
     .put(new JSONObject().put("ts",30L).put("action","quickNote").put("after",new JSONObject().put("merchant","Klinik Mesra").put("category","Health & medical").put("subcategory","Clinic & GP"))));
   JSONArray sum=PersonalAdapter.summarize(ps);
   eq(sum.length(),2);
   yes("klinik mesra".equals(sum.getJSONObject(0).getString("key")));
   eq(sum.getJSONObject(1).getInt("count"),2);
   eq(PersonalAdapter.forgetKey(ps,"kedai kopi maju"),2);
   eq(PersonalAdapter.summarize(ps).length(),1);

   // 2. ReceiptParser cash/subtotal arithmetic recovery & SME item-first classification
   String cashRec="RESIT RASMI\nYAKINIKU LIKE\nJumlah Kecil  RM99.04\nSST 8% MYR 7.92\nTunai  JUMLAH BERSIH  MYR 110.00  RM 106.96\nBaki Kembali  RM3.04\nDate: 11/11/2026";
   JSONObject cr=ReceiptParser.parse(cashRec);
   eq(cr.getLong("amount"),10696L);
   String smeItemRec="SIMPLIFIED TAX INVOICE\nGERAI SELERA TIMUR 202201060\nReceipt No:INV-2026055230\nDate:03/05/2026\nOW-20 FULLY SYNTH ENGINE OIL  RM 187.10\nMF BATTERY 46B24L  RM 246.66\n5-Sen Rounding  +0.01\nFINAL AMOUNT  Tunai  MYR 440.00  (ROUNDED)  RM433.77\nChange  MYR 6.23";
   JSONObject sr=ReceiptParser.parse(smeItemRec);
   yes("Transport".equals(sr.getString("category")));
   eq(sr.getLong("amount"),43377L);

   // 3. QuickEntry physical-item topup stays expense while wallet/cash reload stays reload
   JSONObject qeState=Ledger.initial();
   Ledger.apply(qeState,"account",new JSONObject().put("name","TNG eWallet").put("type","wallet").put("opening","200.00"));
   JSONObject qeItem=Extras.parseQuickEntry(qeState,"topup tisu rumah 123.40 tng 2 days ago",LocalDate.of(2026,11,24));
   yes("expense".equals(qeItem.getString("kind")));
   JSONObject qeReload=Extras.parseQuickEntry(qeState,"reload cash 50",LocalDate.of(2026,11,24));
   yes("reload".equals(qeReload.getString("kind")));

   // 4. PaymentParser upcoming-debit CJK trap rejected & PTPTN explicit order-reversal refund captured
   yes(PaymentParser.parse("您的PETRONAS Setia Alam加油费用即将扣款，金额为RM 138.22。请确保账户余额充足。","com.grabtaxi.passenger")==null);
   JSONObject ptRef=PaymentParser.parse("Order cancelled at PTPTN Pinjaman, refund MYR 100.00 credited back to RHB Mobile Banking!","my.com.rhb.mobilebank");
   yes(ptRef!=null&&"refund".equals(ptRef.getString("kind"))&&ptRef.getLong("amount")==10000L);
  });

  test("Phase D Track D1-D5 Receipt SSM/outlier recovery, metadata persistence, QuickEntry taxonomy & universal PersonalAdapter",()->{
   // 1. ReceiptParser glued SSM prefix strip + arithmetic outlier recovery
   String gluedSsm="SSM Reg No: (368058-H)  Kedai Buku Bestari Sdn Bhd\nNo. 15, Lorong Selamat, Kuching\n93100 Sarawak\nTIN: C7157315481 Invoice: INV-202611636\nDate: 2026-11-04\nSUBTOTAL RM 185.45\nTOTAL PAYABLE RM 18545.00\nTUNAI RM 200.00\nBAKI RM 14.55";
   JSONObject gs=ReceiptParser.parse(gluedSsm);
   yes("Kedai Buku Bestari".equals(gs.getString("merchant")));
   eq(gs.getLong("amount"),18545L);
   yes("C7157315481".equals(gs.optString("lhdnTin")));

   // 2. End-to-end receipt metadata persistence (draft confirm + edit + linkDraft)
   JSONObject st=Ledger.initial();
   String accId=st.getJSONArray("accounts").getJSONObject(0).getString("id");
   JSONObject rDraft=ReceiptParser.parse("Watsons Pharmacy\nTIN: C1234567890\nInvoice: INV-998877\n1. Panadol Actifast RM 15.90\nSubtotal RM 15.90\nSST RM 0.95\nTotal RM 16.85\nDate: 2026-11-28");
   rDraft.put("id","d-rec-1");
   st.getJSONArray("drafts").put(rDraft);
   Ledger.post(st,new JSONObject().put("key","k-rec-1").put("draftId","d-rec-1").put("kind","expense").put("amount","16.85").put("account",accId).put("category","Health & medical").put("merchant","Watsons Pharmacy").put("date","2026-11-28").put("note",""));
   JSONObject savedTx=st.getJSONArray("transactions").getJSONObject(0);
   yes("C1234567890".equals(savedTx.optString("lhdnTin")));
   yes("INV-998877".equals(savedTx.optString("lhdnInvoiceRef")));
   eq(savedTx.optLong("sstMinor"),95L);
   eq(savedTx.getJSONArray("items").length(),1);
   Ledger.post(st,new JSONObject().put("key","k-rec-2").put("editId",savedTx.getString("id")).put("kind","expense").put("amount","16.85").put("account",accId).put("category","Health & medical").put("merchant","Watsons Pharmacy").put("date","2026-11-28").put("note","edited"));
   JSONObject editedTx=st.getJSONArray("transactions").getJSONObject(1);
   yes("C1234567890".equals(editedTx.optString("lhdnTin")));

   // 3. QuickEntry BM/ZH taxonomy + PersonalAdapter in QuickEntry & CsvImport
   JSONObject qeState=Ledger.initial();
   qeState.getJSONObject("settings").put("correctionLogOptIn",true);
   qeState.put("correctionLog",new JSONArray().put(new JSONObject().put("ts",100L).put("action","quickNote").put("after",new JSONObject().put("merchant","Warung Pak Mat").put("category","Food & drinks").put("subcategory","Hawker & Mamak"))));
   yes("Bills & utilities".equals(Extras.parseQuickEntry(qeState,"今天 排污费 48.90令吉 cash",LocalDate.of(2026,11,28)).getString("category")));
   yes("Taxes & government".equals(Extras.parseQuickEntry(qeState,"potongan cukai bulanan 134.80 cash",LocalDate.of(2026,11,28)).getString("category")));
   yes("Education".equals(Extras.parseQuickEntry(qeState,"bengkel latihan 87.40 cash",LocalDate.of(2026,11,28)).getString("category")));
   yes("Food & drinks".equals(Extras.parseQuickEntry(qeState,"Warung Pak Mat refund 15 cash",LocalDate.of(2026,11,28)).getString("category")));
   JSONArray csvPrev=CsvImport.preview("Date,Description,Amount\n2026-11-28,Warung Pak Mat,18.00",new JSONObject().put("account",accId).put("date",0).put("merchant",1).put("amount",2).put("dateFormat","iso"),qeState);
   yes("Food & drinks".equals(csvPrev.getJSONObject(0).getString("category")));
  });

  test("Track 6 Debit/Credit -> TNG reload bank notifications never deduct as expense & fold bidirectionally",()->{
   // 1. Setup with Maybank Debit (bank), Maybank Credit Card (card), and TNG eWallet (wallet)
   JSONObject s=Ledger.initial();
   Ledger.apply(s,"account",new JSONObject().put("name","Maybank Debit").put("type","bank").put("opening","1000.00"));
   Ledger.apply(s,"account",new JSONObject().put("name","Maybank Credit Card").put("type","card").put("opening","0.00"));
   Ledger.apply(s,"account",new JSONObject().put("name","TNG eWallet").put("type","wallet").put("opening","20.00"));
   String mbbDeb=s.getJSONArray("accounts").getJSONObject(1).getString("id");
   String mbbCc=s.getJSONArray("accounts").getJSONObject(2).getString("id");
   String tng=s.getJSONArray("accounts").getJSONObject(3).getString("id");

   JSONObject debCap=Extras.captureState(s,"com.maybank2u.life","Maybank MAE","rl-d","RM 100.00 debited from your Debit Card at TOUCH N GO EWALLET",1_000_000L);
   yes(debCap!=null&&debCap.optBoolean("autoRecorded"));
   JSONObject debTx=Ledger.find(s.getJSONArray("transactions"),debCap.getString("transactionId"));
   yes("reload".equals(debTx.getString("kind")));
   yes(debTx.getString("account").equals(mbbDeb));
   yes(debTx.getString("to").equals(tng));
   eq(balance(s,mbbDeb),900_00L);
   eq(balance(s,tng),120_00L);
   eq(spending(s),0L);

   JSONObject ccCap=Extras.captureState(s,"com.maybank2u.life","Maybank MAE","rl-c","Card transaction RM 100.00 at TNG DIGITAL approved. Credit card ending 1234.",2_000_000L);
   yes(ccCap!=null&&ccCap.optBoolean("autoRecorded"));
   JSONObject ccTx=Ledger.find(s.getJSONArray("transactions"),ccCap.getString("transactionId"));
   yes("reload".equals(ccTx.getString("kind")));
   yes(ccTx.getString("account").equals(mbbCc));
   yes(ccTx.getString("to").equals(tng));
   eq(balance(s,mbbCc),-100_00L);
   eq(balance(s,tng),220_00L);
   eq(spending(s),0L);

   // 2. Without a TNG eWallet account (Cash + Bank only): RM 100 bank alert must NOT deduct 100 or count as expense!
   JSONObject noTng=Ledger.initial();
   Ledger.apply(noTng,"account",new JSONObject().put("name","Maybank").put("type","bank").put("opening","1000.00"));
   String mbb=noTng.getJSONArray("accounts").getJSONObject(1).getString("id");
   JSONObject fpxCap=Extras.captureState(noTng,"com.maybank2u.life","Maybank MAE","rl-fpx","FPX payment of RM 100.00 to TNG Digital successful",3_000_000L);
   yes(fpxCap!=null&&fpxCap.optBoolean("autoRecorded"));
   JSONObject fpxTx=Ledger.find(noTng.getJSONArray("transactions"),fpxCap.getString("transactionId"));
   yes("reload".equals(fpxTx.getString("kind")));
   yes(fpxTx.getString("account").equals(mbb));
   yes(fpxTx.getString("to").equals(mbb));
   eq(balance(noTng,mbb),1000_00L);
   eq(spending(noTng),0L);

   // 3. Bidirectional Bank <-> TNG reload folding
   JSONObject fold1=Ledger.initial();
   Ledger.apply(fold1,"account",new JSONObject().put("name","Maybank").put("type","bank").put("opening","500.00"));
   Ledger.apply(fold1,"account",new JSONObject().put("name","TNG eWallet").put("type","wallet").put("opening","10.00"));
   String f1Mbb=fold1.getJSONArray("accounts").getJSONObject(1).getString("id");
   String f1Tng=fold1.getJSONArray("accounts").getJSONObject(2).getString("id");
   JSONObject wFirst=Extras.captureState(fold1,"my.com.tngdigital.ewallet","TNG eWallet","f1-w","Reload of RM 100.00 is successful.",4_000_000L);
   JSONObject bSecond=Extras.captureState(fold1,"com.maybank2u.life","Maybank MAE","f1-b","Card transaction RM 100.00 at TNG DIGITAL approved",4_040_000L);
   yes(bSecond!=null&&bSecond.optBoolean("autoRecorded"));
   yes("linked".equals(Ledger.find(fold1.getJSONArray("drafts"),wFirst.getString("id")).getString("state")));
   eq(fold1.getJSONArray("transactions").length(),3);
   eq(balance(fold1,f1Mbb),400_00L);
   eq(balance(fold1,f1Tng),110_00L);
   eq(spending(fold1),0L);

   JSONObject fold2=Ledger.initial();
   Ledger.apply(fold2,"account",new JSONObject().put("name","Maybank").put("type","bank").put("opening","500.00"));
   Ledger.apply(fold2,"account",new JSONObject().put("name","TNG eWallet").put("type","wallet").put("opening","10.00"));
   String f2Mbb=fold2.getJSONArray("accounts").getJSONObject(1).getString("id");
   String f2Tng=fold2.getJSONArray("accounts").getJSONObject(2).getString("id");
   JSONObject bFirst=Extras.captureState(fold2,"com.maybank2u.life","Maybank MAE","f2-b","Card transaction RM 100.00 at TNG DIGITAL approved",5_000_000L);
   JSONObject wSecond=Extras.captureState(fold2,"my.com.tngdigital.ewallet","TNG eWallet","f2-w","Reload of RM 100.00 is successful.",5_040_000L);
   yes(bFirst!=null&&bFirst.optBoolean("autoRecorded"));
   yes("linked".equals(Ledger.find(fold2.getJSONArray("drafts"),wSecond.getString("id")).getString("state")));
   yes(wSecond.optString("duplicateOf").equals(bFirst.getString("transactionId")));
   eq(balance(fold2,f2Mbb),400_00L);
   eq(balance(fold2,f2Tng),110_00L);
   eq(spending(fold2),0L);

   // 4. Negative guards: toll, third-party gateway merchant, BNPL, and telco prepaid stay expense
   yes("expense".equals(PaymentParser.parse("PayDirect: RM 2.50 deducted at DUKE TOLL PLAZA","my.com.tngdigital.ewallet").getString("kind")));
   yes("expense".equals(PaymentParser.parse("Card transaction RM 16.90 at TNGD*ZUS COFFEE approved","com.maybank2u.life").getString("kind")));
   yes("expense".equals(PaymentParser.parse("SPayLater payment of RM 49.90 completed","com.shopee.my").getString("kind")));
   yes("expense".equals(PaymentParser.parse("Hotlink Prepaid Reload RM 30.00 paid via MAE","com.maybank2u.life").getString("kind")));

   // 5. Display uiScale settings persistence and validation
   Ledger.apply(s,"settings",new JSONObject().put("uiScale",120));
   eq(s.getJSONObject("settings").getInt("uiScale"),120);
   rejects(()->Ledger.apply(s,"settings",new JSONObject().put("uiScale",50)));
   rejects(()->Ledger.apply(s,"settings",new JSONObject().put("uiScale",200)));
   Ledger.validate(s);Ledger.validate(noTng);Ledger.validate(fold1);Ledger.validate(fold2);
  });

  test("Google Account Backup & Cross-Device 2-Way Merge (Crypto key reuse + Finance.mergeStates)",()->{
   // 1. Crypto extractSalt + restoreWithKey round-trip & mismatch rejection
   char[] pass="MyStrongSyncPass2026!".toCharArray();
   byte[] plain="MoneyLens-Sync-Payload-0123456789ABCDEF".getBytes(java.nio.charset.StandardCharsets.UTF_8);
   byte[] enc=Crypto.backup(plain,pass);
   byte[] salt=Crypto.extractSalt(enc);
   byte[] key=Crypto.derive(pass,salt).getEncoded();
   byte[] dec=Crypto.restoreWithKey(enc,salt,key);
   yes(Arrays.equals(plain,dec));
   byte[] badSalt=Arrays.copyOf(salt,salt.length);badSalt[0]^=1;
   rejects(()->Crypto.restoreWithKey(enc,badSalt,key));

   // 2. Finance.mergeStates merges Phone A + Phone B cleanly, voids winning tombstones, deduplicates keys & budgets
   JSONObject phoneA=Ledger.initial();
   phoneA.getJSONObject("settings").put("appLock",true).put("theme","dark").put("uiScale",110);
   Ledger.apply(phoneA,"account",new JSONObject().put("name","Maybank").put("type","bank").put("opening","1000.00"));
   String aMbb=phoneA.getJSONArray("accounts").getJSONObject(1).getString("id");
   Ledger.apply(phoneA,"transaction",new JSONObject().put("key","k-shared-a1").put("kind","expense").put("amount","10.00").put("account",aMbb).put("category","Food & drinks").put("merchant","Nasi Lemak").put("date","2026-11-20"));
   Ledger.apply(phoneA,"transaction",new JSONObject().put("key","k-void-target").put("kind","expense").put("amount","25.00").put("account",aMbb).put("category","Transport").put("merchant","Grab").put("date","2026-11-21"));
   String voidTxId=phoneA.getJSONArray("transactions").getJSONObject(2).getString("id");
   Ledger.apply(phoneA,"budget",new JSONObject().put("category","Food & drinks").put("amount","500.00"));

   JSONObject phoneB=new JSONObject(phoneA.toString());
   phoneB.getJSONObject("settings").put("appLock",false).put("theme","light").put("uiScale",90);
   Ledger.apply(phoneB,"account",new JSONObject().put("name","TNG eWallet").put("type","wallet").put("opening","200.00"));
   String bTng=phoneB.getJSONArray("accounts").getJSONObject(2).getString("id");
   Ledger.apply(phoneB,"transaction",new JSONObject().put("key","k-phoneb-1").put("kind","expense").put("amount","15.00").put("account",bTng).put("category","Food & drinks").put("merchant","Zus Coffee").put("date","2026-11-22"));
   Ledger.apply(phoneB,"void",new JSONObject().put("id",voidTxId));
   // Re-add duplicate idempotency key on B -> must NOT create a second row in merged state
   phoneB.getJSONArray("transactions").put(new JSONObject(phoneA.getJSONArray("transactions").getJSONObject(1).toString()).put("id",Ledger.id()));
   JSONObject bBud=phoneB.getJSONArray("budgets").getJSONObject(0);
   Ledger.apply(phoneB,"budget",new JSONObject().put("id",bBud.getString("id")).put("category","Food & drinks").put("amount","600.00"));
   Ledger.apply(phoneB,"goal",new JSONObject().put("name","Trip").put("target","1000.00").put("saved","300.00"));

   JSONObject merged=Finance.mergeStates(phoneA,phoneB);
   Ledger.validate(merged);
   eq(merged.getJSONArray("accounts").length(),3);
   eq(merged.getJSONArray("budgets").length(),1);
   eq(merged.getJSONArray("goals").length(),1);
   yes(Ledger.find(merged.getJSONArray("transactions"),voidTxId).optBoolean("voided"));
   int a1Count=0,b1Count=0;
   JSONArray mtx=merged.getJSONArray("transactions");
   for(int i=0;i<mtx.length();i++){
    JSONObject t=mtx.getJSONObject(i);
    if("k-shared-a1".equals(t.optString("key")))a1Count++;
    if("k-phoneb-1".equals(t.optString("key")))b1Count++;
   }
   eq(a1Count,1);eq(b1Count,1);
   yes(merged.getJSONObject("settings").getBoolean("appLock"));
   yes("dark".equals(merged.getJSONObject("settings").getString("theme")));
   eq(merged.getJSONObject("settings").getInt("uiScale"),110);
   JSONObject mSum=Finance.mergeSummary(phoneA,merged);
   yes(mSum.getBoolean("changed")&&mSum.getInt("addedAccounts")==1);

   // 3. Duplicate split repayment conflict across two devices voids excess safely
   JSONObject spBase=Ledger.initial();
   Ledger.apply(spBase,"transaction",new JSONObject().put("key","k-sh-1").put("kind","shared").put("amount","50.00").put("ownAmount","25.00").put("person","Ali").put("account","cash").put("category","Food & drinks").put("merchant","Dinner").put("date","2026-11-20"));
   String shId=spBase.getJSONArray("transactions").getJSONObject(0).getString("id");
   JSONObject dev1=new JSONObject(spBase.toString()),dev2=new JSONObject(spBase.toString());
   Ledger.apply(dev1,"transaction",new JSONObject().put("key","k-rep-1").put("kind","reimbursement").put("reimbursementFor",shId).put("amount","25.00").put("account","cash").put("category","Repayment").put("merchant","Repay 1").put("date","2026-11-21"));
   Ledger.apply(dev2,"transaction",new JSONObject().put("key","k-rep-2").put("kind","reimbursement").put("reimbursementFor",shId).put("amount","25.00").put("account","cash").put("category","Repayment").put("merchant","Repay 2").put("date","2026-11-22"));
   JSONObject mergedSplit=Finance.mergeStates(dev1,dev2);
   Ledger.validate(mergedSplit);
   eq(Finance.balance(mergedSplit,"receivable:"+shId,"9999-12-31"),0L);

   // 4. Google Account & Drive sync timestamps satisfy freshness in vaultHealthCheck and backupNudge
   JSONObject manyTx=Ledger.initial();
   for(int i=0;i<22;i++)Ledger.apply(manyTx,"transaction",new JSONObject().put("key","tx-"+i).put("kind","expense").put("amount","5.00").put("account","cash").put("category","Food & drinks").put("merchant","Stall").put("date","2026-11-10"));
   long now=System.currentTimeMillis();
   JSONObject cloudMeta=new JSONObject().put("googleBackupUpdatedAt",now-3600_000L).put("driveSyncAt",0L);
   yes(!Finance.backupNudge(manyTx,cloudMeta,now).getBoolean("shouldShow"));
   JSONObject hc=Finance.vaultHealthCheck(manyTx,cloudMeta,now);
   yes(hc.getJSONArray("checks").getJSONObject(1).getBoolean("ok"));
  });

  test("Tracks 1-5: LWW merge, Account edit/archive/card limit, Bulk txns & Receipt OCR hardening",()->{
   // 1. Account creation with card limit + updateAccount rename/archive & last-active guard
   JSONObject s=Ledger.initial();
   Ledger.apply(s,"account",new JSONObject().put("name","Maybank Visa").put("type","card").put("color","blue").put("opening","500.00").put("creditLimit","10000.00").put("statementDay","15").put("dueDay","5"));
   JSONObject card=s.getJSONArray("accounts").getJSONObject(1);
   String cardId=card.getString("id");
   eq(card.getLong("creditLimit"),10000_00L);
   eq(card.getInt("statementDay"),15);
   eq(card.getInt("dueDay"),5);
   yes(card.optLong("updatedAt",0L)>0L);

   Ledger.apply(s,"updateAccount",new JSONObject().put("id",cardId).put("name","Maybank 2 Visa").put("color","purple").put("creditLimit","12000.00").put("statementDay","20").put("dueDay","10"));
   yes("Maybank 2 Visa".equals(Ledger.find(s.getJSONArray("accounts"),cardId).getString("name")));
   eq(Ledger.find(s.getJSONArray("accounts"),cardId).getLong("creditLimit"),12000_00L);
   Ledger.apply(s,"updateAccount",new JSONObject().put("id",cardId).put("name","Maybank 2 Visa").put("archived",true));
   yes(Ledger.find(s.getJSONArray("accounts"),cardId).optBoolean("archived"));
   // Archiving last remaining active account (cash) must fail
   rejects(()->Ledger.apply(s,"updateAccount",new JSONObject().put("id","cash").put("name","Cash").put("archived",true)));
   Ledger.apply(s,"updateAccount",new JSONObject().put("id",cardId).put("name","Maybank 2 Visa").put("archived",false));

   // 2. Bulk transactions: recategorize, tag, void
   Ledger.apply(s,"transaction",new JSONObject().put("key","blk-1").put("kind","expense").put("amount","12.00").put("account",cardId).put("category","Miscellaneous").put("merchant","Kopi Shop").put("date","2026-11-15"));
   Ledger.apply(s,"transaction",new JSONObject().put("key","blk-2").put("kind","expense").put("amount","18.00").put("account",cardId).put("category","Miscellaneous").put("merchant","Tea House").put("date","2026-11-16"));
   String t1=s.getJSONArray("transactions").getJSONObject(1).getString("id");
   String t2=s.getJSONArray("transactions").getJSONObject(2).getString("id");
   JSONArray pair=new JSONArray().put(t1).put(t2);
   Ledger.apply(s,"bulkTransactions",new JSONObject().put("op","recategorize").put("ids",pair).put("category","Food & drinks").put("subcategory","Coffee, Tea & Drinks"));
   JSONObject bt1=Ledger.find(s.getJSONArray("transactions"),t1);
   yes("Food & drinks".equals(bt1.getString("category")));
   yes("Coffee, Tea & Drinks".equals(bt1.getString("subcategory")));
   yes("expense:Food & drinks".equals(bt1.getJSONArray("postings").getJSONObject(1).getString("account")));
   Ledger.apply(s,"bulkTransactions",new JSONObject().put("op","tag").put("ids",pair).put("tag","work"));
   Ledger.apply(s,"bulkTransactions",new JSONObject().put("op","tag").put("ids",pair).put("tag","WORK"));
   eq(Ledger.find(s.getJSONArray("transactions"),t1).getJSONArray("tags").length(),1);

   // 3. LWW mergeStates propagates newer account rename & quickNote category fix
   JSONObject copy=new JSONObject(s.toString());
   Thread.sleep(5);
   Ledger.apply(copy,"updateAccount",new JSONObject().put("id",cardId).put("name","Maybank Premier").put("creditLimit","15000.00"));
   Ledger.apply(copy,"quickNote",new JSONObject().put("id",t1).put("note","Client coffee").put("category","Business").put("subcategory","Meetings"));
   JSONObject mergedLww=Finance.mergeStates(s,copy);
   Ledger.validate(mergedLww);
   yes("Maybank Premier".equals(Ledger.find(mergedLww.getJSONArray("accounts"),cardId).getString("name")));
   yes("Client coffee".equals(Ledger.find(mergedLww.getJSONArray("transactions"),t1).getString("note")));
   yes("Business".equals(Ledger.find(mergedLww.getJSONArray("transactions"),t1).getString("category")));

   Ledger.apply(s,"bulkTransactions",new JSONObject().put("op","void").put("ids",new JSONArray().put(t2)));
   yes(Ledger.find(s.getJSONArray("transactions"),t2).optBoolean("voided"));
   Ledger.validate(s);

   // 4. ReceiptParser OCR digit recovery & 100x decimal outlier guard
   JSONObject ocr1=ReceiptParser.parse("TSUTAYA BOOKS\nDate: 11/05/2Q26\nBOOK ONE RM 40.00\nPEN RM 2I.50\nFinal Total RM 6I.50");
   eq(ocr1.getLong("amount"),61_50L);
   yes("2026-05-11".equals(ocr1.getString("date")));
   JSONObject ocr2=ReceiptParser.parse("KEDAI HARIAN\nMILO 2KG RM 35.00\nRICE 10KG RM 40.00\nGrand Total RM 7500.00");
   eq(ocr2.getLong("amount"),75_00L);
  });

  test("Tracks A-D: ZH/BM notifications, CSV bare TNG reload & bulk restore",()->{
   // 1. ZH notifications: income, transfer, reload, refund & BM fail/bill traps
   JSONObject zhInc=PaymentParser.parse("您已收到来自 Ali 的转账 RM 50.00","com.maybank2u.life");
   yes(zhInc!=null&&"income".equals(zhInc.getString("kind"))&&"Ali".equals(zhInc.getString("merchant")));
   eq(zhInc.getLong("amount"),50_00L);

   JSONObject zhTrf=PaymentParser.parse("转账成功 RM 300.00 至 CIMB","com.maybank2u.life");
   yes(zhTrf!=null&&"transfer".equals(zhTrf.getString("kind")));
   eq(zhTrf.getLong("amount"),300_00L);

   JSONObject zhRel=PaymentParser.parse("已为 TNG eWallet 充值 RM 100.00","com.maybank2u.life");
   yes(zhRel!=null&&"reload".equals(zhRel.getString("kind")));
   eq(zhRel.getLong("amount"),100_00L);

   JSONObject zhRef=PaymentParser.parse("收到 Shopee 退款 RM 45.00","com.shopee.pay.my");
   yes(zhRef!=null&&"refund".equals(zhRef.getString("kind"))&&"Shopee".equals(zhRef.getString("merchant")));
   eq(zhRef.getLong("amount"),45_00L);

   yes(PaymentParser.parse("Transaksi tidak dapat dilengkapkan RM 50.00","com.maybank2u.life")==null);
   yes(PaymentParser.parse("Sila bayar sebelum 15 Dis RM 200.00","com.maybank2u.life")==null);

   // 2. CSV bare TNG DIGITAL SDN BHD bank statement line -> reload (while TNGD* & Hotlink stay expense)
   JSONObject cs=Ledger.initial();
   Ledger.apply(cs,"account",new JSONObject().put("name","Maybank").put("type","bank").put("opening","500.00"));
   String mb=cs.getJSONArray("accounts").getJSONObject(1).getString("id");
   String csv="Date,Merchant,Amount\n2026-11-28,TNG DIGITAL SDN BHD,100.00\n2026-11-28,TNGD*ZUS COFFEE,14.90\n2026-11-28,Hotlink Prepaid Reload,30.00\n";
   JSONArray prev=CsvImport.preview(csv,new JSONObject().put("account",mb).put("date",0).put("merchant",1).put("amount",2).put("dateFormat","iso"),cs);
   eq(prev.length(),3);
   yes("reload".equals(prev.getJSONObject(0).getString("kind")));
   yes("Transfers & top-up".equals(prev.getJSONObject(0).getString("category")));
   yes("expense".equals(prev.getJSONObject(1).getString("kind")));
   yes("expense".equals(prev.getJSONObject(2).getString("kind")));

   // 3. Bulk void + bulk restore round-trip
   Ledger.apply(cs,"transaction",new JSONObject().put("key","br-1").put("kind","expense").put("amount","20.00").put("account",mb).put("category","Food & drinks").put("merchant","Cafe").put("date","2026-11-28"));
   String tid=cs.getJSONArray("transactions").getJSONObject(1).getString("id");
   JSONArray ids=new JSONArray().put(tid);
   Ledger.apply(cs,"bulkTransactions",new JSONObject().put("op","void").put("ids",ids));
   eq(balance(cs,mb),500_00L);
   Ledger.apply(cs,"bulkTransactions",new JSONObject().put("op","restore").put("ids",ids));
   eq(balance(cs,mb),480_00L);
   Ledger.validate(cs);
  });

  test("Tracks E-H: Widget reload & card due, archived health check, LWW plan merge & enriched CSV export",()->{
   // 1. WidgetModel: reload formatted neutrally + card due date surfaced in dueText
   JSONObject ws=Ledger.initial();
   Ledger.apply(ws,"account",new JSONObject().put("name","TNG Wallet").put("type","wallet").put("opening","100.00"));
   String tng=ws.getJSONArray("accounts").getJSONObject(1).getString("id");
   Ledger.apply(ws,"account",new JSONObject().put("name","Maybank Visa").put("type","card").put("opening","250.00").put("dueDay","15"));
   Ledger.apply(ws,"account",new JSONObject().put("name","Old Bank").put("type","bank"));
   String oldId=ws.getJSONArray("accounts").getJSONObject(3).getString("id");
   JSONObject hcBefore=Finance.vaultHealthCheck(ws,new JSONObject(),System.currentTimeMillis());
   eq(hcBefore.getJSONObject("summary").getInt("unverifiedAccounts"),2);
   Ledger.apply(ws,"updateAccount",new JSONObject().put("id",oldId).put("name","Old Bank").put("archived",true));
   LocalDate dNow=LocalDate.of(2026,12,2);
   Ledger.apply(ws,"transaction",new JSONObject().put("key","w-rel-1").put("kind","reload").put("amount","100.00").put("account",tng).put("to",tng).put("category","Transfers & top-up").put("merchant","Wallet Reload").put("date",dNow.toString()));
   JSONObject wm=WidgetModel.build(ws,dNow);
   yes(wm.getString("dueText").startsWith("Card: Maybank Visa (12-15)"));
   yes(wm.getJSONArray("recentTx").getString(0).contains(" · RM 100.00 · "));
   yes(!wm.getJSONArray("recentTx").getString(0).contains("-RM 100.00"));

   // 2. Vault health check ignores archived unverified accounts (2 -> 1 after archiving Old Bank; Cash still unverified)
   JSONObject hc=Finance.vaultHealthCheck(ws,new JSONObject(),System.currentTimeMillis());
   eq(hc.getJSONObject("summary").getInt("unverifiedAccounts"),1);

   // 3. LWW merge for bills, goals and debts via updatedAt
   JSONObject devA=Ledger.initial();
   String cashId=devA.getJSONArray("accounts").getJSONObject(0).getString("id");
   Ledger.apply(devA,"bill",new JSONObject().put("id","bill-lww").put("name","Unifi").put("amount","129.00").put("date","2026-12-20").put("account",cashId).put("frequency","monthly"));
   Ledger.apply(devA,"goal",new JSONObject().put("id","goal-lww").put("name","Laptop").put("target","3000.00").put("saved","500.00"));
   Ledger.apply(devA,"debt",new JSONObject().put("id","debt-lww").put("name","PTPTN").put("type","ptptn").put("balance","5000.00").put("minPayment","150.00").put("apr","1.0").put("rateType","flat").put("account",cashId));
   JSONObject devB=new JSONObject(devA.toString());
   long futureTs=System.currentTimeMillis()+60_000L;
   devB.getJSONArray("bills").getJSONObject(0).put("amount",149_00L).put("updatedAt",futureTs);
   devB.getJSONArray("goals").getJSONObject(0).put("saved",900_00L).put("target",3200_00L).put("updatedAt",futureTs);
   devB.getJSONArray("debts").getJSONObject(0).put("minPayment",200_00L).put("balance",4800_00L).put("updatedAt",futureTs);
   JSONObject merged=Finance.mergeStates(devA,devB);
   Ledger.validate(merged);
   eq(merged.getJSONArray("bills").getJSONObject(0).getLong("amount"),149_00L);
   eq(merged.getJSONArray("goals").getJSONObject(0).getLong("saved"),900_00L);
   eq(merged.getJSONArray("goals").getJSONObject(0).getLong("target"),3200_00L);
   eq(merged.getJSONArray("debts").getJSONObject(0).getLong("minPayment"),200_00L);
   eq(merged.getJSONArray("debts").getJSONObject(0).getLong("balance"),4800_00L);

   // 4. Enriched 17-column CSV export with formula safety, LHDN relief & subset filter
   JSONObject cs2=Ledger.initial();
   String cId=cs2.getJSONArray("accounts").getJSONObject(0).getString("id");
   Ledger.apply(cs2,"transaction",new JSONObject().put("key","csv-1").put("kind","expense").put("amount","88.50").put("account",cId).put("category","Education").put("subcategory","Books & Stationery").put("merchant","=SUM(A1)").put("date","2026-12-01").put("lhdnTin","C1234567890").put("lhdnInvoiceRef","INV-2026-9").put("source","Receipt OCR").put("tags",new JSONArray().put("LHDN").put("Book")));
   Ledger.apply(cs2,"transaction",new JSONObject().put("key","csv-2").put("kind","expense").put("amount","12.00").put("account",cId).put("category","Food & drinks").put("merchant","Kopitiam").put("date","2026-12-02"));
   String csvAll=Extras.exportCsv(cs2,null);
   yes(csvAll.startsWith("Date,Type,Amount,Currency,Account,Destination,Category,Subcategory,Merchant,Note,Tags,LHDN Relief,LHDN TIN,e-Invoice Ref,Source,Original Currency,Original Amount\r\n"));
   yes(csvAll.contains("\"'=SUM(A1)\"")&&csvAll.contains("\"LHDN; Book\"")&&csvAll.contains("\"C1234567890\"")&&csvAll.contains("\"INV-2026-9\"")&&csvAll.contains("\"Receipt OCR\""));
   String firstTxId=cs2.getJSONArray("transactions").getJSONObject(0).getString("id");
   String csvOne=Extras.exportCsv(cs2,Collections.singleton(firstTxId));
   yes(csvOne.contains("=SUM(A1)")&&!csvOne.contains("Kopitiam"));
  });

  test("Tracks I-L: CSV currency/date/long-desc/cross-account reload, Receipt CJK/Ogo/OCR digits & LHDN search",()->{
   // 1. CSV hardening: currency-prefixed signed amounts, 2-digit year, Malay Ogo date, long description & cross-account wallet reload
   JSONObject s=Ledger.initial();
   Ledger.apply(s,"account",new JSONObject().put("name","Maybank").put("type","bank").put("opening","1000.00"));
   String bankId=s.getJSONArray("accounts").getJSONObject(1).getString("id");
   Ledger.apply(s,"account",new JSONObject().put("name","TNG eWallet").put("type","wallet").put("opening","50.00"));
   String tngId=s.getJSONArray("accounts").getJSONObject(2).getString("id");
   String longDesc="IBG TRANSFER REF 992817234823482384823482348234823499123482348234 VERY LONG MERCHANT NAME THAT EXCEEDS 120 CHARACTERS IN BANK STATEMENT EXPORTS CLEANLY WITHOUT FAILING";
   String csv="Date,Merchant,Amount,Subcategory,Tags\n"
     +"03/12/26,'=SUM(B2),-RM 50.00,Coffee & Tea,Work; Receipt\n"
     +"12 Ogo 2026,"+longDesc+",18.50-,,Personal\n"
     +"01/12/26,TNG DIGITAL SDN BHD,-RM 100.00,,\n";
   JSONObject insp=CsvImport.inspect(csv);
   JSONObject map=new JSONObject(insp.getJSONObject("autoMap").toString()).put("account",bankId).put("dateFormat","dmy");
   JSONArray prev=CsvImport.preview(csv,map,s);
   eq(prev.length(),3);
   JSONObject r0=prev.getJSONObject(0),r1=prev.getJSONObject(1),r2=prev.getJSONObject(2);
   yes("2026-12-03".equals(r0.getString("date"))&&"expense".equals(r0.getString("kind"))&&"50.00".equals(r0.getString("amount")));
   yes("=SUM(B2)".equals(r0.getString("merchant"))&&"Coffee & Tea".equals(r0.getString("subcategory"))&&r0.getJSONArray("tags").length()==2);
   yes("2026-08-12".equals(r1.getString("date"))&&"18.50".equals(r1.getString("amount"))&&r1.getString("merchant").length()<=120&&r1.getString("note").contains("VERY LONG"));
   yes("reload".equals(r2.getString("kind"))&&tngId.equals(r2.getString("to")));

   // 2. ReceiptParser: CJK date, Malay Ogo month & OCR S->5 / B->8 decimal recovery
   JSONObject recCjk=ReceiptParser.parse("茶室 Kopitiam\n2026年11月28日\nTotal RM 1S.50");
   yes("2026-11-28".equals(recCjk.getString("date")));
   eq(recCjk.getLong("amount"),15_50L);
   JSONObject recOgo=ReceiptParser.parse("Klinik Keluarga\n12 Ogo 2026\nGrand Total RM 2B.00");
   yes("2026-08-12".equals(recOgo.getString("date")));
   eq(recOgo.getLong("amount"),28_00L);

   // 3. Finance.searchTransactions matches supplier TIN and MyInvois reference
   Ledger.apply(s,"transaction",new JSONObject().put("key","tin-srch-1").put("kind","expense").put("amount","99.00").put("account",bankId).put("category","Education").put("merchant","Bookshop").put("date","2026-12-01").put("lhdnTin","C1234567890").put("lhdnInvoiceRef","MYINV-9988"));
   JSONObject srchTin=Finance.searchTransactions(s,"C1234567890","all",null,LocalDate.of(2026,12,3));
   eq(srchTin.getJSONArray("ids").length(),1);
   JSONObject srchInv=Finance.searchTransactions(s,"MYINV-9988","all",null,LocalDate.of(2026,12,3));
   eq(srchInv.getJSONArray("ids").length(),1);
  });

  test("Tracks M-P: Search alias/reload matching, LHDN proof metadata & cycleRecap pacing",()->{
   // 1. Account alias search & reload kind search
   JSONObject s=Ledger.initial();
   Ledger.apply(s,"account",new JSONObject().put("name","TNG eWallet").put("type","wallet").put("opening","100.00"));
   String tngId=s.getJSONArray("accounts").getJSONObject(1).getString("id");
   Ledger.apply(s,"account",new JSONObject().put("name","MAE Wallet").put("type","bank").put("opening","500.00"));
   String maeId=s.getJSONArray("accounts").getJSONObject(2).getString("id");
   Ledger.apply(s,"transaction",new JSONObject().put("key","m1").put("kind","expense").put("amount","12.00").put("account",tngId).put("category","Food & drinks").put("merchant","Zus Coffee").put("date","2026-12-02"));
   Ledger.apply(s,"transaction",new JSONObject().put("key","m2").put("kind","expense").put("amount","9.50").put("account",maeId).put("category","Food & drinks").put("merchant","Nasi Lemak").put("date","2026-12-02"));
   Ledger.apply(s,"transaction",new JSONObject().put("key","m3").put("kind","reload").put("amount","50.00").put("account",maeId).put("to",tngId).put("category","Transfers & top-up").put("merchant","Topup TNG").put("date","2026-12-02"));

   JSONObject qTng=Finance.searchTransactions(s,"coffee via tng","all",null,LocalDate.of(2026,12,3));
   eq(qTng.getJSONArray("ids").length(),1);
   JSONObject qMae=Finance.searchTransactions(s,"nasi via mae","all",null,LocalDate.of(2026,12,3));
   eq(qMae.getJSONArray("ids").length(),1);
   JSONObject qRel=Finance.searchTransactions(s,"type:reload","all",null,LocalDate.of(2026,12,3));
   eq(qRel.getJSONArray("ids").length(),1);

   // 2. calculateTax proof metadata, newest-first sort & >50 claimable capacity
   byte[] dummyJpg=new byte[]{1,2,3,4};
   String recHash=BackupArchive.hex(MessageDigest.getInstance("SHA-256").digest(dummyJpg));
   s.getJSONArray("receipts").put(new JSONObject().put("id",recHash).put("mime","image/jpeg").put("size",4));
   for(int i=1;i<=55;i++){
    String dt=String.format(Locale.US,"2026-%02d-%02d",1+((i-1)%11),1+((i-1)%27));
    Ledger.apply(s,"transaction",new JSONObject().put("key","lhdn-cap-"+i).put("kind","expense").put("amount","25.00").put("account",maeId).put("category","Education").put("subcategory","Books & Stationery").put("merchant","Bookstore "+i).put("date",dt));
   }
   Ledger.apply(s,"transaction",new JSONObject().put("key","lhdn-top").put("kind","expense").put("amount","80.00").put("account",maeId).put("category","Education").put("subcategory","Books & Stationery").put("merchant","Kinokuniya").put("date","2026-12-03").put("receiptId",recHash).put("lhdnTin","C77889900").put("lhdnInvoiceRef","INV-PROOF-1"));
   JSONObject tax=Finance.calculateTax(s,null,2026);
   JSONArray items=tax.getJSONArray("claimableItems");
   eq(items.length(),56);
   JSONObject topItem=items.getJSONObject(0);
   yes("2026-12-03".equals(topItem.getString("date")));
   yes(recHash.equals(topItem.getString("receiptId")));
   yes("C77889900".equals(topItem.getString("lhdnTin")));
   yes("INV-PROOF-1".equals(topItem.getString("lhdnInvoiceRef")));
   yes(topItem.getBoolean("hasProof"));

   // 3. cycleRecap uses clamped mid-cycle reference date for budget pacing
   Ledger.apply(s,"budget",new JSONObject().put("category","Food & drinks").put("amount","1000.00"));
   JSONObject recap=Finance.cycleRecap(s,LocalDate.of(2026,12,15));
   int pacePct=recap.getJSONArray("budgets").getJSONObject(0).getInt("pacePct");
   yes(pacePct>=45&&pacePct<=52);
  });

  test("Tracks Q-T: reload & passive 3DS parser precision, BM debited vs declined, receipt item fusion & item/dup search",()->{
   // Track Q: EN/BM/Manglish reload -> kind=reload, passive 3DS BM/CJK rescued, BM debited vs declined guarded
   JSONObject pRelEn=PaymentParser.parse("Auto-reload RM 30.00 to Touch 'n Go eWallet credited successfully.","MAE by Maybank2u");
   yes(pRelEn!=null&&"reload".equals(pRelEn.getString("kind"))&&pRelEn.optBoolean("reload"));
   JSONObject pRelBm=PaymentParser.parse("Tambah nilai RM 50.00 ke ShopeePay berjaya.","CIMB OCTO");
   yes(pRelBm!=null&&"reload".equals(pRelBm.getString("kind")));
   JSONObject pInc=PaymentParser.parse("Amanda has credited RM50.00 to your account.","MAE by Maybank2u");
   yes(pInc!=null&&"income".equals(pInc.getString("kind")));
   JSONObject p3dsBm=PaymentParser.parse("Pembayaran kepada POPULAR Book Co. RM 37.04 berjaya (3DS terverifikasi).","Boost");
   yes(p3dsBm!=null&&"expense".equals(p3dsBm.getString("kind")));
   JSONObject p3dsZh=PaymentParser.parse("已支付 GSC Cinemas RM 42.00（通过3DS验证）","Maybank MAE");
   yes(p3dsZh!=null&&"expense".equals(p3dsZh.getString("kind")));
   JSONObject pDebBm=PaymentParser.parse("Bayaran RM 85.00 kepada ZUS Coffee telah ditolak dari akaun MAE.","com.maybank2u.life");
   yes(pDebBm!=null&&"expense".equals(pDebBm.getString("kind")));
   yes(PaymentParser.parse("Transaksi RM 85.00 di ZUS Coffee ditolak oleh bank.","com.maybank2u.life")==null);

   // Track R: Receipt canonicalizer + clean item fusion classifies generic SME receipts accurately
   JSONObject smeRec=ReceiptParser.parse("KEDAI SINAR MAJU SDN BHD\n12/11/2026\n1. Panadol Actifast 12s RM 12.90\n2. Vitamin C 1000mg RM 28.00\nTOTAL RM 40.90\nCash RM 50.00\nChange RM 9.10");
   yes("Health & medical".equals(smeRec.getString("category")));
   eq(smeRec.getLong("amount"),4090L);
   yes(smeRec.getJSONArray("items").length()>=2);

   // Track S & T: Receipt item search & "duplicates" filter
   JSONObject st=Ledger.initial();
   Ledger.apply(st,"transaction",new JSONObject().put("key","rec-it-1").put("kind","expense").put("amount","40.90").put("account","cash").put("category","Health & medical").put("merchant","KEDAI SINAR MAJU").put("date","2026-12-03").put("items",new JSONArray().put(new JSONObject().put("name","Panadol Actifast").put("amount",1290)).put(new JSONObject().put("name","Vitamin C").put("amount",2800))));
   Ledger.apply(st,"transaction",new JSONObject().put("key","dup-1").put("kind","expense").put("amount","12.50").put("account","cash").put("category","Food & drinks").put("merchant","Cafe Satu").put("date","2026-12-03"));
   Ledger.apply(st,"transaction",new JSONObject().put("key","dup-2").put("kind","expense").put("amount","12.50").put("account","cash").put("category","Food & drinks").put("merchant","Cafe Satu").put("date","2026-12-03"));
   JSONObject itemSearch=Finance.searchTransactions(st,"Panadol","all",null,LocalDate.of(2026,12,4));
   eq(itemSearch.getJSONArray("ids").length(),1);
   JSONObject dupSearch=Finance.searchTransactions(st,"","duplicates",null,LocalDate.of(2026,12,4));
   eq(dupSearch.getJSONArray("ids").length(),2);
  });

  System.out.println("RESULT: "+passed+" extended tests passed");
 }
}

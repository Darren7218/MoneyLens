package app.moneylens;

import org.json.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/** Pure domain model. No Android dependency. All writes operate on a private snapshot. */
public final class Ledger {
  public static final long MAX = 100_000_000_000L;
  public static String id(){return UUID.randomUUID().toString();}
  public static long minor(String input) {
    if(input==null || !input.matches("[0-9]{1,9}(\\.[0-9]{1,2})?")) throw new IllegalArgumentException("Enter a positive amount with at most two decimal places.");
    long n=new BigDecimal(input).movePointRight(2).longValueExact();
    if(n<=0 || n>MAX) throw new IllegalArgumentException("Amount is outside the supported range.");
    return n;
  }
  public static JSONObject initial() throws JSONException {
    JSONObject s=new JSONObject();s.put("schema",2);s.put("revision",0);
    for(String name: new String[]{"accounts","transactions","drafts","budgets","bills","goals","debts","sources","seen","rules","favorites","receipts","imports","reconciliations","installments","customCategories","alerts","ruleHistory","correctionLog"})s.put(name,new JSONArray());
    s.getJSONArray("accounts").put(new JSONObject().put("id","cash").put("name","Cash").put("type","cash").put("color","sage"));
    s.put("settings",new JSONObject().put("name","Darren").put("theme","light").put("lang","en").put("cycleDay",1).put("appLock",false).put("lockTimeoutSec",0).put("autoRecord",true).put("captureAllSources",true).put("autoOpenOnBoot",true).put("alwaysOnScheduler",true).put("ecoCapture",true).put("categoryAlerts",true).put("anomalyGuard",true).put("splitAutoMatch",true));
    return s;
  }
  public static JSONObject find(JSONArray a,String id) throws JSONException {
    for(int i=0;i<a.length();i++)if(a.getJSONObject(i).optString("id").equals(id))return a.getJSONObject(i);
    throw new IllegalArgumentException("This record no longer exists.");
  }
  static String str(JSONObject a,String key,int max) {
    String v=a.optString(key,"").trim();if(v.length()>max)throw new IllegalArgumentException(key+" is too long.");return v;
  }
  static void date(String v){try{LocalDate.parse(v);}catch(Exception e){throw new IllegalArgumentException("Enter a valid date (YYYY-MM-DD).");}}
  public static JSONObject apply(JSONObject s,String action,JSONObject a)throws Exception{
    migrate(s);
    if(Extras.apply(s,action,a)){validate(s);s.put("revision",s.optLong("revision")+1);return s;}
    switch(action){
      case "transaction": post(s,a);break;
      case "void": {voidTransaction(s,a);break;}
      case "account": {
        String name=str(a,"name",60),type=a.optString("type","bank");
        if(name.isEmpty()||!Arrays.asList("bank","cash","wallet","card").contains(type))throw new IllegalArgumentException("Choose an account name and type.");
        String color=a.optString("color","sage");if(!Arrays.asList("sage","blue","peach","purple").contains(color))color="sage";
        String aid=id();
        JSONObject acct=new JSONObject().put("id",aid).put("name",name).put("type",type).put("color",color).put("balanceVerified",!a.optString("opening").isEmpty()).put("updatedAt",System.currentTimeMillis());
        applyAccountCardMeta(acct,a);
        s.getJSONArray("accounts").put(acct);
        String opening=a.optString("opening","");if(!opening.isEmpty()&&new BigDecimal(opening).signum()!=0){
          long n=minor(opening);if(type.equals("card"))n=-n;
          JSONObject t=new JSONObject().put("id",id()).put("kind","opening").put("account",aid).put("amount",Math.abs(n)).put("date",LocalDate.now().toString()).put("merchant","Opening balance").put("category","Opening balance").put("created",System.currentTimeMillis());
          t.put("postings",new JSONArray().put(entry(aid,n)).put(entry("equity",-n)));s.getJSONArray("transactions").put(t);
        }break;
      }
      case "budget": Extras.budget(s,a);break;
      case "bill": Extras.bill(s,a);break;
      case "goal": {
        long target=minor(a.getString("target"));String raw=a.optString("saved","0");long saved=raw.equals("0")||raw.isEmpty()?0:minor(raw);
        String targetDate=a.optString("targetDate","").trim();if(!targetDate.isEmpty())date(targetDate);
        JSONObject row=new JSONObject().put("id",a.optString("id",id())).put("name",str(a,"name",80)).put("target",target).put("saved",saved).put("updatedAt",System.currentTimeMillis());
        if(!targetDate.isEmpty())row.put("targetDate",targetDate);
        upsert(s,"goals",row);break;
      }
      case "deletePlan": {
        String table=a.getString("table");if(!Arrays.asList("budgets","bills","goals","debts").contains(table))throw new IllegalArgumentException("Invalid plan.");JSONArray rows=s.getJSONArray(table);for(int i=rows.length()-1;i>=0;i--)if(rows.getJSONObject(i).getString("id").equals(a.getString("id")))rows.remove(i);break;
      }
      case "ignore": {
        JSONObject draft=find(s.getJSONArray("drafts"),a.getString("id"));
        if(draft.optString("state").equals("review")){
          draft.put("state","ignored");
          if(!draft.optBoolean("sample")){
            JSONObject before=new JSONObject().put("kind",draft.optString("kind","")).put("category",draft.optString("category","")).put("subcategory",draft.optString("subcategory","")).put("merchant",draft.optString("merchant","")).put("amount",draft.optLong("amount",0));
            recordCorrection(s,"draftIgnore",draft.optString("source",""),draft.optString("package",""),before,new JSONObject().put("ignored",true));
          }
        }
        break;
      }
      case "settings":{
        JSONObject settings=s.getJSONObject("settings");if(a.has("name"))settings.put("name",str(a,"name",50));
        if(a.has("theme"))settings.put("theme",a.getString("theme").equals("dark")?"dark":"light");
        if(a.has("lang")){String lg=str(a,"lang",8);if(!Arrays.asList("en","ms").contains(lg))throw new IllegalArgumentException("Unsupported language.");settings.put("lang",lg);}
        if(a.has("accent")){String ac=str(a,"accent",24);if(Arrays.asList("emerald","indigo","ocean","terracotta").contains(ac))settings.put("accent",ac);}
        if(a.has("cycleMode")){
          String cm=str(a,"cycleMode",16).toLowerCase(Locale.ROOT);
          if(!Arrays.asList("monthly","custom").contains(cm))throw new IllegalArgumentException("Unsupported cycle mode.");
          settings.put("cycleMode",cm);
          if("monthly".equals(cm))settings.put("cycleDay",1);
        }
        if(a.has("cycleDay")&&!"monthly".equals(a.optString("cycleMode",""))){
          int d=a.getInt("cycleDay");if(d<1||d>31)throw new IllegalArgumentException("Cycle day must be 1–31.");
          settings.put("cycleDay",d);
          if(d>1&&!a.has("cycleMode"))settings.put("cycleMode","custom");
        }
        if(a.has("appLock"))settings.put("appLock",a.getBoolean("appLock"));
        if(a.has("lockTimeoutSec")){int v=a.getInt("lockTimeoutSec");if(!Arrays.asList(0,60,300,900).contains(v))throw new IllegalArgumentException("Choose a supported lock timeout.");settings.put("lockTimeoutSec",v);}
        for(String k:new String[]{"quietEnabled","digest","reminders","budgetAlerts","categoryAlerts","weeklyBudgetNudge","widgetAmounts","captureWhileLocked","autoRecord","captureAllSources","autoOpenOnBoot","alwaysOnScheduler","ecoCapture","anomalyGuard","splitAutoMatch","privacyBlur","backupNudgeDismissed","backupNudgeNotify","correctionLogOptIn"})if(a.has(k))settings.put(k,a.getBoolean(k));
        if(a.has("backupNudgeSnoozeUntil"))settings.put("backupNudgeSnoozeUntil",Math.max(0L,a.getLong("backupNudgeSnoozeUntil")));
        for(String k:new String[]{"quietStart","quietEnd","digestHour"})if(a.has(k)){int v=a.getInt(k);if(v<0||v>23)throw new IllegalArgumentException("Choose an hour from 0 to 23.");settings.put(k,v);}
        if(a.has("uiScale")){int sc=a.getInt("uiScale");if(!Arrays.asList(90,100,110,120).contains(sc))throw new IllegalArgumentException("Choose a supported display scale.");settings.put("uiScale",sc);}
        if(a.has("threshold")){int v=a.getInt("threshold");if(v<1||v>100)throw new IllegalArgumentException("Threshold must be 1–100%.");settings.put("threshold",v);}break;
      }
      case "source": {
        String pkg=a.getString("package");if(!pkg.matches("[A-Za-z0-9_.]+"))throw new IllegalArgumentException("Invalid app.");JSONArray rows=s.getJSONArray("sources");
        String prevAcct="";for(int i=rows.length()-1;i>=0;i--)if(rows.getJSONObject(i).getString("package").equals(pkg)){prevAcct=rows.getJSONObject(i).optString("account","");rows.remove(i);}
        if(a.optBoolean("enabled",true)){
          String acct=a.has("account")?a.optString("account",""):prevAcct;
          if(!acct.isEmpty())find(s.getJSONArray("accounts"),acct);
          JSONObject src=new JSONObject().put("package",pkg).put("name",str(a,"name",80));
          if(!acct.isEmpty())src.put("account",acct);
          rows.put(src);
        }break;
      }
      case "sample": {
        JSONObject d=new JSONObject().put("id",id()).put("merchant","ABC Cafe · sample").put("amount",1890).put("kind","expense").put("category","Food & drinks").put("subcategory","Restaurant & Cafe").put("source","Demonstration").put("date",LocalDate.now().toString()).put("state","review").put("sample",true).put("reason","Synthetic example. Saving creates a sample-labelled transaction.");
        Finance.suggest(s,d);s.getJSONArray("drafts").put(d);
        if(a.optBoolean("autoCapture"))Extras.autoPost(s,d);
        break;
      }
      default:throw new IllegalArgumentException("Unknown operation.");
    }
    validate(s);s.put("revision",s.optLong("revision")+1);return s;
  }
  static void voidTransaction(JSONObject s,JSONObject a)throws Exception{
    JSONObject t=find(s.getJSONArray("transactions"),a.getString("id"));
    if(a.optBoolean("restore")&&t.has("replacedBy"))throw new IllegalArgumentException("An edited transaction cannot be restored over its replacement.");
    boolean restoring=a.optBoolean("restore"),wasVoided=t.optBoolean("voided");
    if(restoring!=wasVoided)return;
    if(t.has("billId")){
      JSONObject bill=null;try{bill=find(s.getJSONArray("bills"),t.getString("billId"));}catch(IllegalArgumentException ignored){}
      if(bill!=null){
        String due=t.getString("billDate"),f=bill.optString("frequency",bill.optBoolean("monthly")?"monthly":"once"),next=f.equals("once")?due:Finance.advance(LocalDate.parse(due),f,bill.optInt("anchorDay",LocalDate.parse(due).getDayOfMonth())).toString();
        if(restoring){
          if(!bill.getString("date").equals(due)||bill.optBoolean("paid"))throw new IllegalArgumentException("The bill plan has moved on. Restore manually as a new record.");
          if(f.equals("once"))bill.put("paid",true);else bill.put("date",next);
        }else if(bill.getString("date").equals(next)){
          bill.put("date",due).put("paid",false);
        }
      }
    }
    if(restoring){if(t.has("billId"))Extras.adjustDebtBalance(s,t.optString("billId",""),t,false);}
    else Extras.adjustDebtBalance(s,"",t,true);
    t.put("voided",!restoring).put("updatedAt",System.currentTimeMillis());
  }
  static void applyAccountCardMeta(JSONObject acct,JSONObject a)throws Exception{
    if(a.has("creditLimit")){
      String raw=a.optString("creditLimit","").trim();
      if(raw.isEmpty()||raw.matches("0+(?:\\.0{1,2})?"))acct.remove("creditLimit");
      else acct.put("creditLimit",minor(raw));
    }
    for(String dk:new String[]{"statementDay","dueDay"}){
      if(a.has(dk)){
        String raw=a.optString(dk,"").trim();
        if(raw.isEmpty()||"0".equals(raw))acct.remove(dk);
        else{
          int day;try{day=Integer.parseInt(raw);}catch(NumberFormatException e){throw new IllegalArgumentException("Choose a day from 1 to 31.");}
          if(day<1||day>31)throw new IllegalArgumentException("Choose a day from 1 to 31.");
          acct.put(dk,day);
        }
      }
    }
  }
  static JSONObject entry(String account,long amount)throws JSONException{return new JSONObject().put("account",account).put("amount",amount).put("currency","MYR");}
  static void upsert(JSONObject s,String table,JSONObject row)throws JSONException{
    JSONArray rows=s.getJSONArray(table);for(int i=0;i<rows.length();i++)if(rows.getJSONObject(i).getString("id").equals(row.getString("id"))){rows.put(i,row);return;}rows.put(row);
  }
  static void post(JSONObject s,JSONObject a)throws Exception{
    String key=a.getString("key");if(key.length()>100)throw new IllegalArgumentException("Invalid save key.");
    JSONArray rows=s.getJSONArray("transactions");for(int i=0;i<rows.length();i++)if(key.equals(rows.getJSONObject(i).optString("key")))return;
    String draftId=a.optString("draftId","");JSONObject draft=null;
    if(!draftId.isEmpty()){
      draft=find(s.getJSONArray("drafts"),draftId);
      if(draft.optString("state").equals("confirmed"))return;
      if(a.has("draftRevision")&&a.getInt("draftRevision")!=draft.optInt("revision",1))throw new IllegalArgumentException("This suggestion changed. Open it again.");
      if(!draft.optString("state").equals("review"))throw new IllegalArgumentException("This suggestion has already been dismissed.");
    }
    String account=a.getString("account"),kind=a.getString("kind"),category=str(a,"category",60),dt=a.getString("date");
    find(s.getJSONArray("accounts"),account);date(dt);long n=minor(a.getString("amount"));JSONArray p=new JSONArray();
    String tid=id();p=postings(s,a,tid,n);
    String resolvedTo="reload".equals(kind)?(a.optString("to","").trim().isEmpty()?account:a.optString("to","").trim()):a.optString("to","");
    JSONObject t=new JSONObject().put("id",tid).put("key",key).put("kind",kind).put("amount",n).put("account",account).put("to",resolvedTo).put("category",category).put("merchant",str(a,"merchant",120)).put("date",dt).put("note",str(a,"note",500)).put("postings",p).put("created",System.currentTimeMillis());
    for(String k:new String[]{"subcategory","splits","ownAmount","person","receiptId","items","subtotalMinor","sstMinor","lhdnTin","lhdnInvoiceRef","canonicalMerchant","originalCurrency","originalAmount","exchangeRate","foreignFee","source","sourcePackage","tags","reimbursementFor","autoReconciledSplit","matchedPerson","importBatch","importRow","installmentId","autoRecorded","historyMatch","needsNote","anomaly","anomalyMedian","anomalyRatio","anomalyDismissed"})if(a.has(k))t.put(k,a.get(k));
    if(!a.optString("originalCurrency","").trim().isEmpty()&&!a.optString("originalAmount","").trim().isEmpty()){try{String currency=a.getString("originalCurrency").trim().toUpperCase(java.util.Locale.ROOT);java.util.Currency.getInstance(currency);if(new java.math.BigDecimal(a.getString("originalAmount").trim()).signum()<=0)throw new IllegalArgumentException("Original amount must be positive.");t.put("originalCurrency",currency);BigDecimal fee=new BigDecimal(a.optString("foreignFee","0").trim().isEmpty()?"0":a.optString("foreignFee","0").trim());if(fee.signum()<0||fee.movePointRight(2).longValueExact()>=n)throw new IllegalArgumentException("Included fees must be less than the MYR total.");t.put("exchangeRate",BigDecimal.valueOf(n,2).subtract(fee).divide(new BigDecimal(a.getString("originalAmount").trim()),8,java.math.RoundingMode.HALF_UP).toPlainString());}catch(IllegalArgumentException ex){throw ex;}catch(Exception ex){throw new IllegalArgumentException("Enter valid foreign currency details.");}}
    if(a.has("tags")&&a.getJSONArray("tags").length()>30)throw new IllegalArgumentException("At most 30 tags.");
    if(a.has("foreignFee")&&new BigDecimal(a.getString("foreignFee")).signum()<0)throw new IllegalArgumentException("Fee cannot be negative.");
    if(a.has("receiptId"))find(s.getJSONArray("receipts"),a.getString("receiptId"));
    String edit=a.optString("editId","");JSONObject editedFrom=null;if(!edit.isEmpty()){JSONObject old=find(rows,edit);if(old.optBoolean("voided"))throw new IllegalArgumentException("This transaction was already removed.");editedFrom=old;old.put("voided",true).put("replacedBy",tid);t.put("replaces",edit);for(String k:new String[]{"billId","billDate","installmentId","source","sourcePackage","autoRecorded","subcategory","items","subtotalMinor","sstMinor","lhdnTin","lhdnInvoiceRef","canonicalMerchant"})if(old.has(k)&&!t.has(k))t.put(k,old.get(k));t.put("needsNote",false);Extras.adjustDebtBalance(s,"",old,true);if(t.has("billId"))Extras.adjustDebtBalance(s,t.optString("billId",""),t,false);}
    String original=a.optString("originalId","");if(!original.isEmpty()){JSONObject orig=find(rows,original);if(!kind.equals("refund")||!orig.getString("kind").equals("expense")||orig.optBoolean("voided"))throw new IllegalArgumentException("Choose a recorded expense for this refund.");t.put("originalId",original);}
    rows.put(t);
    if(editedFrom!=null){
      boolean changed=!editedFrom.optString("kind","").equals(t.optString("kind",""))
        ||!editedFrom.optString("category","").equals(t.optString("category",""))
        ||!editedFrom.optString("subcategory","").equals(t.optString("subcategory",""))
        ||!editedFrom.optString("merchant","").equals(t.optString("merchant",""))
        ||editedFrom.optLong("amount",0L)!=t.optLong("amount",0L);
      if(changed){
        JSONObject bef=new JSONObject().put("kind",editedFrom.optString("kind","")).put("category",editedFrom.optString("category","")).put("subcategory",editedFrom.optString("subcategory","")).put("merchant",editedFrom.optString("merchant","")).put("amount",editedFrom.optLong("amount",0L));
        JSONObject aft=new JSONObject().put("kind",t.optString("kind","")).put("category",t.optString("category","")).put("subcategory",t.optString("subcategory","")).put("merchant",t.optString("merchant","")).put("amount",t.optLong("amount",0L));
        recordCorrection(s,"edit",t.optString("source",""),t.optString("sourcePackage",""),bef,aft);
      }
    }
    if(draft!=null){
      t.put("source",draft.optString("source")).put("sourcePackage",draft.optString("package"));if(draft.has("subcategory")&&!t.has("subcategory"))t.put("subcategory",draft.getString("subcategory"));if(draft.has("alsoSeenFrom")&&!t.has("alsoSeenFrom"))t.put("alsoSeenFrom",draft.getString("alsoSeenFrom"));if(draft.has("originalCurrency")&&draft.has("originalAmount")&&!t.has("originalCurrency"))t.put("originalCurrency",draft.getString("originalCurrency")).put("originalAmount",draft.getString("originalAmount")).put("exchangeRate",draft.optString("exchangeRate","1"));for(String rk:new String[]{"items","subtotalMinor","sstMinor","lhdnTin","lhdnInvoiceRef","canonicalMerchant"})if(draft.has(rk)&&!t.has(rk))t.put(rk,draft.get(rk));draft.put("state","confirmed").put("transactionId",tid);if(draft.has("receiptId"))t.put("receiptId",draft.getString("receiptId"));JSONArray allDrafts=s.optJSONArray("drafts");if(allDrafts!=null){String dId=draft.getString("id");for(int i=0;i<allDrafts.length();i++){JSONObject od=allDrafts.getJSONObject(i);if(dId.equals(od.optString("duplicateOf"))){od.put("duplicateOf",tid).put("transactionId",tid);}}}
      if(!draft.optBoolean("sample")){
        boolean dChanged=!draft.optString("kind","").equals(t.optString("kind",""))
          ||!draft.optString("category","").equals(t.optString("category",""))
          ||!draft.optString("subcategory","").equals(t.optString("subcategory",""))
          ||!draft.optString("merchant","").equals(t.optString("merchant",""))
          ||draft.optLong("amount",0L)!=t.optLong("amount",0L);
        if(dChanged){
          JSONObject bef=new JSONObject().put("kind",draft.optString("kind","")).put("category",draft.optString("category","")).put("subcategory",draft.optString("subcategory","")).put("merchant",draft.optString("merchant","")).put("amount",draft.optLong("amount",0L));
          JSONObject aft=new JSONObject().put("kind",t.optString("kind","")).put("category",t.optString("category","")).put("subcategory",t.optString("subcategory","")).put("merchant",t.optString("merchant","")).put("amount",t.optLong("amount",0L));
          recordCorrection(s,"draftConfirm",draft.optString("source",""),draft.optString("package",""),bef,aft);
        }
      }
    }
    s.getJSONObject("settings").put("lastAccount",account).put("lastCategory",category);
    if(a.optBoolean("applyHistory")&&!t.optString("merchant").isEmpty())Extras.updateMerchantHistory(s,t.getString("merchant"),category,t.optString("subcategory",""),account);
    else if(a.optBoolean("rememberRule")&&!t.optString("merchant").isEmpty())Extras.rule(s,new JSONObject().put("match",t.getString("merchant")).put("category",category).put("subcategory",t.optString("subcategory","")).put("account",account).put("priority",10).put("enabled",true));
    String billId=a.optString("billId","");if(!billId.isEmpty()&&edit.isEmpty()){
      JSONObject bill=find(s.getJSONArray("bills"),billId);if(bill.optBoolean("paid")||bill.optBoolean("cancelled"))throw new IllegalArgumentException("This planned payment is already paid or cancelled.");String due=bill.getString("date");
      if(!due.equals(a.optString("billDate")))throw new IllegalArgumentException("This bill occurrence has changed. Open it again.");
      t.put("billId",billId).put("billDate",due);
      String frequency=bill.optString("frequency",bill.optBoolean("monthly")?"monthly":"once");
      if(!frequency.equals("once")){bill.put("date",Finance.advance(LocalDate.parse(due),frequency,bill.optInt("anchorDay",LocalDate.parse(due).getDayOfMonth())).toString());}else bill.put("paid",true);
      Extras.adjustDebtBalance(s,billId,t,false);
    }
  }
  static void recordCorrection(JSONObject s,String action,String source,String pkg,JSONObject before,JSONObject after)throws JSONException{
    JSONObject sets=s.optJSONObject("settings");
    if(sets==null||!sets.optBoolean("correctionLogOptIn",false))return;
    JSONArray log=s.optJSONArray("correctionLog");
    if(log==null){log=new JSONArray();s.put("correctionLog",log);}
    log.put(new JSONObject().put("id",id()).put("ts",System.currentTimeMillis()).put("action",action).put("source",source==null?"":source).put("sourcePackage",pkg==null?"":pkg).put("before",before).put("after",after));
    while(log.length()>500)log.remove(0);
  }
  public static void migrate(JSONObject s)throws Exception{
    int version=s.getInt("schema");if(version<1||version>2)throw new IllegalArgumentException("Unsupported backup version.");
    for(String k:new String[]{"rules","favorites","receipts","imports","reconciliations","installments","customCategories","alerts","ruleHistory","debts","correctionLog"})if(!s.has(k))s.put(k,new JSONArray());s.put("schema",2);
  }
  static JSONArray postings(JSONObject s,JSONObject a,String tid,long n)throws Exception{
    String kind=a.getString("kind"),account=a.getString("account"),category=a.optString("category","Other");JSONArray p=new JSONArray();
    if(kind.equals("transfer")){String to=a.optString("to","").trim();if(to.isEmpty())throw new IllegalArgumentException("Choose a destination account for this transfer.");find(s.getJSONArray("accounts"),to);if(to.equals(account))throw new IllegalArgumentException("Choose two different accounts.");return p.put(entry(account,-n)).put(entry(to,n));}
    if(kind.equals("reload")){String to=a.optString("to","").trim();if(!to.isEmpty())find(s.getJSONArray("accounts"),to);String dest=to.isEmpty()?account:to;return p.put(entry(account,-n)).put(entry(dest,n));}
    if(kind.equals("income"))return p.put(entry(account,n)).put(entry("income:"+(category.isEmpty()?"Other income":category),-n));
    if(kind.equals("reimbursement")){String original=a.optString("reimbursementFor","").trim();if(original.isEmpty())throw new IllegalArgumentException("Choose an active shared expense.");JSONObject t=find(s.getJSONArray("transactions"),original);if(!t.getString("kind").equals("shared")||t.optBoolean("voided"))throw new IllegalArgumentException("Choose an active shared expense.");long outstanding=Finance.balance(s,"receivable:"+original,"9999-12-31");if(!a.has("editId")&&n>outstanding)throw new IllegalArgumentException("Repayment exceeds the amount owed.");return p.put(entry(account,n)).put(entry("receivable:"+original,-n));}
    if(!Arrays.asList("expense","refund","shared").contains(kind))throw new IllegalArgumentException("Invalid transaction type.");long sign=kind.equals("refund")?-1:1;p.put(entry(account,-n*sign));
    if(kind.equals("shared")){String person=str(a,"person",80);if(person.isEmpty())throw new IllegalArgumentException("Enter who owes you.");String rawOwn=a.optString("ownAmount","0").trim();long own=rawOwn.matches("0(\\.0{1,2})?")?0L:minor(rawOwn);if(own>=n)throw new IllegalArgumentException("Your share must be less than the full payment.");if(own>0)p.put(entry("expense:"+category,own));p.put(entry("receivable:"+tid,n-own));return p;}
    JSONArray splits=a.optJSONArray("splits");if(splits==null||splits.length()==0){if(category.isEmpty())throw new IllegalArgumentException("Choose a category.");long fee=a.has("originalCurrency")?new BigDecimal(a.optString("foreignFee","0")).movePointRight(2).longValueExact():0;if(fee<0||fee>=n)throw new IllegalArgumentException("Fee must be less than the payment.");p.put(entry("expense:"+category,(n-fee)*sign));if(fee>0)p.put(entry("expense:Fees & charges",fee*sign));}else{if(splits.length()>30)throw new IllegalArgumentException("At most 30 splits.");long total=0;for(int i=0;i<splits.length();i++){JSONObject part=splits.getJSONObject(i);String cat=str(part,"category",60);if(cat.isEmpty())throw new IllegalArgumentException("Each split needs a category.");long v=minor(part.getString("amount"));total=Math.addExact(total,v);p.put(entry("expense:"+cat,v*sign));}if(total!=n)throw new IllegalArgumentException("Split amounts must add up to the full payment.");}return p;
  }
  public static void validate(JSONObject s)throws Exception{
    migrate(s);Set<String> ac=new HashSet<>(),ids=new HashSet<>();JSONArray accounts=s.getJSONArray("accounts");
    if(accounts.length()<1||accounts.length()>100)throw new IllegalArgumentException("Invalid account count.");
    for(int i=0;i<accounts.length();i++){JSONObject a=accounts.getJSONObject(i);if(!ac.add(a.getString("id"))||a.getString("name").length()>60)throw new IllegalArgumentException("Invalid account.");}
    JSONArray tx=s.getJSONArray("transactions");if(tx.length()>100000)throw new IllegalArgumentException("Maximum 100,000 transactions.");
    Map<String,Long> receivables=new HashMap<>();
    for(int i=0;i<tx.length();i++){
      JSONObject t=tx.getJSONObject(i);if(!ids.add(t.getString("id")))throw new IllegalArgumentException("Duplicate transaction.");date(t.getString("date"));if(!ac.contains(t.getString("account")))throw new IllegalArgumentException("Missing account.");
      long n=t.getLong("amount");if(n<=0||n>MAX)throw new IllegalArgumentException("Invalid amount.");JSONArray p=t.getJSONArray("postings");if(p.length()<2||p.length()>31)throw new IllegalArgumentException("Invalid posting count.");long sum=0;
      String kind=t.getString("kind"),first=p.getJSONObject(0).getString("account");long firstAmount=p.getJSONObject(0).getLong("amount");if(!first.equals(t.getString("account"))||Math.abs(firstAmount)!=n)throw new IllegalArgumentException("Account mismatch.");
      for(int j=0;j<p.length();j++){JSONObject e=p.getJSONObject(j);long v=e.getLong("amount");String destination=e.getString("account");if(v==0||v>MAX||v< -MAX||!e.getString("currency").equals("MYR"))throw new IllegalArgumentException("Invalid posting.");sum=Math.addExact(sum,v);if(!t.optBoolean("voided")&&destination.startsWith("receivable:"))receivables.put(destination,Math.addExact(receivables.getOrDefault(destination,0L),v));
       if(j>0){switch(kind){
        case "expense":case "refund":if(!destination.startsWith("expense:")||Long.signum(v)!=(kind.equals("expense")?1:-1))throw new IllegalArgumentException("Invalid expense allocation.");break;
        case "shared":if(!(destination.startsWith("expense:")||destination.equals("receivable:"+t.getString("id")))||v<=0)throw new IllegalArgumentException("Invalid shared allocation.");break;
        case "income":if(!destination.startsWith("income:")||v>=0)throw new IllegalArgumentException("Invalid income.");break;
        case "transfer":if(!ac.contains(destination)||!destination.equals(t.getString("to"))||destination.equals(first)||v<=0||p.length()!=2)throw new IllegalArgumentException("Invalid transfer.");break;
        case "reload":if(!ac.contains(destination)||!destination.equals(t.optString("to",first))||v<=0||p.length()!=2)throw new IllegalArgumentException("Invalid reload.");break;
        case "reimbursement":if(!destination.equals("receivable:"+t.getString("reimbursementFor"))||v>=0||p.length()!=2)throw new IllegalArgumentException("Invalid repayment.");break;
        case "opening":case "adjustment":if(!destination.equals("equity")||p.length()!=2)throw new IllegalArgumentException("Invalid adjustment.");break;
        default:throw new IllegalArgumentException("Invalid transaction type.");
       }}
      }if(sum!=0)throw new IllegalArgumentException("Unbalanced transaction.");
      if(Arrays.asList("expense","shared","transfer","reload").contains(kind)&&firstAmount!=-n)throw new IllegalArgumentException("Invalid payment direction.");if(Arrays.asList("income","refund","reimbursement").contains(kind)&&firstAmount!=n)throw new IllegalArgumentException("Invalid receipt direction.");
    }
    for(int i=0;i<tx.length();i++){JSONObject t=tx.getJSONObject(i);if(t.optBoolean("voided"))continue;if(t.getString("kind").equals("reimbursement")){JSONObject original=find(tx,t.getString("reimbursementFor"));if(original.optBoolean("voided")||!original.getString("kind").equals("shared"))throw new IllegalArgumentException("Missing shared expense.");}if(t.has("originalId")){JSONObject original=find(tx,t.getString("originalId"));if(!t.getString("kind").equals("refund")||!original.getString("kind").equals("expense"))throw new IllegalArgumentException("Invalid refund link.");}}
    for(long remaining:receivables.values())if(remaining<0)throw new IllegalArgumentException("A repayment would exceed its shared expense. Remove the repayment first.");
    for(String k:new String[]{"drafts","budgets","bills","goals","debts","sources","seen","rules","favorites","receipts","imports","reconciliations","installments","customCategories","alerts","ruleHistory"})if(s.getJSONArray(k).length()>100000)throw new IllegalArgumentException("Too many records.");
    if(s.getJSONArray("correctionLog").length()>500)throw new IllegalArgumentException("Too many correction log entries.");
    JSONArray debts=s.getJSONArray("debts");for(int i=0;i<debts.length();i++){JSONObject d=debts.getJSONObject(i);long bal=d.getLong("balance"),minP=d.getLong("minPayment");int bps=d.optInt("aprBps",0);if(d.optString("name","").trim().isEmpty()||bal<0||bal>MAX||minP<=0||minP>MAX||bps<0||bps>10000||!Arrays.asList("reducing","flat").contains(d.optString("rateType","reducing")))throw new IllegalArgumentException("Invalid debt entry.");}
    Set<String> cats=new HashSet<>();JSONArray budgets=s.getJSONArray("budgets");for(int i=0;i<budgets.length();i++){JSONObject b=budgets.getJSONObject(i);if(b.getLong("limit")<=0||b.getLong("limit")>MAX||!cats.add(b.getString("category")+"\u0000"+b.optString("subcategory","").trim()))throw new IllegalArgumentException("Invalid or duplicate category budget.");}
    JSONArray bills=s.getJSONArray("bills");for(int i=0;i<bills.length();i++){JSONObject b=bills.getJSONObject(i);date(b.getString("date"));if(!ac.contains(b.getString("account"))||b.getLong("amount")<=0)throw new IllegalArgumentException("Invalid bill.");}
    JSONObject stSet=s.getJSONObject("settings");int day=stSet.optInt("cycleDay",1);if(day<1||day>31)throw new IllegalArgumentException("Invalid cycle day.");
    if(stSet.has("cycleMode")&&!Arrays.asList("monthly","custom").contains(stSet.optString("cycleMode","")))throw new IllegalArgumentException("Invalid cycle mode.");
    if(stSet.has("uiScale")&&!Arrays.asList(90,100,110,120).contains(stSet.optInt("uiScale",100)))throw new IllegalArgumentException("Invalid display scale.");
  }
}

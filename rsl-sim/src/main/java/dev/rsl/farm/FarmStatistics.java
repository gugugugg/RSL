package dev.rsl.farm;

import com.google.gson.*;
import dev.rsl.core.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Evaluate a frozen sample roster. Missing trials retain their scheduled position. */
public final class FarmStatistics {
    private FarmStatistics() {}
    private static final List<String> KEYS=List.of("siteRevision","profileId","dimension","direction","input",
            "inputId","levelSeed","worldSeed","trialSeed","randomSeries","ordinal","windowGt","window","arm");
    private static final List<String> PRIORITY=List.of("PASS","INCONCLUSIVE","FAIL","ERROR");
    private static final List<String> PAIR_KEYS=List.of("profileId","runtimeProfileId","installationId","siteRevision","dimension",
            "mounts","direction","inputId","worldSeed","randomSeries","ordinal","windowGt","fromGt",
            "warmupGt","arm","players","afk","rules","declaredRules","collectionBoundary");
    public record Archive(Blueprint candidate,Scenario scenario,JsonObject observed,JsonObject report) {}
    /** Comparable across independent compilations, including the opaque entity and container data. */
    public static String layoutId(Blueprint candidate) {
        var cells=candidate.cells().stream().map(c->new CandidateReuse.Grid(c.part(),c.pos(),c.block(),c.state(),c.owner())).toList();
        return Scenario.identity("layout",obj("parts",candidate.parts(),"cells",cells,"ports",candidate.ports(),
                "blockEntities",CandidateReuse.records(candidate.blockEntities()),"entities",CandidateReuse.records(candidate.entities())));
    }
    private static boolean same(JsonElement a,JsonElement b) {
        if(a!=null && b!=null && a.isJsonPrimitive() && b.isJsonPrimitive()
                && a.getAsJsonPrimitive().isNumber() && b.getAsJsonPrimitive().isNumber())
            return a.getAsBigDecimal().compareTo(b.getAsBigDecimal())==0;
        return Objects.equals(a,b);
    }
    private static final class Invalid extends RuntimeException {
        @java.io.Serial private static final long serialVersionUID=1L;
        Invalid(String why) { super(why); }
    }
    private record Interval(double minimum,double maximum) {
        Interval {
            if(!Double.isFinite(minimum) || !Double.isFinite(maximum) || maximum<minimum)
                throw new Invalid("数量区间矛盾");
        }
        Interval scaled(double k) { return new Interval(minimum*k,maximum*k); }
        Interval difference(Interval b) { return new Interval(minimum-b.maximum,maximum-b.minimum); }
        String compare(String op, double v) {
            return switch(op) {
                case ">" -> minimum>v?"PASS":maximum<=v?"FAIL":"INCONCLUSIVE";
                case ">=" -> minimum>=v?"PASS":maximum<v?"FAIL":"INCONCLUSIVE";
                case "<" -> maximum<v?"PASS":minimum>=v?"FAIL":"INCONCLUSIVE";
                case "<=" -> maximum<=v?"PASS":minimum>v?"FAIL":"INCONCLUSIVE";
                case "==" -> maximum<v || minimum>v?"FAIL":minimum==maximum?"PASS":"INCONCLUSIVE";
                case "!=" -> maximum<v || minimum>v?"PASS":minimum==maximum?"FAIL":"INCONCLUSIVE";
                default -> throw new Invalid("未知比较方向 "+op);
            };
        }
    }
    private record Pair(String id,String left,String right) {}
    private record Round(String id,JsonObject raw,Interval measurement,String reason) {}
    private static String text(JsonObject o,String key,String d) {
        return o!=null && o.has(key) && !o.get(key).isJsonNull()?o.get(key).getAsString():d;
    }
    private static String id(JsonObject o,String key) {
        String id=text(o,key,"");
        if(id.isBlank())throw new Invalid("样本计划缺少 "+key);
        return id;
    }
    private static JsonArray rows(JsonObject o,String key) { return o.has(key)?o.getAsJsonArray(key):new JsonArray(); }
    private static int ticks(JsonObject o) {
        return o.has("windowGt")?o.get("windowGt").getAsInt():o.has("window")?o.get("window").getAsInt():-1;
    }
    private static Interval interval(JsonElement value) {
        if(value.isJsonPrimitive())return new Interval(value.getAsDouble(),value.getAsDouble());
        if(value.isJsonArray()) {
            var a=value.getAsJsonArray();
            if(a.size()!=2)throw new Invalid("区间需要上下界");
            return new Interval(a.get(0).getAsDouble(),a.get(1).getAsDouble());
        }
        var o=value.getAsJsonObject();
        return new Interval(o.get("minimum").getAsDouble(),o.get("maximum").getAsDouble());
    }

    public static JsonObject evaluate(JsonObject request) {
        return evaluate(request,Map.of(),Map.of());
    }
    public static void validateFormal(JsonObject plan) {
        new Plan(plan,true);
    }
    public static JsonObject evaluate(JsonObject request,Map<String,Archive> archives,Map<String,String> rejected) {
        try { return new Plan(request.getAsJsonObject("plan"),!archives.isEmpty()).run(rows(request,"samples"),archives,rejected); }
        catch(RuntimeException ex) {
            return obj("status","ERROR","reason","INVALID_SAMPLING_PLAN","message",
                    ex.getMessage()==null?ex.getClass().getSimpleName():ex.getMessage());
        }
    }

    private static final class Plan {
        final JsonObject plan;
        final String planId,metric,statistic;
        final FarmMetric measure;
        final List<Pair> pairs=new ArrayList<>();
        final Map<String,JsonObject> roster=new LinkedHashMap<>();
        final Set<String> varying=new LinkedHashSet<>();
        final int minimum,required;
        final double percentile;
        final boolean rate,formal,modern;
        int severity;

        Plan(JsonObject plan,boolean verifiedV3) {
            if(plan==null)throw new Invalid("缺少预定样本计划");
            this.plan=plan;
            formal=plan.has("formal") && plan.get("formal").getAsBoolean();
            modern=formal || verifiedV3 || Semantics.isV3(Semantics.revision(plan)) || Semantics.isV3();
            this.planId=Scenario.identity("sampling",plan);
            measure=modern?FarmMetric.select(plan):null;
            metric=text(plan,"metric","count");
            rate=Set.of("perGameHour","rate").contains(metric);
            statistic=text(plan,"statistic","mean");
            percentile=plan.has("percentile")?plan.get("percentile").getAsDouble():0.5;
            if(!(0<=percentile && percentile<=1))throw new Invalid("分位数须在 0 到 1 之间");
            for(var v:rows(plan,"compareBy"))varying.add(v.getAsString());
            if(varying.contains("windowGt") || varying.contains("window"))
                throw new Invalid("配对样本必须等长");
            for(var f:rows(plan,"frozen")) {
                var sample=f.getAsJsonObject();
                String key=id(sample,"id");
                if(roster.putIfAbsent(key,sample)!=null)throw new Invalid("预定样本键重复 "+key);
            }
            boolean declared=!roster.isEmpty();
            if(formal) {
                if(!declared || !plan.has("metric"))throw new Invalid("正式统计必须在试验前冻结指标和独立样本");
                if(FarmObservation.entry(plan)==null && measure==FarmMetric.ENTRIES)
                    throw new Invalid("FARM_ENTRY_REGION 进入量需要预先指定 entryRegion");
                if(plan.has("targets") && (!plan.get("targets").isJsonArray() || rows(plan,"targets").isEmpty()))
                    throw new Invalid("FARM_TARGETS 收集目标不能为空");
                if(plan.has("semanticRevision") && !Semantics.isV3(Semantics.revision(plan)))
                    throw new Invalid("正式统计计划和原生试次须使用相同的 draft.3 或 draft.4 修订");
                if(plan.has("deadlineGt") && plan.get("deadlineGt").getAsBigDecimal().intValueExact()<0)
                    throw new Invalid("掉落送达期限不能为负数");
                if(plan.has("threshold")) {
                    var cutoff=plan.getAsJsonObject("threshold");
                    new Interval(0,0).compare(id(cutoff,"op"),cutoff.get("value").getAsDouble());
                }
                if(!Set.of("mean","minimum","maximum","median","p90","percentile").contains(statistic))
                    throw new Invalid("未知统计量 "+statistic);
                for(String key:varying)if(!PAIR_KEYS.contains(key) && !Set.of("levelSeed","trialSeed","candidateId","designId").contains(key))
                    throw new Invalid("未知配对变量 "+key);
            }
            var pairIds=new HashSet<String>();
            var pairedSamples=new HashSet<String>();
            for(var row:rows(plan,"pairs")) {
                var o=row.getAsJsonObject();
                var pair=new Pair(id(o,"id"),id(o,"left"),id(o,"right"));
                if(!pairIds.add(pair.id))throw new Invalid("配对键重复 "+pair.id);
                for(String sample:List.of(pair.left,pair.right)) {
                    if(!pairedSamples.add(sample))throw new Invalid("样本配对有歧义 "+sample);
                    if(declared && !roster.containsKey(sample))throw new Invalid("样本未预定 "+sample);
                    roster.putIfAbsent(sample,obj("id",sample));
                }
                var a=roster.get(pair.left);
                var b=roster.get(pair.right);
                if(modern)for(String key:varying)if(!present(a,key) || !present(b,key))
                    throw new Invalid("预定配对 "+pair.id+" 未指定变量对应关系 "+key);
                String conflict=modern?fixedConflict(a,b,false):mismatch(a,b);
                if(conflict!=null)throw new Invalid("预定配对 "+pair.id+" 条件不同 "+conflict);
                pairs.add(pair);
            }
            if(roster.isEmpty())throw new Invalid("没有预定样本或配对");
            if(!pairs.isEmpty() && !roster.keySet().equals(pairedSamples))throw new Invalid("存在未配对的预定样本");
            required=pairs.isEmpty()?roster.size():pairs.size();
            minimum=plan.has("minimum")?plan.get("minimum").getAsBigDecimal().intValueExact():required;
            if(minimum<1 || minimum>required)throw new Invalid("有效样本数超出预定范围");
        }
        static boolean present(JsonObject sample,String key) {
            return sample.has(key) && !sample.get(key).isJsonNull() && (!sample.get(key).isJsonPrimitive() ||
                    !sample.get(key).getAsString().isBlank());
        }
        String fixedConflict(JsonObject a,JsonObject b,boolean observed) {
            for(String key:PAIR_KEYS) {
                if(observed && (!present(a,key) || !present(b,key)))return "MISSING_PAIR_KEY_"+key;
                if(varying.contains(key) || key.equals("randomSeries") && varying.contains("trialSeed")
                        || key.equals("worldSeed") && varying.contains("levelSeed")
                        || key.equals("installationId") && (varying.contains("candidateId") || varying.contains("designId")))continue;
                if(!same(a.get(key),b.get(key)))return "PAIR_MISMATCH_"+key;
            }
            return null;
        }
        String mismatch(JsonObject a,JsonObject b) {
            if(!varying.contains("siteRevision") && !varying.contains("mounts") &&
                    !Objects.equals(a.get("mounts"),b.get("mounts")))return "mounts";
            for(String k:KEYS)if(!varying.contains(k) && !Objects.equals(a.get(k),b.get(k)))return k;
            return null;
        }
        String participation(JsonObject raw) {
            if(modern) {
                var condition=raw.getAsJsonObject("condition");
                boolean required="natural".equals(text(raw,"arm","")) && (formal || plan.has("threshold")) ||
                        List.of("requireAfk","requireParticipation","requireEligible").stream()
                                .anyMatch(k->plan.has(k) && plan.get(k).getAsBoolean());
                if(!required)return null;
                String state=text(condition,"status","UNKNOWN");
                if("PASS".equals(state))return null;
                if("ERROR".equals(state) || "FAIL".equals(state))severity=Math.max(severity,PRIORITY.indexOf(state));
                return text(condition,"reason","MISSING_PARTICIPATION_EVIDENCE");
            }
            boolean afk=plan.has("requireAfk") && plan.get("requireAfk").getAsBoolean();
            boolean full=plan.has("requireParticipation") && plan.get("requireParticipation").getAsBoolean();
            boolean dependent=plan.has("threshold") && "natural".equals(text(raw,"arm",""));
            if(!afk && !full && !dependent)return null;
            int window=ticks(raw);
            if(window<=0 || !raw.has("participationEvidenceGt") || raw.get("participationEvidenceGt").getAsInt()!=window
                    || afk && !raw.has("afkGt") || full && !raw.has("participatedGt")) {
                raw.add("condition",obj("status","UNKNOWN","reason","MISSING_PARTICIPATION_EVIDENCE"));
                return "MISSING_PARTICIPATION_EVIDENCE";
            }
            boolean left=afk && raw.get("afkGt").getAsInt()!=window;
            boolean absent=full && raw.get("participatedGt").getAsInt()!=window;
            if(!left && !absent)return null;
            String owner=text(plan,"responsibility","unspecified");
            String status=switch(owner) {
                case "machine","site" -> "FAIL";
                case "script" -> "ERROR";
                case "unspecified" -> "INCONCLUSIVE";
                default -> throw new Invalid("未知的挂机责任主体 "+owner);
            };
            String why=left?"AFK_INTERRUPTED":"PARTICIPATION_INTERRUPTED";
            var failed=new JsonArray();
            for(var e:rows(raw,"participationPeriods")) {
                var period=e.getAsJsonObject();
                if(left && period.has("atStation") && !period.get("atStation").getAsBoolean() ||
                        absent && !"PARTICIPATED".equals(text(period,"status","")))failed.add(period);
            }
            raw.add("condition",obj("status",status,"responsibility",owner,"reason",why,
                    "machineViolation",owner.equals("machine"),"periods",failed));
            severity=Math.max(severity,PRIORITY.indexOf(status));
            return why;
        }
        Round qualify(String id,JsonObject raw,String reason) {
            var frozen=roster.get(id);
            if(raw!=null) {
                String status=text(raw,"status","");
                if("FAIL".equals(status) || "ERROR".equals(status))
                    severity=Math.max(severity,PRIORITY.indexOf(status));
            }
            if(raw!=null && raw.has("missing")) {
                if(modern && raw.has("condition"))participation(raw);
                return new Round(id,raw,null,text(raw,"missing","INCOMPLETE_EVIDENCE"));
            }
            if(reason==null) {
                for(var field:frozen.entrySet())if(!same(field.getValue(),raw.get(field.getKey()))) {
                    reason="FROZEN_MISMATCH_"+field.getKey();
                    break;
                }
                if(raw.has("planId") && !planId.equals(text(raw,"planId","")))reason="PLAN_MISMATCH";
                if(raw.has("evidence") && !"COMPLETE".equals(text(raw,"evidence","")))reason="INCOMPLETE_EVIDENCE";
                if(raw.has("replayOf") || raw.has("parentRunId"))reason="REPLAY_OR_BRANCH";
                if(raw.has("status")) {
                    var s=text(raw,"status","");
                    if(s.equals("ERROR") || s.equals("FAIL")) {
                        severity=Math.max(severity,PRIORITY.indexOf(s));
                        reason=s;
                    }
                }
                if(raw.has("eligible") && !raw.get("eligible").getAsBoolean())reason="PRECONDITION_NOT_MET";
                if(raw.has("completedGt") && ticks(raw)!=raw.get("completedGt").getAsInt())reason="INCOMPLETE_WINDOW";
                if(plan.has("windowGt") && ticks(plan)!=ticks(raw))reason="WINDOW_MISMATCH";
                if(modern && plan.has("fromGt") && !same(plan.get("fromGt"),raw.get("fromGt")))reason="WINDOW_MISMATCH";
                if(rate && ticks(raw)<=0)reason="MISSING_ADVANCES";
                if(reason==null)reason=participation(raw);
            }
            if(reason!=null)return new Round(id,raw,null,reason);
            JsonElement v=formal?measure.value(raw):raw.get("value");
            if(!formal && v==null)v=raw.get(rate?"count":metric);
            if(!formal && v==null && rate)v=raw.get("firstDelivery");
            if(v==null || v.isJsonNull())return new Round(id,raw,null,"MISSING_MEASUREMENT");
            var measurement=interval(v);
            if(rate)measurement=measurement.scaled(72000.0/ticks(raw));
            return new Round(id,raw,measurement,null);
        }
        Interval delta(Round a,Round b) {
            // An explicitly shared assignment is joined by witness ID, never by independently sorted bounds.
            String joint=text(a.raw,"joint",null);
            if(joint==null || !joint.equals(text(b.raw,"joint",null)))return a.measurement.difference(b.measurement);
            var av=a.raw.getAsJsonObject("possibilities");
            var bv=b.raw.getAsJsonObject("possibilities");
            if(av==null || bv==null)return a.measurement.difference(b.measurement);
            if(av.isEmpty() || !av.keySet().equals(bv.keySet()))throw new Invalid("相容轨迹集合不一致 "+joint);
            double lo=Double.POSITIVE_INFINITY,hi=Double.NEGATIVE_INFINITY;
            for(String key:av.keySet()) {
                double x=av.get(key).getAsDouble(),y=bv.get(key).getAsDouble();
                if(rate){x*=72000.0/ticks(a.raw);y*=72000.0/ticks(b.raw);}
                if(x<a.measurement.minimum || x>a.measurement.maximum || y<b.measurement.minimum || y>b.measurement.maximum)
                    throw new Invalid("轨迹值超出样本区间 "+joint);
                lo=Math.min(lo,x-y);hi=Math.max(hi,x-y);
            }
            return new Interval(lo,hi);
        }
        JsonObject run(JsonArray samples,Map<String,Archive> archives,Map<String,String> rejected) {
            String revision=Semantics.revision(plan);
            var byId=new HashMap<String,JsonObject>();
            var duplicates=new HashSet<String>();
            var runs=new HashMap<String,String>();
            var exclusions=new JsonArray();
            var trials=new LinkedHashMap<String,Round>();
            var verifiedRows=Collections.newSetFromMap(new IdentityHashMap<JsonObject,Boolean>());
            boolean manual=false,legacy=false;
            var ordered=new ArrayList<>(samples.asList());
            if(!archives.isEmpty())ordered.sort(Comparator.comparing(e->!archives.containsKey(text(e.getAsJsonObject(),"report",""))));
            for(var e:ordered) {
                var point=e.getAsJsonObject();
                String ref=text(point,"report","");
                JsonObject row;
                if(rejected.containsKey(ref))row=obj("id",point.get("id"),"report",ref,"missing",rejected.get(ref));
                else if(archives.containsKey(ref)) {
                    var archive=archives.get(ref);
                    if(roster.containsKey(text(point,"id",""))) {
                        String recorded=Semantics.revision(archive.scenario().dependencies());
                        if(revision==null)revision=recorded;
                        else if(!revision.equals(recorded))throw new Invalid("MIXED_SEMANTIC_REVISION 统计计划和试次的语义修订不一致");
                    }
                    row=FarmSample.resolve(point,plan,archive);
                }
                else if(formal)row=obj("id",point.get("id"),"missing",ref.isEmpty()?"SELF_REPORTED_SAMPLE":"UNVERIFIED_REPORT");
                else {
                    row=FarmSample.resolve(point,plan).deepCopy();
                    if(ref.isEmpty())manual=true;else legacy=true;
                }
                String id=id(row,"id");
                if(!roster.containsKey(id)) {
                    exclusions.add(obj("sample",row,"reason","NOT_SCHEDULED"));
                    continue;
                }
                if(archives.containsKey(ref) && !row.has("missing"))verifiedRows.add(row);
                if(byId.putIfAbsent(id,row)!=null) {
                    if(verifiedRows.contains(byId.get(id)) && !verifiedRows.contains(row)) {
                        exclusions.add(obj("sample",row,"reason",text(row,"missing","UNVERIFIED_SAMPLE")));
                        continue;
                    }
                    if(byId.get(id).equals(row) || modern && row.has("runId") && row.has("trial") &&
                            row.get("runId").equals(byId.get(id).get("runId")) &&
                            row.get("trial").equals(byId.get(id).get("trial")))
                        exclusions.add(obj("sample",row,"reason","DUPLICATE_RECORD"));
                    else duplicates.add(id);
                }
                String run=text(row,"runId",null);
                if(run!=null && !(modern && row.has("missing"))) {
                    String prior=runs.putIfAbsent(run+"#"+text(row,"trial",""),id);
                    if(prior!=null && !prior.equals(id)) {
                        if(!modern)duplicates.add(prior);
                        duplicates.add(id);
                    }
                }
            }
            for(String id:roster.keySet()) {
                var raw=byId.get(id);
                String error=raw==null?"MISSING_SAMPLE":duplicates.contains(id)?"AMBIGUOUS_SAMPLE":
                        text(raw,"runId","").isBlank()?"MISSING_RUN":null;
                trials.put(id,qualify(id,raw,error));
            }
            var values=new ArrayList<Interval>();
            var pairRows=new JsonArray();
            var left=new ArrayList<Interval>();
            var right=new ArrayList<Interval>();
            var worlds=new LinkedHashMap<String,List<Interval>>();
            if(pairs.isEmpty()) {
                for(var sample:trials.values())if(sample.measurement!=null) {
                    values.add(sample.measurement);
                    worlds.computeIfAbsent(seed(sample),k->new ArrayList<>()).add(sample.measurement);
                }
            } else for(var pair:pairs) {
                var a=trials.get(pair.left);
                var b=trials.get(pair.right);
                var info=obj("id",pair.id,"left",pair.left,"right",pair.right);
                String mismatch=a.reason!=null?a.reason:b.reason!=null?b.reason:
                        modern?fixedConflict(a.raw,b.raw,true):mismatch(a.raw,b.raw);
                if(mismatch!=null)info.addProperty("missing",mismatch);
                else {
                    var d=delta(a,b);
                    values.add(d);left.add(a.measurement);right.add(b.measurement);
                    String world=seed(a).equals(seed(b))?seed(a):seed(a)+" vs "+seed(b);
                    worlds.computeIfAbsent(world,k->new ArrayList<>()).add(d);
                    info.add("difference",dev.rsl.core.Json.GSON.toJsonTree(d));
                }
                pairRows.add(info);
            }
            boolean grouped=worlds.size()>1;
            var distribution=grouped?obj("n",values.size(),"groupedBy","worldSeed"):distribution(values);
            if(grouped && plan.has("threshold"))severity=Math.max(severity,1);
            if(values.size()<minimum || values.size()<required && (!plan.has("requireAll") || plan.get("requireAll").getAsBoolean()))
                severity=Math.max(severity,1);
            if(plan.has("threshold") && severity==0) {
                var t=plan.getAsJsonObject("threshold");
                var bounds=distribution.get(statistic);
                if(bounds==null)throw new Invalid("未知统计量 "+statistic);
                severity=PRIORITY.indexOf(interval(bounds).compare(id(t,"op"),t.get("value").getAsDouble()));
            }
            String unit=rate?"items per 72000gt":metric;
            if(modern)unit=measure.unit+(rate?" per 72000gt":"");
            var result=obj("status",PRIORITY.get(severity),"planId",planId,"plan",plan,
                    "metric",metric,"unit",unit,"valid",values.size(),"scheduled",required,
                    "minimum",minimum,"samples",trials.values(),"excluded",exclusions,
                    "pairs",pairRows,"distribution",distribution);
            long nativeSamples=trials.values().stream().filter(t->verifiedRows.contains(t.raw) && t.measurement!=null).count();
            result.addProperty("formalRequested",formal);
            result.addProperty("formal",formal && !values.isEmpty());
            result.addProperty("nativeSamples",nativeSamples);
            result.addProperty("source",formal?nativeSamples>0?"VERIFIED_NATIVE":"UNVERIFIED":
                    manual?"CALCULATION":legacy?"LEGACY_REPORT":archives.isEmpty()?"NO_VERIFIED_SAMPLE":"NATIVE_MEASUREMENT");
            if(!formal)result.add("limitations",Json.GSON.toJsonTree(List.of("UNREGISTERED_PLAN","NOT_ACCEPTANCE_EVIDENCE")));
            else if(values.isEmpty())result.add("limitations",Json.GSON.toJsonTree(List.of(
                    nativeSamples==0?"NO_ELIGIBLE_NATIVE_SAMPLE":"NO_ELIGIBLE_PAIR")));
            if(modern && !formal && plan.has("threshold") && severity!=3) {
                result.add("calculationStatus",result.get("status"));
                result.addProperty("status","INCONCLUSIVE");
            }
            if(grouped) {
                var groups=new JsonObject();
                worlds.forEach((seed,group)->groups.add(seed,distribution(group)));
                result.add("worlds",groups);
                result.addProperty("reason","DISTINCT_WORLD_SEEDS");
            }
            if(!plan.has("threshold")) {
                result.addProperty("measurementOnly",true);
                result.addProperty("kind","MEASURE");
                if(severity==0)result.remove("status");
            }
            if(!pairs.isEmpty()) {
                result.addProperty("direction","left - right");
                if(!grouped) {
                    result.add("left",distribution(left));
                    result.add("right",distribution(right));
                }
            }
            return result;
        }
        static String seed(Round r) {
            return text(r.raw,"worldSeed",text(r.raw,"levelSeed","unknown"));
        }
        JsonObject distribution(List<Interval> values) {
            if(values.isEmpty())return obj("n",0);
            double[] low=values.stream().mapToDouble(Interval::minimum).sorted().toArray();
            double[] high=values.stream().mapToDouble(Interval::maximum).sorted().toArray();
            int last=values.size()-1;
            return obj("n",values.size(),"zeroSamples",values.stream().filter(v->v.minimum==0 && v.maximum==0).count(),
                    "mean",new Interval(Arrays.stream(low).average().orElseThrow(),Arrays.stream(high).average().orElseThrow()),
                    "minimum",new Interval(low[0],high[0]),"maximum",new Interval(low[last],high[last]),
                    "median",rank(low,high,0.5),"p90",rank(low,high,0.9),
                    "percentile",rank(low,high,percentile),"p",percentile,"method","nearest-rank");
        }
        static Interval rank(double[] low,double[] high,double p) {
            int i=Math.max(1,(int)Math.ceil(p*low.length))-1;
            return new Interval(low[i],high[i]);
        }
    }
}

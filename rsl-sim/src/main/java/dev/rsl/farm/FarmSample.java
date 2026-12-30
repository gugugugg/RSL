package dev.rsl.farm;

import com.google.gson.*;
import dev.rsl.core.Json;
import dev.rsl.core.LogisticsWait;
import dev.rsl.core.Scenario;
import dev.rsl.core.Semantics;
import dev.rsl.history.TrialArchive;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Bind a preassigned sample slot to observations in one archived native run. */
final class FarmSample {
    private FarmSample() {}
    static JsonArray rows(JsonObject o,String k) {
        return o!=null && o.has(k) && o.get(k).isJsonArray()?o.getAsJsonArray(k):new JsonArray();
    }
    static String str(JsonObject o,String k,String fallback) {
        return o!=null && o.has(k) && !o.get(k).isJsonNull()?o.get(k).getAsString():fallback;
    }
    static void copy(JsonObject into,JsonObject from,String... keys) {
        if(from!=null)for(String k:keys)if(from.has(k))into.add(k,from.get(k));
    }
    static boolean matchingSpawn(JsonObject source,JsonObject filter) {
        for(String key:List.of("entity","region","by")) {
            if(!filter.has(key))continue;
            if(key.equals("by") && str(source,key,"point").equals(str(filter,key,"point")))continue;
            if(!filter.get(key).equals(source.get(key)))return false;
        }
        return true;
    }
    private static boolean coversBirths(JsonObject history,JsonObject filter,int from) {
        if(!history.has("facts") || !history.has("subscriptions"))return false;
        boolean covered=false,modern=Semantics.isV3(Semantics.revision(history));
        for(var entry:history.getAsJsonObject("subscriptions").entrySet()) {
            var observation=entry.getValue().getAsJsonObject();
            var expr=observation.getAsJsonObject("expression");
            if(!"naturalSpawns".equals(str(expr,"name","")))continue;
            if(!matchingSpawn(expr,filter))continue;
            if(modern && filter.has("subscription") && !entry.getKey().equals(filter.get("subscription").getAsString()))continue;
            if(observation.has("fromGt") && observation.get("fromGt").getAsInt()<=from) {
                if(!modern)return true;
                covered=true;
            } else if(modern)return false;
        }
        return covered;
    }
    record Selection(JsonObject query,JsonObject window,JsonObject cohort,String missing) {}

    private static JsonObject rate(JsonObject expr) {
        if(expr==null || "rate".equals(str(expr,"name","")))return expr;
        for(String key:List.of("left","right","expression","arg"))if(expr.has(key) && expr.get(key).isJsonObject()) {
            var nested=rate(expr.getAsJsonObject(key));
            if(nested!=null)return nested;
        }
        return null;
    }
    private static boolean sourceFilter(JsonObject plan) {
        return plan.has("entity") || plan.has("region") || plan.has("by");
    }
    // A compound assertion can read several flows. Bind the selected quantity to its own subscription.
    private static JsonObject queryCohort(JsonObject result,JsonObject query,JsonObject history,JsonObject declared) {
        JsonObject bound=null;
        for(var read:rows(result,"readSet")) {
            var field=read.getAsJsonObject();
            if(!"quantity".equals(str(field,"kind","")) || !Objects.equals(query.get("id"),field.get("id")))continue;
            var subscriptions=history.getAsJsonObject("subscriptions");
            if(subscriptions==null || !field.has("subscription"))return null;
            String alias=field.get("subscription").getAsString();
            var sub=subscriptions.getAsJsonObject(alias);
            var source=sub==null?null:sub.getAsJsonObject("expression");
            if(!"naturalSpawns".equals(str(source,"name","")) ||
                    bound!=null && !alias.equals(str(bound,"subscription","")))return null;
            bound=source.deepCopy();
            bound.addProperty("subscription",alias);
        }
        return bound!=null || rows(result,"queries").size()!=1?bound:declared;
    }
    private static Selection select(JsonObject report,String trial,JsonObject plan,JsonObject history,String metric,FarmMetric measure) {
        var found=new ArrayList<Selection>();
        boolean modern=measure!=null;
        boolean birthsMetric=modern?measure.cohort():"naturalSpawns".equals(metric);
        boolean filtered=modern && sourceFilter(plan);
        if(filtered && !measure.supportsSource())
            return new Selection(null,null,null,"UNFILTERED_MEASUREMENT_"+metric);
        boolean requested=plan.has("group") || plan.has("query") || plan.has("batch");
        if(modern && !requested && measure.inventoryOnly(plan))
            return new Selection(null,null,null,null);
        for(String section:List.of("checks","metrics"))for(var check:rows(report,section)) {
            var result=check.getAsJsonObject();
            JsonObject cohort=null;
            if(!trial.equals(str(result,"trial",trial)))continue;
            if(plan.has("group") && !plan.get("group").equals(result.get("group")))continue;
            var clauses=rows(result,"clauses");
            if(clauses.size()==1) {
                var expression=clauses.get(0).getAsJsonObject().getAsJsonObject("expression");
                if(modern)expression=rate(expression);
                if("rate".equals(str(expression,"name",""))) {
                    var source=expression.getAsJsonObject("source");
                    boolean births="naturalSpawns".equals(str(source,"name",""));
                    boolean direct=modern && plan.has("targets") && plan.has("group") &&
                            !plan.has("query") && !plan.has("batch");
                    if(birthsMetric!=births && !(births && direct))continue;
                    if(plan.has("item") && source.has("item") && !plan.get("item").equals(source.get("item")))continue;
                    var origin=births?source:source.getAsJsonObject("source");
                    if("naturalSpawns".equals(str(origin,"name",""))) {
                        if(!matchingSpawn(origin,plan))continue;
                        cohort=origin;
                    } else if(filtered)continue;
                    // Older archives carried final totals beside a rate read earlier in the trial.
                    // Rebuild both from the frozen subscription and the original observations.
                    if(!modern)result=LogisticsWait.review(clauses,history);
                    if(!result.has("window")) {
                        if(plan.has("group"))return new Selection(null,null,cohort,str(result,"reason","RATE_END_SAMPLE_MISSING"));
                        continue;
                    }
                    if(births) {
                        if(modern && (plan.has("query") || plan.has("batch")))continue;
                        found.add(new Selection(null,result.getAsJsonObject("window"),cohort,null));
                        continue;
                    }
                }
            }
            if(birthsMetric)continue;
            for(var q:rows(result,"queries")) {
                var query=q.getAsJsonObject();
                var origin=modern?queryCohort(result,query,history,cohort):cohort;
                if(modern && origin==null && (cohort!=null || filtered))continue;
                if(modern && origin!=null && (!matchingSpawn(origin,plan) ||
                        !query.has("dropOnly") || !query.get("dropOnly").getAsBoolean() ||
                        !query.has("batches") || rows(query,"batches").contains(new JsonPrimitive("*"))))continue;
                if(plan.has("query") && !plan.get("query").equals(query.get("id")))continue;
                if(modern && plan.has("targets") && !FarmEvidence.sameTargets(plan,query))continue;
                if(plan.has("batch") && !rows(query,"batches").contains(plan.get("batch")) &&
                        !(modern && rows(query,"batches").contains(new JsonPrimitive("*"))))continue;
                if(plan.has("item") && query.has("item") && !plan.get("item").equals(query.get("item")))continue;
                if(modern && result.has("group")) {
                    query=query.deepCopy();
                    query.add("measurementGroup",result.get("group"));
                }
                found.add(new Selection(query,result.getAsJsonObject("window"),origin,null));
            }
        }
        if(found.size()==1)return found.getFirst();
        if(modern && found.size()>1)return new Selection(null,null,null,"AMBIGUOUS_METRIC_"+metric);
        if(filtered && !birthsMetric && (requested || !plan.has("targets")))
            return new Selection(null,null,null,"MISSING_NATURAL_SOURCE");
        return new Selection(null,null,null,requested?"AMBIGUOUS_OR_MISSING_METRIC_"+metric:null);
    }

    static boolean after(JsonObject event,int gt,int seq) {
        int at=event.has("gt")?event.get("gt").getAsInt():0;
        return at>gt || at==gt && event.has("seq") && event.get("seq").getAsInt()>seq;
    }
    private static boolean atStation(JsonObject environment,String player,JsonObject observed,String dimension) {
        if(environment==null || !environment.has("player."+player))return false;
        var station=environment.getAsJsonObject("player."+player);
        if(!str(station,"dimension",dimension).equals(str(observed,"dimension","")))return false;
        if(station.has("mode") && !station.get("mode").equals(observed.get("mode")))return false;
        var point=station.getAsJsonObject("pos");
        var position=rows(observed,"position");
        if(point==null || position.size()!=3)return false;
        int i=0;
        for(String axis:List.of("x","y","z")) {
            if(!point.has(axis) || point.get(axis).getAsDouble()!=position.get(i++).getAsDouble())return false;
        }
        return true;
    }
    private static void orientation(JsonObject row,JsonObject raw,JsonObject binding) {
        String part=str(binding,"part","main");
        String key=str(binding,"property","facing");
        for(var entry:rows(raw,"cells")) {
            var cell=entry.getAsJsonObject();
            if(!part.equals(str(cell,"part","main")) || !Objects.equals(binding.get("local"),cell.get("local")))continue;
            String state=str(cell,"actualState","");
            int start=state.indexOf('['),end=state.lastIndexOf(']');
            if(start>=0 && end>start)for(String token:state.substring(start+1,end).split(",")) {
                var pair=token.trim().split("=",2);
                if(pair.length!=2 || !key.equals(pair[0]))continue;
                row.addProperty("direction",pair[1]);
                row.add("orientationCell",cell);
                return;
            }
        }
        row.addProperty("missing","MISSING_ORIENTATION_"+part+"_"+key);
    }
    private static void legacyConditions(Path dir,String name,JsonObject raw,JsonObject row,JsonObject plan,
                                         JsonObject point,int start,int end) throws IOException {
        var scenario=Files.isRegularFile(dir.resolve("scenario.json"))?
                Json.read(dir.resolve("scenario.json")):null;
        var env=scenario==null?null:scenario.getAsJsonObject("conditions");
        String dimension=str(raw,"dimension","");
        if(env!=null && env.has("dimensions"))
            dimension=str(env.getAsJsonObject("dimensions"),"main",dimension);
        var observers=new TreeMap<String,Integer>();
        var stations=new TreeMap<String,Integer>();
        var active=new TreeMap<String,Integer>();
        var evidence=new TreeMap<String,Integer>();
        var periods=new JsonArray();
        var participants=new TreeMap<String,String>();
        for(var e:rows(raw,"playerParticipation")) {
            var f=e.getAsJsonObject();
            if(!name.equals(str(f,"trial",name)))continue;
            String player=f.get("name").getAsString();
            if(plan.has("observer") && !player.equals(plan.get("observer").getAsString()))continue;
            int from=Math.max(start+1,f.get("fromGt").getAsInt()),to=Math.min(end,f.get("toGt").getAsInt());
            int ticks=Math.max(0,to-from+1);
            if(ticks==0)continue;
            String status=str(f,"status","UNKNOWN");
            boolean eligible=f.has("eligible") && f.get("eligible").getAsBoolean();
            boolean stationary=eligible && atStation(env,player,f,dimension);
            periods.add(obj("name",player,"fromGt",from,"toGt",to,"status",status,
                    "atStation",stationary,"eligible",eligible,"selectedChunks",f.get("selectedChunks")));
            if(Set.of("PARTICIPATED","NOT_SELECTED","INELIGIBLE").contains(status))
                evidence.merge(player,ticks,Integer::sum);
            participants.put(player,str(f,"participant","unknown"));
            if(eligible) {
                observers.merge(player,ticks,Integer::sum);
                if(stationary)stations.merge(player,ticks,Integer::sum);
            }
            if("PARTICIPATED".equals(status))active.merge(player,ticks,Integer::sum);
        }
        row.add("participants",Json.GSON.toJsonTree(participants));
        row.add("eligibleTicks",Json.GSON.toJsonTree(observers));
        row.add("atStationTicks",Json.GSON.toJsonTree(stations));
        row.add("participantTicks",Json.GSON.toJsonTree(active));
        row.add("participationPeriods",periods);
        row.addProperty("participationEvidenceGt",evidence.values().stream().mapToInt(Integer::intValue).max().orElse(0));
        row.addProperty("afkGt",stations.values().stream().mapToInt(Integer::intValue).max().orElse(0));
        row.addProperty("participatedGt",active.values().stream().mapToInt(Integer::intValue).max().orElse(0));
        if(scenario!=null) {
            String arm=env!=null && env.has("naturalSpawning") && env.get("naturalSpawning").getAsBoolean()?
                    "natural":"controlled";
            row.addProperty("arm",arm);
            row.add("mounts",raw.has("mounts")?raw.get("mounts"):scenario.get("mounts"));
            if(env!=null && plan.has("observer")) {
                var player=env.getAsJsonObject("player."+plan.get("observer").getAsString());
                if(player!=null)row.add("afk",player.get("pos"));
            }
        }
        for(String key:List.of("ordinal","randomSeries","input","inputId","direction","siteRevision"))
            if(point.has(key))row.add(key,point.get(key));
        if(plan.has("orientation"))orientation(row,raw,plan.getAsJsonObject("orientation"));
        if(row.has("worldRevision"))row.add("siteRevision",row.get("worldRevision"));
        else if(!row.has("siteRevision") && env!=null)
            row.addProperty("siteRevision",Scenario.identity("site",obj("world",env.get("world"),
                    "dimensions",env.get("dimensions"),"mounts",row.get("mounts"),"seed",row.get("levelSeed"))));
        if(scenario!=null) {
            var inputs=new JsonArray();
            for(var t:rows(scenario,"trials"))if(name.equals(str(t.getAsJsonObject(),"id",""))) {
                for(var e:rows(t.getAsJsonObject(),"actions")) {
                    var action=e.getAsJsonObject();
                    if("observe".equals(str(action,"kind","")))continue;
                    var signature=new JsonObject();
                    copy(signature,action,"kind","port","gt","data");
                    inputs.add(signature);
                }
            }
            row.addProperty("inputId",Scenario.identity("input",inputs));
        }
    }

    static JsonObject resolve(JsonObject point,JsonObject plan) {
        return resolve(point,plan,null);
    }
    static JsonObject resolve(JsonObject point,JsonObject plan,FarmStatistics.Archive archive) {
        if(!point.has("report"))return point;
        Path ref=Path.of(point.get("report").getAsString()).toAbsolutePath().normalize();
        Path dir=Files.isDirectory(ref)?ref:ref.getParent();
        var row=obj("id",point.get("id"),"report",ref.toString());
        try {
            boolean modern=archive!=null;
            var raw=modern?archive.observed():TrialArchive.read(dir);
            var report=modern?archive.report():Json.read(dir.resolve("report.json"));
            if(!modern && Semantics.isV3(Semantics.revision(raw)))
                return obj("id",point.get("id"),"missing","NATIVE_VERIFICATION_REQUIRED");
            for(String key:List.of("runId","candidateId","specId")) {
                var actual=modern && key.equals("candidateId") && report.has("fixtureId")?report.get("fixtureId"):report.get(key);
                if(!raw.has(key) || !raw.get(key).equals(actual)) {
                    row.addProperty("status","ERROR");
                    row.addProperty("missing","REPORT_BINDING_"+key);
                    return row;
                }
            }
            copy(row,raw,"runId","profileId","specId","candidateId","dimension");
            copy(row,report,"worldRevision","status");
            copy(row,report.getAsJsonObject("branch"),"parentRunId");
            if(raw.has("seed"))row.add("levelSeed",raw.get("seed"));
            var trial=TrialArchive.trial(raw,str(point,"trial",null));
            String name=trial.get("id").getAsString();
            row.addProperty("trial",name);
            if(modern && plan.has("formal") && plan.get("formal").getAsBoolean()) {
                var deps=archive.scenario().dependencies();
                if(!plan.equals(deps.get("farmPlan")) || !Objects.equals(point.get("id"),deps.has("farmSlots")?
                        deps.getAsJsonObject("farmSlots").get(name):null)) {
                    row.addProperty("missing","FROZEN_SAMPLING_PLAN_MISMATCH");
                    return row;
                }
                row.addProperty("planId",Scenario.identity("sampling",deps.get("farmPlan")));
            }
            var history=trial.getAsJsonObject("history");
            if(history==null || !history.has("completedGt")) {
                row.addProperty("missing","MISSING_HISTORY");
                return row;
            }
            copy(row,history,"completedGt","wallMillis","trialSeed","randomSource","worldSeed");
            var measure=modern?FarmMetric.select(plan):null;
            String metric=modern?measure.field:str(plan,"metric","count");
            if(!modern && Set.of("perGameHour","rate","count").contains(metric))metric=str(plan,"sourceMetric","firstDelivery");
            var selection=select(report,name,plan,history,metric,measure);
            var selectedGroup=selection.query==null?plan.get("group"):selection.query.get("measurementGroup");
            if(selection.missing!=null) {
                row.addProperty("missing",selection.missing);
                return row;
            }
            if(modern && selection.window!=null && (plan.has("fromGt") &&
                    plan.get("fromGt").getAsBigDecimal().intValueExact()!=selection.window.get("fromGt").getAsInt() ||
                    plan.has("windowGt") && plan.get("windowGt").getAsBigDecimal().intValueExact()!=selection.window.get("windowGt").getAsInt())) {
                row.add("observationWindow",selection.window);
                row.addProperty("missing","WINDOW_MISMATCH");
                return row;
            }
            if(modern && selection.window==null && (plan.has("windowGt") || plan.has("fromGt"))) {
                var cut=FarmEvidence.window(history,plan);
                if(cut==null) {
                    row.addProperty("missing","MISSING_PRODUCTION_WINDOW");
                    return row;
                }
                cut.addProperty("fromPlan",true);
                selection=new Selection(selection.query,cut,selection.cohort,null);
            }
            if(modern && selection.query!=null) {
                selection=FarmEvidence.queryAt(history,selection,plan);
                if(selection.missing()!=null) {
                    row.addProperty("status","ERROR");
                    row.addProperty("missing",selection.missing());
                    return row;
                }
            }
            var filter=selection.cohort==null?plan:selection.cohort;
            int total=history.get("completedGt").getAsInt();
            var window=selection.window;
            int start=window==null?0:window.get("fromGt").getAsInt();
            int end=window==null?total:window.get("toGt").getAsInt();
            int cursor=window==null?-1:window.get("cursorSeq").getAsInt();
            int through=window==null?Integer.MAX_VALUE:window.get("throughSeq").getAsInt();
            if(window!=null) {
                row.add("observationWindow",window);
                row.addProperty("trialDurationGt",total);
                row.addProperty("completedGt",Math.max(0,Math.min(total,end)-start));
                if(start!=0 || end!=total) {
                    if(row.has("wallMillis"))row.add("trialWallMillis",row.remove("wallMillis"));
                }
            }
            row.addProperty("windowGt",end-start);
            if(modern) {
                if(plan.has("orientation"))orientation(row,raw,plan.getAsJsonObject("orientation"));
                FarmEvidence.describe(row,archive,trial,plan,selection,start,end,metric);
            } else legacyConditions(dir,name,raw,row,plan,point,start,end);
            String item=str(plan,"item",modern?str(selection.query,"item",null):null);
            int prior=0,ending=0,born=0;
            for(var e:rows(history,"events")) {
                var f=e.getAsJsonObject();
                if(after(f,end,through))continue;
                String kind=str(f,"kind","");
                int n=f.get("count").getAsInt();
                boolean selected=item==null || item.equals(str(f,"item",""));
                int added=selected && Set.of("initial","inject","drop","generate","create").contains(kind)?n:0;
                int removed=selected && Set.of("consume","destroy","despawn","remove","convert").contains(kind)?n:0;
                if(modern && selected && f.has("external") && f.get("external").getAsBoolean())removed=n;
                if("convert".equals(kind) && (item==null || item.equals(str(f,"outputItem",""))))
                    added=f.get("outCount").getAsInt();
                if("initial".equals(kind) || !after(f,start,cursor))prior+=added-removed;
                else born+=added;
                if(window!=null)ending+=added-removed;
            }
            if(window==null)for(var e:rows(history,"endingInventory")) {
                var s=e.getAsJsonObject();
                if(item==null || item.equals(str(s,"item","")))ending+=s.get("count").getAsInt();
            }
            var births=new HashSet<String>();
            for(var e:rows(history,"facts")) {
                var f=e.getAsJsonObject();
                if(after(f,end,through) || !after(f,start,cursor))continue;
                if("naturalSpawn".equals(str(f,"kind","")) && matchingSpawn(f,filter))
                    births.add(f.get("uuid").getAsString());
            }
            row.addProperty("generated",born);
            if((!modern || "natural".equals(str(row,"arm",""))) && coversBirths(history,filter,start))
                row.addProperty("naturalSpawns",births.size());
            if(modern && (measure.cohort() || sourceFilter(plan) || selection.cohort!=null) && !row.has("naturalSpawns")) {
                row.addProperty("missing","MISSING_NATURAL_SOURCE");
                return row;
            }
            row.addProperty("initial",prior);
            row.addProperty("ending",ending);
            row.addProperty("net",ending-prior);
            if(selection.query!=null) {
                var q=selection.query;
                copy(row,q,"firstDelivery","intake","inTransit","lossBeforeDelivery","inTarget","unknown");
            }
            if(modern)FarmEvidence.stages(row,history,plan,selection,filter,start,end,cursor,through,births,metric);
            if(modern && selectedGroup!=null && Set.of("firstDelivery","onTime","collectionRate").contains(metric))
                for(var e:rows(report,"uncovered")) {
                    var gap=e.getAsJsonObject();
                    if(name.equals(str(gap,"trial","")) && "NO_DROPS".equals(str(gap,"reason",""))
                            && selectedGroup.equals(gap.get("group"))) {
                        row.addProperty("missing","NO_DROPS");
                        row.addProperty("coverage","NO_DROPS");
                    }
                }
            var measured=modern?measure.value(row):row.get(metric);
            if(measured==null && !row.has("missing"))row.addProperty("missing","AMBIGUOUS_OR_MISSING_METRIC_"+metric);
            else row.add("value",measured);
            if(!modern && !metric.equals("naturalSpawns"))for(var e:rows(history,"gaps"))
                if(!after(e.getAsJsonObject(),end,through))row.addProperty("missing","INCOMPLETE_EVIDENCE");
            if(Boolean.FALSE.toString().equals(str(history,"observed","true")))row.addProperty("missing","HISTORY_NOT_OBSERVED");
        } catch(IOException | IllegalArgumentException ex) {
            row.addProperty("missing",ex.getMessage());
        }
        return row;
    }
}

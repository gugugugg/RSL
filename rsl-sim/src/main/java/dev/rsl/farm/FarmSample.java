package dev.rsl.farm;

import com.google.gson.*;
import dev.rsl.core.Json;
import dev.rsl.core.LogisticsWait;
import dev.rsl.core.Scenario;
import dev.rsl.history.TrialArchive;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Bind a preassigned sample slot to observations in one archived native run. */
final class FarmSample {
    private FarmSample() {}
    private static JsonArray rows(JsonObject o,String k) {
        return o!=null && o.has(k) && o.get(k).isJsonArray()?o.getAsJsonArray(k):new JsonArray();
    }
    private static String str(JsonObject o,String k,String fallback) {
        return o!=null && o.has(k) && !o.get(k).isJsonNull()?o.get(k).getAsString():fallback;
    }
    private static void copy(JsonObject into,JsonObject from,String... keys) {
        if(from!=null)for(String k:keys)if(from.has(k))into.add(k,from.get(k));
    }
    private static boolean matchingSpawn(JsonObject source,JsonObject filter) {
        for(String key:List.of("entity","region","by")) {
            if(!filter.has(key))continue;
            if(key.equals("by") && str(source,key,"point").equals(str(filter,key,"point")))continue;
            if(!filter.get(key).equals(source.get(key)))return false;
        }
        return true;
    }
    private static boolean coversBirths(JsonObject history,JsonObject filter,int from) {
        if(!history.has("facts") || !history.has("subscriptions"))return false;
        for(var entry:history.getAsJsonObject("subscriptions").entrySet()) {
            var observation=entry.getValue().getAsJsonObject();
            var expr=observation.getAsJsonObject("expression");
            if(!"naturalSpawns".equals(str(expr,"name","")))continue;
            if(!matchingSpawn(expr,filter))continue;
            if(observation.has("fromGt") && observation.get("fromGt").getAsInt()<=from)return true;
        }
        return false;
    }
    private record Selection(JsonObject query,JsonObject window,JsonObject cohort,String missing) {}

    private static Selection select(JsonObject report,String trial,JsonObject plan,JsonObject history,String metric) {
        var found=new ArrayList<Selection>();
        for(String section:List.of("checks","metrics"))for(var check:rows(report,section)) {
            var result=check.getAsJsonObject();
            JsonObject cohort=null;
            if(!trial.equals(str(result,"trial",trial)))continue;
            if(plan.has("group") && !plan.get("group").equals(result.get("group")))continue;
            var clauses=rows(result,"clauses");
            if(clauses.size()==1) {
                var expression=clauses.get(0).getAsJsonObject().getAsJsonObject("expression");
                if("rate".equals(str(expression,"name",""))) {
                    var source=expression.getAsJsonObject("source");
                    boolean births="naturalSpawns".equals(str(source,"name",""));
                    if("naturalSpawns".equals(metric)!=births)continue;
                    if(plan.has("item") && source.has("item") && !plan.get("item").equals(source.get("item")))continue;
                    var origin=births?source:source.getAsJsonObject("source");
                    if("naturalSpawns".equals(str(origin,"name",""))) {
                        if(!matchingSpawn(origin,plan))continue;
                        cohort=origin;
                    }
                    // Older archives carried final totals beside a rate read earlier in the trial.
                    // Rebuild both from the frozen subscription and the original observations.
                    result=LogisticsWait.review(clauses,history);
                    if(!result.has("window")) {
                        if(plan.has("group"))return new Selection(null,null,cohort,str(result,"reason","RATE_END_SAMPLE_MISSING"));
                        continue;
                    }
                    if(births) {
                        found.add(new Selection(null,result.getAsJsonObject("window"),cohort,null));
                        continue;
                    }
                }
            }
            if("naturalSpawns".equals(metric))continue;
            for(var q:rows(result,"queries")) {
                var query=q.getAsJsonObject();
                if(plan.has("query") && !plan.get("query").equals(query.get("id")))continue;
                if(plan.has("batch") && !rows(query,"batches").contains(plan.get("batch")))continue;
                if(plan.has("item") && query.has("item") && !plan.get("item").equals(query.get("item")))continue;
                found.add(new Selection(query,result.getAsJsonObject("window"),cohort,null));
            }
        }
        if(found.size()==1)return found.getFirst();
        boolean requested=plan.has("group") || plan.has("query") || plan.has("batch");
        return new Selection(null,null,null,requested?"AMBIGUOUS_OR_MISSING_METRIC_"+metric:null);
    }

    private static boolean after(JsonObject event,int gt,int seq) {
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
    static JsonObject resolve(JsonObject point,JsonObject plan) {
        if(!point.has("report"))return point;
        Path ref=Path.of(point.get("report").getAsString()).toAbsolutePath().normalize();
        Path dir=Files.isDirectory(ref)?ref:ref.getParent();
        var row=obj("id",point.get("id"),"report",ref.toString());
        try {
            var raw=TrialArchive.read(dir);
            var report=Json.read(dir.resolve("report.json"));
            for(String key:List.of("runId","candidateId","specId")) {
                if(!raw.has(key) || !raw.get(key).equals(report.get(key))) {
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
            var history=trial.getAsJsonObject("history");
            if(history==null || !history.has("completedGt")) {
                row.addProperty("missing","MISSING_HISTORY");
                return row;
            }
            copy(row,history,"completedGt","wallMillis","trialSeed","randomSource","worldSeed");
            String metric=str(plan,"metric","count");
            if(Set.of("perGameHour","rate","count").contains(metric))metric=str(plan,"sourceMetric","firstDelivery");
            var selection=select(report,name,plan,history,metric);
            if(selection.missing!=null) {
                row.addProperty("missing",selection.missing);
                return row;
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
            String item=str(plan,"item",null);
            int prior=0,ending=0,born=0;
            for(var e:rows(history,"events")) {
                var f=e.getAsJsonObject();
                if(after(f,end,through))continue;
                String kind=str(f,"kind","");
                int n=f.get("count").getAsInt();
                boolean selected=item==null || item.equals(str(f,"item",""));
                int added=selected && Set.of("initial","inject","drop","generate","create").contains(kind)?n:0;
                int removed=selected && Set.of("consume","destroy","despawn","remove","convert").contains(kind)?n:0;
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
            if(coversBirths(history,filter,start))row.addProperty("naturalSpawns",births.size());
            row.addProperty("initial",prior);
            row.addProperty("ending",ending);
            row.addProperty("net",ending-prior);
            if(selection.query!=null) {
                var q=selection.query;
                copy(row,q,"firstDelivery","intake","inTransit","lossBeforeDelivery","inTarget","unknown");
            }
            if(!row.has(metric))row.addProperty("missing","AMBIGUOUS_OR_MISSING_METRIC_"+metric);
            else row.add("value",row.get(metric));
            if(!metric.equals("naturalSpawns"))for(var e:rows(history,"gaps"))
                if(!after(e.getAsJsonObject(),end,through))row.addProperty("missing","INCOMPLETE_EVIDENCE");
            if(Boolean.FALSE.toString().equals(str(history,"observed","true")))row.addProperty("missing","HISTORY_NOT_OBSERVED");
        } catch(IOException | IllegalArgumentException ex) {
            row.addProperty("missing",ex.getMessage());
        }
        return row;
    }
}

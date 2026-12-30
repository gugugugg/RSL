package dev.rsl.farm;

import com.google.gson.*;
import dev.rsl.core.*;
import java.util.*;

import static dev.rsl.core.Json.obj;
import static dev.rsl.farm.FarmSample.*;

/** Derive condition keys and stage counts from a verified member, never from sample annotations. */
final class FarmEvidence {
    private FarmEvidence() {}

    private static boolean flag(JsonObject row,String key) {
        return row!=null && row.has(key) && row.get(key).getAsBoolean();
    }
    private static int number(JsonObject row,String key,int fallback) {
        return row!=null && row.has(key)?row.get(key).getAsBigDecimal().intValueExact():fallback;
    }
    static JsonObject window(JsonObject history,JsonObject plan) {
        int from=number(plan,"fromGt",0);
        int until=plan.has("windowGt")?Math.addExact(from,number(plan,"windowGt",0)):number(history,"completedGt",-1);
        int cursor=-1,through=-1;
        for(var e:rows(history,"samples")) {
            var sample=e.getAsJsonObject();
            if(!"pre".equals(str(sample,"phase","")))continue;
            int gt=number(sample,"gt",-1);
            if(gt==from)cursor=number(sample,"seq",-1);
            if(gt==until)through=number(sample,"seq",-1);
        }
        if(from<0 || until<=from || cursor<0 || through<cursor)return null;
        return obj("fromGt",from,"toGt",until,"throughSeq",through,"cursorSeq",cursor,
                "windowGt",until-from,"phase","pre");
    }

    /** Select the actual destination item and batch before counting arrivals at the frozen cut. */
    static Selection queryAt(JsonObject history,Selection selected,JsonObject plan) {
        var window=selected.window();
        var original=selected.query();
        int end=number(window,"toGt",number(history,"completedGt",-1));
        int through=number(window,"throughSeq",Integer.MAX_VALUE);
        int cursor=Math.max(number(window,"cursorSeq",-1),number(original,"cursorSeq",-1));
        var q=obj("id",str(original,"id","farm"),"cursorSeq",cursor);
        copy(q,original,"item","targets","batches","batch","dropOnly");
        copy(q,plan,"item");
        if(plan.has("batch")) {
            q.remove("batches");
            q.add("batch",plan.get("batch"));
        }
        var request=obj("gt",end,"queries",List.of(q));
        copy(request,history,"semanticRevision","observed","capabilities","trial");
        for(String key:List.of("events","samples","facts","gaps")) {
            if(!history.has(key))continue;
            var included=new JsonArray();
            for(var event:rows(history,key)) {
                var value=event.getAsJsonObject();
                if(after(value,end,through))continue;
                if(window!=null && number(value,"gt",-1)==end &&
                        Set.of("action","post").contains(str(value,"phase","")))continue;
                included.add(value);
            }
            request.add(key,included);
        }
        var result=FlowLedger.review(request);
        if("ERROR".equals(str(result,"status","")) || rows(result,"queries").size()!=1)
            return new Selection(null,window,selected.cohort(),str(result,"reason","MISSING_FLOW_QUERY"));
        return new Selection(rows(result,"queries").get(0).getAsJsonObject(),window,selected.cohort(),null);
    }

    // Each build receives a new candidateId. Compare the actual installation across builds.
    private static String installation(Blueprint candidate,JsonObject raw,JsonObject plan) {
        if(!raw.has("cells"))return null;
        var cells=new JsonArray();
        var orientation=rows(plan,"compareBy").contains(new JsonPrimitive("direction"))?
                plan.getAsJsonObject("orientation"):null;
        for(var e:rows(raw,"cells")) {
            var value=e.getAsJsonObject();
            if(!value.has("actualState") || !value.has("local"))return null;
            String state=value.get("actualState").getAsString();
            if(orientation!=null && str(orientation,"part","main").equals(str(value,"part","main"))
                    && Objects.equals(orientation.get("local"),value.get("local"))) {
                String axis=str(orientation,"property","facing");
                state=state.replaceAll("([,\\[]\\s*)"+java.util.regex.Pattern.quote(axis)+"=[^,\\]]+","$1");
            }
            cells.add(obj("part",value.get("part"),"local",value.get("local"),"state",state));
        }
        return Scenario.identity("installation",obj("parts",candidate.parts(),"cells",cells,
                "ports",candidate.ports(),"blockEntities",CandidateReuse.records(candidate.blockEntities()),
                "entities",CandidateReuse.records(candidate.entities())));
    }

    static void describe(JsonObject row,FarmStatistics.Archive archive,JsonObject trial,JsonObject plan,
                         Selection selection,int start,int end,String metric) {
        var scenario=archive.scenario();
        var raw=archive.observed();
        var env=scenario.conditions();
        String name=str(trial,"id","");
        row.addProperty("source","VERIFIED_NATIVE");
        row.addProperty("semanticRevision",Semantics.revision(scenario.dependencies()));
        row.addProperty("executionPlanId",scenario.planId());
        copy(row,raw,"designId");
        if(raw.has("profileCheck"))row.add("runtimeProfileId",raw.getAsJsonObject("profileCheck").get("running"));
        row.addProperty("layoutId",FarmStatistics.layoutId(archive.candidate()));
        String placed=installation(archive.candidate(),raw,plan);
        if(placed!=null)row.addProperty("installationId",placed);
        row.addProperty("fromGt",start);
        row.addProperty("warmupGt",number(trial,"warmup",0));
        if(!flag(trial,"complete") || number(trial,"duration",-1)<end)
            row.addProperty("missing","INCOMPLETE_WINDOW");
        var site=raw.has("sitesByTrial")?raw.getAsJsonObject("sitesByTrial").getAsJsonObject(name):raw.getAsJsonObject("site");
        if(site!=null) {
            row.add("siteCondition",site.get("status"));
            if(!"PASS".equals(str(site,"status","")))row.addProperty("missing","SITE_"+str(site,"status","UNKNOWN"));
            copy(row,site,"rules");
            var declaredRules=new JsonObject();
            copy(declaredRules,env,"time","weather","weatherCycle","daylightCycle","randomTickSpeed","difficulty",
                    "simulationDistance","viewDistance","naturalSpawning");
            row.add("declaredRules",declaredRules);
            var terrain=new JsonArray();
            for(var e:rows(site,"chunks")) {
                var chunk=new JsonObject();
                copy(chunk,e.getAsJsonObject(),"part","dimension","x","z","volume","biomes","slimeChunk");
                terrain.add(chunk);
            }
            row.add("terrain",terrain);
        }
        copy(row,raw,"mounts","dimensions","chunkMode");
        var baseline=new JsonObject();
        if(row.has("worldRevision"))baseline.add("worldRevision",row.get("worldRevision"));
        else if(env.has("world")) {
            var world=env.getAsJsonObject("world").deepCopy();
            world.remove("source");
            world.remove("seed");
            baseline.add("world",world);
        }
        if(!baseline.isEmpty()) {
            copy(baseline,env,"overlays","chunks","dimensions");
            copy(baseline,row,"terrain");
            row.addProperty("siteRevision",Scenario.identity("site",baseline));
        }
        if(row.has("trialSeed") && row.has("randomSource")) {
            row.add("randomSeries",row.get("trialSeed"));
            if(!Objects.equals(env.get("trialSeed"),row.get("trialSeed")))row.addProperty("missing","TRIAL_SEED_MISMATCH");
        }
        if(site!=null && (!Objects.equals(site.get("seed"),row.get("worldSeed")) || !site.has("seed")))
            row.addProperty("missing","WORLD_SEED_MISMATCH");
        var players=new JsonObject();
        var stations=new JsonObject();
        var inputs=new JsonArray();
        for(String key:Scenario.playerKeys(env)) {
            String alias=key.substring("player.".length());
            var config=env.getAsJsonObject(key);
            var player=obj("mode",config.get("mode"),"dimension",config.has("dimension")?
                    config.get("dimension"):raw.get("dimension"));
            for(var value:rows(raw,"players")) {
                var event=value.getAsJsonObject();
                if(name.equals(str(event,"trial","")) && alias.equals(str(event,"name",""))
                        && "attach".equals(str(event,"action","")))copy(player,event,"participant","uuid","mode","dimension");
            }
            players.add(alias,player);
            stations.add(alias,config.get("pos"));
            for(var action:rows(config,"actions"))inputs.add(obj("actor",alias,"action",signature(action.getAsJsonObject())));
        }
        row.add("players",players);
        row.add("afk",stations.size()==1?stations.entrySet().iterator().next().getValue():stations);
        var binding=Installation.of(archive.candidate(),scenario);
        var targets=new LinkedHashSet<SpawnTarget>();
        if(selection.cohort()!=null)targets.addAll(SpawnTarget.requested(binding,selection.cohort()));
        var history=trial.getAsJsonObject("history");
        var cohorts=new JsonArray();
        boolean stock=FarmMetric.select(plan).inventoryOnly(plan);
        if(targets.isEmpty() && !stock && selection.query()==null && history.has("subscriptions"))
            for(var subscription:history.getAsJsonObject("subscriptions").entrySet()) {
                var sub=subscription.getValue().getAsJsonObject();
                var expr=sub.getAsJsonObject("expression");
                if("naturalSpawns".equals(str(expr,"name","")) && matchingSpawn(expr,plan)) {
                    targets.addAll(SpawnTarget.requested(binding,expr));
                    var cohort=obj("fromGt",sub.get("fromGt"));
                    copy(cohort,expr,"region","by","entity");
                    cohorts.add(cohort);
                }
            }
        boolean natural=!targets.isEmpty() || metric.equals("naturalSpawns") ||
                flag(env,"naturalSpawning") && selection.query()==null && !stock;
        row.addProperty("arm",natural?"natural":"controlled");
        for(int i=0;i<scenario.trials().size();i++) {
            var script=scenario.trials().get(i);
            if(!name.equals(script.id()))continue;
            row.addProperty("ordinal",i+1);
            var policy=scenario.dependencies().getAsJsonObject("inputPolicy");
            if(policy!=null && policy.has("trials")) {
                var logic=policy.getAsJsonObject("trials").getAsJsonObject(name);
                if(logic!=null) {
                    inputs.add(logic);
                    for(var wait:rows(logic,"stateWaitChecks")) {
                        var check=script.checks().get(wait.getAsInt());
                        inputs.add(obj("expression",check.expression(),"window",check.window(),"mode",check.mode()));
                    }
                }
            }
            for(var action:script.actions())if(!"observe".equals(action.kind()))
                inputs.add(signature(Json.GSON.toJsonTree(action).getAsJsonObject()));
        }
        // A preassigned ordinal may span separate testbenches with different local trial indexes.
        if(plan.equals(scenario.dependencies().get("farmPlan")))for(var e:rows(plan,"frozen")) {
            var slot=e.getAsJsonObject();
            if(slot.get("id").equals(row.get("id")))copy(row,slot,"ordinal");
        }
        row.addProperty("inputId",Scenario.identity("input",inputs));
        if(!plan.has("orientation")) {
            var facings=new JsonArray();
            for(var e:rows(raw,"cells")) {
                var cell=e.getAsJsonObject();
                String state=str(cell,"actualState","");
                int lo=state.indexOf('['),hi=state.lastIndexOf(']');
                if(lo<0 || hi<=lo)continue;
                for(String field:state.substring(lo+1,hi).split(",")) {
                    String property=field.strip();
                    if(property.startsWith("facing=") || property.startsWith("axis=") || property.startsWith("rotation="))
                        facings.add(obj("part",cell.get("part"),"local",cell.get("local"),"property",property));
                }
            }
            if(raw.has("cells"))row.addProperty("direction",facings.isEmpty()?"NOT_APPLICABLE":Scenario.identity("orientation",facings));
        }
        var boundary=new JsonObject();
        copy(boundary,plan,"item","entity","region","targets","deadlineGt","batch","by","entryRegion","entryBy");
        if(selection.query()!=null)copy(boundary,selection.query(),"targets","item");
        if(selection.query()!=null && selection.cohort()==null)copy(boundary,selection.query(),"batches","batch","dropOnly");
        if(selection.cohort()!=null) {
            copy(boundary,selection.cohort(),"region","entity","by");
            String nameOfSource=str(selection.cohort(),"subscription",null);
            if(nameOfSource!=null && history.has("subscriptions")) {
                var sub=history.getAsJsonObject("subscriptions").getAsJsonObject(nameOfSource);
                if(sub!=null && sub.has("fromGt"))boundary.add("sourceFromGt",sub.get("fromGt"));
            }
        }
        if(!cohorts.isEmpty())boundary.add("cohorts",cohorts);
        boundary.addProperty("endPhase",selection.window()==null?"post":"pre");
        row.addProperty("collectionBoundary",Scenario.identity("boundary",boundary));
        if(targets.isEmpty() && !natural)targets.addAll(SpawnTarget.site(binding));
        var sources=new JsonArray();
        if(selection.cohort()!=null)sources.add(selection.cohort());
        else if(cohorts.isEmpty())sources.add(plan);
        else sources.addAll(cohorts);
        var condition=Participation.summarize(raw,scenario,trial,targets,start,end,plan,natural,sources);
        copy(row,condition,"afkGt","eligibleGt","participatedGt","participationEvidenceGt","participants");
        row.add("participationPeriods",condition.remove("participationPeriods"));
        row.add("condition",condition);
    }

    private static JsonObject signature(JsonObject action) {
        var fields=new JsonObject();
        copy(fields,action,"kind","gt","port","data");
        if(action.has("source") && action.get("source").isJsonObject())
            fields.addProperty("phase",str(action.getAsJsonObject("source"),"reason",""));
        return fields;
    }

    private static boolean target(JsonArray targets,String holder) {
        int separator=holder.lastIndexOf('#');
        String container=separator<0?holder:holder.substring(0,separator);
        for(var e:targets)if(e.getAsString().equals(container) || e.getAsString().equals(holder))return true;
        return false;
    }
    static boolean sameTargets(JsonObject plan,JsonObject query) {
        return new HashSet<>(rows(plan,"targets").asList()).equals(new HashSet<>(rows(query,"targets").asList()));
    }

    private static boolean entryCovered(JsonObject history,JsonObject entry,int start,int end,int cursor) {
        if(entry==null)return false;
        for(var e:rows(history,"entryObservers")) {
            var observer=e.getAsJsonObject();
            if(observer.has("entity") || !matchingSpawn(observer,entry))continue;
            int since=number(observer,"fromGt",Integer.MAX_VALUE);
            if(since>start || since==start && number(observer,"cursorSeq",Integer.MAX_VALUE)>Math.max(0,cursor))continue;
            if(number(observer,"throughGt",-1)>=end)return true;
        }
        return false;
    }

    private static boolean targetCovered(JsonObject history,String key,int end,boolean pre) {
        var target=FarmObservation.target(key);
        if(target==null)return false;
        for(var e:rows(history,target.part()==null?"carrierInventories":"containerInstances")) {
            var instance=e.getAsJsonObject();
            if(!target.holder().equals(str(instance,"holder","")))continue;
            if(target.slot()!=null && target.slot()>=number(instance,"slots",0))continue;
            int first=number(instance,"firstObservedGt",Integer.MAX_VALUE);
            if(first>end || first==end && pre && !"pre".equals(str(instance,"firstObservedPhase","")))continue;
            int last=number(instance,"lastObservedGt",-1);
            if(last<end || last==end && !pre && !"post".equals(str(instance,"lastObservedPhase","")))continue;
            int change=number(instance,"changeObservedGt",Integer.MAX_VALUE);
            if(change>end || change==end && pre && !"pre".equals(str(instance,"changeObservedPhase","")))return true;
        }
        return false;
    }

    /** Check each physical slot up to the cut. Its next pre-image or final census confirms the balance. */
    private static Integer targetStock(JsonObject history,JsonArray targets,String item,int end,int through,boolean pre) {
        if(targets.isEmpty() || !history.has("events") || !history.get("events").isJsonArray() ||
                !history.has("endingInventory") || !history.get("endingInventory").isJsonArray())return null;
        boolean cut=false;
        for(var e:rows(history,"samples")) {
            var sample=e.getAsJsonObject();
            if(end==number(sample,"gt",-1) && (pre?"pre":"post").equals(str(sample,"phase","")) &&
                    (!pre || through==number(sample,"seq",-1))) {
                cut=true;
                break;
            }
        }
        if(!cut)return null;
        var balances=new HashMap<String,Integer>();
        var changedAfter=new HashSet<String>();
        int total=0;
        for(var e:rows(history,"events")) {
            var event=e.getAsJsonObject();
            for(String side:List.of("from","to")) {
                String slot=str(event,side,"");
                if(!target(targets,slot) || changedAfter.contains(slot))continue;
                boolean to=side.equals("to"),product=to && "convert".equals(str(event,"kind",""));
                String goods=str(event,product?"outputItem":"item",null);
                if(goods==null)return null;
                if(item!=null && !item.equals(goods))continue;
                int prior=balances.getOrDefault(slot,0);
                if(number(event,side+"Before",-1)!=prior)return null;
                if(after(event,end,through)) {
                    changedAfter.add(slot);
                    continue;
                }
                int count=number(event,product?"outCount":"count",-1);
                int next=prior+(to?count:-count);
                if(count<0 || next<0 || number(event,side+"After",-1)!=next)return null;
                balances.put(slot,next);
                total+=next-prior;
            }
        }
        // A later unload can hide the closing census without affecting an earlier complete cut.
        int completed=number(history,"completedGt",-1);
        var unavailable=new HashSet<String>();
        for(var e:rows(history,"gaps")) {
            var gap=e.getAsJsonObject();
            if(!Set.of("HOLDER_UNLOADED","HOLDER_UNOPENED").contains(str(gap,"reason","")) ||
                    !unavailable(gap,completed,false))continue;
            if(!gap.has("detail") || !gap.get("detail").isJsonObject())return total;
            unavailable.add(str(gap.getAsJsonObject("detail"),"holder",""));
        }
        for(var e:rows(history,"endingInventory")) {
            var value=e.getAsJsonObject();
            String slot=str(value,"holder","");
            if(!target(targets,slot) || item!=null && !item.equals(str(value,"item","")))continue;
            balances.merge(slot,-number(value,"count",-1),Integer::sum);
        }
        for(var value:balances.entrySet()) {
            String slot=value.getKey();
            if(value.getValue()==0 || changedAfter.contains(slot))continue;
            int sep=slot.lastIndexOf('#');
            if(!unavailable.contains(sep<0?slot:slot.substring(0,sep)))return null;
        }
        return total;
    }

    static void stages(JsonObject row,JsonObject history,JsonObject plan,Selection selection,JsonObject filter,
                       int start,int end,int cursor,int through,Set<String> births,String metric) {
        var query=selection.query();
        var family=new LinkedHashSet<>(births);
        var entered=new LinkedHashSet<String>();
        var settled=new LinkedHashSet<String>();
        var split=new LinkedHashSet<String>();
        int actualDrops=0;
        String item=str(plan,"item",str(query,"item",null));
        boolean natural="natural".equals(str(row,"arm","")) && row.has("naturalSpawns");
        if(natural) {
            var entry=FarmObservation.entry(plan);
            boolean observedEntry=entryCovered(history,entry,start,end,cursor);
            for(var f:rows(history,"facts")) {
                var fact=f.getAsJsonObject();
                if(!after(fact,start,cursor) || after(fact,end,through))continue;
                String id=str(fact,"uuid","");
                String parent=str(fact,"parent","");
                String kind=str(fact,"kind","");
                if("child".equals(kind) && family.contains(parent)) {
                    family.add(id);
                    split.add(parent);
                }
                if(!family.contains(id))continue;
                if(observedEntry && "entered".equals(kind) && matchingSpawn(fact,entry))entered.add(id);
                if("settled".equals(kind)) {
                    settled.add(id);
                    if(fact.has("drops"))for(var drop:fact.getAsJsonObject("drops").entrySet())
                        if(item==null || item.equals(drop.getKey()))actualDrops+=drop.getValue().getAsInt();
                }
            }
            row.addProperty("settlements",settled.size());
            row.addProperty("splits",split.size());
            row.addProperty("children",family.size()-births.size());
            row.addProperty("unsettled",family.size()-settled.size());
            row.addProperty("settledDrops",actualDrops);
            if(observedEntry)row.addProperty("entered",entered.size());
            else if(metric.equals("entered"))row.addProperty("missing","MISSING_ENTRY_OBSERVATION");
        }
        if(plan.has("targets")) {
            if(query!=null && !sameTargets(plan,query)) {
                row.addProperty("missing","COLLECTION_BOUNDARY_MISMATCH");
                return;
            }
            if(query==null && natural) {
                query=obj("targets",plan.get("targets"),"batches",family,"cursorSeq",cursor);
                if(item!=null)query.addProperty("item",item);
            }
        }
        if(query!=null || metric.equals("targetEnding") && plan.has("targets")) {
            var targets=rows(query==null?plan:query,"targets");
            row.add("collectionTargets",targets);
            var unobserved=new JsonArray();
            for(var key:targets)if(!targetCovered(history,key.getAsString(),end,selection.window()!=null))unobserved.add(key);
            if(!unobserved.isEmpty()) {
                row.add("unobservedTargets",unobserved);
                if(metric.equals("targetEnding") || plan.has("targets") && (flag(plan,"requireCollection") ||
                        !FarmMetric.select(plan).cohort() && !metric.equals("dropped")))
                    row.addProperty("missing","MISSING_TARGET_OBSERVATION");
            }
            if(unobserved.isEmpty()) {
                var count=targetStock(history,targets,item,end,through,selection.window()!=null);
                if(count!=null)row.addProperty("targetEnding",count);
            }
        }
        if(query!=null) {
            copy(row,query,"jointHistory","unknownDestination");
            if(natural || plan.has("deadlineGt") || flag(plan,"requireCollection")
                    || Set.of("collectionRate","onTime","dropped").contains(metric)) {
                int deadline=number(plan,"deadlineGt",-1);
                var collection=LogisticsWait.collection(history,query,selection.window(),deadline);
                row.add("collection",collection);
                copy(row,collection,"dropped","onTime","collectionRate","coverage","latestDeadlineGt","deadlineGt");
                var fixed=deadline<0?collection:collection.getAsJsonObject("production");
                if("INCOMPLETE".equals(str(fixed,"coverage","INCOMPLETE"))) {
                    row.remove("dropped");
                    if(metric.equals("dropped"))row.addProperty("missing",str(fixed,"reason","INCOMPLETE_DROP_EVIDENCE"));
                }
                if(selection.query()==null) {
                    copy(row,fixed,"firstDelivery","intake","inTransit","lossBeforeDelivery","inTarget",
                            "unknownDestination","jointHistory");
                    if(Set.of("firstDelivery","intake","inTransit","lossBeforeDelivery","inTarget","unknownDestination").contains(metric)
                            && !"PASS".equals(str(fixed,"status","")) && !"NO_DROPS".equals(str(fixed,"coverage","")))
                        row.addProperty("missing",str(fixed,"reason","INCOMPLETE_COLLECTION_EVIDENCE"));
                }
                if("ERROR".equals(str(collection,"status","")))row.addProperty("status","ERROR");
                if(!"PASS".equals(str(collection,"status","")) && (metric.equals("collectionRate") ||
                        metric.equals("onTime") || flag(plan,"requireCollection")))
                    row.addProperty("missing",str(collection,"reason","INCOMPLETE_COLLECTION_EVIDENCE"));
            }
            if("INCONCLUSIVE".equals(str(query,"status","")) && !FarmMetric.select(plan).cohort()
                    && !Set.of("targetEnding","dropped").contains(metric))
                row.addProperty("missing",str(query,"reason","INCOMPLETE_EVIDENCE"));
        } else if(flag(plan,"requireCollection"))row.addProperty("missing","MISSING_COLLECTION_BOUNDARY");
        balance(row,history,metric,start,end,cursor,through);
        var stages=obj("fromGt",start,"toGt",end,"endPhase",selection.window()==null?"post":"pre",
                "lineage","INCLUDE_DESCENDANTS","unobserved",List.of("spawnAttempts","spawnRejections","globalMobCap"));
        for(var measure:FarmMetric.values())measure.describe(stages,row);
        row.add("stages",stages);
    }

    // A reconciliation can identify a count at a boundary without identifying its source.
    private static boolean unavailable(JsonObject gap,int gt,boolean pre) {
        int from=number(gap,"gt",0),until=number(gap,"throughGt",Integer.MAX_VALUE);
        if(gt<from || gt>until)return false;
        if(pre && gt==from && Set.of("action","post").contains(str(gap,"phase","")))return false;
        return pre || gt!=until || !"pre".equals(str(gap,"throughPhase",""));
    }

    private static void balance(JsonObject row,JsonObject history,String metric,int start,int end,int cursor,int through) {
        boolean opening=history.has("events"),closing=opening && history.has("endingInventory");
        boolean production=opening,targetKnown=closing;
        boolean pre=row.has("observationWindow");
        var targets=rows(row,"collectionTargets");
        for(var e:rows(history,"gaps")) {
            var gap=e.getAsJsonObject();
            boolean census=Set.of("HOLDER_UNLOADED","HOLDER_UNOPENED").contains(str(gap,"reason",""));
            if(census) {
                if(unavailable(gap,start,true))opening=false;
                if(unavailable(gap,end,pre)) {
                    closing=false;
                    var detail=gap.has("detail") && gap.get("detail").isJsonObject()?gap.getAsJsonObject("detail"):null;
                    String holder=str(detail,"holder","");
                    if(holder.isEmpty() || target(targets,holder) || targets.asList().stream()
                            .anyMatch(t->t.getAsString().startsWith(holder+"#")))targetKnown=false;
                }
            }
            if(!after(gap,end,through) && (after(gap,start,cursor) ||
                    census && number(gap,"throughGt",Integer.MAX_VALUE)>=start))production=false;
        }
        if(!opening)row.remove("initial");
        if(!closing)row.remove("ending");
        if(!targetKnown)row.remove("targetEnding");
        if(!opening || !closing)row.remove("net");
        if(!production)row.remove("generated");
        if(!row.has("missing") && !row.has(metric) && Set.of("initial","ending","net","generated","targetEnding").contains(metric))
            row.addProperty("missing",metric.equals("generated")?"INCOMPLETE_PRODUCTION":"INCOMPLETE_BALANCE");
    }
}

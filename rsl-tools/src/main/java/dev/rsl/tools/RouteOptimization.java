package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.bridge.Jobs;
import dev.rsl.core.*;
import dev.rsl.farm.FarmStatistics;
import dev.rsl.lang.SyntaxError;
import dev.rsl.route.PlacementMetrics;
import dev.rsl.route.PlacementOrder;
import dev.rsl.route.WorkBudget;
import java.util.*;
import java.util.concurrent.CancellationException;
import static dev.rsl.tools.Arguments.*;
import static dev.rsl.core.Json.obj;

/** A search owns a single work account, even when several parameter or site choices fail before a layout exists. */
final class RouteOptimization {
    private record Option(JsonObject row,PlacementOrder order,String key) {}
    private final JsonObject request;
    private final Jobs.Context job;
    private final WorkBudget budget;
    private final CompatibilityTools.Search search=new CompatibilityTools.Search();
    private final List<Option> eligible=new ArrayList<>();
    private final JsonArray unfinished=new JsonArray(),rejected=new JsonArray(),unassessed=new JsonArray();
    private final Set<String> unknown=new TreeSet<>();
    private final Map<String,JsonElement> yields=new LinkedHashMap<>();
    private final Map<String,List<JsonObject>> samples=new LinkedHashMap<>();
    private Blueprint pinned;
    private JsonObject study;
    private long total;
    private boolean stalled;

    RouteOptimization(JsonObject request,Jobs.Context job) {
        this.request=request;
        this.job=job;
        budget=Design.budget(request,job);
    }
    private static JsonArray rows(JsonObject a,String key) {
        return a.has(key)?a.getAsJsonArray(key):new JsonArray();
    }
    private void enumerate() {
        var variants=rows(request,"variants").deepCopy();
        if(variants.isEmpty())variants.add(request.has("parameters")?request.get("parameters"):obj());
        var sites=rows(request,"sites").deepCopy();
        if(sites.isEmpty())sites.add(request.has("site")?request.get("site"):JsonNull.INSTANCE);
        for(var v:variants)for(var s:sites) {
            var choice=obj("parameters",v);
            if(!s.isJsonNull())choice.add("site",s);
            long size=SiteChoices.count(choice.getAsJsonObject("site"));
            if(size==0)continue;
            total=Math.addExact(total,size);
            unfinished.add(choice);
        }
        if(job!=null)job.unfinished(unfinished.deepCopy());
    }
    private void measurements() {
        if(!request.has("plan") && !request.has("samples"))return;
        budget.spend(WorkBudget.Kind.VERIFY,rows(request,"samples").size(),"review paired site yields");
        study=Semantics.isV3()?FarmReports.evaluate(request):FarmStatistics.evaluate(request);
        if("ERROR".equals(str(study,"status","")))throw new IllegalArgumentException("YIELD_PLAN "+str(study,"message",""));
        if(Semantics.isV3() && (!yes(study,"formal",false) || study.has("status") &&
                !"PASS".equals(str(study,"status",""))))return;
        var pair=strings(request,"pairedSites");
        if(pair.size()!=2 || pair.getFirst().equals(pair.getLast()))throw new IllegalArgumentException("YIELD_PLAN 需要两个场地 ID");
        if(study.has("left") && study.has("right") && study.get("valid").getAsInt()>=study.get("minimum").getAsInt()
                && study.get("valid").getAsInt()==study.get("scheduled").getAsInt()) {
            yields.put(pair.getFirst(),study.getAsJsonObject("left").get("mean"));
            yields.put(pair.getLast(),study.getAsJsonObject("right").get("mean"));
            var raw=new HashMap<String,JsonObject>();
            for(var value:rows(study,"samples")) {
                var trial=value.getAsJsonObject();
                if(trial.has("raw"))raw.put(require(trial,"id"),trial.getAsJsonObject("raw"));
            }
            for(var value:rows(study,"pairs")) {
                var row=value.getAsJsonObject();
                for(String side:List.of("left","right")) {
                    var recorded=raw.get(require(row,side));
                    if(recorded!=null)samples.computeIfAbsent(pair.get(side.equals("left")?0:1),
                            ignored->new ArrayList<>()).add(recorded);
                }
            }
        }
    }
    private void applyYield(JsonObject site,Blueprint bp,JsonObject metrics,Set<String> missing) {
        String id=siteId(site);
        if(!yields.containsKey(id))return;
        for(var sample:samples.getOrDefault(id,List.of())) {
            if(!sample.has("report"))continue;
            if(!bp.candidateId().equals(str(sample,"candidateId","")) &&
                    !(Semantics.isV3() && FarmStatistics.layoutId(bp).equals(str(sample,"layoutId","")))) {
                missing.add("yield.candidateId");
                return;
            }
            if(!bp.profileId().equals(str(sample,"profileId",""))) {
                missing.add("yield.profileId");
                return;
            }
            if(site.has("anchor")) {
                var mounts=sample.getAsJsonObject("mounts");
                if(mounts==null || !mounts.has(Blueprint.MAIN) || !pos(mounts.get(Blueprint.MAIN)).equals(pos(site.get("anchor")))) {
                    missing.add("yield.anchor");
                    return;
                }
            }
            for(String key:List.of("siteRevision","worldRevision","dimension","worldSeed"))
                if(site.has(key) && !site.get(key).equals(sample.get(key))) {
                    missing.add("yield."+key);
                    return;
                }
        }
        metrics.add("yield",yields.get(id));
    }
    private static String siteId(JsonObject site) { return site==null?"local":require(site,"id"); }
    private void siteConditions(JsonObject site,Blueprint bp,JsonObject metrics,Set<String> missing,List<String> conflicts) {
        if(site==null)return;
        String id=siteId(site);
        var facts=site.has("facts")?site.getAsJsonObject("facts"):obj();
        var requirements=site.has("requirements")?site.getAsJsonObject("requirements"):obj();
        for(var item:requirements.entrySet()) {
            String key=item.getKey();
            if(!facts.has(key) || facts.get(key).isJsonNull())missing.add("site."+key);
            else if(!item.getValue().equals(facts.get(key)))conflicts.add("SITE_FACT "+key+" at "+id);
        }
        for(var e:facts.entrySet())if(e.getValue().isJsonNull())missing.add("site."+e.getKey());
        if(site.has("unknown") && site.get("unknown").isJsonArray())for(var issue:site.getAsJsonArray("unknown")) {
            if(issue.isJsonObject() && issue.getAsJsonObject().has("id"))missing.add(require(issue.getAsJsonObject(),"id"));
            else if(issue.isJsonPrimitive())missing.add(issue.getAsString());
        }
        switch(str(site,"status","")) {
            case "FAIL" -> conflicts.add("SITE_CONFLICT "+id);
            case "UNKNOWN","INCONCLUSIVE" -> missing.add("site."+id);
        }
        SiteChoices.survey(site,bp,metrics,conflicts,missing,budget);
        applyYield(site,bp,metrics,missing);
    }
    private void filter(JsonObject metrics,Set<String> missing,List<String> conflicts) {
        if(!request.has("constraints"))return;
        for(var entry:request.getAsJsonObject("constraints").entrySet()) {
            String name=entry.getKey();
            var value=PlacementOrder.Interval.read(metrics.get(name));
            if(value==null) { missing.add("require."+name); continue; }
            var bounds=entry.getValue().isJsonPrimitive()?obj("max",entry.getValue()):entry.getValue().getAsJsonObject();
            for(var constraint:bounds.entrySet()) {
                double target=constraint.getValue().getAsDouble();
                String text=name+" "+constraint.getKey()+" "+target;
                switch(constraint.getKey()) {
                    case "min" -> {
                        if(value.high()<target)conflicts.add(text);
                        else if(value.low()<target)missing.add(text);
                    }
                    case "max" -> {
                        if(value.low()>target)conflicts.add(text);
                        else if(value.high()>target)missing.add(text);
                    }
                    default -> throw new IllegalArgumentException("OBJECTIVE_BOUND "+text);
                }
            }
        }
    }
    private void attempt(JsonObject option,long index) throws Exception {
        if(!search.request(option))return;
        var parameters=option.getAsJsonObject("parameters");
        var site=option.getAsJsonObject("site");
        budget.spend(WorkBudget.Kind.ITERATION,"expand parameter choice "+index+" at "+siteId(site));
        if(pinned!=null) {
            budget.spend(WorkBudget.Kind.VERIFY,"assess fixed candidate at "+siteId(site));
            var row=obj("status","STATIC_OK","candidateId",pinned.candidateId(),"designId",pinned.designId(),
                    "profileId",pinned.profileId(),"blueprint",request.get("blueprint"),"cells",pinned.cells().size());
            if(site!=null)row.add("site",site);
            assess(option,parameters,site,pinned,row);
            return;
        }
        var choice=request.deepCopy();
        choice.add("parameters",parameters);
        if(site!=null)choice.add("site",site);
        choice.addProperty("variantIndex",index);
        choice.addProperty("variantCount",total);
        if(total>1 && request.has("out"))choice.addProperty("out",path(request,"out").resolve("variant-"+(index+1)).toString());
        Compile.Product product;
        try {
            product=Design.build(choice,budget);
        } catch(SyntaxError problem) {
            switch(problem.code()) {
                case "SEARCH_STALLED" -> stalled=true;
                case "NO_SOLUTION","CONFLICT","BOUNDS","IMPL_FIT","MISSING_IMPL","ORIENTATION","SUPPORT",
                        "WIRE_SHORT","WIRE_OPEN","WIRE_STRENGTH","OUTSIDE","UNSHAREABLE" -> {}
                default -> throw problem;
            }
            rejected.add(obj("choice",option,"code",problem.code(),"reason",problem.getMessage(),"source",problem.span()));
            return;
        }
        var row=result(product);
        String state=str(row,"status","");
        boolean stopped=Set.of("BUDGET_EXHAUSTED","CANCELLED").contains(state);
        String reason=stopped?require(row,"stopReason"):null;
        if(stopped) {
            row.addProperty("status","STATIC_OK");
            for(var key:List.of("stopReason","lastFeasible","unfinished"))row.remove(key);
        }
        var alternatives=rows(row,"layoutAlternatives");
        row.remove("layoutAlternatives");
        assess(option,parameters,site,product.blueprint(),row);
        for(var e:alternatives) {
            var alternative=e.getAsJsonObject();
            assess(option,parameters,site,BlueprintIO.read(path(alternative,"blueprint")),alternative);
        }
        if(stopped)throw new WorkBudget.Stop(reason,"CANCELLED".equals(state));
    }

    private void assess(JsonObject option,JsonObject parameters,JsonObject site,Blueprint bp,JsonObject row) {
        row.add("requestedParameters",parameters);
        if(pinned==null && !search.accept(bp,row))return;
        var metrics=Json.GSON.toJsonTree(new PlacementMetrics(bp).at("","")).getAsJsonObject();
        row.add("metrics",metrics);
        var missing=new TreeSet<String>();
        var conflicts=new ArrayList<String>();
        siteConditions(site,bp,metrics,missing,conflicts);
        // Numerical planning inputs can prioritize trials. Hard measured bounds use observations.
        JsonElement plannedYield=null;
        if(metrics.has("yield")) {
            var group=samples.getOrDefault(siteId(site),List.of());
            boolean recorded=!group.isEmpty() && group.stream().allMatch(sample->sample.has("report"));
            row.addProperty("yieldBasis",recorded?"native reports":"declared values");
            if(!recorded)plannedYield=metrics.remove("yield");
        }
        filter(metrics,missing,conflicts);
        if(plannedYield!=null)metrics.add("yield",plannedYield);
        if(!conflicts.isEmpty()) {
            row.add("conflicts",Json.GSON.toJsonTree(conflicts));
            rejected.add(row);
        } else {
            var layout=bp.metadata().getAsJsonObject("layout");
            if(layout!=null && layout.has("estimates")) {
                var estimates=layout.getAsJsonObject("estimates");
                row.add("estimates",estimates);
                for(String key:List.of("delay","latency"))if(estimates.has(key))metrics.add(key,estimates.get(key));
            }
            var order=new PlacementOrder(request,bp,row,missing);
            if(order.usesEstimates())row.addProperty("basis","trial scheduling");
            if(missing.isEmpty())eligible.add(new Option(row,order,CandidateReuse.key(option)));
            else {
                unknown.addAll(missing);
                row.add("missingMetrics",Json.GSON.toJsonTree(missing));
                unassessed.add(row);
            }
        }
        if(job!=null)job.retain(row);
    }
    JsonObject run() throws Exception {
        enumerate();
        String status=null,reason=null;
        try {
            if(request.has("blueprint")) {
                if(request.has("variants") || request.has("parameters"))
                    throw new IllegalArgumentException("SITE_CANDIDATE 已选蓝图的参数已经固定");
                budget.spend(WorkBudget.Kind.PREPARATION,"load fixed candidate");
                pinned=BlueprintIO.read(path(request,"blueprint"));
                Compile.requireSelection(request,str(pinned.metadata(),"revision",null),pinned.profileId());
            }
            measurements();
            long index=0;
            while(!unfinished.isEmpty()) {
                if(job!=null)job.checkpoint();
                attempt(SiteChoices.current(unfinished.get(0).getAsJsonObject()),index++);
                SiteChoices.advance(unfinished);
                if(job!=null)job.unfinished(unfinished.deepCopy());
            }
        } catch(WorkBudget.Stop stop) {
            status=stop.cancelled()?"CANCELLED":"BUDGET_EXHAUSTED";
            reason=stop.getMessage();
        } catch(CancellationException cancelled) {
            status="CANCELLED";
            reason=cancelled.getMessage();
        }
        var ranked=new JsonArray();
        var frontier=new JsonArray();
        var lastFeasible=eligible.isEmpty()?null:eligible.getLast().row.get("candidateId");
        eligible.sort(Comparator.comparing(Option::key));
        for(var choice:eligible) {
            long beaten=eligible.stream().filter(other->other.order.compare(choice.order)==-1).count();
            choice.row.addProperty("dominatedBy",beaten);
            if(beaten==0)frontier.add(choice.row);
        }
        eligible.sort(Comparator.comparingLong(c->c.row.get("dominatedBy").getAsLong()));
        eligible.forEach(c->ranked.add(c.row));
        if(status==null) {
            status=!eligible.isEmpty()?"STATIC_OK":!unassessed.isEmpty()?"INCONCLUSIVE":stalled?"SEARCH_STALLED":"NO_SOLUTION";
            reason=switch(status) {
                case "STATIC_OK" -> "STATIC_FEASIBILITY";
                case "NO_SOLUTION" -> "EXHAUSTED_DECLARED_VARIANTS_AND_SITES";
                case "INCONCLUSIVE" -> "MISSING_COMPARABLE_MEASUREMENTS";
                default -> "HEURISTIC_SEARCH_EXHAUSTED";
            };
        }
        var result=obj("status",status,"stopReason",reason,"ranking",ranked,"frontier",frontier,
                "objectives",strings(request,"objectives"),"unknown",unknown,"unassessed",unassessed,
                "rejected",rejected,"duplicates",search.duplicates(),"unfinished",unfinished,"work",budget.progress(),
                "scope","declared variants and sites","totalChoices",total);
        if(study!=null)result.add("yieldComparison",study);
        if(!unfinished.isEmpty() && lastFeasible!=null)result.add("lastFeasible",lastFeasible);
        if(frontier.size()==1) {
            var best=frontier.get(0).getAsJsonObject();
            boolean trial=eligible.stream().anyMatch(c->c.order.usesEstimates());
            if(trial || unfinished.isEmpty()) {
                String key=trial?"nextTrial":"selected";
                result.add(key,best.get("candidateId"));
                if(best.has("site")) {
                    var site=best.getAsJsonObject("site");
                    result.add(key+"Site",site.get("id"));
                    if(site.has("anchor"))result.add(key+"Anchor",site.get("anchor"));
                }
            }
        }
        return result;
    }
}

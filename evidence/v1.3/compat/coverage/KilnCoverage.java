import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.history.TrialArchive;
import dev.rsl.sim.Judge;
import dev.rsl.tools.RslApi;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

// Re-evaluate a private copy of the two-case Porcelain recording with the released Java API.
class KilnCoverage {
    static String text(JsonObject row,String field) { return row.has(field)?row.get(field).getAsString():""; }
    static int number(JsonObject row,String key) { return row.has(key)?row.get(key).getAsInt():-1; }
    static List<JsonObject> rows(JsonObject row,String key) {
        return row.has(key)?row.getAsJsonArray(key).asList().stream().map(JsonElement::getAsJsonObject).toList():List.of();
    }
    static void check(boolean condition,Object detail) { if(!condition)throw new AssertionError(detail); }
    static JsonObject page(RslApi api,JsonObject args,String field,JsonArray result)throws Exception {
        var request=args.deepCopy();
        JsonObject first=null;
        do {
            var page=api.execute(field.equals("records")?"trace_read":"design_diagnose",request);
            check(page.has(field)&&page.has("verified")&&page.get("verified").getAsBoolean(),page);
            if(first==null)first=page;
            check(first.get("pageRef").equals(page.get("pageRef"))&&number(page,"offset")==result.size(),field);
            result.addAll(page.getAsJsonArray(field));
            if(page.get("next").isJsonNull())break;
            request.add("pageRef",page.get("pageRef"));
            request.add("offset",page.get("next"));
        } while(true);
        check(result.size()==number(first,"total"),field);
        return first;
    }
    static JsonObject trace(JsonObject args,JsonObject row) {
        return obj("project",args.get("project"),"report",args.get("report"),"view","evidence",
                "evidenceRef",row.get("evidenceRef"),"limit",1);
    }
    static Path isolate(Path source,Path project,Path original,boolean unchanged)throws Exception {
        Path dir=Files.createDirectories(project.resolve("out/runs").resolve(original.getFileName()));
        for(String name:List.of("rsl.toml","rsl.lock"))Files.copy(source.resolve(name),project.resolve(name));
        try(var stream=Files.list(original)) {
            for(var path:stream.filter(Files::isRegularFile).toList()) {
                String name=path.getFileName().toString();
                if(!unchanged&&Set.of("observations.json","report.json","history.rsev","evidence.rsi").contains(name))continue;
                if(name.endsWith(".json")||name.endsWith(".rsbp")||name.endsWith(".rsev")||name.endsWith(".rsi"))
                    Files.copy(path,dir.resolve(name));
            }
        }
        return dir;
    }
    static JsonObject copy(Path source,Path project,String run,String variant)throws Exception {
        Path original=source.resolve("out/runs").resolve(run);
        Path dir=isolate(source,project,original,variant.equals("original"));
        var raw=Json.read(original.resolve("observations.json"));
        if(variant.equals("original"))return raw;
        var samples=raw.getAsJsonArray("spatialSamples");
        var selected=rows(raw,"spatialSamples").stream().filter(row->{
            var p=row.getAsJsonObject("pos");
            return text(row,"trial").equals("case-1")&&number(row,"gt")==241&&text(row,"phase").equals("post")&&
                number(p,"y")==3&&number(p,"z")==-4&&number(p,"x")==focus(variant);
        }).toList();
        check(selected.size()==1,"Porcelain case-1 241 post");
        var cell=selected.getFirst();
        if(variant.startsWith("missing"))samples.remove(cell);
        else {
            cell.addProperty("loaded",false);
            cell.addProperty("blockTicking",false);
            cell.addProperty("entityTicking",false);
            for(String key:List.of("block","state","quantity","stacks","entityCounts"))cell.remove(key);
        }
        replay(original,dir,raw);
        return raw;
    }
    static void replay(Path original,Path dir,JsonObject raw)throws Exception {
        Files.writeString(dir.resolve("observations.json"),Json.GSON.toJson(raw));
        var report=Json.read(original.resolve("report.json"));
        var bp=BlueprintIO.read(dir.resolve("candidate.rsbp"));
        var spec=Json.read(dir.resolve("scenario.json"),Scenario.class);
        var recomputed=new Judge(bp,spec,raw).evaluate();
        recomputed.entrySet().forEach(e->report.add(e.getKey(),e.getValue()));
        report.add("history",TrialArchive.write(dir,raw,null));
        Json.write(dir.resolve("report.json"),report);
    }
    static int focus(String variant) { return variant.equals("missingMiddle")?12:13; }
    static void sites(RslApi api,JsonObject args,JsonObject raw,JsonObject result)throws Exception {
        args.addProperty("section","conditions");
        var conditions=new JsonArray();
        page(api,args,"conditions",conditions);
        var sizes=new JsonObject();
        for(var entry:conditions) {
            var condition=entry.getAsJsonObject();
            if(!text(condition,"name").equals("site"))continue;
            String trial=text(condition,"trial");
            var records=new JsonArray();
            var page=page(api,trace(args,condition),"records",records);
            var original=raw.getAsJsonObject("sitesByTrial").getAsJsonObject(trial);
            check(text(page,"trial").equals(trial)&&text(condition,"basis").endsWith("/sitesByTrial/"+trial),condition);
            check(original.get("chunks").equals(records)&&text(condition,"status").equals(text(original,"status")),condition);
            sizes.addProperty(trial,records.size());
        }
        check(sizes.size()==2,sizes);
        result.add("siteChunks",sizes);
    }
    static void events(RslApi api,JsonObject args,JsonObject raw,JsonObject result)throws Exception {
        args.addProperty("section","metrics");
        var metrics=new JsonArray();
        page(api,args,"metrics",metrics);
        var transport=new JsonArray();
        JsonElement prior=null;
        for(var entry:metrics) {
            var metric=entry.getAsJsonObject();
            if(!text(metric,"kind").equals("transport"))continue;
            var trial=rows(raw,"trials").get(number(metric,"trialIndex"));
            var history=trial.getAsJsonObject("history");
            var expected=new JsonArray();
            for(var row:rows(history,"events"))if(text(row,"kind").equals("move"))expected.add(row);
            var actual=new JsonArray();
            var request=trace(args,metric.getAsJsonObject("relatedEvents"));
            var first=page(api,request,"records",actual);
            check(text(first,"trial").equals(text(trial,"id"))&&actual.equals(expected),first);
            check(text(first,"coverage").equals("RECORDED")&&text(first,"recordKind").equals("history.events"),first);
            if(prior!=null) {
                var other=request.deepCopy();
                other.add("pageRef",prior);
                other.addProperty("offset",1);
                var rejected=api.execute("trace_read",other);
                check(text(rejected,"code").equals("STALE_PAGE"),rejected);
                result.add("crossTrialPage",rejected.get("code"));
            }
            prior=first.get("pageRef");
            request.addProperty("from",8);
            request.addProperty("to",8);
            var simultaneous=new JsonArray();
            page(api,request,"records",simultaneous);
            var operations=new JsonArray();
            var selected=new JsonArray();
            for(var event:expected)if(number(event.getAsJsonObject(),"gt")==8) {
                var row=event.getAsJsonObject();
                selected.add(row);
                operations.add(row.get("operation"));
                check(row.has("fromInstance")&&row.has("toInstance")&&row.has("fromBefore")&&row.has("toAfter"),row);
            }
            check(selected.size()>1&&selected.equals(simultaneous),simultaneous);
            transport.add(obj("trial",trial.get("id"),"pages",actual.size(),"gt8Operations",operations,
                    "sameOrder",true,"coverage",first.get("coverage")));
        }
        check(transport.size()==2,transport);
        result.add("transport",transport);
    }
    static JsonObject inspect(RslApi api,Path source,Path project,String run,String variant)throws Exception {
        var raw=copy(source,project,run,variant);
        var args=obj("project",project.toString(),"report",run,"section","problems","view","explain","limit",7);
        var problems=new JsonArray();
        var headline=page(api,args,"problems",problems);
        var result=obj("case",variant,"verified",headline.get("verified"));
        if(variant.equals("original")) {
            events(api,args,raw,result);
            sites(api,args,raw,result);
        }
        var probes=new JsonArray();
        int attempted=focus(variant)-10;
        boolean checkedConjunction=false,checkedDynamic=false,checkedState=false;
        for(var entry:problems) {
            var row=entry.getAsJsonObject();
            if(!text(row,"trial").equals("case-1"))continue;
            if(number(row,"reportCheckIndex")==1) {
                var read=rows(row,"readSet").getFirst();
                check(row.get("evidenceRef").equals(read.get("evidenceRef"))&&
                        row.getAsJsonObject("object").get("local").equals(read.get("local")),row);
                var samples=new JsonArray();
                page(api,trace(args,row),"records",samples);
                var sample=samples.get(0).getAsJsonObject();
                check(samples.size()==1&&number(sample,"gt")==21&&text(sample,"phase").equals("post")&&
                        number(sample.getAsJsonObject("pos"),"x")==12&&text(sample.getAsJsonObject("state"),"lit").equals("false"),sample);
                checkedState=true;
            }
            if(number(row,"reportCheckIndex")==3) {
                checkedConjunction=true;
                for(var fact:rows(row,"facts"))check(!text(fact,"kind").equals("OBSERVED_ARRIVALS"),fact);
                var second=rows(row,"readSet").getLast();
                check(row.getAsJsonObject("object").get("local").equals(second.get("local")),row.get("object"));
                result.add("activeOperand",second.get("local"));
                if(variant.equals("missingMiddle")) {
                    check(text(second,"coverage").equals("PARTIAL")&&!second.has("evidenceRef"),second);
                    check(!row.has("evidenceRef")&&!row.has("comparison")&&rows(row,"comparisons").getFirst().get("result").getAsBoolean(),row);
                    result.addProperty("missingSingleHasReference",false);
                } else {
                    check(row.get("evidenceRef").equals(second.get("evidenceRef")),row.get("evidenceRef"));
                    var samples=new JsonArray();
                    page(api,trace(args,row),"records",samples);
                    check(samples.size()==1&&number(samples.get(0).getAsJsonObject().getAsJsonObject("pos"),"x")==12,samples);
                }
            }
            if(number(row,"reportCheckIndex")==6&&variant.equals("original")) {
                var both=rows(row,"readSet");
                check(!row.has("evidenceRef")&&both.size()==2&&rows(row.getAsJsonObject("object"),"objects").size()==2,row);
                var positions=new JsonArray();
                for(var read:both) {
                    var samples=new JsonArray();
                    page(api,trace(args,read),"records",samples);
                    positions.add(samples.get(0).getAsJsonObject().getAsJsonObject("pos").get("x"));
                }
                check(positions.toString().equals("[11,13]"),positions);
                result.add("dynamicOperandX",positions);
                checkedDynamic=true;
            }
            for(var read:rows(row,"readSet")) {
                if(!text(read,"op").equals("quantity")||read.getAsJsonArray("local").size()!=attempted)continue;
                check(Objects.equals(row.get("evidenceRef"),read.get("evidenceRef")),row);
                var records=new JsonArray();
                var page=page(api,trace(args,read),"records",records);
                var detail=page.getAsJsonObject("coverageDetail");
                check(number(detail,"requested")==attempted,detail);
                if(!variant.equals("original")) {
                    check(text(page,"coverage").equals("PARTIAL")&&detail.equals(read.get("coverageDetail")),read);
                    check(text(row,"status").equals("INCONCLUSIVE")&&number(detail,"usable")==attempted-1&&number(detail,"gapCount")==1,detail);
                    String reason=variant.startsWith("missing")?"UNSAMPLED":"UNLOADED";
                    var gap=rows(detail,"gaps").getFirst();
                    check(text(gap,"reason").equals(reason)&&gap.get("local").toString().equals("["+focus(variant)+",3,-4]"),gap);
                    check(rows(row,"gaps").stream().anyMatch(g->text(g,"reason").equals(reason)),row.get("gaps"));
                    check(records.size()==(variant.startsWith("missing")?attempted-1:attempted),records);
                } else check(text(page,"coverage").equals("COMPLETE")&&number(detail,"usable")==3,detail);
                probes.add(obj("check",row.get("reportCheckIndex"),"status",row.get("status"),"coverage",page.get("coverage"),
                        "detail",detail,"pages",records.size()));
            }
        }
        check(checkedConjunction&&checkedState&&(!variant.equals("original")||checkedDynamic)&&probes.size()==2,probes);
        result.addProperty("priorSatisfiedClauseUsedForArrivals",false);
        result.addProperty("stateAt21PostLit",false);
        result.add("probes",probes);
        return result;
    }
    static JsonObject signal(RslApi api,Path source,Path project,Path original,String change)throws Exception {
        boolean unchanged=change.equals("late");
        Path dir=isolate(source,project,original,unchanged);
        if(!unchanged) {
            var raw=Json.read(original.resolve("observations.json"));
            var setup=rows(rows(raw,"trials").getFirst(),"setupSamples").getLast();
            check(number(setup,"gt")==0&&text(setup,"phase").equals("post"),setup);
            if(change.equals("missingPort")) {
                check(setup.getAsJsonObject("contacts").has("outB"),setup);
                setup.getAsJsonObject("values").remove("outB");
            } else setup.getAsJsonObject("values").addProperty("outA",15);
            replay(original,dir,raw);
        }
        var args=obj("project",project.toString(),"report",dir.getFileName().toString(),
                "section","problems","view","explain","limit",7);
        var problems=new JsonArray();
        page(api,args,"problems",problems);
        var row=problems.asList().stream().map(JsonElement::getAsJsonObject)
                .filter(p->number(p,"reportCheckIndex")== (unchanged?6:1)).findFirst().orElseThrow();
        String port=change.equals("shortCircuit")?"outA":"outB";
        check(text(row.getAsJsonObject("object"),"port").equals(port),row.get("object"));
        var active=rows(row,"readSet").getLast();
        var result=obj("case",change,"port",port,"stage",row.get("stage"),"status",row.get("status"));
        if(change.equals("missingPort")) {
            check(!row.has("evidenceRef")&&!active.has("evidenceRef")&&text(active,"coverage").equals("PARTIAL"),active);
            result.add("detail",active.get("coverageDetail"));
            return result;
        }
        check(row.get("evidenceRef").equals(active.get("evidenceRef")),active);
        var request=trace(args,row);
        if(unchanged) {request.addProperty("from",8);request.addProperty("to",10);}
        var records=new JsonArray();
        var evidence=page(api,request,"records",records);
        result.add("recordKind",evidence.get("recordKind"));
        var levels=new JsonArray();
        for(var entry:records) {
            var record=entry.getAsJsonObject();
            var projected=record.getAsJsonObject("values");
            check(record.has("sourceIndex")&&projected.size()==1&&projected.has(port),record);
            levels.add(obj("gt",record.get("gt"),"phase",record.get("phase"),"value",projected.get(port)));
        }
        if(unchanged) {
            check(number(row.getAsJsonObject("time"),"expectedGt")==8&&number(row.getAsJsonObject("time"),"observedGt")==10,row.get("time"));
            check(number(levels.get(0).getAsJsonObject(),"value")==0&&number(levels.get(levels.size()-1).getAsJsonObject(),"value")==15,levels);
        } else check(text(evidence,"recordKind").equals("setupSamples")&&rows(row,"readSet").size()==1&&levels.size()==1,levels);
        result.add("levels",levels);
        return result;
    }
    public static void main(String[] args)throws Exception {
        Path source=Path.of(args[0]).toRealPath();
        Path out=Files.createTempDirectory(Path.of(args[2]),"kiln-").toRealPath();
        System.out.println(out);
        try(var scope=Semantics.use(Semantics.V3);var api=new RslApi()) {
            var results=new JsonArray();
            for(String variant:List.of("original","missing","unloaded","missingMiddle")) {
                var result=inspect(api,source,out.resolve(variant),args[1],variant);
                results.add(result);
                System.out.println(result);
            }
            var summary=obj("sourceRun",args[1],"results",results);
            if(args.length==5)try(var legacy=Semantics.use(Semantics.V2)) {
                var signals=new JsonArray();
                var original=Path.of(args[4]).toRealPath();
                for(String change:List.of("late","shortCircuit","missingPort"))
                    signals.add(signal(api,Path.of(args[3]),out.resolve(change),original,change));
                summary.addProperty("signalRun",original.getFileName().toString());
                summary.add("signals",signals);
                System.out.println(signals);
            }
            Json.write(out.resolve("coverage.json"),summary);
        }
    }
}

package dev.rsl.sim;

import com.google.gson.*;
import dev.rsl.core.*;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.*;

public class Boundary {
    static final JsonObject results = new JsonObject();
    static void run(Path dir,String name,String expected) throws Exception {
        var bp=BlueprintIO.read(BlueprintIO.forEvidence(dir));
        var spec=Json.read(dir.resolve("scenario.json"),Scenario.class);
        var raw=Json.read(dir.resolve("observations.json"));
        var actual=raw.getAsJsonArray("trials").get(0).getAsJsonObject();
        if(name.equals("injection"))raw.getAsJsonArray("injections").get(0).getAsJsonObject().addProperty("count",0);
        if(name.equals("site"))raw.getAsJsonObject("site").addProperty("status","FAIL");
        if(name.equals("runner"))raw.addProperty("advancedGt",0);
        for(var element:actual.getAsJsonArray("samples")) {
            var row=element.getAsJsonObject();
            int t=row.get("gt").getAsInt();boolean post="post".equals(row.get("phase").getAsString());
            var v=row.getAsJsonObject("values");
            switch(name) {
                case "none" -> v.addProperty("outB",0);
                case "phase" -> {if(t==8 && post || t>8)v.addProperty("outB",15);}
                case "missing" -> {if(t==8)v.remove("outB");}
                case "interval" -> {if(t==2)v.remove("outB");if(t>=6)v.addProperty("outB",15);}
                case "deadline" -> {if(t==9)v.remove("outB");}
            }
        }
        var judge=new Judge(bp,spec,raw).collectExplanations();
        var report=judge.evaluate();
        var facts=judge.explanations();
        if(!report.equals(new Judge(bp,spec,raw).evaluate()))throw new AssertionError("changed verdict");
        var row=facts.getAsJsonArray("problems").get(0).getAsJsonObject();
        var time=row.getAsJsonObject("time");
        if (!row.get("code").getAsString().equals(expected)) throw new AssertionError(row);
        if (name.equals("interval") && (time.has("firstViolationGt")
                || time.get("earliestGt").getAsInt()!=2 || time.get("latestGt").getAsInt()!=6))
            throw new AssertionError(time);
        if (name.equals("phase") && !"post".equals(time.get("observedPhase").getAsString()))
            throw new AssertionError(time);
        if (name.equals("missing") && !row.get("status").getAsString().equals("INCONCLUSIVE"))
            throw new AssertionError(row);
        results.add(name, obj("runId",raw.get("runId"),"status",report.get("status"),
                "diagnostic",row.get("code"),"responsibility",row.get("responsibility"),"time",time,
                "sameWithAndWithoutExplanation",true));
    }
    static void cursor(Blueprint bp) throws Exception {
        var reader=new AssertionRead(bp,new ActionValues(bp));
        reader.eventsComplete(true);reader.setup(false);
        var trace=new ReadTrace();
        reader.observeWith(trace);
        var event=obj("seq",1,"stage","timeline","phase","tick","gt",3,"kind","power","port","outB",
                "before",0,"after",15,"afterValues",obj("outA",15));
        reader.event(event);
        var query=obj("op","atEvent","event",obj("op","rise","port","outB"),"signal",obj("op","value","port","outA"));
        trace.begin(4);
        var first=reader.evaluateEventually(obj("op","||","left",obj("op","const","value",true),"right",query),4,"post");
        var summary=obj("first",first.status(),"readsBeforeSecond",trace.reads.size(),"branches",trace.branches.size(),
                "firstMatchedSeq",first.matchedSeq(),"firstQueries",first.queries().size());
        if(!first.status().equals("PASS") || first.matchedSeq()!=null || !trace.reads.isEmpty() || trace.branches.size()!=1)
            throw new AssertionError(summary);
        var second=reader.evaluateEventually(query,4,"post");
        summary.addProperty("next",second.status());
        summary.addProperty("nextMatchedSeq",second.matchedSeq());
        if(!second.status().equals("PASS") || !Integer.valueOf(1).equals(second.matchedSeq()))throw new AssertionError(summary);
        results.add("shortCircuit",summary);
    }
    public static void main(String[] args) throws Exception {
        Path twin=Path.of(args[0],"preview","twin-fail.rsbp.files");
        run(twin,"none","NO_EDGE");
        run(twin,"phase","TIMING_PHASE");
        run(twin,"missing","MISSING_DATA");
        run(twin,"interval","TIMING_INTERVAL");
        run(twin,"deadline","TIMING_DEADLINE");
        run(twin,"site","SITE_FAIL");
        run(twin,"runner","TICK_USAGE");
        cursor(BlueprintIO.read(BlueprintIO.forEvidence(twin)));
        if(args.length>2)run(Path.of(args[2]),"injection","INJECTION_READBACK");
        Files.writeString(Path.of(args[1]),Json.GSON.toJson(results)+"\n",StandardOpenOption.CREATE_NEW);
        System.out.println(results.keySet());
    }
}

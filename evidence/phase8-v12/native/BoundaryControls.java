package dev.rsl.sim;

import com.google.gson.*;
import dev.rsl.core.*;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Re-evaluate controlled event streams and feedback timings in memory, preserving the native records. */
public final class BoundaryControls {
    private record Input(Blueprint bp, Scenario spec, Scenario.Trial plan, JsonObject raw, JsonObject actual) {}
    private static Input read(Path folder) throws Exception {
        var spec=Json.read(folder.resolve("scenario.json"),Scenario.class);
        var raw=Json.read(folder.resolve("observations.json"));
        return new Input(BlueprintIO.read(folder.resolve("candidate.rsbp")),spec,spec.trials().getFirst(),
                raw,raw.getAsJsonArray("trials").get(0).getAsJsonObject());
    }
    private static void require(boolean ok,Object detail) {
        if(!ok)throw new AssertionError(detail);
    }
    private static JsonObject evaluate(Input in,JsonObject actual,boolean events,int gt,String mode,
                                       int width,JsonObject expression,String expected,int at) {
        var test=new Scenario.Check(gt,mode,width,expression,in.plan.checks().getLast().source());
        var checker=new TrialChecks(in.bp,in.plan,in.raw,actual,new ActionValues(in.bp),events);
        var result=checker.evaluate(test);
        var detail=result.detail().deepCopy();
        detail.remove("source");
        require(expected.equals(result.status().name()) && detail.get("evaluatedGt").getAsInt()==at,detail);
        return detail;
    }
    private static JsonObject history(Input in) {
        var action=in.plan.actions().stream().filter(a->a.kind().equals("evaluate")).findFirst().orElseThrow();
        var values=new ActionValues(in.bp);
        var request=values.capture(action,name->15);
        require(request.get("status").getAsString().equals("ERROR") &&
                request.get("message").getAsString().contains("TEST_PHASE"),request);
        var data=action.data().deepCopy();
        data.addProperty("phase","post");
        values=new ActionValues(in.bp);
        values.sample(0,"post",Map.of("inA",15));
        var closed=values.capture(new Scenario.Action(0,action.kind(),action.port(),data,action.source()),name->15);
        require(closed.get("status").getAsString().equals("OK") && closed.get("value").getAsBoolean(),closed);
        return obj("open",request,"closed",closed);
    }
    private static JsonObject high(Input in,Set<Integer> low) {
        var actual=in.actual.deepCopy();
        for(var entry:actual.getAsJsonArray("samples")) {
            var sample=entry.getAsJsonObject();
            int gt=sample.get("gt").getAsInt();
            if(!"post".equals(sample.get("phase").getAsString()) || gt>4)continue;
            sample.getAsJsonObject("values").addProperty("outA",gt==0||low.contains(gt)?0:15);
        }
        return evaluate(in,actual,true,0,"always",4,obj("op","value","port","outA"),
                low.isEmpty()?"PASS":"FAIL",low.isEmpty()?4:Collections.min(low));
    }
    private static JsonObject transitions(Input in) {
        var signal=obj("op","singleRise","port","outA","tick",8);
        var varied=in.actual.deepCopy();
        var rebuilt=new JsonArray();
        for(var entry:varied.getAsJsonArray("events")) {
            var e=entry.getAsJsonObject();
            e.addProperty("seq",rebuilt.size()+1);
            rebuilt.add(e);
            if(!"outA".equals(e.has("port")?e.get("port").getAsString():null)
                    || !"power".equals(e.get("kind").getAsString()) || e.get("gt").getAsInt()!=8)continue;
            var flip=e.deepCopy();
            flip.addProperty("seq",rebuilt.size()+1);
            flip.add("before",e.get("after"));flip.add("after",e.get("before"));
            flip.add("beforeValues",e.get("afterValues"));flip.add("afterValues",e.get("beforeValues"));
            rebuilt.add(flip);
            var again=e.deepCopy();
            again.addProperty("seq",rebuilt.size()+1);
            rebuilt.add(again);
        }
        varied.add("events",rebuilt);
        require(varied.get("samples").equals(in.actual.get("samples")),"samples changed");
        require(rebuilt.size()==in.actual.getAsJsonArray("events").size()+2,"expected one native rise");
        return obj("sameBoundaries",true,
                "single",evaluate(in,in.actual,true,8,"instant",0,signal,"PASS",8),
                "riseFallRise",evaluate(in,varied,true,8,"instant",0,signal,"FAIL",8),
                "noSubscription",evaluate(in,in.actual,false,8,"instant",0,signal,"INCONCLUSIVE",8));
    }
    private static JsonObject adjacent(Input in) {
        var query=obj("op","atEvent","event",obj("op","rise","port","inA"),
                "signal",obj("op","value","port","inA"));
        var varied=in.actual.deepCopy();
        for(var entry:varied.getAsJsonArray("events")) {
            var event=entry.getAsJsonObject();
            if(event.has("afterValues"))event.getAsJsonObject("afterValues").remove("inA");
        }
        return obj("native",evaluate(in,in.actual,true,0,"instant",0,query,"PASS",0),
                "missingAdjacent",evaluate(in,varied,true,0,"instant",0,query,"INCONCLUSIVE",0));
    }
    private static JsonObject drive(Input in,int highAt,int window,int wait) throws Exception {
        var t=in.plan;
        var checks=new ArrayList<>(t.checks());
        var first=checks.getFirst();
        var instructions=in.spec.dependencies().getAsJsonObject("inputPolicy").getAsJsonObject("trials")
                .getAsJsonObject(t.id()).getAsJsonObject("script").getAsJsonArray("timeline");
        boolean timed=first.mode().equals("eventually");
        if(timed)checks.set(0,new Scenario.Check(first.gt(),first.mode(),window,first.expression(),first.source()));
        else instructions.get(2).getAsJsonObject().addProperty("wait",wait);
        var current=new Scenario.Trial(t.id(),t.warmup(),t.duration(),t.actions(),checks);
        var script=new TrialScript(in.bp,in.spec,current,new ActionValues(in.bp));
        var points=new LinkedHashMap<String,Integer>();
        points.put("start",0);
        var effects=new TrialScript.Effects(){
            public TrialScript.Position perform(Scenario.Action action) {
                require(action.kind().equals("drive"),action);
                points.put(action.port(),action.data().get("value").getAsInt());
                return new TrialScript.Position(action.gt(),0);
            }
            public JsonObject history(){return null;}
        };
        for(int stage=0;stage<2;stage++) {
            if(stage==1)script.timeline();
            int bound=stage==0?t.warmup():Math.max(t.duration(),wait+1);
            for(int gt=0;!script.done()&&gt<=bound;gt++) {
                points.put("arrival",stage==1&&gt>=highAt?15:0);
                for(boolean post:List.of(false,true)) {
                    script.sample(gt,post?"post":"pre",Map.copyOf(points));
                    script.run(gt,post,effects);
                }
            }
            require(script.done(),script.checkpoint());
        }
        var resolved=script.resolved();
        int drive=resolved.actions().getLast().gt();
        int last=resolved.checks().getLast().gt();
        int expected=timed?Math.min(window,highAt)+1:Math.max(wait,1);
        var outcome=obj("highAt",highAt,"window",window,"wait",wait,
                "nextDriveGt",drive,"nextCheckGt",last,"feedback",script.feedback());
        require(drive==expected && last==expected+1,outcome);
        if(timed)require(script.feedback().getFirst().get("outcome").getAsString()
                .equals(highAt>window?"TIMEOUT":"MATCH"),outcome);
        return outcome;
    }
    /** Reorder a shared event and a later state clause without changing their start position. */
    private static JsonObject parallel(Input in,boolean reverse) throws Exception {
        var checks=new ArrayList<Scenario.Check>();
        var actual=in.plan.checks();
        for(int number:reverse?List.of(7,4,3,8):List.of(3,4,7,8)) {
            var original=actual.get(number);
            checks.add(new Scenario.Check(0,"eventually",number==8?0:5,original.expression(),original.source()));
        }
        var program=in.spec.dependencies().getAsJsonObject("inputPolicy").getAsJsonObject("trials")
                .getAsJsonObject(in.plan.id()).getAsJsonObject("script");
        program.add("timeline",Json.GSON.toJsonTree(List.of(obj("checks",List.of(0,1,2)),obj("checks",List.of(3)))));
        var plan=new Scenario.Trial(in.plan.id(),0,5,List.of(),checks);
        var script=new TrialScript(in.bp,in.spec,plan,new ActionValues(in.bp));
        var history=obj("gt",5,"samples",new JsonArray(),"gaps",new JsonArray(),"events",new JsonArray(),"facts",new JsonArray());
        var facts=history.getAsJsonArray("facts");
        for(var row:in.actual.getAsJsonObject("history").getAsJsonArray("facts")) {
            var fact=row.getAsJsonObject().deepCopy();
            if(!fact.has("alias") || !fact.get("alias").getAsString().equals("guest"))continue;
            if(fact.has("by")&&!fact.get("by").getAsString().equals("point"))continue;
            int tick=switch(fact.get("kind").getAsString()) {
                case "injected" -> 0;
                case "entered" -> 1;
                case "killedIn" -> 3;
                default -> -1;
            };
            if(tick<0)continue;
            fact.addProperty("gt",tick);
            fact.addProperty("seq",facts.size()+1);
            fact.addProperty("phase",tick==0?"action":"tick");
            facts.add(fact);
        }
        require(facts.size()==3,facts);
        var effects=new TrialScript.Effects() {
            public TrialScript.Position perform(Scenario.Action action) {throw new AssertionError(action);}
            public JsonObject history(){return history;}
        };
        var holder=in.raw.getAsJsonArray("spatialSamples").get(0).getAsJsonObject().deepCopy();
        for(int gt=0;gt<=5;gt++) {
            for(var fact:facts)if(fact.getAsJsonObject().get("gt").getAsInt()==gt)script.event(fact.getAsJsonObject());
            history.getAsJsonArray("samples").add(obj("gt",gt,"phase","post","seq",script.sequence()));
            for(boolean post:List.of(false,true)) {
                String phase=post?"post":"pre";
                var sample=holder.deepCopy();
                sample.addProperty("gt",gt);
                sample.addProperty("phase",phase);
                sample.addProperty("block",gt==5?"minecraft:barrel":"minecraft:air");
                script.spatial(gt,phase,sample);
                script.sample(gt,phase,Map.of());
                script.run(gt,post,effects);
            }
        }
        var rows=script.feedback();
        require(rows.size()==4 && script.done(),rows);
        for(var row:rows) {
            int index=row.get("check").getAsInt();
            boolean state=index==(reverse?0:2);
            require(row.get("gt").getAsInt()==(index==3||state?5:1),rows);
            if(index==3)require(row.get("outcome").getAsString().equals("TIMEOUT")
                    && row.get("cursorSeq").getAsInt()==3 && row.get("eventStartGt").getAsInt()==5,rows);
            else if(!state)require(row.get("matchedSeq").getAsInt()==2,rows);
        }
        return obj("stateFirst",reverse,"feedback",rows);
    }
    public static void main(String[] args) throws Exception {
        var root=Path.of(args[0]);
        var chapter=read(root.resolve("chapter"));
        var output=obj("kind","controlled-replay",
                "T08",history(read(root.resolve("prefix"))),
                "T09",List.of(drive(read(root.resolve("sample")),0,0,0),drive(read(root.resolve("sample")),0,0,3)),
                "T10",obj("highNextFour",high(chapter,Set.of()),"lowAt2And4",high(chapter,Set.of(2,4))),
                "T11",List.of(drive(read(root.resolve("early01")),3,8,0),drive(read(root.resolve("early01")),8,8,0),
                        drive(read(root.resolve("early01")),0,0,0),drive(read(root.resolve("early01")),1,0,0)),
                "T12",List.of(parallel(read(root.resolve("passage02")),false),parallel(read(root.resolve("passage02")),true)),
                "T14",transitions(chapter),"T17",adjacent(chapter));
        Json.write(root.resolve("controls.json"),output);
        System.out.println("PASS "+output.keySet());
    }
}

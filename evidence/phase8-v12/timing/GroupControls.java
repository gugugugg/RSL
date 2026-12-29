package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.sim.Judge;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Verify aggregation using the same judgments as the native timing cases. */
public final class GroupControls {
    private record Member(Scenario spec,JsonObject report) {}
    private static final JsonArray controls=new JsonArray();

    private static Member read(Path root,String caseName,boolean damageInput) throws Exception {
        Path dir;
        try(var search=Files.walk(root.resolve(caseName))) {
            dir=search.filter(f->f.getFileName().toString().equals("observations.json")).findFirst().orElseThrow().getParent();
        }
        var spec=Json.read(dir.resolve("scenario.json"),Scenario.class);
        var report=Json.read(dir.resolve("report.json"));
        if(damageInput) {
            var raw=Json.read(dir.resolve("observations.json"));
            var trial=raw.getAsJsonArray("trials").get(0).getAsJsonObject();
            trial.getAsJsonArray("driveReadbacks").get(1).getAsJsonObject().addProperty("contact",0);
            report=new Judge(BlueprintIO.read(dir.resolve("candidate.rsbp")),spec,raw).evaluate();
        }
        return new Member(spec,report);
    }

    private static JsonObject leaf(int index) {return obj("member",index);}
    private static JsonObject node(String kind,JsonObject... children) {return obj(kind,List.of(children));}
    private static void expect(JsonObject rule,String status,int pending,Member... items) {
        var groupItems=new ArrayList<Acceptance.Member>();
        var statuses=new ArrayList<String>();
        var reports=new JsonArray();
        for(var item:items) {
            groupItems.add(new Acceptance.Member("case"+groupItems.size(),item.spec));
            reports.add(item.report);
            statuses.add(item.report.has("status")?item.report.get("status").getAsString():"MEASURE");
        }
        var group=new Acceptance.Group("controls","controls",rule,groupItems);
        var result=obj("members",reports);
        Simulations.complete(result,group,statuses);
        String actual=result.has("status")?result.get("status").getAsString():result.get("kind").getAsString();
        var gaps=result.getAsJsonArray("unexecuted");
        if(!status.equals(actual) || gaps.size()!=pending || result.get("complete").getAsBoolean()!=(pending==0))
            throw new AssertionError(rule+" "+statuses+" -> "+actual+" "+gaps);
        for(var e:gaps) {
            var row=e.getAsJsonObject();
            var i=row.get("member").getAsInt();
            if(!group.members().get(i).role().equals(row.get("role").getAsString()) ||
                    !items[i].report.get("runId").equals(row.get("runId")))throw new AssertionError(row);
        }
        if(result.getAsJsonArray("members").size()!=items.length)throw new AssertionError("Lost alternative");
        controls.add(obj("rule",rule,"members",statuses,"status",actual,"complete",result.get("complete"),
                "unexecuted",gaps,"measurementOnly",result.get("measurementOnly")));
    }

    public static void main(String[] args)throws Exception {
        Path root=Path.of(args[0]);
        Member pass=read(root,"looser",false),fail=read(root,"tighter",false),measure=read(root,"measurement",false);
        Member invalid=read(root,"looser",true),unknown=read(root,"untriggered",false);
        var all=node("all",leaf(0),leaf(1));
        var any=node("any",leaf(0),leaf(1));
        expect(all,"ERROR",1,fail,invalid);
        expect(all,"ERROR",1,invalid,fail);
        expect(all,"FAIL",0,fail,pass);
        expect(all,"FAIL",0,unknown,fail);
        expect(all,"INCONCLUSIVE",0,unknown,pass);
        expect(all,"MEASURE",0,measure,measure);
        expect(all,"PASS",0,pass,measure);
        expect(any,"PASS",0,fail,pass);
        expect(any,"PASS",0,invalid,pass);
        expect(any,"INCONCLUSIVE",0,unknown,fail);
        expect(node("all",any,leaf(2)),"FAIL",0,invalid,pass,fail);
        expect(node("all",any,leaf(2)),"ERROR",1,fail,pass,invalid);
        if(!"FAIL".equals(Acceptance.verdict(all,List.of("FAIL","ERROR"),false)))
            throw new AssertionError("Legacy precedence changed");
        Json.write(Path.of(args[1]),obj("controls",controls,"phase2FailAndError","FAIL"));
        System.out.println("Verified "+controls.size()+" grouped judgments and legacy precedence");
    }
}

import dev.rsl.core.Json;
import dev.rsl.core.Blueprint;
import dev.rsl.core.BlueprintIO;
import dev.rsl.core.Pos;
import dev.rsl.core.Scenario;
import dev.rsl.sim.RouteCheck;
import java.nio.file.*;
import java.util.*;

/** Recompute assertions against the frozen route fixtures and recorded level samples. */
public class ReviewWaves {
    record Material(String block, Map<String,String> state, String owner) {}

    static Map<Pos,Material> cells(Blueprint bp) {
        var result=new HashMap<Pos,Material>();
        for(var c:bp.cells()) {
            var value=new Material(c.block(),c.state(),c.owner());
            if(!Blueprint.MAIN.equals(c.part()) || result.put(c.pos(),value)!=null)
                throw new IllegalStateException("Unexpected route cell "+c.pos());
        }
        return result;
    }

    static void physical(Path fixtures, Blueprint parent, Blueprint child, String run, String network) throws Exception {
        var before=fixtures.resolve("baseline");
        var after=fixtures.resolve("retested");
        for(String name:List.of("ports.tsv","sweep.tsv","interference.tsv"))
            if(Files.mismatch(before.resolve(name),after.resolve(name))!=-1)
                throw new IllegalStateException("Changed "+name);
        var origin=parent.metadata().getAsJsonObject("crossbar");
        var route=child.metadata().getAsJsonObject("crossbar");
        var feedback=route.getAsJsonObject("feedback");
        String net=network.substring(network.lastIndexOf('.')+1);
        if(!parent.candidateId().equals(feedback.get("parentId").getAsString()) ||
           !run.equals(feedback.get("runId").getAsString()) || !net.equals(feedback.get("net").getAsString()) ||
           !origin.get("fixed").equals(route.get("fixed")) || !parent.ports().equals(child.ports()))
            throw new IllegalStateException("Changed array boundary or feedback");
        var fixed=Set.of(Json.GSON.fromJson(origin.get("fixed"),Pos[].class));
        var left=cells(parent);
        var right=cells(child);
        var changed=new TreeSet<>(left.keySet());
        changed.addAll(right.keySet());
        changed.removeIf(p->Objects.equals(left.get(p),right.get(p)));
        for(var pos:changed)for(var m:List.of(left,right)) {
            var cell=m.get(pos);
            if(fixed.contains(pos) || cell!=null && (!net.equals(cell.owner()) || Blueprint.RESERVED.equals(cell.block())))
                throw new IllegalStateException("Unrelated or fixed cell changed at "+pos);
        }
        var reported=new HashSet<Pos>();
        for(String row:Files.readAllLines(after.resolve("changes.tsv")).stream().skip(1).toList()) {
            var f=row.split("\t");
            var p=new Pos(Integer.parseInt(f[0]),Integer.parseInt(f[1]),Integer.parseInt(f[2]));
            if(!reported.add(p) || !net.equals(f[5]))throw new IllegalStateException("Unexpected edit "+row);
        }
        if(changed.isEmpty() || !changed.equals(reported))throw new IllegalStateException("Different physical edits");
        System.out.println(Json.obj("scope","physical","runId",run,"parentId",parent.candidateId(),
            "candidateId",child.candidateId(),"network",network,"fixed",fixed.size(),"ports",parent.ports().size(),
            "sweep",left.values().stream().filter(c->Blueprint.RESERVED.equals(c.block())).count(),
            "changedCells",changed));
    }

    public static void main(String... args) throws Exception {
        var root=Path.of(args[0]);
        var records=Json.read(Path.of(args[1]));
        boolean single=args.length==3 && args[2].equals("--river16");
        for(String name:single?List.of("river16"):List.of("river16","river10")) {
            var item=records.getAsJsonObject(name);
            var fixtures=root.resolve(name).resolve("fixtures");
            var spec=Json.read(fixtures.resolve("baseline/spec.json"),Scenario.class);
            var parent=BlueprintIO.read(root.resolve(name).resolve("parent/candidate.rsbp"));
            var child=BlueprintIO.read(root.resolve(name).resolve("child/candidate.rsbp"));
            spec.requireCompatible(parent);
            spec.requireCompatible(child);
            physical(fixtures,parent,child,item.getAsJsonArray("attempts").get(0).getAsJsonObject().get("runId").getAsString(),
                     item.get("authorizedNetwork").getAsString());
            for(var row:item.getAsJsonArray("attempts")) {
                var a=row.getAsJsonObject();
                var source=root.resolve(name).resolve(a.get("runId").getAsString());
                var fixture=fixtures.resolve(a.get("stage").getAsString().equals("reproduce")?"baseline":"retested");
                var review=RouteCheck.verifyRun(source,fixture,spec);
                if(!review.equals(a.get("waveformReview")))throw new IllegalStateException(review.toString());
                System.out.println(review);
            }
        }
        if(args.length>2 && !single) {
            var historical=Path.of(args[2]);
            for(String name:new String[]{"array16","array16-repaired","alternate16","alternate16-repaired"}) {
                var fixture=historical.resolve("fixtures").resolve(name);
                var spec=Json.read(fixture.resolve("spec.json"),Scenario.class);
                var review=RouteCheck.readHistory(historical.resolve(name),fixture,spec);
                if(!"history-only".equals(review.get("scope").getAsString()))throw new IllegalStateException(name);
                System.out.println(review);
            }
        }
    }
}

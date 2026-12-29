import dev.rsl.core.*;
import dev.rsl.compiler.RslCompiler;
import dev.rsl.profile.TargetProfile;
import dev.rsl.sim.Judge;
import com.google.gson.*;
import java.nio.file.*;
import java.util.*;

/** Re-run from source and exercise the same Scenario compatibility and obligation merge as a retest. */
public class Replacement {
    private static RslCompiler load(String contents,TargetProfile profile) {
        return new RslCompiler(Map.of("src/switch.rsl",contents),profile);
    }
    private static void require(boolean ok,String reason) {
        if(!ok)throw new IllegalStateException(reason);
    }
    static List<Integer> windows(JsonArray checks,String scope,String operation,String field) {
        var result=new ArrayList<Integer>();
        for(var item:checks) {
            var row=item.getAsJsonObject();
            if(!scope.equals(row.get("scope").getAsString()) || !operation.equals(row.get("operation").getAsString()))continue;
            var details=operation.equals("transfer")?row.getAsJsonObject("protocol"):row;
            result.add(details.get(field).getAsInt());
        }
        return result;
    }
    static List<Pos> reservations(Blueprint bp) {
        return bp.cells().stream().filter(c->c.block().equals(Blueprint.RESERVED)).map(Blueprint.Cell::pos).toList();
    }
    static JsonObject changeUpstream(Path folder,Path network) throws Exception {
        var profile=TargetProfile.read(folder.resolve("profile.json"));
        var initial=BlueprintIO.read(folder.resolve("candidate.rsbp"));
        var original=Json.read(folder.resolve("scenario.json"),Scenario.class);
        var raw=Json.read(folder.resolve("observations.json"));
        var previous=Json.read(folder.resolve("report.json"));
        require(previous.get("status").getAsString().equals("PASS") &&
                previous.get("runId").equals(raw.get("runId")) &&
                initial.candidateId().equals(raw.get("candidateId").getAsString()),"unverified initial wiring");
        String source=Files.readString(network);
        var name=original.target().substring(original.target().lastIndexOf('.')+1);
        // The public start/finish contacts stay in place. Alter the sender and route through an extra buffer.
        String connector="connect emitter.out -> detector.inp";
        int start=source.indexOf("machine "+name+" {");
        int end=source.indexOf("}",start);
        String body=source.substring(start,end).replace("place Buffer() as emitter","place Buffer(lag=2rt) as emitter")
                .replaceFirst(connector+"[^\\n]*","place Buffer() as step at (0,0,5)\n"+
                        "    connect emitter.out -> step.inp auto\n    connect step.out -> detector.inp auto");
        var module=source.substring(0,source.indexOf("machine Chain"))+body+"}\n";
        var changed=load(module,profile).compile(name).blueprint();
        original.requireCompatible(changed);
        require(!initial.candidateId().equals(changed.candidateId()),"changed candidate must have a new identity");
        require(changed.cells().stream().anyMatch(c->c.owner().equals("step")),"relay not installed");
        String reason="";
        try { new Judge(changed,original,raw).evaluate(); }
        catch(IllegalArgumentException err) { reason=err.getMessage(); }
        require(reason.contains("Mismatched candidateId"),"reused initial observations "+reason);
        return Json.obj("initialCandidate",initial.candidateId(),"recordedRun",raw.get("runId"),
                "specId",original.specId(),"rewiredCandidate",changed.candidateId(),"rejection",reason,
                "beforeCellCount",initial.cells().size(),"afterCellCount",changed.cells().size());
    }
    public static void main(String[] args) throws Exception {
        var profile=TargetProfile.read(Path.of(args[0]));
        String old=Files.readString(Path.of(args[1]));
        String next=old.replace("using North","using South");
        var untested=load(old.substring(0,old.indexOf("environment Lab")),profile);
        var base=untested.compile("Shelf").blueprint();
        var before=load(old,profile);
        var bp=before.compile("Shelf").blueprint();
        var first=before.scenario("First",bp);
        var second=before.scenario("Second",bp);
        require(untested.entries("testbench").isEmpty() && before.entries("testbench").size()==2,"test association");
        require(base.cells().equals(bp.cells()) && base.ports().equals(bp.ports()),"adding tests changed construction");
        require(!first.specId().equals(second.specId()),"lost independent tests");
        var after=load(next,profile);
        var replacement=after.compile("Shelf").blueprint();
        first.requireCompatible(replacement);
        second.requireCompatible(replacement);
        require(!replacement.candidateId().equals(bp.candidateId()),"physical variants were merged");
        var prior=first.obligations(bp);
        var merged=first.obligations(replacement);
        var oldLimits=windows(prior,"IMPLEMENTATION","transfer","latestGt");
        var active=windows(merged,"IMPLEMENTATION","transfer","latestGt");
        var limits=windows(merged,"ACCEPTANCE","transfer","latestGt");
        var deadlines=windows(merged,"ACCEPTANCE","latency","limitGt");
        require(oldLimits.equals(List.of(4)) && active.equals(List.of(6)), "private transfer "+oldLimits+" -> "+active);
        require(limits.equals(List.of(8)) && deadlines.equals(List.of(9)),"old requirements "+limits+" "+deadlines);
        require(reservations(bp).equals(List.of(new Pos(1,1,-1))) &&
                reservations(replacement).equals(List.of(new Pos(1,1,1))),"wrong private clearance");
        var hidden=load(next.replace("as result","as masked").replace("command,result","command,masked"),profile)
                .compile("Shelf").blueprint();
        String rejection="";
        try { first.requireCompatible(hidden); }
        catch(IllegalArgumentException err) { rejection=err.getMessage(); }
        require(rejection.contains("MISSING_PORT") && rejection.contains("result"),"old measured port disappeared "+rejection);
        var restated=load(next.replace("<= 9gt","<= 14gt"),profile).compile("Shelf").blueprint();
        var changed=first.obligations(restated);
        require(windows(changed,"ACCEPTANCE","latency","limitGt").equals(List.of(9)) &&
                windows(changed,"CALLER","latency","limitGt").equals(List.of(14)),"relaxed retest lost its original deadline");
        var result=Json.obj("unaccompanied",base.candidateId(),"tests",before.entries("testbench"),
                "first",first.specId(),"second",second.specId(),"oldCandidate",bp.candidateId(),
                "replacement",replacement.candidateId(),"oldPrivateGt",oldLimits,"activePrivateGt",active,
                "before",reservations(bp),"after",reservations(replacement),"originalGuaranteeGt",limits,
                "originalCallerGt",deadlines,"revisedCallerGt",windows(changed,"CALLER","latency","limitGt"),
                "missingPort",rejection);
        if(args.length==4) result.add("changedUpstream",changeUpstream(Path.of(args[3]),
                Path.of(args[1]).resolveSibling("connector.rsl")));
        Json.write(Path.of(args[2]),result);
        System.out.println(result);
    }
}

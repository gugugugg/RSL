package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.route.WorkBudget;
import dev.rsl.history.TrialArchive;
import dev.rsl.sim.Judge;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Local V3 controls. Write only to a distinct diagnostic directory inside the disposable project. */
public final class ObservationFault {
    private static Blueprint reverseWrite(Blueprint source,String symbol,JsonObject edit) {
        var logic=source.metadata().getAsJsonObject("logic");
        var node=logic.getAsJsonArray("nodes").asList().stream().map(JsonElement::getAsJsonObject)
                .filter(n->"register".equals(n.get("op").getAsString())&&symbol.equals(n.get("name").getAsString()))
                .findFirst().orElseThrow();
        var reg=logic.getAsJsonArray("registers").asList().stream().map(JsonElement::getAsJsonObject)
                .filter(r->r.get("old").equals(node.get("id"))).findFirst().orElseThrow();
        var point=reg.getAsJsonArray("storage");
        var storage=new Pos(point.get(0).getAsInt(),point.get(1).getAsInt(),point.get(2).getAsInt());
        var cells=new ArrayList<>(source.cells());
        int changed=0;
        for(int i=0;i<cells.size();i++) {
            var c=cells.get(i);
            if(!c.block().equals("minecraft:comparator")||!"subtract".equals(c.state().get("mode")))continue;
            var facing=Pos.dir(c.state().get("facing"));
            if(!c.pos().sub(facing).equals(storage))continue;
            String opposite=switch(c.state().get("facing")) {
                case "north" -> "south";
                case "south" -> "north";
                case "west" -> "east";
                case "east" -> "west";
                default -> throw new IllegalStateException(c.state().toString());
            };
            var state=new TreeMap<>(c.state());
            state.put("facing",opposite);
            edit.add("change",obj("register",symbol,"storage",storage,"part",c.part(),"pos",c.pos(),"block",c.block(),
                    "before",c.state(),"after",state));
            cells.set(i,new Blueprint.Cell(c.part(),c.pos(),c.block(),state,c.owner(),c.sources()));
            changed++;
        }
        if(changed!=1)throw new IllegalStateException("Expected one register write comparator, found "+changed);
        var metadata=source.metadata().deepCopy();
        metadata.addProperty("parentCandidateId",source.candidateId());
        metadata.add("diagnosticControl",edit.deepCopy());
        return new Blueprint(Json.id("candidate"),source.designId(),source.profileId(),source.name(),
                source.parts(),cells,source.ports(),source.entities(),source.blockEntities(),metadata);
    }

    public static void main(String[] args)throws Exception {
        String kind=args[0];
        Path project=Path.of(args[1]).toRealPath(), source=Path.of(args[2]).toRealPath();
        var spec=Json.read(source.resolve("scenario.json"),Scenario.class);
        var old=Json.read(source.resolve("report.json"));
        try(var semantics=Semantics.use(Semantics.revision(spec.dependencies()))) {
            boolean gap=kind.equals("gap");
            String run=gap?old.get("runId").getAsString():Json.id("run");
            var root=project.resolve("out").resolve(gap?"diagnostic-copy":"runs");
            Files.createDirectories(root);
            Path dir=Files.createDirectory(root.resolve(run));
            var edit=obj("kind",kind,"sourceRunId",old.get("runId"),"sourceCandidateId",old.get("candidateId"),
                    "newNativeExecution",!gap,"diagnosticOnly",true);
            var bp=BlueprintIO.read(source.resolve("candidate.rsbp"));
            if(kind.equals("wire"))bp=reverseWrite(bp,args[3],edit);
            if(kind.equals("swap")) {
                var fixture=obj("trial",spec.trials().getFirst().id(),"ports",List.of(args[3],args[4]));
                edit.add("fixtureSwap",fixture);
                Json.write(dir.resolve("fixture-swap.json"),fixture);
            }
            if(kind.equals("wire"))BlueprintIO.write(dir.resolve("candidate.rsbp"),bp);
            else Files.copy(source.resolve("candidate.rsbp"),dir.resolve("candidate.rsbp"));
            for(String name:List.of("profile.json","scenario.json","acceptance.json"))
                Files.copy(source.resolve(name),dir.resolve(name));
            spec.requireCompatible(bp);
            Json.write(dir.resolve("installation.json"),Installation.of(bp,spec).describe(bp,spec));
            JsonObject raw,receipt;
            if(gap) {
                for(String name:List.of("reservation.json","tick-usage.json","execution.json"))
                    Files.copy(source.resolve(name),dir.resolve(name));
                receipt=Json.read(dir.resolve("reservation.json"));
                raw=TrialArchive.read(source);
                var events=raw.getAsJsonArray("trials").get(0).getAsJsonObject().getAsJsonArray("events");
                int cut=events.size()/2;
                var lost=events.remove(cut).getAsJsonObject();
                edit.add("removed",obj("seq",lost.get("seq"),"gt",lost.get("gt"),"phase",lost.get("phase"),
                        "kind",lost.get("kind"),"beforeSeq",events.get(cut-1).getAsJsonObject().get("seq"),
                        "afterSeq",events.get(cut).getAsJsonObject().get("seq")));
                try(var writer=Files.newBufferedWriter(dir.resolve("observations.json"))) {
                    Json.GSON.toJson(raw,writer);
                }
            } else {
                receipt=obj("reservedGt",InputPolicy.maxTicks(spec),"runId",run,"candidateId",bp.candidateId(),
                        "specId",spec.specId(),"member",0,"role",old.get("role"),"specRevision",old.get("specRevision"),
                        "planId",spec.planId());
                try(var timing=new RunTiming(dir,"diagnostic");
                    var account=new TrialRunner.Account(new WorkBudget(Long.MAX_VALUE),run,0,spec,receipt)) {
                    Json.write(dir.resolve("reservation.json"),receipt);
                    Json.write(dir.resolve("diagnostic.json"),edit);
                    var runner=new TrialRunner(obj("offline",true));
                    raw=runner.run(dir,dir,spec,null,account,receipt,timing,bp);
                    timing.measured(raw.get("advancedGt").getAsLong());
                }
            }
            Json.write(dir.resolve("diagnostic.json"),edit);
            var result=new Judge(bp,spec,raw).evaluate();
            for(String name:List.of("rootJobId","groupRunId","member","role","specRevision","reservedGt","attempt"))
                if(receipt.has(name))result.add(name,receipt.get(name));
            result.add("advancedGt",raw.get("advancedGt"));
            result.add("mapping",spec.mapping(bp));
            if(bp.metadata().has("revision"))result.add("candidateRevision",bp.metadata().get("revision"));
            result.add("history",TrialArchive.write(dir,raw,null));
            result.add("diagnosticControl",edit);
            Json.write(dir.resolve("report.json"),result);
            var out=obj("runId",run,"candidateId",bp.candidateId(),"status",result.get("status"),
                    "report",dir.resolve("report.json").toString(),"specId",spec.specId(),"control",edit);
            if(!gap)out.add("advancedGt",raw.get("advancedGt"));
            System.out.write((Json.GSON.toJson(out)+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            System.out.flush();
        }
    }
}

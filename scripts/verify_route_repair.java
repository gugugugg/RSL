import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.route.RouteBlueprint;
import dev.rsl.sim.RouteCheck;
import dev.rsl.tools.RslApi;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Exercises the same async endpoint as SDK clients. The project must be a disposable copy. */
class verify_route_repair {
    static String str(JsonObject o,String name) { return o.get(name).getAsString(); }
    static void check(boolean value,Object detail) {
        if(!value)throw new AssertionError(detail);
    }
    static JsonObject invoke(RslApi api,Path root,String id,JsonObject request) throws Exception {
        var start=api.call("design_route_repair",request);
        var key=obj("jobId",str(start,"jobId"));
        JsonObject job;
        do {
            Thread.sleep(300);
            job=api.call("job_result",key);
        } while(!Set.of("SUCCEEDED","FAILED","CANCELLED").contains(str(job,"status")));
        Json.write(root.resolve(id+"-job.json"),job);
        var answer=job.getAsJsonObject("result");
        check(answer!=null && (str(answer,"status").equals("ERROR")?"FAILED":"SUCCEEDED").equals(str(job,"status")),job);
        System.out.println(id+" "+str(answer,"status")+" "+str(answer,"stopReason")+" "+answer.get("work"));
        return answer;
    }
    static JsonObject testProgram(Scenario scenario) {
        var conditions=scenario.conditions().deepCopy();
        conditions.remove("profileId");
        var trials=new JsonArray();
        for(var trial:scenario.trials()) {
            var actions=trial.actions().stream().map(a->obj("gt",a.gt(),"kind",a.kind(),"port",a.port(),"data",a.data())).toList();
            var checks=trial.checks().stream().map(c->obj("gt",c.gt(),"mode",c.mode(),"window",c.window(),"expression",c.expression())).toList();
            trials.add(obj("id",trial.id(),"warmup",trial.warmup(),"duration",trial.duration(),"actions",actions,"checks",checks));
        }
        return obj("environment",scenario.environment(),"mounts",scenario.mounts(),"conditions",conditions,"trials",trials);
    }
    public static void main(String[] args) throws Exception {
        Path root=Path.of(args[0]).toRealPath(), ref=Path.of(args[1]).toRealPath();
        String project=root.toString();
        try(var api=new RslApi()) {
            var compiled=api.execute("design_compile",obj("project",project));
            Path original=Path.of(str(compiled,"blueprint"));
            var parent=BlueprintIO.read(original);
            String revision=str(parent.metadata(),"revision");
            var summary=obj("revision",revision,"candidate",parent.candidateId(),"designId",parent.designId(),
                    "profileId",parent.profileId());
            if(args.length>2 && args[2].equals("--policy")) {
                var request=obj("project",project,"blueprint",original.toString(),"scene","array16",
                        "authorizedNetworks",List.of("X0"),"editableNetworks",List.of("bus.X0"));
                Json.write(root.resolve("undeclared-request.json"),request);
                var answer=invoke(api,root,"undeclared",request);
                check(str(answer,"stopReason").equals("NOT_AUTHORIZED") && !answer.has("blueprint") &&
                        answer.getAsJsonArray("attempts").isEmpty(),answer);
                return;
            }
            for(String scene:List.of("array16","alternate16")) {
                String net=scene.equals("array16")?"X0":"X4";
                Path historical=ref.resolve("fixtures/"+scene+"/spec.json");
                Path spec=root.resolve(scene+".json");
                var stage04=Json.read(historical,Scenario.class);
                var oldRun=RouteCheck.readHistory(ref.resolve(scene),historical.getParent(),stage04);
                var oldRepair=RouteCheck.readHistory(ref.resolve(scene+"-repaired"),
                        ref.resolve("fixtures/"+scene+"-repaired"),stage04);
                var frozen=RouteBlueprint.specification(parent,scene);
                frozen.requireCompatible(parent);
                check(!stage04.specId().equals(frozen.specId()),"New route contract expected");
                check(testProgram(frozen).equals(testProgram(stage04)),"different input or assertion in "+scene);
                Json.write(spec,frozen);
                var originalProfile=str(stage04.conditions(),"profileId");
                summary.add(scene+"History",obj("scope","history-only","profileId",originalProfile,
                        "target",stage04.target(),"specId",stage04.specId(),"before",oldRun,"after",oldRepair,
                        "newTarget",frozen.target(),"newSpecId",frozen.specId(),"sameTestProgram",true));
                var input=obj("project",project,"blueprint",original.toString(),"scene",scene,"spec",spec.toString(),
                        "baseRevision",revision,"authorizedNetworks",List.of(net));
                Json.write(root.resolve(scene+"-request.json"),input);
                if(scene.equals("array16")) {
                    var old=input.deepCopy();
                    old.addProperty("spec",Files.copy(historical,root.resolve("previous.json")).toString());
                    var rejected=invoke(api,root,"previous",old);
                    check(str(rejected,"stopReason").equals("CHANGED_SPEC") &&
                            str(rejected.getAsJsonObject("historicalSpecification"),"scope").equals("history-only") &&
                            rejected.getAsJsonArray("attempts").isEmpty(),rejected);
                    summary.addProperty("previousProfile",originalProfile);
                    summary.addProperty("previousSpecRejected",true);
                    var stale=input.deepCopy();
                    stale.addProperty("baseRevision","superseded");
                    var denied=invoke(api,root,"stale",stale);
                    check(str(denied,"stopReason").equals("STALE_REVISION"),denied);
                    var outside=input.deepCopy();
                    outside.add("authorizedNetworks",Json.GSON.toJsonTree(List.of("X1")));
                    outside.add("editableNetworks",Json.GSON.toJsonTree(List.of("bus.X1")));
                    denied=invoke(api,root,"unauthorized",outside);
                    check(str(denied,"stopReason").equals("NOT_AUTHORIZED"),denied);
                }
                if(args.length>2 && args[2].equals("--contracts")) {
                    input.add("budget",obj("simulationTicks",1));
                    var bound=invoke(api,root,scene+"-bound",input);
                    check("BUDGET_EXHAUSTED".equals(str(bound,"status")) && frozen.specId().equals(str(bound,"specId"))
                            && bound.getAsJsonArray("attempts").isEmpty(),bound);
                    Json.write(root.resolve("contracts.json"),summary);
                    continue;
                }
                var answer=invoke(api,root,scene,input);
                check(str(answer,"status").equals("PASS"),answer);
                var attempts=answer.getAsJsonArray("attempts");
                check(attempts.size()==2,attempts);
                var failed=attempts.get(0).getAsJsonObject();
                var passed=attempts.get(1).getAsJsonObject();
                check(str(failed,"result").equals("FAIL") && str(passed,"result").equals("PASS"),attempts);
                check(str(answer.getAsJsonObject("diagnostic"),"net").equals(net),answer.get("diagnostic"));
                var child=BlueprintIO.read(Path.of(str(answer,"blueprint")));
                frozen.requireCompatible(child);
                check(frozen.specId().equals(str(answer,"specId")) && frozen.specId().equals(str(failed,"specId"))
                        && frozen.specId().equals(str(passed,"specId")),answer);
                var fb=child.metadata().getAsJsonObject("crossbar").getAsJsonObject("feedback");
                check(str(fb,"net").equals(net) && str(fb,"parentId").equals(parent.candidateId())
                        && str(fb,"runId").equals(str(failed,"runId")) && fb.get("frozenNets").getAsInt()==15,fb);
                Path task=Path.of(str(answer,"report")).getParent();
                for(String variant:List.of(scene,scene+"-repaired")) {
                    Path current=task.resolve(variant.equals(scene)?"fixtures/baseline":"fixtures/retested");
                    check(frozen.equals(Json.read(current.resolve("spec.json"),Scenario.class)),current);
                    for(String name:List.of("ports.tsv","blocks.tsv","sweep.tsv","interference.tsv","changes.tsv")) {
                        if(name.equals("changes.tsv") && variant.equals(scene))continue;
                        String file="fixtures/"+variant+"/"+name;
                        check(Files.mismatch(ref.resolve(file),current.resolve(name))==-1,file);
                    }
                }
                var work=answer.getAsJsonObject("work");
                check(work.get("used").getAsLong()==passed.get("workAfterSimulation").getAsLong()+
                        passed.get("assertions").getAsLong(),work);
                check(work.getAsJsonObject("counts").get("SIMULATION").getAsLong()==1152,work);
                check(BlueprintIO.read(original).equals(parent),"parent changed");
                summary.add(scene,obj("diagnostic",answer.get("diagnostic"),"attempts",attempts,
                        "changes",answer.getAsJsonArray("physicalChanges").size(),"work",work,"frozenNets",15,
                        "matchedStimulusAndGeometry",true,"candidate",child.candidateId(),"specId",frozen.specId()));
                Json.write(root.resolve("verification.json"),summary);
                if(scene.equals("array16")) {
                    var limited=input.deepCopy();
                    limited.add("budget",obj("work",passed.get("priorWork").getAsLong()+passed.get("simulationTicks").getAsLong()-1));
                    var low=invoke(api,root,"budget",limited);
                    check(str(low,"status").equals("BUDGET_EXHAUSTED") && low.has("blueprint")
                            && low.getAsJsonArray("attempts").size()==1 &&
                            low.getAsJsonObject("work").get("used").getAsLong()==passed.get("priorWork").getAsLong(),low);
                    summary.add("budget",obj("work",low.get("work"),"status",low.get("status"),
                            "attempts",low.get("attempts"),"candidate",low.get("candidateId")));
                    Json.write(root.resolve("verification.json"),summary);
                }
            }
        }
    }
}

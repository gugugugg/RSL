package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.bridge.Jobs;
import dev.rsl.bridge.ReadTools;
import dev.rsl.build.BuildBridge;
import dev.rsl.core.*;
import dev.rsl.history.History;
import dev.rsl.lang.SyntaxError;
import dev.rsl.project.*;
import dev.rsl.route.WorkBudget;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

/** Shared entry point for MCP, CLI and the Java and Python adapters. */
public final class RslApi implements AutoCloseable {
    private final Jobs jobs=new Jobs();

    private static boolean metered(String op,JsonObject args) {
        return switch (op) {
            case "circuit_preview","logic_preview","design_ir","design_check","design_compile","design_optimize","design_patch","design_patch_preview","design_repair_preview",
                    "design_repair","design_route_repair","design_impl_repair",
                    "sim_batch","sim_branch","history_restore","spec_freeze" -> true;
            case "sim_run" -> !args.has("report");
            default -> false;
        };
    }
    public JsonObject call(String operation,JsonObject args) throws Exception {
        boolean async=yes(args,"background",false) && metered(operation,args)
                || Set.of("circuit_preview","logic_preview","sim_batch","sim_branch","history_restore","design_optimize","design_repair","design_route_repair","design_impl_repair").contains(operation)
                || operation.equals("sim_run") && !args.has("report");
        return dispatch(operation,args,async);
    }
    /** One-shot and persistent clients open the same root account. Pure reads are never billed. */
    public JsonObject execute(String operation,JsonObject args) throws Exception {
        return dispatch(operation,args,false);
    }
    private JsonObject dispatch(String operation,JsonObject args,boolean async) throws Exception {
        try {
            if (operation.equals("circuit_preview")) CircuitTool.validate(args);
            if (operation.equals("project_export") && args.has("compact") &&
                    (!args.get("compact").isJsonPrimitive() || !args.getAsJsonPrimitive("compact").isBoolean()))
                throw new IllegalArgumentException("INVALID_SELECTOR compact 需要布尔值");
            if (operation.startsWith("job_")) return jobs.dispatch(operation,args);
            if (async) {
                var request=args.deepCopy();
                return jobs.submit(operation,request,ctx->invoke(operation,request.deepCopy(),ctx));
            }
            if (metered(operation,args)) return jobs.execute(operation,args,ctx->invoke(operation,args.deepCopy(),ctx));
            return invoke(operation,args.deepCopy(),null);
        } catch (IllegalArgumentException e) {
            // Root authorization is checked before a job is created or resumed.
            return error(operation,e);
        }
    }
    /** Enter on the worker thread. Pure historical operations select their own frozen revision. */
    private static Semantics.Scope requestScope(String operation,JsonObject a) throws IOException {
        boolean source=switch(operation) {
            case "project_inspect","circuit_preview","logic_preview","design_check","design_compile","design_optimize","design_patch",
                 "design_patch_preview","design_repair_preview","design_repair","design_route_repair",
                 "design_impl_repair","spec_freeze","library_promote","library_compare","library_search",
                 "structure_import","sim_batch","project_export","candidate_save" -> true;
            case "design_ir" -> !a.has("from") || a.has("project");
            case "sim_run" -> !a.has("report");
            default -> false;
        };
        if (!source) return null;
        if (!a.has("project") && a.has("blueprint") && !a.has("source")) {
            var file=Path.of(require(a,"blueprint"));
            if (Files.isRegularFile(file)) {
                var enclosing=file.toAbsolutePath().getParent();
                while(enclosing!=null&&!Files.isRegularFile(enclosing.resolve("rsl.toml")))enclosing=enclosing.getParent();
                if(enclosing!=null)return Semantics.use(Project.revisionAt(enclosing));
                var bp=BlueprintIO.read(file);
                return Semantics.use(Semantics.revision(bp.metadata()));
            }
        }
        var root=a.has("project")?path(a,"project"):a.has("source")?path(a,"source"):Path.of("");
        return Semantics.use(Project.revisionAt(root));
    }

    private JsonObject invoke(String operation,JsonObject a,Jobs.Context job) throws Exception {
        try (var scope=requestScope(operation,a)) {
            if (operation.equals("circuit_preview")) return CircuitTool.run(a,job);
            if (operation.equals("logic_preview")) return Design.preview(a,Design.budget(a,job));
            if (operation.equals("design_diagnose")) {
                if ("explain".equals(str(a,"view",""))) return EvidenceView.explain(a);
                if (a.has("view") || a.has("problemRef") || a.has("trial") || a.has("planCheckIndex") || a.has("section") || a.has("pageRef") || a.has("offset") || a.has("limit"))
                    throw new IllegalArgumentException("INVALID_VIEW 问题与分页参数需要 view=explain");
            }
            if (operation.equals("trace_read")) {
                if ("evidence".equals(str(a,"view",""))) return EvidenceView.evidence(a);
                if (a.has("evidenceRef") || a.has("pageRef"))
                    throw new IllegalArgumentException("INVALID_VIEW 证据引用需要 view=evidence");
            }
            if (operation.equals("source_locate") && a.has("view")) return LogicLocation.read(a);
            if (a.has("candidateId") && !a.has("blueprint") && !BuildBridge.OPERATIONS.contains(operation))
                a.addProperty("blueprint",require(a,"candidateId"));
            if (a.has("blueprint") && !operation.equals("design_ir")) {
                var file=Acceptance.candidate(a,require(a,"blueprint"));
                if (a.has("candidateId") && !require(a,"candidateId").equals(BlueprintIO.readManifest(file).candidateId()))
                    throw new IllegalArgumentException("CANDIDATE_MISMATCH "+file);
                a.addProperty("blueprint",file.toString());
            }
            if (operation.equals("design_compile") && a.has("incrementalFrom"))
                a.addProperty("incrementalFrom",Acceptance.candidate(a,require(a,"incrementalFrom")).toString());
            if (operation.equals("design_diff")) {
                for (String key:List.of("parent","child"))
                    a.addProperty(key,Acceptance.candidate(a,require(a,key)).toString());
                if (a.has("view")) return ImpactView.read(a);
                if (a.has("spec") || a.has("role") || a.has("pageRef") || a.has("offset") || a.has("limit"))
                    throw new IllegalArgumentException("INVALID_VIEW 规格与分页参数需要 view=impact");
            }
            if (operation.equals("deployment_view")) return DeploymentTools.view(a);
            if (a.has("deploymentId")) {
                if (a.has("placementId") && !require(a,"placementId").equals(require(a,"deploymentId")))
                    throw new IllegalArgumentException("DEPLOYMENT_MISMATCH");
                a.add("placementId",a.remove("deploymentId"));
            }
            if(BuildBridge.OPERATIONS.contains(operation))return build(operation,a);
            if(operation.equals("design_route_repair"))return RouteRepair.run(a,job);
            if(operation.equals("design_impl_repair"))return ImplementationRepair.run(a,job);
            if (Set.of("design_diagnose","design_repair_preview","design_repair").contains(operation))
                return Repair.call(operation,a,job);
            return switch(operation) {
                case "project_inspect","design_check" -> Design.inspect(a,operation.equals("design_check"));
                case "profile_compare" -> CompatibilityTools.compare(a);
                case "reuse_check" -> CompatibilityTools.reuse(a);
                case "design_ir" -> IrTools.run(a,Design.budget(a,job));
                case "spec_freeze" -> Acceptance.describe(a,true);
                case "spec_read" -> Acceptance.describe(a,false);
                case "acceptance_review" -> AcceptanceReview.review(a);
                case "design_compile" -> result(Design.build(a,Design.budget(a,job)));
                case "design_optimize" -> Design.optimize(a,job);
                case "design_patch","design_patch_preview" -> PatchPlan.execute(a,Design.budget(a,job),operation.equals("design_patch"));
                case "space_resolve" -> SpaceTools.call(a);
                case "installation_read" -> Installations.read(a);
                case "logistics_review" -> dev.rsl.farm.Attribution.review(a);
                case "farm_statistics" -> FarmReports.evaluate(a);
                case "candidate_save","library_promote","project_export","project_import","structure_export","structure_import"
                        -> ExchangeTools.call(operation,a);
                case "design_query","source_locate","trace_read" -> {
                    var inputs=a.deepCopy();
                    if (a.has("report")) {
                        var archived=runDir(a).resolve("report.json");
                        inputs.addProperty("report",archived.toString());
                        if (Files.isRegularFile(archived) && Json.read(archived).has("members")) {
                            if (!operation.equals("design_query"))
                                throw new IllegalArgumentException("MEMBER_REQUIRED 事件与波形请指定成员运行号");
                            var verify=obj("report",archived.toString());
                            var aggregate=Simulations.verify(verify);
                            var id=BlueprintIO.readManifest(path(inputs,"blueprint")).candidateId();
                            if (!aggregate.getAsJsonObject("bindings").asMap().containsValue(new JsonPrimitive(id)))
                                throw new IllegalArgumentException("CANDIDATE_MISMATCH "+id);
                            inputs.remove("report");
                            var answer=ReadTools.call(operation,inputs);
                            for (var key:List.of("specId","runId","groupRunId","status","kind","rule","bindings","members"))
                                if (aggregate.has(key)) answer.add(key,aggregate.get(key));
                            yield answer;
                        }
                    }
                    yield ReadTools.call(operation,inputs);
                }
                case "sim_run" -> Simulations.run(a,job,Design.budget(a,job));
                case "sim_batch" -> Simulations.batch(a,job);
                case "sim_branch" -> Simulations.branch(a,job);
                case "history_show" -> History.show(Simulations.historyPath(a),a.get("at").getAsInt(),str(a,"phase","pre"),str(a,"trial",null));
                case "history_compare" -> Simulations.compare(a);
                case "history_restore" -> Simulations.restore(a,job);
                case "design_diff","blueprint_read" -> ArchiveTools.call(operation,a);
                case "library_search" -> search(a);
                case "library_compare" -> obj("results",new Library(project(a)).compare(strings(a,"names")));
                case "lock_preview","lock_update" -> ExchangeTools.lock(operation,a);
                default -> throw new UnsupportedOperationException("未知操作 "+operation);
            };
        } catch(SyntaxError e) {
            var diagnostic=obj("code",e.code(),"message",e.getMessage(),"source",e.span(),
                    "stage",e.stage(),"responsibility","source","basis",e.getMessage());
            if (e.effectiveValue()!=null) {
                diagnostic.addProperty("instance",e.instance());
                diagnostic.addProperty("effectiveValue",e.effectiveValue());
                diagnostic.addProperty("sourceStatus",e.argumentSource()==null?"UNKNOWN":"KNOWN");
                if (e.argumentSource()!=null) diagnostic.add("argumentSource",Json.GSON.toJsonTree(e.argumentSource()));
            }
            String outcome=Set.of("NO_SOLUTION","SEARCH_STALLED").contains(e.code())?e.code():"ERROR";
            return obj("status",outcome,"code",e.code(),"message",e.getMessage(),"diagnostics",List.of(diagnostic));
        } catch (Acceptance.Missing e) {
            var error=error(operation,e);
            error.add("missing",Json.GSON.toJsonTree(e.missing));
            return error;
        } catch(WorkBudget.Stop e) {
            return obj("status",e.cancelled()?"CANCELLED":"BUDGET_EXHAUSTED","message",e.getMessage());
        } catch (Simulations.SiteRejection denied) {
            return denied.response();
        } catch (IllegalArgumentException | IOException e) {
            return error(operation,e);
        }
    }
    public static JsonObject error(String op,Exception e) {
        String message=Objects.toString(e.getMessage(),e.getClass().getSimpleName());
        String first=message.split(" ",2)[0];
        String code=message.startsWith("Unknown jobId ")?"UNKNOWN_JOB":first.matches("[A-Z][A-Z_0-9]+")?first:e.getClass().getSimpleName();
        String stage=Set.of("locate","trace","query","source_locate","trace_read","design_query","design_diagnose").contains(op)?"query":op.startsWith("sim_")?"simulation":op.startsWith("design_")?"compiler":
                op.startsWith("spec_")||op.equals("acceptance_review")?"acceptance":op.startsWith("build_")?"deployment":"request";
        String owner=code.startsWith("SITE_")?"environment":code.startsWith("MISSING_") || code.contains("MISMATCH") || code.contains("SPEC_CHANGED")?
                "evidence":code.startsWith("FIXED_") || code.endsWith("_CONTRACT")?"candidate":
                code.equals("RECOMPILE_REQUIRED")?"profile":code.startsWith("ENGINE_")?"engine":"request";
        var fault=obj("status","ERROR","code",code,"message",message,"stage",stage,"responsibility",owner,"basis",message);
        if(message.contains("PENDING_ACCOUNTING"))fault.addProperty("accountingStatus","PENDING_ACCOUNTING");
        if(Set.of("design_diagnose","design_repair_preview","design_repair","design_impl_repair","design_route_repair").contains(op)) {
            String stop=switch(owner) {
                case "engine" -> "EXECUTOR_FAILURE";
                case "evidence" -> "INSUFFICIENT_EVIDENCE";
                case "environment","profile" -> "UNMET_ENVIRONMENT";
                default -> code;
            };
            fault.addProperty("stopReason",stop);
        }
        return fault;
    }
    static final Set<String> FILTERS=Set.of("tags","interfaces","maxVolume","kind","tier","shape","conditions",
                "maxWidth","maxHeight","maxDepth","maxDelayGt","interfaceVersion","profileId","orientation","parameters","environment",
                "specId","package","id","entry","orientationSupported","loader","category","version","packageVersion","includeCandidates");
    static JsonObject search(JsonObject a) throws IOException {
        JsonObject filter=obj();
        for(String key:FILTERS)
            if(a.has(key) && !Set.of("version","packageVersion","includeCandidates").contains(key))filter.add(key,a.get(key));
        if(a.has("version"))filter.add("minecraft",a.get("version"));
        if(a.has("packageVersion"))filter.add("version",a.get("packageVersion"));
        return obj("results",new Library(project(a)).search(str(a,"query",""),filter,yes(a,"includeCandidates",yes(a,"candidates",false))));
    }
    private static JsonObject build(String op,JsonObject args) throws IOException {
        var payload=args.deepCopy();
        payload.remove("sessionId");
        payload.remove("project");
        if (op.equals("projection_preview") || op.equals("build_plan")) {
            if (!payload.has("blueprint") && !payload.has("candidateId"))
                throw new IllegalArgumentException("MISSING_CANDIDATE 提供本地蓝图或候选号");
            if (!payload.has("blueprint") && !payload.has("name"))
                throw new IllegalArgumentException("MISSING_NAME 直接使用候选号时请提供服务器蓝图名");
        }
        if(payload.has("blueprint")) {
            Path file=path(payload,"blueprint");
            String name=file.getFileName().toString().replaceFirst("\\.rsbp$","");
            var bp=BlueprintIO.read(file);
            payload.addProperty("candidateId",bp.candidateId());
            payload.addProperty("name",str(payload,"name",name));
            payload.remove("blueprint");
        }
        if(payload.has("target"))payload.add("target",Json.GSON.toJsonTree(pos(payload.get("target"))));
        var result=BuildBridge.call(path(args,"sessionId"),op,payload);
        if (result.has("placementId")) result.add("deploymentId",result.get("placementId"));
        return result;
    }
    @Override public void close() { jobs.close(); }
}

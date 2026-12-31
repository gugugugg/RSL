package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.bridge.Jobs;
import dev.rsl.core.*;
import dev.rsl.profile.TargetProfile;
import dev.rsl.route.WorkBudget;
import dev.rsl.sim.CircuitPreview;
import java.io.*;
import java.math.BigInteger;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CancellationException;

import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

/** The physical preview owns neither an execution receipt nor a native verdict. */
final class CircuitTool implements CircuitPreview.Meter {
    private final Jobs.Context job;
    private final WorkBudget budget;
    private WorkBudget.Reservation installation, execution;
    private JsonObject prefix;

    private CircuitTool(Jobs.Context job) {
        this.job=job;
        budget=WorkBudget.current();
    }

    static void validate(JsonObject args) {
        var selectors=Set.of("project","candidateId","specId","rootJobId","budget");
        for (var entry:args.entrySet()) {
            String k=entry.getKey();
            var v=entry.getValue();
            if (!selectors.contains(k) || ("budget".equals(k)?!v.isJsonObject():
                    !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isString() || v.getAsString().isBlank()))
                throw new IllegalArgumentException("INVALID_SELECTOR circuit_preview "+k);
        }
        require(args,"project");
        for (String key:List.of("candidateId","specId"))
            if (!require(args,key).matches("[A-Za-z0-9_-]+"))
                throw new IllegalArgumentException("INVALID_REFERENCE "+key+" 仅接受工程中的标识");
    }

    @Override public long remaining() { return budget.remaining(); }

    @Override public void reserve(long prepare,long verify) {
        if (installation!=null || execution!=null) throw new IllegalStateException("Unsettled preview batch");
        if (prepare>0) installation=budget.reserve(WorkBudget.Kind.PREPARATION,prepare,"circuit install");
        try {
            if (verify>0) execution=budget.reserve(WorkBudget.Kind.VERIFY,verify,"circuit sample");
        } catch (RuntimeException ex) {
            if (installation!=null) installation.settle(0);
            installation=null;
            throw ex;
        }
    }

    @Override public void settle(long prepare,long verify) {
        if (installation!=null) installation.settle(prepare);
        if (execution!=null) execution.settle(verify);
        installation=execution=null;
    }

    @Override public void progress(JsonObject value) {
        prefix=value;
        job.checkpoint();
    }

    @Override public void uncertain(long confirmed,long pending) {
        execution.interruptedVerification(confirmed,pending);
        execution=null;
    }

    @Override public void checkpoint() {
        // Pause only between confirmed batches. An unacknowledged batch remains allocated.
        if (budget.expired() || job.cancelled())
            throw new WorkBudget.Stop("circuit worker",job.cancelled());
    }

    static JsonObject summary(JsonObject result) {
        var out=new JsonObject();
        for (var e:result.entrySet())
            if (!Set.of("checks","observations","reports").contains(e.getKey())) out.add(e.getKey(),e.getValue());
        return out;
    }

    private static Path installationHome() {
        String custom=System.getenv("RSL_CIRCUIT_HOME");
        String base=System.getProperty("rsl.home",System.getenv("RSL_HOME"));
        if (custom!=null && !custom.isBlank()) {
            Path p=Path.of(custom);
            return p.isAbsolute()?p.normalize():null;
        }
        if (base==null || !Path.of(base).isAbsolute()) return null;
        return Path.of(base).resolve("circuit").normalize();
    }

    // Scope the adapter to the tested server behaviour, independently of catalogue
    // metadata such as entity shapes that changed between language releases.
    private static boolean supportedRuntime(Path file) throws IOException {
        try (var reader=new InputStreamReader(CircuitTool.class.getResourceAsStream("/circuit-runtime.json"),
                java.nio.charset.StandardCharsets.UTF_8)) {
            var target=TargetProfile.read(file);
            return JsonParser.parseReader(reader).equals(obj("minecraft",target.minecraft(),"loader",target.loader(),
                    "mods",target.mods(),"packs",target.packs(),"configuration",target.configuration()));
        }
    }

    static JsonObject run(JsonObject args,Jobs.Context job) throws IOException {
        String candidate=require(args,"candidateId"),specId=require(args,"specId");
        Path root=Acceptance.root(args,null);
        Path file=Acceptance.lookup(root,"candidates",candidate);
        if (file==null) throw new IOException("MISSING_CANDIDATE "+candidate);
        var manifest=BlueprintIO.readManifest(CandidatePublication.published(file));
        if (!candidate.equals(manifest.candidateId())) throw new IOException("CANDIDATE_MISMATCH "+candidate);
        if (!Semantics.current().equals(manifest.semanticRevision()))
            throw new IOException("SEMANTIC_REVISION "+manifest.semanticRevision());
        var group=Acceptance.frozen(obj("spec",specId),root,file);
        var out=obj("kind","circuit","backend","mc-tick","candidateId",candidate,"specId",specId,
                "designId",manifest.designId(),"profileId",manifest.profileId(),"semanticRevision",manifest.semanticRevision(),
                "previewGt",0,"complete",false,"match",0,"mismatch",0,"unresolved",0,"unreached",JsonNull.INSTANCE,
                "simulationTicks",0,"candidates",0,"checks",new JsonArray());
        out.add("verdict",JsonNull.INSTANCE);
        out.add("firstMismatch",JsonNull.INSTANCE);
        out.add("firstUncovered",JsonNull.INSTANCE);
        var next=obj("project",root.toString(),"candidateId",candidate,"specId",specId,"rootJobId",job.jobId());
        if (group.members().size()!=1 || !"dut".equals(group.members().getFirst().role()) ||
                !specId.equals(group.members().getFirst().scenario().specId())) {
            out.add("nextAction",obj("operation","spec_read","arguments",obj("project",root.toString(),"specId",specId)));
            return refuse(out,"UNSUPPORTED_GROUP","请按原规格绑定全部角色并提交 sim_run");
        }
        Scenario spec=group.plan(0);
        out.addProperty("role","dut");
        out.addProperty("planId",spec.planId());
        int total=0,reports=0;
        for (var trial:spec.trials()) for (var check:trial.checks()) {
            if ("report".equals(check.mode())) reports++;
            else total++;
        }
        var assertions=obj("total",total,"compared",0,"match",0,"mismatch",0,"unresolved",0,"unreached",total,
                "reason",total==0?"NO_ASSERTIONS":"NO_COMPARABLE_ASSERTIONS");
        out.add("coverage",obj("samples",0,"boundaries",0,"visits",0,"actions",0,
                "assertions",assertions,"reports",obj("total",reports,"read",0)));
        out.addProperty("unreached",total);
        if (spec.trials().size()==1) out.addProperty("trial",spec.trials().getFirst().id());
        // An already excessive lower bound can be rejected without materializing millions of cells.
        // The full world box, including fixtures and neighbours, is checked again before allocation.
        if (manifest.parts().size()==1) {
            var part=manifest.parts().getFirst();
            var min=part.min();
            var max=part.max();
            if (min!=null && max!=null) {
                var volume=BigInteger.valueOf(1L+max.x()-min.x()).multiply(BigInteger.valueOf(1L+max.y()-min.y()))
                        .multiply(BigInteger.valueOf(1L+max.z()-min.z()));
                if (volume.compareTo(BigInteger.valueOf(8_000_000))>0) {
                    out.add("installation",obj("lowerBound",volume,"limit",8_000_000,"part",part.id(),"min",min,"max",max));
                    // The compiler's own frozen plan can be offered directly to sim_run.
                    // For a different plan, inspect the binding first without loading the full machine.
                    Path compiled=sidecars(file).resolve("scenario.json");
                    var local=Files.isRegularFile(compiled)?Json.read(compiled,Scenario.class):null;
                    if (local!=null && specId.equals(local.specId()) && spec.sameExecution(local))
                        out.add("nextAction",obj("operation","sim_run","arguments",next));
                    else
                        out.add("nextAction",obj("operation","spec_read","arguments",obj("project",root.toString(),"specId",specId)));
                    return refuse(out,"VOLUME_LIMIT","仅蓝图包围盒已有 "+volume+" 格，超过 mc-tick 0.22.0 的 8000000 格上限");
                }
            }
        }
        var bound=Acceptance.select(obj("project",root.toString(),"blueprint",file.toString(),"specId",specId),false)
                .members().getFirst();
        if (!bound.physical().candidateId().equals(candidate) || !bound.plan().planId().equals(spec.planId()))
            throw new IOException("REFERENCE_MISMATCH "+candidate+" "+specId);
        out.add("nextAction",obj("operation","sim_run","arguments",next));
        if (spec.trials().size()!=1) return refuse(out,"UNSUPPORTED_TRIALS","电路预检需要单个确定试次");
        if (!supportedRuntime(bound.profile()))
            return refuse(out,"UNSUPPORTED_RUNTIME","目标版本、模组、数据包或服务器配置超出已验证的 26.4.1 环境");
        Path local=installationHome();
        if (local==null || !Files.isRegularFile(local.resolve("venv/Scripts/python.exe")) ||
                !Files.isRegularFile(local.resolve("worker.py")))
            return refuse(out,"CIRCUIT_BACKEND_MISSING","请运行工具包 scripts/circuit/Install-Circuit.ps1，或将 RSL_CIRCUIT_HOME 指向已安装组件的绝对目录");
        var command=List.of(local.resolve("venv/Scripts/python.exe").toString(),"-I","-B",local.resolve("worker.py").toString());
        var meter=new CircuitTool(job);
        try {
            var result=CircuitPreview.run(bound.physical(),bound.plan(),command,meter);
            result.entrySet().forEach(e->out.add(e.getKey(),e.getValue()));
            if (!out.has("status")) out.addProperty("status",yes(out,"complete",false)?"COMPLETED":"NOT_VERIFIED");
        } catch (WorkBudget.Stop | CancellationException ex) {
            if (meter.prefix!=null) meter.prefix.entrySet().forEach(e->out.add(e.getKey(),e.getValue()));
            boolean cancelled=ex instanceof CancellationException || ((WorkBudget.Stop)ex).cancelled();
            out.addProperty("status",cancelled?"CANCELLED":"BUDGET_EXHAUSTED");
            out.addProperty("message",ex.getMessage());
            out.addProperty("complete",false);
            out.remove("nextAction");
        }
        out.add("verdict",JsonNull.INSTANCE);
        return out;
    }

    private static JsonObject refuse(JsonObject out,String code,String message) {
        out.addProperty("status","NOT_VERIFIED");
        out.addProperty("code",code);
        out.addProperty("message",message);
        out.add("firstUncovered",obj("code",code,"message",message));
        return out;
    }
}

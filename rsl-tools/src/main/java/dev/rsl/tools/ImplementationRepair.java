package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.bridge.Jobs;
import dev.rsl.compiler.RslCompiler;
import dev.rsl.core.*;
import dev.rsl.lang.Ast;
import dev.rsl.lang.Lexer;
import dev.rsl.lang.Parser;
import dev.rsl.profile.TargetProfile;
import dev.rsl.project.Project;
import dev.rsl.route.WorkBudget;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CancellationException;

import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

/** Replace one explicit implementation identifier in a private source overlay. Never edit project files. */
final class ImplementationRepair {
    private record Edit(Ast.Span token,String previous) {}
    private record CellKey(String part,Pos pos) {}
    private record Material(String owner,String block,Map<String,String> state) {}
    private final Jobs.Context job;
    private final WorkBudget work;
    private final JsonObject result=obj("operation","design_impl_repair");
    private final JsonArray attempts=new JsonArray(),runs=new JsonArray();
    private final JsonArray pending=new JsonArray();
    private Project project;
    private String revision,instance,entry;
    private Path root,task,archive;
    private Blueprint parent;
    private TargetProfile profile;
    private Scenario frozen;
    private Acceptance.Group group;
    private Path spec;
    private JsonObject bindings;
    private String role;
    private int selectedIndex;
    private Map<String,String> units;
    private Map<String,Object> parameters;
    private JsonObject diagnostic;

    private ImplementationRepair(JsonObject args,Jobs.Context job) {
        this.job=job;
        work=Design.budget(args,job);
        result.add("attempts",attempts);
        result.add("runs",runs);
    }

    static JsonObject run(JsonObject a,Jobs.Context job) throws Exception {
        var op=new ImplementationRepair(a,job);
        try { return op.repair(a); }
        catch(WorkBudget.Stop e) {
            return op.finish(e.cancelled()?"CANCELLED":"BUDGET_EXHAUSTED",e.getMessage());
        } catch(CancellationException e) {
            return op.finish("CANCELLED","CANCELLED");
        } catch(IllegalArgumentException | IOException e) {
            return op.finish("ERROR",String.valueOf(e.getMessage()));
        }
    }

    private JsonObject repair(JsonObject a) throws Exception {
        project=Project.open(path(a,"project"));
        root=project.root().toRealPath();
        instance=require(a,"instance");
        archive=path(a,"blueprint").toRealPath();
        parent=BlueprintIO.read(archive);
        entry=require(parent.metadata(),"entry");
        units=project.sources(entry);
        revision=Compile.revision(project,units);
        result.addProperty("instance",instance);
        result.addProperty("baseRevision",revision);
        if(!revision.equals(require(a,"baseRevision")))return finish("ERROR","STALE_REVISION");
        String prefix=instance+".";
        var allowed=new TreeSet<String>();
        for(String permission:project.editableImplementations())if(permission.startsWith(prefix)) {
            String implementation=permission.substring(prefix.length());
            if(identifier(implementation))allowed.add(implementation);
        }
        if(allowed.isEmpty())return finish("ERROR","NOT_AUTHORIZED");
        var options=new TreeSet<>(allowed);
        if(a.has("implementations")) {
            options.clear();
            for(var requested:strings(a,"implementations")) {
                String name=requested.startsWith(prefix)?requested.substring(prefix.length()):requested;
                if(!allowed.contains(name))return finish("ERROR","NOT_AUTHORIZED");
                options.add(name);
            }
        }
        if(!revision.equals(str(parent.metadata(),"revision","")))return finish("ERROR","STALE_REVISION");
        profile=Compile.targetProfile(project);
        parameters=parameters(parent.metadata().getAsJsonObject("parameters"));
        result.addProperty("parentId",parent.candidateId());
        result.addProperty("entry",entry);
        var compiler=compiler(units);
        work.spend(WorkBudget.Kind.VERIFY,"recompile archived input");
        RslCompiler.Output fresh;
        try(var scope=work.verification()) { fresh=compiler.compile(entry,parameters,work); }
        if(!sameDesign(parent,fresh.blueprint()))return finish("ERROR","PARENT_MISMATCH");
        var selected=selection(fresh.blueprint());
        if(selected==null || !yes(selected,"explicit",false))return finish("ERROR","EXPLICIT_USING_REQUIRED");
        var edit=edit(fresh);
        if(!allowed.contains(edit.previous()) || !using(selected,edit.previous()))return finish("ERROR","NOT_AUTHORIZED");
        options.remove(edit.previous());
        if(options.isEmpty())return finish("ERROR","NO_AUTHORIZED_ALTERNATIVE");
        result.addProperty("from",edit.previous());
        result.add("authorized",Json.GSON.toJsonTree(options));
        var verified=PatchPlan.original(a);
        if (!"FAIL".equals(str(verified,"status",""))) return finish("ERROR","ORIGINAL_FAIL_REQUIRED");
        var dir=runDir(verified);
        if(verified.has("branch") || Files.exists(dir.resolve("branch.json"))) return finish("ERROR","BRANCH_REPORT");
        var chosen=Acceptance.normalized(a);
        var fromRecord=obj("spec-from-run",dir.toString());
        group=Acceptance.frozen(fromRecord,root,archive);
        if(chosen.has("spec") || chosen.has("spec-from-run")) {
            var supplied=Acceptance.frozen(chosen,root,archive);
            if(!supplied.specId().equals(group.specId()))return finish("ERROR","CHANGED_SPEC");
        }
        role=PatchPlan.role(verified,parent.candidateId(),str(a,"role",null));
        bindings=verified.has("bindings")?verified.getAsJsonObject("bindings").deepCopy():obj(role,parent.candidateId());
        var required=new JsonArray();
        var members=members(verified);
        selectedIndex=-1;
        for(int i=0;i<group.members().size();i++){
            var plan=group.plan(i);
            String owner=group.members().get(i).role();
            var actual=members.get(i).getAsJsonObject();
            if(actual.has("branch"))return finish("ERROR","BRANCH_REPORT");
            required.add(obj("test",plan.name(),"specId",plan.specId(),"member",i,"role",owner,"priorRunId",actual.get("runId")));
            if(!owner.equals(role))continue;
            plan.requireCompatible(parent);
            if("FAIL".equals(str(actual,"status",""))) {
                String block=Diagnosis.blocking(actual);
                if(block!=null)return finish("ERROR",block);
                var diagnosis=diagnose(actual);
                if(selectedIndex<0 && diagnosis!=null) {
                    selectedIndex=i;
                    diagnostic=diagnosis;
                    frozen=plan;
                }
            }
        }
        if(selectedIndex<0)return finish("ERROR","UNRELATED_FAILURE");
        var authorization=obj("actor",str(a,"actor","local"),"rootJobId",job==null?null:job.jobId(),
                "candidateId",parent.candidateId(),"baseRevision",revision,"role",role,"specId",group.specId(),
                "paths",options.stream().map(option->instance+"."+option).toList());
        Jobs.bindPatch(authorization);
        result.add("authorization",authorization);
        result.addProperty("specId",group.specId());
        result.addProperty("originalRunId",require(verified,"runId"));
        result.addProperty("member",selectedIndex);
        result.addProperty("role",role);
        result.add("baseline",required);
        result.add("diagnostic",diagnostic);
        checkCurrent();
        task=newTask();
        result.addProperty("report",task.resolve("repair.json").toString());
        spec=task.resolve("acceptance.json");
        Json.write(spec,group);
        pending.add(obj("stage","reproduce","tests",required));
        for(String name:options)pending.add(obj("stage","screen","implementation",name));
        if(job!=null)job.unfinished(pending);
        var replay=measure("reproduce",archive);
        completeStep();
        if(!sameFailure(verified,replay))return finish("FAIL","NOT_REPRODUCED");
        checkCurrent();
        for(String implementation:options) {
            work.spend(WorkBudget.Kind.ITERATION,"select "+implementation);
            checkCurrent();
            var attempt=obj("implementation",implementation,"stage","screen");
            attempts.add(attempt);
            var token=edit.token();
            String originalSource=units.get(token.file());
            String edited=originalSource.substring(0,token.start())+implementation+originalSource.substring(token.end());
            var overlay=Map.of(token.file(),edited);
            var next=new TreeMap<>(units);
            next.putAll(overlay);
            var proposed=compiler(next);
            try(var scope=work.verification()) {
                work.spend(WorkBudget.Kind.VERIFY,"check layout and interface");
                var candidate=proposed.compile(entry,parameters,work).blueprint();
                String reason=screen(candidate,implementation,proposed,attempt);
                if(reason!=null) {
                    attempt.addProperty("rejected",reason);
                    completeStep();
                    continue;
                }
            } catch(IllegalArgumentException ex) {
                attempt.addProperty("rejected",ex.getMessage());
                completeStep();
                continue;
            }
            checkCurrent();
            work.spend(WorkBudget.Kind.REPAIR,"replace "+instance);
            work.spend(WorkBudget.Kind.RECOMPUTE,"compile source overlay");
            var compiled=Compile.build(project,entry,null,parameters,task.resolve("candidate-"+attempts.size()),
                    overlay,archive,bindings.size()==1?spec:null,work);
            var child=compiled.blueprint();
            if(!revision.equals(str(child.metadata(),"sourceRevision","")) ||
                    !Compile.revision(project,next).equals(str(child.metadata(),"revision","")) ||
                    !parent.candidateId().equals(str(child.metadata(),"parentCandidateId","")) ||
                    screen(child,implementation,proposed,attempt)!=null ||
                    bindings.size()==1 && !group.plan(0).sameExecution(compiled.scenario()))
                return finish("ERROR","OUT_OF_SCOPE_CHANGE");
            if(bindings.size()>1) {
                var side=sidecars(compiled.path());
                Json.write(side.resolve("scenario.json"),frozen);
                Json.write(side.resolve("acceptance.json"),group);
                Acceptance.register(root,group);
            }
            var delta=Design.diff(parent,child);
            var change=obj("instance",instance,"file",token.file(),"line",token.line(),"column",token.column(),
                    "start",token.start(),"end",token.end(),"before",edit.previous(),"after",implementation);
            attempt.addProperty("stage","full_fresh_baseline");
            attempt.addProperty("candidateId",child.candidateId());
            attempt.addProperty("blueprint",compiled.path().toString());
            attempt.add("sourceChange",change);
            attempt.add("physicalChanges",delta);
            Json.write(sidecars(compiled.path()).resolve("implementation-diff.json"),attempt);
            if(job!=null)job.retain(attempt.deepCopy());
            pending.remove(0);
            pending.asList().add(0,obj("stage","full_fresh_baseline","implementation",implementation,
                    "candidateId",child.candidateId(),"tests",required));
            if(job!=null)job.unfinished(pending);
            var outcome=measure("full_fresh_baseline",compiled.path());
            completeStep();
            String verdict=str(outcome,"status","INCONCLUSIVE");
            attempt.add("runId",outcome.get("runId"));
            attempt.add("acceptance",outcome.get("report"));
            checkCurrent();
            attempt.addProperty("status",verdict);
            if("ERROR".equals(verdict))return finish("ERROR","BASELINE_ERROR");
            if("INCONCLUSIVE".equals(verdict))return finish("INCONCLUSIVE","INCOMPLETE_BASELINE");
            if(!"PASS".equals(verdict))continue;
            result.addProperty("to",implementation);
            result.add("runId",outcome.get("runId"));
            result.add("acceptance",outcome.get("report"));
            result.addProperty("candidateId",child.candidateId());
            result.addProperty("blueprint",compiled.path().toString());
            result.addProperty("revision",require(child.metadata(),"revision"));
            result.add("sourceChange",change);
            result.add("physicalChanges",delta);
            if(job!=null)job.unfinished(new JsonArray());
            return finish("PASS","SATISFIED");
        }
        return finish("FAIL","NO_SATISFYING_IMPLEMENTATION");
    }

    private RslCompiler compiler(Map<String,String> sources) {
        return new RslCompiler(sources,profile,project.lock(),project.writePolicy(),project.editableParameters());
    }

    private static boolean identifier(String name) {
        if(name.isBlank())return false;
        var tokens=Lexer.lex("implementation",name);
        return tokens.size()==2 && tokens.getFirst().kind()==Lexer.Kind.ID && tokens.getFirst().text().equals(name);
    }

    private static Ast.Place find(List<Ast.Stmt> statements,Ast.Span span) {
        for(var stmt:statements) {
            if(stmt instanceof Ast.Place p && p.span().equals(span))return p;
            var found=switch(stmt) {
                case Ast.Block b -> find(b.body(),span);
                case Ast.Part p -> find(p.body(),span);
                case Ast.For f -> find(f.body(),span);
                case Ast.If i -> {
                    var branch=find(i.thenBody(),span);
                    yield branch==null?find(i.elseBody(),span):branch;
                }
                default -> null;
            };
            if(found!=null)return found;
        }
        return null;
    }

    /** Resolve the actual expanded instance; a placement reused by another instance is not editable here. */
    private Edit edit(RslCompiler.Output fresh) throws IOException {
        var placements=fresh.ir().get("layout").getAsJsonArray("placements");
        JsonElement source=null;
        for(var item:placements) {
            var place=item.getAsJsonObject();
            if(instance.equals(str(place,"instance",""))) {
                if(source!=null)throw new IllegalArgumentException("AMBIGUOUS_INSTANCE");
                source=place.get("source");
            }
        }
        if(source==null)throw new IllegalArgumentException("UNKNOWN_INSTANCE");
        int count=0;
        for(var item:placements)if(source.equals(item.getAsJsonObject().get("source")))count++;
        if(count!=1)throw new IllegalArgumentException("SHARED_PLACEMENT");
        var span=Json.GSON.fromJson(source,Ast.Span.class);
        var text=units.get(span.file());
        if(text==null || !span.file().startsWith("src/") || !local(root.resolve(span.file())).startsWith(root.resolve("src")))
            throw new IllegalArgumentException("NOT_AUTHORIZED");
        for(var declaration:Parser.parse(span.file(),text).declarations()) {
            var placement=find(declaration.body(),span);
            if(placement!=null && placement.options().get("using") instanceof Ast.Name name)
                return new Edit(name.span(),name.name());
        }
        throw new IllegalArgumentException("EXPLICIT_USING_REQUIRED");
    }

    private JsonObject selection(Blueprint bp) {
        if(!bp.metadata().has("implementations"))return null;
        for(var item:bp.metadata().getAsJsonArray("implementations")) {
            var choice=item.getAsJsonObject();
            if(instance.equals(str(choice,"instance","")))return choice;
        }
        return null;
    }

    private static boolean using(JsonObject choice,String name) {
        if(choice==null || !yes(choice,"explicit",false))return false;
        String selected=require(choice,"using");
        return selected.equals(name)||selected.endsWith("."+name);
    }

    private static boolean sameDesign(Blueprint a,Blueprint b) {
        return a.designId().equals(b.designId()) && a.profileId().equals(b.profileId()) && a.name().equals(b.name()) &&
                a.parts().equals(b.parts()) && a.ports().equals(b.ports()) && a.cells().equals(b.cells()) &&
                a.entities().equals(b.entities()) && a.blockEntities().equals(b.blockEntities()) &&
                Objects.equals(a.metadata().get("implementations"),b.metadata().get("implementations"));
    }

    private boolean owns(String owner) { return instance.equals(owner) || owner.startsWith(instance+"."); }

    private Map<CellKey,Material> outside(Blueprint bp) {
        var cells=new HashMap<CellKey,Material>();
        for(var c:bp.cells())if(!owns(c.owner()))
            cells.put(new CellKey(c.part(),c.pos()),new Material(c.owner(),c.block(),c.state()));
        return cells;
    }

    private Map<String,String> otherImplementations(Blueprint bp) {
        var selected=new TreeMap<String,String>();
        for(var item:bp.metadata().getAsJsonArray("implementations")) {
            var value=item.getAsJsonObject();
            String owner=str(value,"instance","");
            if(!owns(owner))selected.put(owner,require(value,"using"));
        }
        return selected;
    }

    private String screen(Blueprint child,String implementation,RslCompiler compiler,JsonObject attempt) {
        if(!using(selection(child),implementation))return "UNEXPECTED_SELECTION";
        if(!parent.parts().equals(child.parts()) || !parent.ports().equals(child.ports()) ||
                !parent.profileId().equals(child.profileId()) || !parent.entities().equals(child.entities()) ||
                !parent.blockEntities().equals(child.blockEntities()) || !outside(parent).equals(outside(child)) ||
                !otherImplementations(parent).equals(otherImplementations(child)))return "OUT_OF_SCOPE_CHANGE";
        for(int i=0;i<group.members().size();i++) if(role.equals(group.members().get(i).role()))
            group.plan(i).requireCompatible(child);
        if(Design.diff(parent,child).isEmpty())return "NO_PHYSICAL_CHANGE";
        // A straight isolated repeater chain has an exact delay. Only use the model after it also
        // predicts the archived failure. More general layouts remain eligible for the native replay.
        var trial=frozen.trials().stream().filter(t->t.id().equals(str(diagnostic,"trial",""))).findFirst().orElseThrow();
        String output=require(diagnostic,"port");
        Integer before=edge(parent,parent.port(output),trial),after=edge(child,child.port(output),trial);
        if(before!=null && after!=null && diagnostic.has("observedGt") && before==diagnostic.get("observedGt").getAsInt()) {
            int expected=diagnostic.get("expectedGt").getAsInt();
            attempt.add("timing",obj("model","straight_repeaters","port",output,"priorGt",before,"estimatedGt",after,"expectedGt",expected));
            if(after!=expected)return "TIMING_UNSAT";
        }
        return null;
    }

    private Integer edge(Blueprint bp,Blueprint.Port output,Scenario.Trial trial) {
        var inputs=bp.ports().stream().filter(p->p.direction().equals("input")&&owns(p.owner())).toList();
        if(inputs.size()!=1)return null;
        var in=inputs.getFirst();
        var direction=Pos.dir(output.face());
        var diff=output.pos().sub(in.pos());
        int length=diff.dot(direction);
        if(length<1 || !direction.scale(length).equals(diff) || !Pos.dir(in.face()).equals(direction.scale(-1)))return null;
        int delay=0;
        for(int i=0;i<=length;i++) {
            var cell=bp.cell(output.part(),in.pos().add(direction.scale(i))).orElse(null);
            if(cell==null || !owns(cell.owner()))return null;
            if(cell.block().equals("minecraft:redstone_wire"))continue;
            if(!cell.block().equals("minecraft:repeater") || !Pos.dir(cell.state().get("facing")).equals(direction.scale(-1)))return null;
            delay+=2*Integer.parseInt(cell.state().get("delay"));
        }
        for(var action:trial.actions())if(action.kind().equals("drive") && in.name().equals(action.port()) &&
                action.data().has("value") && action.data().get("value").getAsInt()>0)return action.gt()+delay;
        return null;
    }

    private JsonObject diagnose(JsonObject report) {
        var diagnostics=report.getAsJsonArray("diagnostics");
        if(diagnostics==null || diagnostics.isEmpty())return null;
        for(var element:diagnostics) {
            var diag=element.getAsJsonObject();
            if(!Set.of("TIMING_LATE","TIMING_EARLY","NO_EDGE","TIMING_PHASE").contains(str(diag,"code",""))
                    || !diag.has("port") || !diag.has("expectedGt"))return null;
            var p=parent.port(require(diag,"port"));
            if(!p.direction().equals("output") || !owns(p.owner()))return null;
        }
        return diagnostics.get(0).getAsJsonObject();
    }

    private static List<JsonElement> members(JsonObject group) {
        return group.has("members")?group.getAsJsonArray("members").asList():List.of(group);
    }

    private static boolean sameFailure(JsonObject original,JsonObject actual) {
        if(!"FAIL".equals(str(actual,"status","")))return false;
        var before=members(original);
        var after=members(actual);
        if(before.size()!=after.size())return false;
        for(int i=0;i<before.size();i++) {
            var left=before.get(i).getAsJsonObject();
            var right=after.get(i).getAsJsonObject();
            for(String key:List.of("candidateId","designId","specId","profileId","role","status","assertions","checks","observedEdges"))
                if(!Objects.equals(left.get(key),right.get(key)))return false;
            if(!Repair.comparable(left).equals(Repair.comparable(right)))return false;
        }
        return true;
    }

    private JsonObject measure(String stage,Path bp) throws Exception {
        checkCurrent();
        var bound=bindings.deepCopy();
        bound.addProperty(role,bp.toString());
        var actual=Simulations.run(obj("project",root.toString(),"bindings",bound,"spec",spec.toString(),
                "results",task.resolve("runs").toString(),"offline",true),job==null?null:job.subtask(),work);
        if(!group.specId().equals(require(actual,"specId")) || members(actual).size()!=group.members().size())
            throw new IOException("INCOMPLETE_BASELINE");
        String selected=BlueprintIO.readManifest(bp).candidateId();
        int i=0;
        for(var member:members(actual)) {
            var test=group.plan(i);
            var row=member.getAsJsonObject();
            var owner=group.members().get(i).role();
            String candidate=role.equals(owner)?selected:require(bindings,owner);
            if(!candidate.equals(str(row,"candidateId","")) || !test.specId().equals(str(row,"specId","")))
                throw new IOException("MEMBER_PLAN_MISMATCH "+i);
            var item=obj("stage",stage,"test",test.name(),"member",i++,"role",owner,"work",work.progress());
            for(var field:List.of("groupRunId","runId","report","candidateId","specId","status","assertions","observedEdges","diagnostics"))
                if(row.has(field))item.add(field,row.get(field));
            runs.add(item);
        }
        return actual;
    }

    private void completeStep() {
        pending.remove(0);
        if(job!=null)job.unfinished(pending);
    }

    private void checkCurrent() throws IOException {
        if(job!=null)job.checkpoint();
        var now=Project.open(root);
        if(!project.entry().equals(now.entry()) || !revision.equals(Compile.revision(now,now.sources(entry))) ||
                !project.editableImplementations().equals(now.editableImplementations()) || !profile.id().equals(Compile.targetProfile(now).id()))
            throw new IllegalArgumentException("STALE_REVISION");
    }

    private Path local(Path path) throws IOException {
        var file=path.toRealPath();
        if(!file.startsWith(root))throw new IllegalArgumentException("OUTSIDE_PROJECT");
        return file;
    }
    private Path newTask() throws IOException {
        Path base=Files.createDirectories(root.resolve("out/repairs/implementation-repair"));
        return Files.createDirectory(base.resolve(Json.id("task")));
    }
    private JsonObject finish(String status,String reason) throws IOException {
        result.addProperty("status",status);
        result.addProperty("stopReason",reason);
        if(!"PASS".equals(status))result.addProperty("code","ERROR".equals(status)?reason:status);
        result.add("work",Json.GSON.toJsonTree(work.progress()));
        if(task!=null)Json.write(task.resolve("repair.json"),result);
        return result;
    }
}

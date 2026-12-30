package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.bridge.Jobs;
import dev.rsl.core.*;
import dev.rsl.project.Project;
import dev.rsl.route.WorkBudget;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

/** Apply the same revision and write permissions for every tool caller. */
final class PatchPlan {
    private final JsonObject request;
    private final Path file;
    private final Project project;
    private final Blueprint before;
    private final String baseline,revision,entry;
    private final Acceptance.Group group;
    private final int pivot;
    private final boolean apply;
    private final JsonObject grant;
    private final Set<String> approved=new TreeSet<>();
    private final Set<String> unresolved=new LinkedHashSet<>();
    private final PatchSource.Output edit;
    private final JsonObject answer=new JsonObject();

    Acceptance.Group group() { return group; }
    int pivot() { return pivot; }
    boolean matches(int index) { return group.members().get(index).role().equals(group.members().get(pivot).role()); }
    List<String> types() { return strings(before.metadata(),"typeArguments"); }

    static JsonObject execute(JsonObject args,WorkBudget budget,boolean apply) throws IOException {
        var a=Acceptance.normalized(args);
        var project=project(a);
        var file=path(a,"blueprint");
        var prior=BlueprintIO.read(file);
        var meta=prior.metadata();
        var units=new TreeMap<>(project.sources(require(meta,"entry")));
        String baseline=Compile.revision(project,units);
        var previous=Design.edits(file);
        units.putAll(previous);
        String current=Compile.revision(project,units);
        String expected=require(a,"baseRevision");
        var changes=a.getAsJsonArray("changes");
        if (changes==null || changes.isEmpty()) throw new IllegalArgumentException("EMPTY_PATCH");
        if (!current.equals(expected) || !current.equals(str(meta,"revision",null)) ||
                !baseline.equals(str(meta,"sourceRevision",current))) {
            var affected=new JsonArray();
            for (var change:changes) affected.add(change.getAsJsonObject().get("path"));
            var files=new TreeSet<String>();
            var archived=meta.getAsJsonObject("sourceRevisions");
            if (archived!=null) {
                var now=sourceRevisions(units);
                files.addAll(archived.keySet()); files.addAll(now.keySet());
                files.removeIf(k->Objects.equals(now.get(k),archived.get(k)));
            }
            return obj("status","ERROR","code","STALE_REVISION","message","STALE_REVISION "+expected+" / "+current,
                    "candidateId",prior.candidateId(),"expected",expected,"revision",current,"sourceRevision",baseline,
                    "affected",affected,"changedFiles",files);
        }
        var plan=new PatchPlan(a,project,file,prior,baseline,current,units,previous,apply);
        return plan.build(budget);
    }

    static JsonObject sourceRevisions(Map<String,String> sources) {
        var refs=new JsonObject();
        sources.forEach((file,text)->{
            if (file.startsWith("src/") || file.startsWith("tests/"))
                refs.addProperty(file,Scenario.identity("unit",new JsonPrimitive(text)));
        });
        return refs;
    }

    private PatchPlan(JsonObject a,Project project,Path file,Blueprint prior,String base,String current,
                      Map<String,String> units,Map<String,String> previous,boolean apply) throws IOException {
        this.request=a;
        this.project=project;
        this.file=file;
        this.before=prior;
        this.baseline=base;
        this.revision=current;
        this.apply=apply;
        entry=require(prior.metadata(),"entry");
        if (a.has("group") || a.has("testParameters")) throw new IllegalArgumentException("SELECTOR_CONFLICT 补丁只能沿用已冻结的验收");
        if (a.has("candidateId") && !prior.candidateId().equals(require(a,"candidateId")))
            throw new IllegalArgumentException("CANDIDATE_MISMATCH");
        var restricted=a.has("authorization")?a.getAsJsonObject("authorization"):obj();
        var permitted=new TreeSet<>(project.editableParameters());
        if (prior.metadata().has("editPolicy"))
            permitted.retainAll(strings(prior.metadata().getAsJsonObject("editPolicy"),"parameters"));
        if (restricted.has("paths")) permitted.retainAll(strings(restricted,"paths"));
        for (var e:a.getAsJsonArray("changes")) {
            var change=e.getAsJsonObject();
            String path=require(change,"path");
            if (!permitted.contains(path) || !approved.add(path)) throw new IllegalArgumentException("OUT_OF_SCOPE "+path);
            if (!Set.of("path","before","value").containsAll(change.keySet())) throw new IllegalArgumentException("PATCH_FIELD "+change.keySet());
        }
        var recorded=Acceptance.frozen(obj(),project.root(),file);
        var requested=Acceptance.frozen(a,project.root(),file);
        String selectedRole=str(a,"role",null);
        if (a.has("report")) {
            var result=original(a);
            var evidence=Acceptance.frozen(obj("spec-from-run",result.get("report")),project.root(),file);
            if ((a.has("spec") || a.has("spec-from-run")) && !equivalent(requested,evidence))
                throw new IllegalArgumentException("FROZEN_SPEC_CHANGED "+evidence.specId());
            requested=evidence;
            selectedRole=role(result,prior.candidateId(),str(result,"selectedRole",selectedRole));
        } else if (recorded!=null && !equivalent(recorded,requested)) {
            throw new IllegalArgumentException("FROZEN_SPEC_CHANGED "+recorded.specId()+" / "+requested.specId());
        }
        group=requested;
        if (a.has("test")) {
            String name=require(a,"test");
            if (group==null || group.members().size()!=1) throw new IllegalArgumentException("FROZEN_SPEC_CHANGED "+name);
            String saved=group.plan(0).name();
            if (!saved.equals(name) && !saved.endsWith("."+name)) throw new IllegalArgumentException("FROZEN_SPEC_CHANGED "+name);
        }
        int first=-1;
        if (group!=null) {
            if (selectedRole==null && group.members().stream().map(Acceptance.Member::role).distinct().count()!=1)
                throw new IllegalArgumentException("ROLE_REQUIRED 多角色验收需要指定原角色");
            if (selectedRole==null) selectedRole=group.members().getFirst().role();
            for (int i=0;i<group.members().size();i++) {
                if (!selectedRole.equals(group.members().get(i).role())) continue;
                if (first<0) first=i;
                group.plan(i).requireCompatible(prior);
            }
            if (first<0) throw new IllegalArgumentException("UNKNOWN_ROLE "+selectedRole);
        }
        pivot=first;
        String root=Jobs.current()!=null?Jobs.current().jobId():str(a,"rootJobId",null);
        String actor=str(a,"actor","local");
        grant=obj("actor",actor,"rootJobId",root,"candidateId",prior.candidateId(),"baseRevision",current,
                "role",selectedRole,"specId",group==null?null:group.specId(),"paths",approved);
        for (var pair:restricted.entrySet()) if (!pair.getKey().equals("paths") && !pair.getValue().equals(grant.get(pair.getKey())))
            throw new IllegalArgumentException("OUT_OF_SCOPE "+pair.getKey());
        var source=new PatchSource(prior,units);
        for (var change:a.getAsJsonArray("changes")) source.add(change.getAsJsonObject());
        edit=source.finish(previous);
        unresolved.addAll(source.unresolved);
        var changed=new ArrayList<dev.rsl.lang.Ast.Span>();
        for (var edit:edit.definitions())
            changed.add(Json.GSON.fromJson(edit.getAsJsonObject().get("span"),dev.rsl.lang.Ast.Span.class));
        if (!changed.isEmpty()) {
            var compiler=new dev.rsl.compiler.RslCompiler(units,Compile.targetProfile(project),
                    project.lock(),project.writePolicy(),project.editableParameters());
            var affected=compiler.affectedMachines(changed);
            answer.add("affectedEntries",Json.GSON.toJsonTree(affected));
            for (String machine:affected.keySet())
                if (!machine.equals(entry) && !(!entry.contains(".") && machine.endsWith("."+entry)))
                    unresolved.add("shared definition in "+machine);
        }
        answer.add("authorization",grant);
        answer.add("changes",edit.changes());
        answer.add("sourceChanges",edit.definitions());
        answer.addProperty("baseRevision",revision);
        answer.addProperty("parentCandidateId",prior.candidateId());
        answer.addProperty("verification",group==null?"UNSPECIFIED":"PENDING");
        if (group!=null) {
            answer.addProperty("specId",group.specId());
            answer.addProperty("role",selectedRole);
            var members=new JsonArray();
            for (int i=0;i<group.members().size();i++) members.add(obj("member",i,"role",group.members().get(i).role(),
                    "test",group.plan(i).name(),"planId",group.plan(i).planId(),"rebind",matches(i)));
            answer.add("requiredRuns",members);
        }
        Jobs.bindPatch(grant);
    }

    static JsonObject original(JsonObject args) throws IOException {
        return original(args,false);
    }
    static JsonObject original(JsonObject args,boolean diagnoseOnly) throws IOException {
        var dir=runDir(args).toRealPath();
        var root=Acceptance.root(args,dir).toRealPath();
        var saved=EvidenceView.reportAt(root,dir);
        if (!saved.has("members")) {
            if (args.has("role") && !require(args,"role").equals(str(saved,"role","dut")))
                throw new IllegalArgumentException("ROLE_MISMATCH 原报告成员与选择的角色不同");
            String expected=str(saved,"candidateId",str(saved,"fixtureId",null));
            if (args.has("candidateId") && !require(args,"candidateId").equals(expected))
                throw new IllegalArgumentException("CANDIDATE_MISMATCH");
            if (args.has("blueprint") && !BlueprintIO.readManifest(path(args,"blueprint")).candidateId().equals(expected))
                throw new IllegalArgumentException("CANDIDATE_MISMATCH 所选蓝图不属于该成员");
        }
        if (saved.has("groupRunId") && !saved.has("members")) {
            String parent=require(saved,"groupRunId");
            if(!parent.matches("[a-zA-Z0-9_-]+"))throw new IOException("INVALID_REFERENCE 验收组运行号");
            var aggregate=dir.resolveSibling(parent).toRealPath();
            var group=EvidenceView.reportAt(root,aggregate);
            if (!require(group,"runId").equals(parent) ||
                    group.getAsJsonArray("members").asList().stream().noneMatch(v->saved.get("runId").equals(v.getAsJsonObject().get("runId"))))
                throw new IOException("GROUP_RUN_MISMATCH "+parent);
            dir=aggregate;
        }
        var request=obj("report",dir.toString(),"project",Acceptance.root(args,dir).toString());
        if (args.has("blueprint") && !saved.has("members") && !saved.has("groupRunId")) {
            request.add("blueprint",args.get("blueprint"));
        }
        var verified=Simulations.verify(request);
        if ("HISTORICAL".equals(str(verified,"status","")) ||
                !diagnoseOnly && ("ERROR".equals(str(verified,"status","")) || Diagnosis.diverged(verified)))
            throw new IOException("UNVERIFIED_REPORT "+dir);
        if(saved.has("groupRunId")&&!saved.has("members")&&saved.has("role"))
            verified.add("selectedRole",saved.get("role"));
        verified.addProperty("report",dir.resolve("report.json").toString());
        return verified;
    }
    static String role(JsonObject result,String candidate,String selected) {
        var roles=result.has("bindings")?result.getAsJsonObject("bindings"):obj(str(result,"role","dut"),result.has("fixtureId")?result.get("fixtureId"):result.get("candidateId"));
        var matching=roles.entrySet().stream().filter(e->new JsonPrimitive(candidate).equals(e.getValue())).map(Map.Entry::getKey).toList();
        if (matching.isEmpty() || selected!=null && !matching.contains(selected)) throw new IllegalArgumentException("CANDIDATE_MISMATCH "+candidate);
        if (selected==null && matching.size()>1) throw new IllegalArgumentException("ROLE_REQUIRED "+matching);
        return selected==null?matching.getFirst():selected;
    }
    private static boolean equivalent(Acceptance.Group left,Acceptance.Group right) {
        if (left==null || right==null || !left.specId().equals(right.specId()) || !left.rule().equals(right.rule())
                || left.members().size()!=right.members().size()) return false;
        for (int i=0;i<left.members().size();i++) if (!left.plan(i).sameExecution(right.plan(i))) return false;
        return true;
    }

    private JsonObject refuse() {
        answer.addProperty("status",apply?"ERROR":"PROPOSAL_ONLY");
        answer.addProperty("applicable",false);
        answer.addProperty("code","OUT_OF_SCOPE");
        answer.addProperty("message","OUT_OF_SCOPE "+String.join(", ",unresolved));
        answer.add("unapproved",Json.GSON.toJsonTree(unresolved));
        return answer;
    }

    private JsonObject build(WorkBudget budget) throws IOException {
        if (!unresolved.isEmpty()) return refuse();
        Compile.Product product;
        try (var scope=apply?null:budget.verification()) {
            product=Compile.build(project,entry,null,parameters(before.metadata().getAsJsonObject("parameters")),
                    apply?optional(request,"out"):null,edit.edits(),file,null,budget,Map.of(),Map.of(),Map.of(),obj(),this);
        }
        if (!unresolved.isEmpty()) return refuse();
        if (!apply) return answer;
        var response=result(product);
        answer.entrySet().forEach(e->response.add(e.getKey(),e.getValue()));
        response.addProperty("status","STATIC_OK");
        response.addProperty("applied",true);
        Json.write(sidecars(product.path()).resolve("patch.json"),response);
        return response;
    }

    boolean check(Blueprint bp,String next) throws IOException {
        var changes=Design.diff(before,bp);
        var actual=new JsonArray();
        var prior=PatchSource.instances(before);
        var now=PatchSource.instances(bp);
        if (!prior.keySet().equals(now.keySet())) unresolved.add("instance set");
        var seen=new TreeSet<String>();
        for (var e:prior.entrySet()) {
            String owner=e.getKey();
            var left=e.getValue();
            var right=now.get(owner);
            if (right==null || !Objects.equals(left.get("definition"),right.get("definition"))) { unresolved.add(owner);continue; }
            var params=left.getAsJsonObject("parameters");
            if (params==null) continue;
            var updated=right.getAsJsonObject("parameters");
            if (updated==null || !params.keySet().equals(updated.keySet())) { unresolved.add(owner); continue; }
            for (var arg:params.entrySet()) {
                String key=arg.getKey(),path=owner+"."+key;
                if (arg.getValue().equals(updated.get(key))) continue;
                String origin=path;
                if (left.has("origins") && left.getAsJsonObject("origins").has(key))
                    origin=str(left.getAsJsonObject("origins").getAsJsonObject(key),"path",path);
                actual.add(obj("path",path,"before",arg.getValue(),"after",updated.get(key),"origin",origin));
                if (approved.contains(path)) seen.add(path);
                else if (!approved.contains(origin) || !path.startsWith(origin.substring(0,origin.lastIndexOf('.')+1))) unresolved.add(path);
            }
        }
        for (var path:approved) if (!seen.contains(path)) unresolved.add(path+" unchanged");
        if (!before.ports().equals(bp.ports())) unresolved.add("port contract");
        if (!before.parts().equals(bp.parts())) unresolved.add("physical bounds");
        if (!before.profileId().equals(bp.profileId())) unresolved.add("profile");
        for (var node:changes) {
            var change=node.getAsJsonObject();
            String path=str(change,"sourcePath","");
            if (!approved.contains(path)) unresolved.add(path.isEmpty()?str(change,"kind","physical change"):path);
        }
        answer.add("physicalChanges",changes);
        answer.add("instanceChanges",actual);
        answer.add("recompute",obj("entry",entry,"scope","whole_candidate","attributes",approved,
                "acceptance",group==null?"UNSPECIFIED":"ALL_MEMBERS"));
        answer.addProperty("revision",next);
        answer.addProperty("status","PREVIEW");
        answer.addProperty("applied",false);
        answer.addProperty("applicable",unresolved.isEmpty());
        if (!unresolved.isEmpty()) return false;
        String proposal=Scenario.identity("proposal",obj("authorization",grant,"changes",edit.changes(),
                "revision",next,"physical",changes,"instances",actual,"profileId",bp.profileId()));
        answer.addProperty("proposalId",proposal);
        if (request.has("proposalId") && !require(request,"proposalId").equals(proposal))
            throw new IllegalArgumentException("PROPOSAL_MISMATCH "+proposal);
        if (!apply) return false;
        var current=Project.open(project.root());
        if (!Compile.revision(current,current.sources(entry)).equals(baseline)
                || !current.editableParameters().containsAll(approved)
                || !before.equals(BlueprintIO.read(file)) || !Compile.targetProfile(current).id().equals(bp.profileId()))
            throw new IllegalArgumentException("STALE_REVISION "+revision);
        return true;
    }
}

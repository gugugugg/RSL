package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.exchange.StructureExchange;
import dev.rsl.profile.ProfileComparison;
import dev.rsl.profile.TargetProfile;
import dev.rsl.project.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

/** Local package and physical interchange for all public front ends. */
public final class ExchangeTools {
    private ExchangeTools() {}

    /** Preview never registers an old candidate, spec or run in the destination project. */
    static JsonObject lock(String operation,JsonObject a) throws IOException {
        Path input=a.has("project")?path(a,"project"):Path.of("");
        String requested=str(a,"semanticRevision",null);
        if (operation.equals("lock_update") && !a.has("out"))
            return JsonParser.parseString(Project.updateLock(input,requested).lock()).getAsJsonObject();
        var preview=Project.previewUpdate(input,requested);
        var root=Acceptance.root(obj("project",input.toAbsolutePath().normalize().toString()),null);
        var bindings=priorBindings(root);
        preview.add("previousBindings",bindings);
        if (operation.equals("lock_preview")) return preview;
        var next=Project.migrate(input,requested,path(a,"out"));
        var migration=obj("before",preview.get("previousSemanticRevision"),"after",next.semanticRevision(),
                "previousBindings",bindings,"revision",Compile.revision(next,next.sources()),"entry",next.entry(),
                "requiresNewSpec",preview.get("revisionChanged"));
        Json.write(next.root().resolve("migration.json"),migration);
        var output=JsonParser.parseString(next.lock()).getAsJsonObject();
        output.addProperty("project",next.root().toString());
        output.add("migration",migration);
        return output;
    }

    private static JsonObject priorBindings(Path root) throws IOException {
        var result=new JsonObject();
        for (String kind:List.of("candidates","specs","runs")) {
            var rows=new JsonArray();
            result.add(kind,rows);
            var folder=Acceptance.indexDirectory(root,kind);
            if (!Files.isDirectory(folder)) continue;
            try (var entries=Files.list(folder)) {
                for (var file:entries.filter(f->Files.isRegularFile(f,LinkOption.NOFOLLOW_LINKS) &&
                        f.getFileName().toString().endsWith(".json")).sorted().toList()) {
                    try {
                        var index=Json.read(file);
                        var row=new JsonObject();
                        for (String key:List.of("candidateId","designId","profileId","specId","revision","semanticRevision","runId"))
                            if (index.has(key)) row.add(key,index.get(key));
                        if (kind.equals("specs") && index.has("members")) {
                            var members=new JsonArray();
                            for (var entry:index.getAsJsonArray("members")) {
                                var member=entry.getAsJsonObject();
                                var scenario=member.getAsJsonObject("scenario");
                                var deps=scenario.getAsJsonObject("dependencies");
                                members.add(obj("role",member.get("role"),"test",scenario.get("name"),"entry",scenario.get("target"),
                                        "specId",scenario.get("specId"),"profileId",deps.get("profileId"),
                                        "semanticRevision",deps.get("semanticRevision")));
                            }
                            row.add("members",members);
                        }
                        rows.add(row);
                    } catch (IOException | JsonParseException | IllegalStateException | ClassCastException | NullPointerException failure) {
                        rows.add(obj("reference",file.getFileName().toString(),"status","UNREADABLE"));
                    }
                }
            }
        }
        return result;
    }

    public static JsonObject call(String operation,JsonObject args) throws IOException {
        var a=args.deepCopy();
        if (a.has("blueprint")) a.addProperty("blueprint",Acceptance.candidate(a,require(a,"blueprint")).toString());
        return switch (operation) {
            case "candidate_save" -> save(a);
            case "library_promote" -> {
                var target=new Library(project(a)).promote(require(a,"id"),require(a,"version"),
                        run->Simulations.verify(obj("report",run.toString())));
                yield obj("status","PROMOTED","path",target.toString(),"promotion",Json.read(target.resolve("promotion.json")));
            }
            case "project_export" -> pack(a);
            case "project_import" -> {
                var destination=path(a,"out");
                var report=ProjectArchive.extract(path(a,"archive"),destination);
                String revision=Semantics.revision(report);
                try (var scope=Semantics.use(Semantics.supported(revision)?revision:null)) {
                    if(report.has("requiredCapabilities") && report.getAsJsonArray("requiredCapabilities")
                            .contains(new JsonPrimitive(ObservationArchive.EMBEDDED)))
                        verifyCompactImport(destination,report);
                    yield Acceptance.imported(report,destination);
                }
            }
            case "structure_export" -> {
                var bp=BlueprintIO.read(path(a,"blueprint"));
                var out=path(a,"out");
                var written=StructureExchange.write(out,bp);
                yield obj("candidateId",bp.candidateId(),"designId",bp.designId(),"profileId",bp.profileId(),
                        "files",written.files().stream().map(Path::toString).toList(),
                        "manifest",out.resolveSibling(out.getFileName()+".exchange.json").toString(),"report",written.report());
            }
            case "structure_import" -> physical(a);
            default -> throw new IllegalArgumentException("未知本地交换操作 "+operation);
        };
    }

    private static void verifyCompactImport(Path project,JsonObject bundle) throws IOException {
        var root=project.resolve("out/runs");
        var ids=bundle.getAsJsonArray("runs");
        for(var id:ids) {
            var dir=root.resolve(id.getAsString());
            var report=Json.read(dir.resolve("report.json"));
            if(report.has("groupRunId") && !report.has("members")) {
                var group=report.get("groupRunId");
                if(!ids.contains(group))throw new IOException("MISSING_GROUP "+id+" "+group);
                var parent=Json.read(root.resolve(group.getAsString()).resolve("report.json"));
                if(!parent.has("members") || parent.getAsJsonArray("members").asList().stream()
                        .noneMatch(row->id.equals(row.getAsJsonObject().get("runId"))))
                    throw new IOException("GROUP_RUN_MISMATCH "+id);
                continue; // The group is verified together with all its members.
            }
            if(report.has("branch") && report.getAsJsonObject("branch").has("parentRunId")
                    && !ids.contains(report.getAsJsonObject("branch").get("parentRunId")))
                throw new IOException("MISSING_RESTORE_PARENT "+id);
            if(report.has("snapshotAttempt") && !ids.contains(report.getAsJsonObject("snapshotAttempt").get("runId")))
                throw new IOException("MISSING_RESTORE_ATTEMPT "+id);
            var verified=Simulations.verify(obj("report",dir.toString(),"spec",bundle.get("specId")));
            if(yes(verified,"historicalOnly",false) || !id.equals(verified.get("runId")))
                throw new IOException("COMPACT_RUN_REQUIRED "+id);
        }
    }

    private static JsonObject physical(JsonObject a) throws IOException {
        var project=project(a);
        var profile=TargetProfile.read(project.profilePath());
        var read=StructureExchange.readPlaced(path(a,"source"),profile.id(),str(a,"dimension",null),
                a.has("offset")?pos(a.get("offset")):null);
        var bp=read.blueprint();
        Semantics.stamp(bp.metadata());
        ProfileComparison.stamp(bp,profile);
        var gaps=new LinkedHashSet<String>();
        for (var part:bp.parts()) try {profile.dimension(part.dimension());}
        catch (IllegalArgumentException failure) {gaps.add(failure.getMessage());}
        for (var cell:bp.cells()) if (cell.material()) try {profile.block(cell.block(),cell.state());}
        catch (IllegalArgumentException failure) {gaps.add(failure.getMessage());}
        var known=profile.entities();
        for (var entity:bp.entities()) if (!known.contains(str(entity,"id",""))) gaps.add("UNKNOWN_ENTITY "+entity.get("id"));
        for (var records:List.of(bp.entities(),bp.blockEntities())) for (var entry:records)
            if (entry.has("inventory")) for (var item:entry.getAsJsonArray("inventory")) {
                var stack=item.getAsJsonObject();
                try {
                    int limit=profile.maxStackSize(require(stack,"id"));
                    var components=stack.getAsJsonObject("components");
                    if (components!=null && components.has("minecraft:max_stack_size"))
                        limit=components.get("minecraft:max_stack_size").getAsInt();
                    if (stack.has("count") && (stack.get("count").getAsInt()>limit || stack.get("count").getAsInt()<=0))
                        gaps.add("STACK_LIMIT "+stack.get("id")+" "+stack.get("count")+"/"+limit);
                } catch (IllegalArgumentException failure) {gaps.add(failure.getMessage());}
            }
        var compatibility=obj("canRead",true,"canCompile",false,"canRetest",false,"canDeploy",gaps.isEmpty(),
                "missing",obj("read",List.of(),"compile",List.of("NO_DESIGN_SOURCE"),"retest",List.of("NO_FROZEN_SPEC"),"deploy",gaps));
        read.report().add("compatibility",compatibility);
        if (!gaps.isEmpty()) bp.metadata().addProperty("buildable",false);
        Path out=path(a,"out");
        if (Files.exists(out)) throw new FileAlreadyExistsException(out.toString());
        BlueprintIO.write(out,bp);
        Acceptance.recordCandidate(project.root(),bp,out);
        var result=compatibility.deepCopy();
        result.addProperty("candidateId",bp.candidateId());
        result.addProperty("designId",bp.designId());
        result.addProperty("profileId",bp.profileId());
        result.addProperty("blueprint",out.toString());
        result.add("report",read.report());
        return result;
    }

    private static JsonObject pack(JsonObject a) throws IOException {
        var project=project(a);
        var file=path(a,"blueprint");
        var edited=Design.edits(file);
        var units=new TreeMap<>(project.sources());
        units.putAll(edited);
        var bp=BlueprintIO.read(file);
        var revision=Compile.revision(project,units);
        if (a.has("revision") && !revision.equals(a.remove("revision").getAsString())
                || bp.metadata().has("revision") && !revision.equals(require(bp.metadata(),"revision")))
            throw new IllegalArgumentException("STALE_REVISION 请选用与蓝图一致的工程和修改记录");
        var spec=Acceptance.exportPath(a,project.root(),file);
        var group=Acceptance.readGroup(spec);
        var selected=new LinkedHashMap<String,Path>();
        var extras=new LinkedHashSet<Path>();
        boolean compact=yes(a,"compact",false);
        var refs=new LinkedHashSet<>(strings(a,"runs"));
        for (String extra:strings(a,"extras")) {
            var input=Path.of(extra).toAbsolutePath().normalize();
            if (Files.isDirectory(input) && Files.isRegularFile(input.resolve("report.json"))
                     || input.endsWith("report.json")) refs.add(extra);
            else {
                var owner=ProjectArchive.snapshotOwner(input);
                owner.ifPresent(path->refs.add(path.toString()));
                extras.add(input);
            }
        }
        for(String ref:refs) {
            try { include(project,file,group,ref,selected,new HashSet<>()); }
            catch(IOException failure) {
                if(!compact)throw failure;
                throw new IOException("COMPACT_RUN_REQUIRED "+ref+" "+failure.getMessage()+" 请改用兼容导出或重新选择运行",failure);
            }
        }
        var attachments=new LinkedHashSet<>(selected.values());
        attachments.addAll(extras);
        return ProjectArchive.export(project,path(a,"out"),file,spec,List.copyOf(attachments),edited,compact);
    }

    private static void remember(Map<String,Path> runs,String id,Path dir) throws IOException {
        if (!id.matches("[a-zA-Z0-9_-]+")) throw new IOException("INVALID_RUN_ID "+id);
        var previous=runs.putIfAbsent(id,dir);
        if (previous!=null && !Files.isSameFile(previous,dir)) throw new IOException("DUPLICATE_RUN_ID "+id);
    }

    private static JsonObject include(Project project,Path file,Acceptance.Group group,String reference,
                                      Map<String,Path> runs,Set<String> exportChain) throws IOException {
        return include(project,file,group,reference,runs,exportChain,null);
    }

    // A failed snapshot attempt and its fallback share the same parent, not each other's verdict.
    static void checkAttempt(JsonObject fallback,JsonObject failed) throws IOException {
        var link=fallback.getAsJsonObject("snapshotAttempt");
        var branch=failed.getAsJsonObject("branch");
        var resume=fallback.getAsJsonObject("branch");
        String id=require(link,"runId");
        if (branch==null || resume==null || !id.equals(str(failed,"runId","")) || !branch.equals(link.get("branch"))
                || !"L3".equals(str(branch,"attemptedLevel","")) || !"DIVERGED".equals(str(branch,"comparison",""))
                || failed.has("snapshotAttempt") || failed.has("groupRunId"))
            throw new IOException("RESTORE_ATTEMPT_MISMATCH "+id);
        for (String key:List.of("candidateId","designId","specId","planId","profileId","member","role","rootJobId","attempt"))
            if (!Objects.equals(failed.get(key),fallback.get(key))) throw new IOException("RESTORE_ATTEMPT_MISMATCH "+id+" "+key);
        for (String key:List.of("parentRunId","trial","at","phase","baseSpecRevision","baseMember","baseRole"))
            if (!Objects.equals(branch.get(key),resume.get(key))) throw new IOException("RESTORE_ATTEMPT_MISMATCH "+id+" "+key);
    }

    private static JsonObject include(Project project,Path file,Acceptance.Group group,String reference,
                                      Map<String,Path> runs,Set<String> exportChain,JsonObject fallback) throws IOException {
        var dir=runDir(obj("project",project.root().toString(),"report",reference));
        var archive=Json.read(dir.resolve("report.json"));
        var id=require(archive,"runId");
        if (reference.matches("[a-zA-Z0-9_-]+") && !Files.exists(Path.of(reference)) && !id.equals(reference))
            throw new IOException("RUN_ID_MISMATCH "+reference);
        if (!group.specId().equals(str(archive,"specId",""))) throw new IOException("SPEC_ID_MISMATCH "+id);
        if (archive.has("members") && archive.has("bindings")) {
            var ids=new HashSet<JsonElement>(archive.getAsJsonObject("bindings").asMap().values());
            if (ids.size()>1) throw new IOException("MULTIPLE_CANDIDATES 当前导出只支持所有角色使用同一选定候选的验收组");
        }
        if (archive.has("candidateId") && !BlueprintIO.readManifest(file).candidateId().equals(str(archive,"candidateId","")))
            throw new IOException("CANDIDATE_ID_MISMATCH "+id+" candidateId "+archive.get("candidateId"));
        if (Files.exists(dir.resolve("fixture-swap.json"))) throw new IOException("DIAGNOSTIC_ONLY "+id);
        if (exportChain!=null && !exportChain.add(id)) throw new IOException("RUN_PARENT_CYCLE "+id);
        boolean restored=archive.has("branch");
        if (restored) {
            var branch=archive.getAsJsonObject("branch");
            if (exportChain==null || !branch.has("exploratory") || branch.get("exploratory").getAsBoolean()
                    || branch.has("inputs") || !group.specId().equals(str(branch,"baseSpecId","")))
                throw new IOException("DIAGNOSTIC_ONLY "+id);
            if (fallback!=null) checkAttempt(fallback,archive);
            else {
                if (!"MATCH".equals(str(branch,"comparison","")) || !yes(branch,"inheritVerdict",true))
                    throw new IOException("DIAGNOSTIC_ONLY "+id);
                String parent=require(branch,"parentRunId");
                if (!parent.matches("[a-zA-Z0-9_-]+")) throw new IOException("INVALID_RUN_ID "+parent);
                var source=dir.resolveSibling(parent);
                var prior=Json.read(source.resolve("report.json"));
                for (String key:List.of("candidateId","specId","profileId","role","member"))
                    if (!Objects.equals(prior.get(key),archive.get(key))) throw new IOException("RESTORE_PARENT_MISMATCH "+id+" "+key);
                if (!parent.equals(str(prior,"runId",""))) throw new IOException("RESTORE_PARENT_MISMATCH "+id);
                include(project,file,group,source.toString(),runs,exportChain);
                if (archive.has("snapshotAttempt")) {
                    String failed=require(archive.getAsJsonObject("snapshotAttempt"),"runId");
                    if (!failed.matches("[a-zA-Z0-9_-]+")) throw new IOException("INVALID_RUN_ID "+failed);
                    var attempt=dir.resolveSibling(failed);
                    if (!Files.isRegularFile(attempt.resolve("report.json"))) throw new IOException("MISSING_RESTORE_ATTEMPT "+failed);
                    include(project,file,group,attempt.toString(),runs,exportChain,archive);
                }
            }
        } else if (fallback!=null || Files.isRegularFile(dir.resolve("branch.json"))) throw new IOException("MISSING_BRANCH_RECORD "+id);
        if (!archive.has("members") && archive.has("groupRunId")) {
            String parent=require(archive,"groupRunId");
            if (parent.equals(id) || !parent.matches("[a-zA-Z0-9_-]+")) throw new IOException("GROUP_ID_MISMATCH "+id);
            var parentDir=dir.resolveSibling(parent);
            var data=Json.read(parentDir.resolve("report.json"));
            if (!data.has("members") || data.getAsJsonArray("members").asList().stream().noneMatch(m->
                    id.equals(str(m.getAsJsonObject(),"runId","")))) throw new IOException("GROUP_RUN_MISMATCH "+id);
            return include(project,file,group,parentDir.toString(),runs,exportChain);
        }
        var result=Simulations.verify(obj("blueprint",file.toString(),"report",dir.toString(),"spec",group.specId()));
        if (!id.equals(str(result,"runId","")) || result.has("historicalOnly")) throw new IOException("HISTORICAL_ONLY "+id);
        remember(runs,id,dir);
        if (archive.has("members")) {
            if (!group.rule().equals(archive.get("rule")) || group.members().size()!=archive.getAsJsonArray("members").size())
                throw new IOException("GROUP_MISMATCH "+id);
            for (var member:archive.getAsJsonArray("members")) {
                var child=require(member.getAsJsonObject(),"runId");
                remember(runs,child,dir.resolveSibling(child));
            }
        } else {
            int index=restored ? archive.get("member").getAsInt() : 0;
            if ((!restored && group.members().size()!=1) || index<0 || index>=group.members().size() ||
                    !group.plan(index).sameExecution(Json.read(dir.resolve("scenario.json"),Scenario.class)))
                throw new IOException("FROZEN_SPEC_CHANGED "+group.specId());
        }
        return result;
    }

    private static JsonObject save(JsonObject a) throws IOException {
        var p=project(a);
        var file=path(a,"blueprint");
        var bp=BlueprintIO.read(file);
        Semantics.requireCurrent(bp,null);
        if (bp.metadata().has("environmentOnly")) throw new IllegalArgumentException("环境测试夹具不能存为元件");
        var sources=new TreeMap<>(p.sources());
        sources.putAll(Design.edits(file));
        String revision=Compile.revision(p,sources);
        if (!revision.equals(str(bp.metadata(),"revision","")) || a.has("revision") && !revision.equals(a.remove("revision").getAsString()))
            throw new IllegalArgumentException("STALE_REVISION "+bp.candidateId());
        String name=str(a,"name",bp.name().toLowerCase(Locale.ROOT));
        String id=name.contains("/")?name:"ai/"+name;
        var materials=new TreeMap<String,Integer>();
        for (var cell:bp.cells()) if (cell.material()) materials.merge(cell.block(),1,Integer::sum);
        long volume=0;
        int width=0,height=0,depth=0;
        for (var part:bp.parts()) {
            var span=part.max().sub(part.min()).add(1,1,1);
            volume+=(long)span.x()*span.y()*span.z();
            width=Math.max(width,span.x());height=Math.max(height,span.y());depth=Math.max(depth,span.z());
        }
        String kind=str(bp.metadata(),"kind","machine");
        var trace=bp.metadata().getAsJsonObject("traceData");
        if (trace!=null && trace.has("instances")) for (var instance:trace.getAsJsonArray("instances")) {
            var row=instance.getAsJsonObject();
            if (str(row,"path","").isEmpty()) {kind=str(row,"kind",kind);break;}
        }
        var card=obj("id",id,"name",bp.name(),"entry",bp.metadata().get("entry"),"version",str(a,"version","0.1.0"),
                "candidateId",bp.candidateId(),"designId",bp.designId(),"profileId",bp.profileId(),"kind",kind,
                "interfaces",bp.ports().stream().map(Blueprint.Port::type).distinct().toList(),
                "ports",bp.ports(),"tags",List.of("candidate"),"volume",volume,"width",width,"height",height,"depth",depth,
                "materials",materials,"coverage",List.of(),"originProject",p.name(),"source",str(a,"source",p.name()),
                "shape",width+"x"+height+"x"+depth,"category","candidate","orientations",List.of("identity"),
                "interfaceVersion",p.language(),"minecraft",p.minecraft(),"loader",p.loader(),
                "geometry",bp.parts(),"dependencies",JsonParser.parseString(p.lock()));
        for (String key:List.of("parameters","semanticRevision","revision","parentCandidateId","anchors","requires","obligations"))
            if (bp.metadata().has(key)) card.add(key,bp.metadata().get(key));
        var refs=new LinkedHashSet<>(strings(a,"reports"));
        if (a.has("report")) refs.add(require(a,"report"));
        if (a.has("runId")) refs.add(require(a,"runId"));
        var selected=Acceptance.normalized(a);
        var group=Acceptance.frozen(selected,p.root(),file);
        if (group==null && !refs.isEmpty()) group=Acceptance.frozen(obj("spec-from-run",refs.iterator().next()),p.root(),file);
        var runs=new LinkedHashMap<String,Path>();
        var ids=new HashSet<String>();
        if (group!=null) {
            for (int i=0;i<group.members().size();i++) group.plan(i).requireCompatible(bp);
            if (a.has("test") && group.members().stream().noneMatch(m->m.scenario().name().equals(require(a,"test"))
                    || m.scenario().name().endsWith("."+require(a,"test")))) throw new IOException("TEST_MISMATCH "+a.get("test"));
            card.addProperty("specId",group.specId());
            for (String ref:refs) {
                var run=include(p,file,group,ref,runs,null);
                String runId=require(run,"runId");
                if (!ids.add(runId)) continue;
                var coverage=obj("profileId",bp.profileId(),"candidateId",bp.candidateId(),"runId",runId,
                        "status",str(run,"status","MEASURE"),"specId",group.specId(),"parameters",bp.metadata().get("parameters"),
                        "orientation","identity","environment",group.members().stream().map(m->m.scenario().environment()).distinct().toList(),
                        "report","runs/"+runId+"/report.json","test",group.members().stream().map(m->m.scenario().name()).toList());
                if (run.has("members")) coverage.add("rule",run.get("rule"));
                card.getAsJsonArray("coverage").add(coverage);
            }
        } else if (a.has("test")) throw new IOException("MISSING_SPEC "+a.get("test"));
        var dir=new Library(p).saveCandidate(card,sources);
        Files.copy(file,dir.resolve("candidate.rsbp"));
        for (String side:List.of("patch.json","profile.json","repair.json")) {
            Path src=sidecars(file).resolve(side);
            if (Files.isRegularFile(src)) Files.copy(src,dir.resolve(side));
        }
        if (group!=null) {
            Json.write(dir.resolve("acceptance.json"),group);
            Json.write(dir.resolve("scenario.json"),group.plan(0));
        }
        for (var entry:runs.entrySet()) {
            var target=dir.resolve("runs").resolve(entry.getKey());
            Library.copyRun(entry.getValue(),target);
            if(!Files.isRegularFile(target.resolve("candidate.rsbp")) && Files.isRegularFile(target.resolve("scenario.json")))
                Files.copy(file,target.resolve("candidate.rsbp"));
        }
        if(runs.size()==1)Library.singleReport(dir,dir.resolve("runs").resolve(runs.keySet().iterator().next()));
        return obj("status","SAVED","candidateId",bp.candidateId(),"tier","candidates","path",dir.toString(),"card",card);
    }
}

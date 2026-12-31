package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.history.WorldCopy;
import dev.rsl.profile.ProfileComparison;
import dev.rsl.profile.TargetProfile;
import dev.rsl.project.Project;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

/** Read-only compatibility decisions. Reuse never publishes a new run or a deployment grant. */
final class CompatibilityTools {
    private CompatibilityTools() {}

    static void stamp(Blueprint bp,TargetProfile profile,Project project) {
        ProfileComparison.stamp(bp,profile);
        MountMigration.stamp(bp);
        bp.metadata().add("editPolicy",obj("write",project.writePolicy(),"parameters",project.editableParameters(),
                "networks",project.editableNetworks(),"implementations",project.editableImplementations()));
    }

    static void requireTarget(Blueprint bp,Scenario plan,TargetProfile compiled,TargetProfile active) {
        if (compiled.id().equals(active.id()) && bp.profileId().equals(compiled.id())) return;
        var diff=ProfileComparison.compare(compiled,active,bp,plan);
        if (!diff.getAsJsonArray("conflicts").isEmpty())
            throw new IllegalArgumentException("RECOMPILE_REQUIRED "+bp.candidateId()+" "+plan.specId()+" "+diff.get("conflicts"));
    }

    static JsonObject imported(JsonObject report,Path root) throws IOException {
        root=root.toAbsolutePath().normalize();
        var args=obj("project",root.toString());
        for (String field:List.of("blueprint","spec","profile")) {
            var file=root.resolve(require(report,field)).normalize();
            if (!file.startsWith(root)) throw new IOException("Invalid bundle "+field);
            args.addProperty(field,file.toString());
        }
        args.add("compiledProfile",args.get("profile"));
        var compatibility=compare(args);
        for (String phase:List.of("Read","Compile","Retest","Deploy")) {
            String key=phase.toLowerCase(Locale.ROOT);
            var gaps=compatibility.getAsJsonObject("missing").getAsJsonArray(key);
            if (phase.equals("Compile")) {
                for (String field:List.of("missingDependencies","missingDependencySources"))
                    if (report.has(field)) for (var item:report.getAsJsonArray(field)) gaps.add(field+" "+item.getAsString());
            }
            if ((phase.equals("Compile") || phase.equals("Retest")) && !yes(report,"currentSemantics",false))
                gaps.add("BUNDLE_SEMANTIC_REVISION");
            if ((phase.equals("Compile") || phase.equals("Retest")) && report.has("lockConflict"))
                gaps.add("LOCK_CONFLICT "+report.get("lockConflict"));
            compatibility.addProperty("can"+phase,gaps.isEmpty());
            report.addProperty("can"+phase,gaps.isEmpty());
        }
        report.add("compatibility",compatibility);
        return report;
    }

    static final class Search {
        private final Map<String,Integer> requests=new HashMap<>();
        private final Map<CandidateReuse.Physical,String> installations=new HashMap<>();
        private final JsonArray duplicates=new JsonArray();
        private int index;
        boolean request(JsonElement parameters) {
            Integer prior=requests.putIfAbsent(CandidateReuse.key(parameters),index++);
            if (prior==null) return true;
            duplicates.add(obj("reason","SAME_PARAMETERS","variant",index-1,"originalVariant",prior,"parameters",parameters));
            return false;
        }
        boolean accept(Blueprint bp,JsonObject row) {
            String prior=installations.putIfAbsent(CandidateReuse.physical(bp),bp.candidateId());
            if (prior==null) return true;
            duplicates.add(obj("reason","SAME_INSTALLATION","variant",index-1,"candidateId",bp.candidateId(),
                    "blueprint",row.get("blueprint"),"sameAs",prior,"specId",row.get("specId")));
            return false;
        }
        JsonArray duplicates() { return duplicates; }
    }

    private record Selection(Path file,Blueprint bp,TargetProfile compiled,TargetProfile active,
                             List<Scenario> plans,JsonObject rule,JsonObject result) {}
    private static TargetProfile catalog(Path file,List<String> issues) {
        try { return TargetProfile.read(file); }
        catch (IOException|IllegalArgumentException|JsonParseException e) {
            issues.add("PROFILE "+file+" "+e.getMessage());
            return null;
        }
    }
    private static void availability(JsonObject result,String name,Collection<String> gaps) {
        result.addProperty("can"+name,gaps.isEmpty());
        result.getAsJsonObject("missing").add(name.toLowerCase(Locale.ROOT),Json.GSON.toJsonTree(gaps));
    }

    private static void checkSource(Project project,Blueprint bp,Path file,TargetProfile target,Set<String> issues) {
        if (project==null) return;
        try {
            var units=new TreeMap<>(project.sources(str(bp.metadata(),"entry",bp.name())));
            units.putAll(Design.edits(file));
            if (!bp.metadata().has("revision")) issues.add("MISSING_SOURCE_REVISION");
            else if (!Compile.revision(project,units).equals(require(bp.metadata(),"revision"))) {
                issues.add("SOURCE_REVISION_CHANGED "+require(bp.metadata(),"revision"));
                var recorded=bp.metadata().getAsJsonObject("editPolicy");
                if (recorded!=null && (!project.editableParameters().equals(new TreeSet<>(strings(recorded,"parameters")))
                        || !project.editableNetworks().equals(new TreeSet<>(strings(recorded,"networks")))
                        || !project.editableImplementations().equals(new TreeSet<>(strings(recorded,"implementations")))))
                    issues.add("LOCAL_EDIT_SCOPE_CHANGED 本机 rsl.toml [edit] 与历史候选不同，请按本机授权重新构建或核准原范围");
            }
            if (target==null) return;
            if (!target.minecraft().equals(project.minecraft())) issues.add("TARGET_MINECRAFT "+project.minecraft());
            if (!project.loader().equals(target.loader()) && !(project.loader().equals("fabric")
                    && target.loader().equals(target.mods().get("fabricloader")))) issues.add("TARGET_LOADER "+project.loader());
            for (var part:bp.parts()) target.dimension(part.dimension());
            for (var cell:bp.cells()) if (cell.material()) target.block(cell.block(),cell.state());
            for (var tile:bp.blockEntities()) if (tile.has("inventory"))
                for (var entry:tile.getAsJsonArray("inventory")) {
                    var stack=entry.getAsJsonObject();
                    if (stack.get("count").getAsInt()>target.maxStackSize(require(stack,"id")))
                        issues.add("STACK_LIMIT "+stack.get("id")+" slot "+stack.get("slot"));
                }
        } catch (IOException|IllegalArgumentException failure) { issues.add(failure.getMessage()); }
    }

    private static Selection inspect(JsonObject a) throws IOException {
        Path file=Acceptance.candidate(a,require(a,"blueprint"));
        var bp=BlueprintIO.read(file);
        var compile=new LinkedHashSet<>(Semantics.gaps(bp,null));
        var retest=new LinkedHashSet<>(compile);
        var deploy=new LinkedHashSet<String>();
        Project project=null;
        try { project=Project.open(a.has("project")?path(a,"project"):file); }
        catch (IOException|IllegalArgumentException failure) { compile.add("PROJECT "+failure.getMessage()); }
        var paths=new ArrayList<String>();
        var base=a.has("compiledProfile")?path(a,"compiledProfile"):sidecars(file).resolve("profile.json");
        var old=Files.isRegularFile(base)?catalog(base,paths):null;
        if (old!=null && !old.id().equals(bp.profileId())) {
            paths.add("COMPILED_PROFILE_MISMATCH "+base);
            old=null;
        }
        var active=a.has("profile")?catalog(path(a,"profile"),paths):
                project!=null?catalog(project.profilePath(),paths):old;
        if (project==null && !a.has("profile") && a.has("project")) {
            var root=Acceptance.root(a,file);
            if (Files.isRegularFile(root.resolve("rsl.toml"))) try { active=catalog(Project.profileAt(root),paths); }
            catch (IOException failure) { active=null;paths.add("TARGET_PROFILE "+failure.getMessage()); }
        }
        if (old==null && !a.has("compiledProfile") && active!=null && active.id().equals(bp.profileId())) old=active;
        if (old==null) retest.add("MISSING_COMPILED_PROFILE "+bp.profileId());
        if (active==null) {
            compile.add("MISSING_TARGET_PROFILE");
            retest.add("MISSING_TARGET_PROFILE");
            deploy.add("MISSING_TARGET_PROFILE");
        }
        checkSource(project,bp,file,active,compile);
        List<Scenario> plans=List.of();
        JsonObject rule=obj("member",0);
        try {
            var selection=Acceptance.normalized(a);
            if (!selection.has("spec") && !selection.has("spec-from-run") && !Files.exists(sidecars(file).resolve("scenario.json"))) {
                String run=str(a,"report",str(a,"runId",null));
                if (run==null && a.has("reports") && !a.getAsJsonArray("reports").isEmpty())
                    run=a.getAsJsonArray("reports").get(0).getAsString();
                if (run!=null) selection.addProperty("spec-from-run",run);
            }
            plans=Acceptance.resolveScenarios(selection,file);
            rule=Acceptance.resolveRule(selection,file);
        } catch (IOException|IllegalArgumentException failure) { retest.add(failure.getMessage()); }
        var comparable=new ArrayList<Scenario>();
        if (plans.isEmpty()) retest.add("MISSING_SPEC");
        for (var plan:plans) {
            retest.addAll(WorldCopy.gaps(plan));
            try { plan.requireCompatible(bp);comparable.add(plan); }
            catch (IllegalArgumentException failure) { retest.add(failure.getMessage()); }
        }
        JsonObject result;
        if (old!=null && active!=null) {
            result=ProfileComparison.compareGroup(old,active,bp,comparable);
            for (var conflict:result.getAsJsonArray("conflicts")) retest.add("RECOMPILE_REQUIRED "+conflict.getAsString());
            for (var change:result.getAsJsonArray("usedChanges")) {
                var d=change.getAsJsonObject();
                if ("removed".equals(require(d,"change")) && !Set.of("setting","pack").contains(require(d,"kind"))
                        && (!d.has("firstUse") || !d.getAsJsonObject("firstUse").has("trial")))
                    compile.add("MISSING_RULE "+require(d,"kind")+" "+require(d,"id"));
            }
        } else result=obj("status","MISSING_DEPENDENCIES","compiled",bp.profileId(),"running",active==null?null:active.id(),
                "semanticGaps",Semantics.gaps(bp,null),"conflicts",List.of(),"usedChanges",List.of());
        if (active!=null) {
            var placement=ProfileComparison.deployment(bp,active,old);
            for (var conflict:placement.getAsJsonArray("conflicts")) deploy.add("RECOMPILE_REQUIRED "+conflict.getAsString());
            for (var missing:placement.getAsJsonArray("missing")) deploy.add(missing.getAsString());
            result.add("deployment",placement);
        }
        result.add("missing",obj());
        result.add("profileDiagnostics",Json.GSON.toJsonTree(paths));
        result.addProperty("candidateId",bp.candidateId());
        result.addProperty("designId",bp.designId());
        if (!plans.isEmpty()) result.addProperty("specId",plans.getFirst().specId());
        availability(result,"Read",List.of());
        availability(result,"Compile",compile);
        availability(result,"Retest",retest);
        availability(result,"Deploy",deploy);
        var affected=new JsonArray();
        if ("RECOMPILE_REQUIRED".equals(require(result,"status")) || deploy.stream().anyMatch(x->x.startsWith("RECOMPILE_REQUIRED")))
            affected.add(obj("candidateId",bp.candidateId(),"action","COMPILE_NEW_CANDIDATE"));
        if (!retest.isEmpty()) for (var plan:plans)
            affected.add(obj("specId",plan.specId(),"test",plan.name(),"action","RETEST"));
        if (!deploy.isEmpty()) affected.add(obj("candidateId",bp.candidateId(),"action","RECHECK_DEPLOYMENT"));
        result.add("revalidate",affected);
        return new Selection(file,bp,old,active,plans,rule,result);
    }

    static JsonObject compare(JsonObject args) throws IOException {
        try { return inspect(args).result; }
        catch (IOException failure) {
            var issues=List.of(failure.getMessage());
            var result=obj("status","UNREADABLE","missing",obj());
            for (var phase:List.of("Read","Compile","Retest","Deploy")) availability(result,phase,issues);
            return result;
        }
    }

    private static boolean samePlans(Selection left,Selection right) {
        if (left.plans.isEmpty() || left.plans.size()!=right.plans.size() || !left.rule.equals(right.rule)) return false;
        for (int i=0;i<left.plans.size();i++) {
            var a=left.plans.get(i);
            var b=right.plans.get(i);
            if (!a.specId().equals(b.specId()) || !a.sameExecution(b)) return false;
        }
        return true;
    }

    private static JsonObject subset(JsonObject rules,String registry) {
        var selected=new JsonObject();
        rules.entrySet().forEach(entry->{
            String key=entry.getKey();
            if (key.startsWith("target ") || key.startsWith("mod ") || key.startsWith(registry+" ")
                    || key.startsWith("registry "+registry+" ") || key.startsWith("tag "+registry+" "))
                selected.add(key,entry.getValue());
        });
        return selected;
    }
    private static JsonObject checks(Selection original,Selection current,boolean samePhysical) {
        var a=original.bp;
        var b=current.bp;
        boolean known=original.compiled!=null && current.active!=null && Semantics.gaps(a,null).isEmpty()
                && Semantics.gaps(b,null).isEmpty();
        var old=known?ProfileComparison.rules(a,original.compiled,false):new JsonObject();
        var now=known?ProfileComparison.rules(b,current.active,false):new JsonObject();
        boolean blocks=known && subset(old,"minecraft:block").equals(subset(now,"minecraft:block"));
        boolean dimension=known && subset(old,"minecraft:dimension").equals(subset(now,"minecraft:dimension"));
        boolean states=blocks && a.cells().stream().map(c->List.of(c.block(),c.state())).toList()
                .equals(b.cells().stream().map(c->List.of(c.block(),c.state())).toList());
        boolean shape=states && dimension && a.parts().equals(b.parts()) && a.cells().stream()
                .map(c->List.of(c.part(),c.pos())).toList().equals(b.cells().stream().map(c->List.of(c.part(),c.pos())).toList());
        boolean slots=known && subset(old,"minecraft:item").equals(subset(now,"minecraft:item"))
                && subset(old,"minecraft:data_component_type").equals(subset(now,"minecraft:data_component_type"))
                && CandidateReuse.records(a.blockEntities()).equals(CandidateReuse.records(b.blockEntities()))
                && CandidateReuse.records(a.entities()).equals(CandidateReuse.records(b.entities()));
        boolean ports=Semantics.gaps(a,null).isEmpty() && Semantics.gaps(b,null).isEmpty()
                && a.ports().stream().map(Scenario::describe).toList().equals(b.ports().stream().map(Scenario::describe).toList());
        return obj("blockStates",states,"supportGeometry",shape,"inventoryCounts",slots,"portTypes",ports,
                "designChecks",known && old.equals(now) && samePhysical && a.designId().equals(b.designId()),
                "dependencies",obj("blockStates",List.of("states","blockRules"),"supportGeometry",List.of("blockStates","cells","parts","dimensions"),
                        "inventoryCounts",List.of("inventories","items","components"),"portTypes",List.of("ports","semanticRevision"),
                        "designChecks",List.of("designId","physical","usedRules")));
    }

    private static void requireEvidence(boolean condition,String detail) throws IOException {
        if (!condition) throw new IOException(detail);
    }

    /** Verify the actual sampling window and binding as well as the archived assertion verdict. */
    private static void coverage(Path dir,Selection prior,int index,JsonObject group,JsonObject frozen,
                                 Set<String> samples,Set<String> runs) throws IOException {
        var plan=prior.plans.get(index);
        var original=Json.read(dir.resolve("scenario.json"),Scenario.class);
        var raw=ObservationArchive.readOriginal(dir);
        var report=Json.read(dir.resolve("report.json"));
        String run=require(raw,"runId");
        requireEvidence(run.equals(require(report,"runId")) && runs.add(run),"DUPLICATE_OR_MISMATCHED_MEMBER "+run);
        if (group!=null) {
            var row=group.getAsJsonArray("members").get(index).getAsJsonObject();
            requireEvidence(!run.equals(require(group,"runId")) && run.equals(require(row,"runId"))
                    && Objects.equals(group.get("revision"),report.get("specRevision"))
                    && Objects.equals(group.get("groupRunId"),report.get("groupRunId"))
                    && Set.of("PASS","FAIL","MEASURE").contains(str(report,"status","MEASURE")),
                    "GROUP_RUN_MISMATCH "+run);
            for (String field:List.of("profileId","designId","profileCheck","candidateRevision","specRevision","mapping","worldRevision"))
                requireEvidence(Objects.equals(row.get(field),report.get(field)),"GROUP_MEMBER_MISMATCH "+run+" "+field);
            requireEvidence(Files.isRegularFile(dir.resolve("candidate.rsbp"))
                    && frozen.equals(Json.read(dir.resolve("acceptance.json"))),"GROUP_ARTIFACT_MISMATCH "+run);
        }
        requireEvidence(plan.specId().equals(original.specId()) && plan.sameExecution(original)
                && original.planId().equals(str(raw,"planId","")),"EXECUTION_PLAN_CHANGED "+run);
        if (Files.isRegularFile(BlueprintIO.forEvidence(dir))) {
            var archived=BlueprintIO.read(BlueprintIO.forEvidence(dir));
            requireEvidence(archived.candidateId().equals(prior.bp.candidateId()) &&
                    CandidateReuse.physical(archived).equals(CandidateReuse.physical(prior.bp)),"ARCHIVED_CANDIDATE_CHANGED "+run);
        }
        var mounts=new TreeMap<String,Pos>();
        var ports=new JsonObject();
        for (var part:prior.bp.parts()) mounts.put(part.id(),plan.mount(part.id()));
        requireEvidence(Json.GSON.toJsonTree(mounts).equals(raw.get("mounts")),"MOUNTS_CHANGED "+run);
        for (var port:prior.bp.ports()) {
            var offset=mounts.get(port.part()).sub(prior.bp.part(port.part()).anchor());
            var row=obj("part",port.part(),"direction",port.direction(),"type",port.type(),"face",port.face(),
                    "local",port.pos(),"world",port.pos().add(offset));
            if (Set.of("input","inout").contains(port.direction())) row.add("drive",Json.GSON.toJsonTree(port.outside().add(offset)));
            ports.add(port.name(),row);
        }
        requireEvidence(ports.equals(raw.get("ports")),"OBSERVATION_BINDINGS_CHANGED "+run);
        requireEvidence(!raw.has("fixtureSwap") && !Files.exists(dir.resolve("fixture-swap.json"))
                && !report.has("branch"),"DIAGNOSTIC_ONLY "+run);
        var profile=raw.getAsJsonObject("profileCheck");
        requireEvidence(profile!=null && "COMPATIBLE".equals(str(profile,"status",""))
                && prior.bp.profileId().equals(str(profile,"compiled","")) && !str(profile,"running","").isBlank()
                && profile.has("conflicts") && profile.getAsJsonArray("conflicts").isEmpty()
                && profile.equals(report.get("profileCheck")),"MISSING_PROFILE_CHECK "+run);
        requireEvidence(ProfileComparison.runtimeCompatible(prior.compiled,prior.bp,plan,profile),
                "RUNTIME_RULES_CHANGED "+run);
        if (plan.dependencies().has("worldBaseline")) {
            var revision=plan.dependencies().getAsJsonObject("worldBaseline").get("revision");
            requireEvidence(revision!=null && revision.equals(report.get("worldRevision")),"WORLD_REVISION_MISMATCH "+run);
        }
        var trials=raw.getAsJsonArray("trials");
        requireEvidence(trials!=null && trials.size()==plan.trials().size(),"MISSING_TRIAL "+run);
        for (int i=0;i<trials.size();i++) {
            var expected=plan.trials().get(i);
            var observed=trials.get(i).getAsJsonObject();
            var source=dev.rsl.core.TrialArchive.view(raw,i).data();
            var actual=source.getAsJsonObject("profileCheck");
            if(!Objects.equals(profile,actual)) {
                requireEvidence(actual!=null && "COMPATIBLE".equals(str(actual,"status",""))
                        && prior.bp.profileId().equals(str(actual,"compiled","")) && !str(actual,"running","").isBlank()
                        && actual.has("conflicts") && actual.getAsJsonArray("conflicts").isEmpty(),
                        "MISSING_PROFILE_CHECK "+run+"/"+expected.id());
                requireEvidence(ProfileComparison.runtimeCompatible(prior.compiled,prior.bp,plan,actual),
                        "RUNTIME_RULES_CHANGED "+run+"/"+expected.id());
            }
            requireEvidence(!source.has("fixtureSwap"),"DIAGNOSTIC_ONLY "+run+"/"+expected.id());
            // verify() has replayed waits from post samples. Only those waits can shorten the frozen window.
            int duration=observed.has("duration")?observed.get("duration").getAsInt():-1;
            boolean resolved=duration==expected.duration() || (duration>=0 && duration<expected.duration()
                    && new InputPolicy.Clock(prior.bp,plan,expected).hasWaits());
            var timeline=observed.getAsJsonArray("samples");
            requireEvidence(expected.id().equals(str(observed,"id","")) && resolved && timeline!=null
                    && observed.has("warmup") && observed.get("warmup").getAsInt()==expected.warmup()
                    && timeline.size()==2L*(duration+(long)expected.warmup()+1)
                    && timeline.get(timeline.size()-1).getAsJsonObject().get("gt").getAsInt()==duration,
                    "INCOMPLETE_SAMPLING "+run+"/"+expected.id());
            samples.add(run+"/"+i);
        }
    }

    private static JsonObject reference(String ref,Selection prior,JsonObject args,Set<String> samples,Set<String> runs) throws IOException {
        var query=obj("report",ref,"project",Acceptance.root(args,prior.file).toString());
        Path dir=runDir(query);
        Path file=dir.resolve("report.json");
        Path requested=Path.of(ref);
        if (Files.isRegularFile(requested))
            requireEvidence(requested.endsWith("report.json") || requested.endsWith(ObservationArchive.HISTORY)
                    || Files.isSameFile(requested,file),"EXPECTED_RUN_REPORT "+ref);
        var report=Json.read(file);
        String id=require(report,"runId");
        if (ref.matches("[a-zA-Z0-9_-]+") && !Files.exists(Path.of(ref))) requireEvidence(ref.equals(id),"RUN_ID_MISMATCH "+ref);
        requireEvidence(!prior.plans.isEmpty() && prior.plans.getFirst().specId().equals(str(report,"specId","")),"SPEC_ID_MISMATCH "+id);
        var evaluated=Simulations.verify(obj("blueprint",prior.file.toString(),"report",file.toString()));
        String status=str(evaluated,"status","MEASURE");
        requireEvidence(Set.of("PASS","FAIL","MEASURE").contains(status),"INCOMPLETE_EVIDENCE "+status);
        var memberRuns=new LinkedHashSet<String>();
        var memberSamples=new LinkedHashSet<String>();
        if (report.has("members")) {
            var members=report.getAsJsonArray("members");
            var frozen=Json.read(dir.resolve("acceptance.json"));
            requireEvidence(id.equals(str(report,"groupRunId","")) && prior.rule.equals(report.get("rule"))
                    && Objects.equals(report.get("revision"),frozen.get("revision"))
                    && (!report.has("unfinished") || report.getAsJsonArray("unfinished").isEmpty())
                    && prior.plans.size()==members.size(),"GROUP_SCOPE_CHANGED "+id);
            for (int i=0;i<members.size();i++) {
                var row=members.get(i).getAsJsonObject();
                coverage(dir.resolveSibling(require(row,"runId")),prior,i,report,frozen,memberSamples,memberRuns);
            }
        } else {
            requireEvidence(prior.plans.size()==1 && !report.has("groupRunId"),"MISSING_GROUP "+id);
            coverage(dir,prior,0,null,null,memberSamples,memberRuns);
        }
        int before=samples.size();
        samples.addAll(memberSamples);
        runs.addAll(memberRuns);
        return obj("runId",id,"report",file.toString(),"candidateId",prior.bp.candidateId(),
                "specId",report.get("specId"),"originalStatus",status,"memberRunIds",memberRuns,
                "duplicate",samples.size()==before,"referenceOnly",true);
    }

    static JsonObject reuse(JsonObject a) throws IOException {
        var current=inspect(a);
        var request=a.deepCopy();
        if (a.has("parent")) {
            request.add("blueprint",a.get("parent"));
            request.remove("compiledProfile");
            request.remove("profile");
        }
        if (a.has("parent") || a.has("parentSpec")) {
            for (String key:List.of("spec","specId","spec-from-run","specFromRun","fromRun")) request.remove(key);
            if (a.has("parentSpec")) request.add("spec",a.get("parentSpec"));
        }
        var prior=a.has("parent") || a.has("parentSpec")?inspect(request):current;
        var physical=CandidateReuse.differences(CandidateReuse.physical(prior.bp),CandidateReuse.physical(current.bp));
        boolean equivalent=physical.isEmpty() && Semantics.gaps(prior.bp,null).isEmpty() && Semantics.gaps(current.bp,null).isEmpty();
        boolean sameSpec=samePlans(prior,current);
        var reasons=new LinkedHashSet<String>();
        if (!equivalent) reasons.add("DIFFERENT_INSTALLATION");
        if (!sameSpec) reasons.add("DIFFERENT_SPEC_OR_BINDINGS");
        if (!prior.bp.profileId().equals(current.bp.profileId())) reasons.add("PROFILE_REVISION_CHANGED");
        if (!yes(prior.result,"canRetest",false) || !yes(current.result,"canRetest",false)) reasons.add("RETEST_DEPENDENCIES_CHANGED");
        if (yes(a,"fresh",false)) reasons.add("FRESH_RUN_REQUIRED");
        var refs=new ArrayList<>(strings(a,"reports"));
        for (var field:List.of("report","runId")) if (a.has(field)) refs.add(require(a,field));
        var accepted=new JsonArray();
        var rejected=new JsonArray();
        var samples=new LinkedHashSet<String>();
        var runs=new LinkedHashSet<String>();
        for (String ref:refs) {
            try { accepted.add(reference(ref,prior,a,samples,runs)); }
            catch (IOException|IllegalArgumentException|JsonParseException failure) {
                rejected.add(obj("report",ref,"reason",failure.getMessage()));
            }
        }
        if (accepted.isEmpty()) reasons.add("NO_VERIFIED_RECORD");
        boolean allowed=reasons.isEmpty();
        return obj("status","CHECKED","candidateId",current.bp.candidateId(),"parentCandidateId",prior.bp.candidateId(),
                "compatibility",current.result,"mountMigration",MountMigration.inspect(prior.bp,current.bp),
                "staticReuse",checks(prior,current,equivalent),"physicalReuse",obj("equivalent",equivalent,"differences",physical),
                "evidenceReuse",obj("allowed",allowed,"sameSpec",sameSpec,"reasons",reasons,"records",accepted,"rejected",rejected,
                        "independentRuns",runs.size(),"independentSamples",samples.size(),"applicableSamples",allowed?samples.size():0,
                        "newIndependentSamples",0,"newRuns",0,"deploymentAuthorization",false));
    }
}

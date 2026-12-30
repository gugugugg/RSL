package dev.rsl.tools;

import dev.rsl.compiler.RslCompiler;
import dev.rsl.compiler.IncrementalLayout;
import dev.rsl.compiler.LayoutFrontier;
import dev.rsl.route.Layout;
import dev.rsl.core.*;
import dev.rsl.profile.TargetProfile;
import dev.rsl.history.WorldCopy;
import dev.rsl.project.Project;
import dev.rsl.route.WorkBudget;
import java.nio.charset.StandardCharsets;
import com.google.gson.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Common materialization path used by the tools, exported examples and regression runs. */
public final class Compile {
    private Compile() {}
    public record Product(Blueprint blueprint, Scenario scenario, Path path, JsonObject summary) {}
    public static String revision(Project project,Map<String,String> sources) {
        String canonical=project.lock()+"\n"+project.writePolicy()+"\n"+project.editableParameters()+"\n"+Json.GSON.toJson(project.revisionSources(sources));
        if(!project.editableNetworks().isEmpty())canonical+="\nnetworks="+project.editableNetworks();
        if(!project.editableImplementations().isEmpty())canonical+="\nimplementations="+project.editableImplementations();
        return "rev-"+UUID.nameUUIDFromBytes(canonical.getBytes(StandardCharsets.UTF_8));
    }

    public static void requireSelection(JsonObject options,String revision,String profileId) {
        if (options.has("revision") && !Arguments.require(options,"revision").equals(revision))
            throw new IllegalArgumentException("STALE_REVISION "+Arguments.require(options,"revision")+" / "+revision);
        if (options.has("profileId") && !Arguments.require(options,"profileId").equals(profileId))
            throw new IllegalArgumentException("PROFILE_MISMATCH "+Arguments.require(options,"profileId")+" / "+profileId);
    }

    static TargetProfile targetProfile(Project project) throws IOException {
        var profile=TargetProfile.read(project.profilePath());
        if (!profile.minecraft().equals(project.minecraft()))
            throw new IllegalArgumentException("TARGET_MINECRAFT "+project.minecraft()+" / "+profile.minecraft());
        String loader=project.loader();
        boolean matches=loader.equals(profile.loader()) || (loader.equals("fabric")
                && profile.loader().equals(profile.mods().get("fabricloader")));
        if (!matches) throw new IllegalArgumentException("TARGET_LOADER "+loader+" / "+profile.loader());
        return profile;
    }
    public static Product build(Project project,String entry,String test,Map<String,Object> parameters,Path out,
                                Map<String,String> edits, Path old, Path frozen) throws IOException {
        return build(project,entry,test,parameters,out,edits,old,frozen,new WorkBudget());
    }
    public static Product build(Project project,String entry,String test,Map<String,Object> parameters,Path out,
                                Map<String,String> edits,Path old,Path frozen,WorkBudget budget) throws IOException {
        return build(project,entry,test,parameters,out,edits,old,frozen,budget,Map.of(),Map.of(),Map.of());
    }
    static Product build(Project project,String entry,String test,Map<String,Object> parameters,Path out,
                         Map<String,String> edits,Path old,Path frozen,WorkBudget budget,
                         Map<String,Blueprint.Source> origins,Map<String,Object> testParameters,
                         Map<String,Blueprint.Source> testOrigins) throws IOException {
        return build(project,entry,test,parameters,out,edits,old,frozen,budget,origins,testParameters,testOrigins,new JsonObject());
    }
    static Product build(Project project,String entry,String test,Map<String,Object> parameters,Path out,
                         Map<String,String> edits,Path old,Path frozen,WorkBudget budget,
                         Map<String,Blueprint.Source> origins,Map<String,Object> testParameters,
                         Map<String,Blueprint.Source> testOrigins,JsonObject options) throws IOException {
        return build(project,entry,test,parameters,out,edits,old,frozen,budget,origins,testParameters,testOrigins,options,null);
    }

    /** Approve the actual expanded result before any blueprint or acceptance record is published. */
    static Product build(Project project,String entry,String test,Map<String,Object> parameters,Path out,
                         Map<String,String> edits,Path old,Path frozen,WorkBudget budget,
                         Map<String,Blueprint.Source> origins,Map<String,Object> testParameters,
                         Map<String,Blueprint.Source> testOrigins,JsonObject options,PatchPlan patch) throws IOException {
        try (var scope=Semantics.bind(project.semanticRevision())) {
            return compile(project,entry,test,parameters,out,edits,old,frozen,budget,origins,testParameters,testOrigins,options,patch);
        }
    }

    private static Product compile(Project project,String entry,String test,Map<String,Object> parameters,Path out,
                         Map<String,String> edits,Path old,Path frozen,WorkBudget budget,
                         Map<String,Blueprint.Source> origins,Map<String,Object> testParameters,
                         Map<String,Blueprint.Source> testOrigins,JsonObject options,PatchPlan patch) throws IOException {
        long charged=budget.count(WorkBudget.Kind.CANDIDATE);
        budget.spend(WorkBudget.Kind.PREPARATION,"read project and profile");
        var profile=targetProfile(project);
        var selected=patch!=null?patch.group():frozen==null?null:Acceptance.frozen(obj("spec",frozen.toAbsolutePath().toString()),project.root(),null);
        Scenario scenario=selected==null?null:selected.plan(patch==null?0:patch.pivot());
        if((options.has("farmPlan") || options.has("farmSlots")) && (test==null || selected!=null))
            throw new IllegalArgumentException("FARM_PLAN_REQUIRES_NEW_TEST 统计计划必须在编译新测试时冻结");
        if (patch==null && selected!=null && selected.members().stream().map(Acceptance.Member::role).distinct().count()>1)
            throw new IllegalArgumentException("MULTIPLE_ROLES 多角色请分别生成候选，再整体复验");
        var units=new TreeMap<>(project.sources(entry,test,scenario==null?null:scenario.target()));
        units.putAll(edits);
        if (options.has("revision") || options.has("profileId")) requireSelection(options,revision(project,units),profile.id());
        var compiler=new RslCompiler(units,profile,project.lock(),project.writePolicy(),project.editableParameters());
        String target=entry==null||entry.isBlank()?(scenario==null?project.entry():scenario.target()):entry;
        RslCompiler.Output compiled;
        if(old==null && options.has("incrementalFrom"))old=Arguments.path(options,"incrementalFrom");
        if (old!=null && !project.semanticRevision().equals(BlueprintIO.readManifest(old).semanticRevision()))
            throw new IllegalArgumentException("SEMANTIC_REVISION 增量候选与工程的语义修订不一致，请另建候选");
        Path former=old==null?null:Arguments.sidecars(old).resolve("ir/layout.json");
        Layout.Site site=site(options);
        try(var frontier=new LayoutFrontier(patch==null);
            var reuse=new IncrementalLayout(old==null?null:BlueprintIO.read(old),
                former!=null && Files.isRegularFile(former)?Json.read(former):null,site)) {
        if (patch!=null) {
            compiled=compiler.compile(target,parameters,budget,origins,patch.types());
        } else if (scenario!=null) {
            if (test!=null || !testParameters.isEmpty()) throw new IllegalArgumentException("已指定冻结规格，不能同时绑定工作区测试");
            Semantics.requireCurrent(null,scenario);
            var merged=new LinkedHashMap<>(parameters);
            var locations=new LinkedHashMap<>(origins);
            for (var item:Arguments.parameters(scenario.dependencies().getAsJsonObject("fixedParameters")).entrySet()) {
                String name=item.getKey();
                if (merged.containsKey(name)) continue;
                merged.put(name,item.getValue());
                locations.put(name,new Blueprint.Source(frozen.toString(),1,1,0,0,name,"frozen",
                        List.of(scenario.specId(),"fixedParameters",name)));
            }
            compiled=compiler.compile(target,merged,budget,locations,Arguments.strings(scenario.dependencies(),"fixedTypeArguments"));
        } else if (test!=null) {
            var initial=compiler.compileTest(test,entry,parameters,budget,origins,testParameters,testOrigins);
            compiled=initial.output();
            scenario=WorldCopy.freeze(initial.scenario(),project.root());
            scenario=FarmReports.freeze(scenario,options);
        } else {
            if (!testParameters.isEmpty()) throw new IllegalArgumentException("测试参数需要 --test");
            compiled=compiler.compile(target,parameters,budget,origins);
        }
        var products=new LayoutProducts(compiled,frontier,budget);
        var first=publish(project,out,edits,old,budget,options,patch,profile,selected,scenario,units,
                compiler,products.first(),site,charged);
        if(first.path()==null)return first;
        var alternatives=new JsonArray();
        String stop=null;
        boolean cancelled=false;
        try {
            for(var next=products.next();next!=null;next=products.next()) {
                Path destination=out==null?null:Arguments.sidecars(first.path()).resolve("alternatives")
                        .resolve(next.blueprint().candidateId());
                var product=publish(project,destination,edits,old,budget,options,patch,profile,selected,scenario,
                        units,compiler,next,site,charged);
                alternatives.add(Arguments.result(product));
            }
            stop=frontier.stopReason();
        } catch(WorkBudget.Stop interruption) {
            // A later tradeoff may run out of work after earlier blueprints were read back.
            stop=interruption.getMessage();
            cancelled=interruption.cancelled();
        }
        if(!alternatives.isEmpty())first.summary().add("layoutAlternatives",alternatives);
        if(stop!=null) {
            first.summary().addProperty("status",cancelled?"CANCELLED":"BUDGET_EXHAUSTED");
            first.summary().addProperty("stopReason",stop);
            first.summary().add("lastFeasible",alternatives.isEmpty()?first.summary().get("candidateId"):
                    alternatives.get(alternatives.size()-1).getAsJsonObject().get("candidateId"));
            first.summary().add("unfinished",Json.GSON.toJsonTree(List.of(obj("stage","layout","entry",target))));
        }
        if(!alternatives.isEmpty() || stop!=null) {
            Json.write(Arguments.sidecars(first.path()).resolve("compile.json"),first.summary());
        }
        return first;
        }
    }

    private static Product publish(Project project,Path out,Map<String,String> edits,Path old,WorkBudget budget,
                                   JsonObject options,PatchPlan patch,TargetProfile profile,Acceptance.Group selected,
                                   Scenario scenario,Map<String,String> units,RslCompiler compiler,
                                   RslCompiler.Output compiled,Layout.Site site,long charged) throws IOException {
        Blueprint bp=compiled.blueprint();
        if(site!=null)bp.metadata().add("site",options.get("site").deepCopy());
        String target=bp.metadata().get("entry").getAsString();
        String revision=revision(project,units);
        bp.metadata().addProperty("revision",revision);
        bp.metadata().add("sourceRevisions",PatchPlan.sourceRevisions(units));
        bp.metadata().add("tests",Json.GSON.toJsonTree(compiler.entries("testbench")));
        var generation=bp.metadata().has("generation")?bp.metadata().getAsJsonObject("generation"):obj("algorithm","deterministic");
        for (String key:List.of("objectives","variantIndex","variantCount","searchOrder"))
            if (options.has(key)) generation.add(key,options.get(key).deepCopy());
        bp.metadata().add("generation",generation);
        CompatibilityTools.stamp(bp,profile,project);
        if(!edits.isEmpty())bp.metadata().addProperty("sourceRevision",revision(project,project.sources()));
        if (old!=null)bp.metadata().addProperty("parentCandidateId",BlueprintIO.readManifest(old).candidateId());
        if (scenario!=null) {
            if (selected==null) selected=Acceptance.single(scenario,revision);
            for (int i=0;i<selected.members().size();i++)
                if (patch==null || patch.matches(i)) selected.plan(i).requireCompatible(bp);
        }
        if (patch!=null && !patch.check(bp,revision)) return new Product(bp,scenario,null,null);
        var dir=out==null?project.root().resolve("out/candidates").resolve(bp.candidateId()):out.toAbsolutePath();
        Path file;
        if(dir.getFileName().toString().endsWith(".rsbp")) { file=dir;dir=dir.resolveSibling(dir.getFileName()+".files"); }
        else file=dir.resolve("candidate.rsbp");
        Files.createDirectories(dir);
        if(Files.exists(file))throw new FileAlreadyExistsException("候选已存在，请提供新输出路径 "+file);
        if (budget.count(WorkBudget.Kind.CANDIDATE)==charged)
            budget.spend(WorkBudget.Kind.CANDIDATE,"materialize "+target);
        BlueprintIO.write(file,bp,old);
        Blueprint read=BlueprintIO.read(file);
        if(!bp.equals(read))throw new IOException("蓝图回读与编译结果不符 "+file);
        if(!dir.resolve("profile.json").equals(project.profilePath()))
            Files.copy(project.profilePath(),dir.resolve("profile.json"),StandardCopyOption.REPLACE_EXISTING);
        Acceptance.recordCandidate(project.root(),bp,file);
        if (scenario!=null) {
            Json.write(dir.resolve("scenario.json"),scenario);
            Json.write(dir.resolve("acceptance.json"),selected);
            Acceptance.register(project.root(),selected);
        }
        for (var stage:compiled.ir().entrySet()) {
            var checkpoint=stage.getValue();
            checkpoint.addProperty("revision",revision);
            if (dev.rsl.bridge.Jobs.current()!=null) checkpoint.addProperty("rootJobId",dev.rsl.bridge.Jobs.current().jobId());
            if ("physical".equals(stage.getKey())) checkpoint.add("metadata",bp.metadata().deepCopy());
            else if (checkpoint.has("metadata")) {
                var meta=checkpoint.getAsJsonObject("metadata");
                meta.addProperty("revision",revision);
                meta.add("editPolicy",bp.metadata().get("editPolicy").deepCopy());
            }
            Json.write(dir.resolve("ir").resolve(stage.getKey()+".json"),checkpoint);
        }
        Map<String,Integer> counts=new TreeMap<>();
        for(var cell:bp.cells())if(cell.material())counts.merge(cell.block(),1,Integer::sum);
        JsonObject summary=obj("status","STATIC_OK","entry",target,"revision",revision,"designId",bp.designId(),"candidateId",bp.candidateId(),
                "profileId",bp.profileId(),"specId",scenario==null?null:scenario.specId(),"blueprint",file.getFileName().toString(),
                "parts",bp.parts(),"cells",bp.cells().size(),"counts",counts,"ports",bp.ports(),
                "tests",compiler.entries("testbench"),"unchecked",bp.metadata().get("unchecked"));
        for (String k:List.of("language","semanticRevision","compiler","compilerBuild","minecraft","loader",
                "parameters","parameterOrigins","parameterDeclarations","typeArguments","pendingChecks","capabilities","obligations","generation",
                "incremental","implementationBacktracks","site"))
            if(bp.metadata().has(k))summary.add(k,bp.metadata().get(k));
        if (scenario!=null) {
            summary.add("effectiveObligations",scenario.obligations(bp));
            summary.add("missing",Json.GSON.toJsonTree(WorldCopy.gaps(scenario)));
        }
        summary.add("warnings",Json.GSON.toJsonTree(project.lockWarnings()));
        Json.write(dir.resolve("compile.json"),summary);
        if(!edits.isEmpty())Json.write(dir.resolve("edits.json"),edits);
        return new Product(read,scenario,file,summary);
    }

    static Layout.Site site(JsonObject options) {
        if(!options.has("site"))return null;
        var row=options.getAsJsonObject("site");
        var facts=new TreeMap<String,Boolean>();
        if(row.has("facts"))row.getAsJsonObject("facts").entrySet().forEach(item->{
            if(!item.getValue().isJsonNull())facts.put(item.getKey(),item.getValue().getAsBoolean());
        });
        var positions=new HashSet<Pos>();
        if(row.has("occupied"))for(var p:row.getAsJsonArray("occupied"))positions.add(Arguments.pos(p));
        return new Layout.Site(Arguments.require(row,"id"),facts,positions,
                row.has("anchor")?Arguments.pos(row.get("anchor")):null);
    }
}

package dev.rsl.compiler;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.lang.Ast.*;
import dev.rsl.lang.JsonInput;
import dev.rsl.profile.TargetProfile;
import dev.rsl.route.WorkBudget;
import java.util.*;
import static dev.rsl.compiler.Sources.*;

/** Compile offline. Nothing here requires a Minecraft or Fabric class. */
public final class RslCompiler {
    public record Output(Blueprint blueprint, Map<String,JsonObject> ir) {
        public JsonObject materialization() {
            var physical=ir instanceof IrStages output?output.header("physical"):ir.get("physical");
            return physical==null?null:physical.getAsJsonObject("materialization");
        }
        public void bindExpansion(java.nio.file.Path archive) throws java.io.IOException {
            if(!Semantics.isV4() || !LiteralLayout.flat(blueprint))return;
            var layout=ir instanceof IrStages output?output.header("layout"):ir.get("layout");
            if(layout!=null)layout.addProperty("literalBlueprintCrc32c",LiteralLayout.checksum(archive));
        }
        public void writeStages(java.nio.file.Path directory,String revision,String jobId) throws java.io.IOException {
            IrStages.write(ir,blueprint,directory,revision,jobId);
        }
    }
    public record Tested(Output output, Scenario scenario) {}
    static final Set<String> BUILD_KINDS=Set.of("structure","redstone","component","machine","fn","type","record","enum","impl","implementation","const");
    private final Sources sources;
    private final TargetProfile profile;
    private final String dependencies;
    private final String semanticRevision;
    private final String policy;
    private final Set<String> editable;
    private final Set<Decl> checked = Collections.newSetFromMap(new IdentityHashMap<>());

    public RslCompiler(Map<String,String> sourceFiles,TargetProfile profile) {
        this(sourceFiles,profile,"");
    }
    public RslCompiler(Map<String,String> sourceFiles,TargetProfile profile,String dependencies) {
        this(sourceFiles,profile,dependencies,"strict");
    }
    public RslCompiler(Map<String,String> sourceFiles,TargetProfile profile,String dependencies,String policy) {
        this(sourceFiles,profile,dependencies,policy,Set.of());
    }
    public RslCompiler(Map<String,String> sourceFiles,TargetProfile profile,String dependencies,String policy,
                       Set<String> editableParameters) {
        this.semanticRevision = dependencies == null || dependencies.isBlank() ? Semantics.current()
                : Semantics.revision(JsonParser.parseString(dependencies).getAsJsonObject());
        try (var scope=Semantics.bind(semanticRevision)) {
            this.sources = new Sources(sourceFiles,dependencies);
        }
        this.profile = profile;
        this.dependencies = Objects.requireNonNullElse(dependencies,"");
        this.policy = policy;
        this.editable = Set.copyOf(editableParameters);
    }

    public List<String> entries(String kind) { return sources.entries(kind); }

    /** Resolve each local machine through normal module scopes, including imported aliases. */
    public Map<String,List<String>> affectedMachines(Collection<Span> changes) {
        try (var scope=Semantics.bind(semanticRevision)) {
            var affected=new TreeMap<String,List<String>>();
            if (changes.isEmpty()) return affected;
            for (var name:sources.entries("machine")) {
                var root=sources.find(name);
                if (!root.span().file().startsWith("src/") && !root.span().file().startsWith("tests/")) continue;
                Map<String,Decl> dependencies;
                try {
                    check(root);
                    dependencies=sources.dependencies(root,BUILD_KINDS);
                } catch (dev.rsl.lang.SyntaxError unavailable) {
                    // Only the selected machine was required to type check when the parent was compiled.
                    // Resolve possible uses conservatively for unfinished neighbours.
                    var all=new Sources(sources.files,this.dependencies);
                    dependencies=all.dependencies(all.find(name),BUILD_KINDS);
                }
                var matches=new TreeSet<String>();
                for (var decl:dependencies.values()) {
                    var span=decl.span();
                    for (var edit:changes) if (span.file().equals(edit.file()) &&
                            span.start()<=edit.start() && span.end()>=edit.end())
                        matches.add(decl.name()+" @ "+span.location());
                }
                if (!matches.isEmpty()) affected.put(name,List.copyOf(matches));
            }
            return affected;
        }
    }

    /** The very same nodes consumed by semantic checking and expansion, keyed by project-relative file. */
    public Map<String,Program> syntax(String file) {
        if (file!=null && !sources.programs.containsKey(file)) throw new IllegalArgumentException("SOURCE "+file);
        var programs=new TreeMap<String,Program>();
        sources.programs.forEach((path,program)->{
            if (file==null ? !path.startsWith(".rsl/packages/") : path.equals(file)) programs.put(path,program);
        });
        return Collections.unmodifiableMap(programs);
    }

    /** Check declarations without requiring a default constructor or a physical layout. */
    public void check(String file) {
        check(file,null,Set.of());
    }
    public void check(String file,String selectedTest,Set<String> supplied) {
        try (var scope=Semantics.bind(semanticRevision)) {
            Decl selected=selectedTest==null?null:sources.find(selectedTest);
            if (selected!=null) SemanticChecks.checkTest(sources,selected,supplied);
            var roots = syntax(file).values().stream()
                    .flatMap(program->program.declarations().stream()).filter(d->d!=selected && !checked.contains(d)).toList();
            SemanticChecks.check(sources,roots);
            checked.addAll(roots);
        }
    }

    private void check(Decl d) {
        if (!checked.contains(d)) {
            SemanticChecks.check(sources,d);
            checked.add(d);
        }
    }

    private Decl testTarget(Decl test) {
        if (!test.kind().equals("testbench")) throw error(test,"TEST",test.name());
        return sources.resolve(test,key(test.target()),test.target());
    }
    public boolean requiresTestParameters(String test) {
        return sources.find(test).params().stream().anyMatch(p->p.defaultValue()==null);
    }
    public String target(String test) { return sources.name(testTarget(sources.find(test))); }
    public Output compile(String target) { return compile(target, Map.of()); }
    public Output compile(String target, Map<String,Object> parameters) {
        return compile(target,parameters,new WorkBudget());
    }
    public Output compile(String target, Map<String,Object> parameters, WorkBudget budget) {
        return compile(target,parameters,budget,Map.of());
    }
    public Output compile(String target,Map<String,Object> parameters,WorkBudget budget,Map<String,Blueprint.Source> origins) {
        return compile(target,parameters,budget,origins,List.of());
    }
    public Output compile(String target,Map<String,Object> parameters,WorkBudget budget,Map<String,Blueprint.Source> origins,
                          List<String> typeArguments) {
        try (var scope=Semantics.bind(semanticRevision)) {
            Decl d=sources.find(target);
            check(d);
            var binding=EntryBinding.create(sources,d,null,parameters,origins,Map.of(),Map.of()).withTypes(typeArguments);
            if (d.kind().equals("environment")) {
                var planner=planner(null);
                planner.prepareScene(binding);
                return fixture(d,planner);
            }
            return build(binding,budget);
        }
    }

    public Tested compileTest(String test,String entry,Map<String,Object> parameters,WorkBudget budget,
                              Map<String,Blueprint.Source> origins,Map<String,Object> testParameters) {
        return compileTest(test,entry,parameters,budget,origins,testParameters,Map.of());
    }

    /** Use the test header and the same pre-selection equations as a build, without entering layout. */
    public LogicPlan logicPlan(String test,Map<String,Object> testParameters,WorkBudget budget) {
        return logicPlan(test,testParameters,budget,Map.of());
    }

    public LogicPlan logicPlan(String test,Map<String,Object> testParameters,WorkBudget budget,
                               Map<String,Blueprint.Source> testOrigins) {
        try (var scope=Semantics.bind(semanticRevision); var meter=budget.bind()) {
            var bench=sources.find(test);
            var d=testTarget(bench);
            check(bench);
            check(d);
            var binding=EntryBinding.create(sources,d,bench,Map.of(),Map.of(),testParameters,testOrigins);
            var design=expand(binding,budget);
            var root=design.frame();
            try {
                root.checkLogic(new LinkedHashMap<>());
            } catch (dev.rsl.lang.SyntaxError failure) { throw failure.atStage("logic"); }
            root.previewProviders();
            var metadata=design.expansion().metadata;
            var model=LogicComposition.compose(root,metadata.getAsJsonArray("logicContracts"),bench.target());
            var portTypes=new JsonObject();
            if(root.program!=null)root.program.ports().forEach((name,port)->portTypes.addProperty(name,port.type()));
            else root.ports.forEach((name,port)->portTypes.addProperty(name,port.type()));
            var testCompiler=planner(null);
            var trials=testCompiler.logicTrials(bench,binding,root.ports);
            return new LogicPlan(design.id(),sources.name(bench),model,trials,metadata.getAsJsonObject("parameters"),
                    EntryBinding.values(binding.testValues(),bench.params(),null),portTypes,
                    testCompiler.pendingTeardown(),testCompiler.waitGroupEnds());
        }
    }

    public Tested compileTest(String test,String entry,Map<String,Object> parameters,WorkBudget budget,
                              Map<String,Blueprint.Source> origins,Map<String,Object> testParameters,
                              Map<String,Blueprint.Source> testLocations) {
        try (var scope=Semantics.bind(semanticRevision)) {
            Decl bench=sources.find(test);
            Decl d=testTarget(bench);
            if (entry!=null && !entry.isBlank() && sources.find(entry)!=d)
                throw error(bench.target(),"WRONG_TARGET",entry+" 与 "+sources.name(d)+" 不同");
            if (parameters.isEmpty()) check(bench);
            else SemanticChecks.checkTest(sources,bench,parameters.keySet());
            check(d);
            var binding=EntryBinding.create(sources,d,bench,parameters,origins,testParameters,testLocations);
            if (d.kind().equals("environment")) {
                var planner=planner(null);
                var spec=planner.compile(bench,binding);
                return new Tested(fixture(d,planner),spec);
            }
            var out=build(binding,budget);
            return new Tested(out,planner(out.blueprint()).compile(bench,binding));
        }
    }

    private void describe(JsonObject metadata) {
        Semantics.stamp(metadata);
        metadata.addProperty("minecraft",profile.minecraft());
        metadata.addProperty("loader",profile.loader());
        metadata.addProperty("profileId",profile.id());
        if (!dependencies.isBlank()) metadata.add("lock",JsonParser.parseString(dependencies));
    }

    /** Stop after the requested IR has been produced. No later lowering step runs. */
    public JsonObject pause(String target,Map<String,Object> parameters,WorkBudget budget,
                            Map<String,Blueprint.Source> origins,String stage) {
        return pause(target,null,parameters,budget,origins,Map.of(),Map.of(),stage);
    }

    public JsonObject pause(String entry,String test,Map<String,Object> parameters,WorkBudget budget,
                            Map<String,Blueprint.Source> origins,Map<String,Object> testParameters,
                            Map<String,Blueprint.Source> testOrigins,String stage) {
        try (var scope=Semantics.bind(semanticRevision)) {
            IrPipeline.stage(stage);
            Decl bench=test==null?null:sources.find(test);
            Decl d=bench==null?sources.find(entry):testTarget(bench);
            if(bench!=null) {
                if(entry!=null && !entry.isBlank() && sources.find(entry)!=d)
                    throw error(bench.target(),"WRONG_TARGET",entry+" 与 "+sources.name(d)+" 不同");
                if(parameters.isEmpty())check(bench);
                else SemanticChecks.checkTest(sources,bench,parameters.keySet());
            }
            check(d);
            var binding=EntryBinding.create(sources,d,bench,parameters,origins,testParameters,testOrigins);
            return pipeline(binding,budget).run(stage).get(stage);
        }
    }

    public static JsonObject resume(JsonObject archive,String stage,WorkBudget budget) {
        try (var scope=Semantics.bind(Semantics.revision(archive))) {
            return IrPipeline.resume(archive,stage,budget);
        }
    }

    public static Blueprint materialize(JsonObject physical) {
        try (var scope=Semantics.bind(Semantics.revision(physical))) {
            return IrPipeline.materialize(physical);
        }
    }
    public static TargetProfile.Catalog archivedCatalog(JsonObject archive) {
        try (var scope=Semantics.bind(Semantics.revision(archive))) {
            IrPipeline.check(archive);
            return IrState.catalog(archive);
        }
    }
    public static JsonObject affected(JsonObject before,JsonObject after) { return IrDiff.compare(before,after); }

    private Output build(EntryBinding binding,WorkBudget budget) {
        if(Semantics.isV4())return pipeline(binding,budget).build();
        var ir=pipeline(binding,budget).run("physical");
        return new Output(materialize(ir.get("physical")),ir);
    }

    private record Expanded(Expansion expansion,Expansion.Frame frame,String id,JsonObject context) {}

    private IrPipeline pipeline(EntryBinding binding,WorkBudget budget) {
        var design=expand(binding,budget);
        return new IrPipeline(design.expansion(),design.frame(),design.id(),design.context());
    }

    private Expanded expand(EntryBinding binding,WorkBudget budget) {
        Decl d=binding.target();
        if (!Set.of("machine","component","redstone","structure").contains(d.kind()))
            throw error(d,"NOT_BUILDABLE",d.kind());
        var defs=new StringBuilder(semanticRevision).append('\n').append(sources.canonicalName(d))
                .append('\n').append(dependencies).append('\n').append(policy);
        var used=sources.dependencies(d,BUILD_KINDS);
        for (var decl:used.values()) defs.append('\n').append(sources.canonicalName(decl)).append('\n').append(sources.text(decl));
        var expansion=new Expansion(sources,profile,id("definitions",defs.toString()),budget,policy);
        describe(expansion.metadata);
        expansion.literals=IncrementalLayout.literals(expansion,d,policy);
        Expansion.Frame frame;
        try {
            frame=expansion.expand(d,binding.caller(),binding.arguments(),binding.scope(),binding.origins(),binding.types(),binding.testOrigins());
            binding.confirm(sources,expansion.rootArguments);
        } catch(dev.rsl.lang.SyntaxError error) { throw error.atStage("structure"); }
        var root=expansion.instances.getFirst();
        var args=root.getAsJsonObject("parameters");
        var values=EntryBinding.values(expansion.rootArguments,d.params(),args);
        String design=id("design",defs.append('\n').append(identity(args)).append('\n').append(identity(values)).toString());
        var meta=expansion.metadata;
        meta.add("parameters",values);
        meta.add("parameterOrigins",root.get("origins"));
        meta.add("parameterDeclarations",EntryBinding.declarations(d));
        meta.add("typeArguments",EntryBinding.typeValues(d,expansion.rootArguments));
        meta.addProperty("entry",sources.name(d));
        meta.add("generation",Json.obj("entry",sources.name(d),"parameters",values,"typeArguments",meta.get("typeArguments"),
                "writePolicy",policy,"deterministic",true,"seeded",false));
        var context=Json.obj("symbols",IrState.symbols(sources,used.values()),"lock",dependencies,
                "definitions",expansion.design,"writePolicy",policy);
        return new Expanded(expansion,frame,design,context);
    }

    /** Locations are evidence. Moving a test earlier in its file cannot change a construction argument. */
    private static JsonElement identity(JsonElement value) {
        if(value.isJsonArray()) {
            var result=new JsonArray();
            value.getAsJsonArray().forEach(v->result.add(identity(v)));
            return result;
        }
        if(!value.isJsonObject())return value;
        var obj=value.getAsJsonObject();
        var result=new JsonObject();
        obj.entrySet().forEach(entry->{
            if(entry.getKey().equals("construction") && obj.has("definition") && obj.has("readonly")
                    && entry.getValue().isJsonObject() && entry.getValue().getAsJsonObject().has("start"))return;
            result.add(entry.getKey(),identity(entry.getValue()));
        });
        return result;
    }

    /** Empty simulator fixture for a standalone environment. It has no construction target. */
    public Output environment(String target) { return environment(target,null); }
    public Output environment(String target,String test) {
        if (!sources.find(target).kind().equals("environment")) throw new IllegalArgumentException("ENVIRONMENT "+target);
        return test==null?compile(target):compileTest(test,target,Map.of(),new WorkBudget(),Map.of(),Map.of()).output();
    }

    private Output fixture(Decl scene,TestCompiler compiler) {
        String dimension=compiler.dimension(scene);
        String name=sources.name(scene);
        String design=id("environment",semanticRevision+"\n"+name+"\n"+dependencies+"\n"+dimension
                +"\n"+sources.text(scene)+"\n"+compiler.sceneTypes()+"\n"+compiler.sceneParameters());
        var part=new Blueprint.Part(Blueprint.MAIN,dimension,Pos.ZERO,Pos.ZERO,Pos.ZERO,Pos.ZERO,Pos.ZERO);
        var metadata=Json.obj("entry",name,"environmentOnly",true,"buildable",false,"unchecked",List.of(),
                "parameters",compiler.sceneParameters(),"parameterOrigins",compiler.sceneOrigins(),
                "typeArguments",compiler.sceneTypes(),"parameterDeclarations",EntryBinding.declarations(scene));
        describe(metadata);
        var bp=new Blueprint(Json.id("fixture"),design,profile.id(),scene.name(),List.of(part),
                List.of(),List.of(),List.of(),List.of(),metadata);
        return new Output(bp,Map.of("layout",Json.obj("candidateId",bp.candidateId(),"parts",bp.parts(),"placements",List.of())));
    }

    private TestCompiler planner(Blueprint bp) { return new TestCompiler(sources,bp,dependencies,profile,editable); }
    public Scenario scenario(String test, Blueprint blueprint) {
        return scenario(test,blueprint,Map.of());
    }
    public Scenario scenario(String test,Blueprint blueprint,Map<String,Object> testParameters) {
        return scenario(test,blueprint,testParameters,Map.of());
    }
    public Scenario scenario(String test,Blueprint blueprint,Map<String,Object> testParameters,Map<String,Blueprint.Source> locations) {
        try (var scope=Semantics.bind(semanticRevision)) {
            var bench=sources.find(test);
            var target=testTarget(bench);
            var inherited=new LinkedHashMap<String,Object>();
            var origins=new LinkedHashMap<String,Blueprint.Source>();
            // Reopening an existing candidate must retain externally supplied required parameters.
            // A header argument is still an independent constraint on that candidate.
            if (blueprint!=null && blueprint.metadata().has("parameters")) {
                var selected=blueprint.metadata().getAsJsonObject("parameters");
                var sites=blueprint.metadata().getAsJsonObject("parameterOrigins");
                var args=bench.target() instanceof Call call?call.args():List.<Arg>of();
                for (int i=0;i<target.params().size();i++) {
                    Param p=target.params().get(i);
                    if (p.defaultValue()!=null || !selected.has(p.name()) ||
                            i<args.size() && args.get(i).name()==null ||
                            args.stream().anyMatch(a->p.name().equals(a.name()))) continue;
                    inherited.put(p.name(),new JsonInput(selected.get(p.name())));
                    if (sites!=null && sites.has(p.name()))
                        origins.put(p.name(),Json.GSON.fromJson(sites.get(p.name()),Blueprint.Source.class));
                }
            }
            if (inherited.isEmpty()) check(bench);
            else SemanticChecks.checkTest(sources,bench,inherited.keySet());
            var binding=EntryBinding.create(sources,target,bench,inherited,origins,testParameters,locations);
            boolean environment=binding.target().kind().equals("environment");
            if (!environment) binding.checkSelected(sources,blueprint,editable);
            var spec=planner(environment?null:blueprint).compile(bench,binding);
            if (blueprint!=null) spec.requireCompatible(blueprint);
            return spec;
        }
    }
}

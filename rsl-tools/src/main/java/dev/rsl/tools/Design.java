package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.bridge.Jobs;
import dev.rsl.compiler.RslCompiler;
import dev.rsl.core.*;
import dev.rsl.profile.TargetProfile;
import dev.rsl.project.*;
import dev.rsl.route.WorkBudget;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

final class Design {
    private Design() {}
    static JsonObject inspect(JsonObject args,boolean check) throws IOException {
        var p=project(args);
        Map<String,String> files=p.sources(str(args,"entry",null),str(args,"test",null));
        String file=null;
        if(args.has("source")) {
            Path local=path(args,"source");
            if(!Files.exists(local))local=p.root().resolve(require(args,"source")).normalize();
            file=p.root().relativize(local).toString().replace('\\','/');
            if(!files.containsKey(file))
                throw new IOException("找不到此工程内的源码 "+local);
        }
        var profile=Compile.targetProfile(p);
        String revision=Compile.revision(p,files);
        Compile.requireSelection(args,revision,profile.id());
        var c=new RslCompiler(files,profile,p.lock(),p.writePolicy(),p.editableParameters());
        var result=obj("status","OK","name",p.name(),"revision",revision,"entry",p.entry(),
                "profileId",profile.id(),"minecraft",p.minecraft(),"sources",files.keySet(),
                "dependencies",JsonParser.parseString(p.lock()),"machines",c.entries("machine"),
                "components",c.entries("component"),"tests",c.entries("testbench"),"editableParameters",p.editableParameters(),
                "editableNetworks",p.editableNetworks(),"editableImplementations",p.editableImplementations());
        Semantics.stamp(result);
        result.add("warnings",Json.GSON.toJsonTree(p.lockWarnings()));
        if(check) {
            var meter=budget(args,Jobs.current());
            var params=parameters(args.getAsJsonObject("parameters"));
            if (args.has("testParameters") && !args.has("test")) throw new IllegalArgumentException("测试参数需要 --test");
            c.check(file,str(args,"test",null),params.keySet());
            if (yes(args,"ast",false)) result.add("ast",syntax(c.syntax(file)));
            result.addProperty("status","STATIC_OK");
            if(file!=null)result.addProperty("checkedSource",file);
            if(file!=null && !args.has("entry") && !args.has("test"))return result;
            String entry=str(args,"entry",p.entry());
            if(entry.isBlank() && !args.has("test"))return result;
            var selected=args.has("test")?c.compileTest(require(args,"test"),str(args,"entry",null),params,
                    meter,ParameterSource.origins(args),parameters(args.getAsJsonObject("testParameters")),
                    ParameterSource.origins(args,"testParameters")):null;
            var b=selected!=null?selected.output().blueprint():c.compile(entry,params,meter,ParameterSource.origins(args)).blueprint();
            result.addProperty("entry",require(b.metadata(),"entry"));
            result.addProperty("status","STATIC_OK");
            result.addProperty("designId",b.designId());
            result.addProperty("cells",b.cells().size());
            for (var key:List.of("parameters","parameterOrigins","parameterDeclarations","typeArguments"))
                if (b.metadata().has(key)) result.add(key,b.metadata().get(key));
            result.add("ports",Json.GSON.toJsonTree(b.ports()));
            var specs=new JsonArray();
            if(selected!=null)specs.add(dev.rsl.history.WorldCopy.freeze(selected.scenario(),p.root()).specId());
            else for(String name:c.entries("testbench"))if(c.target(name).equals(require(b.metadata(),"entry"))) {
                if(!c.requiresTestParameters(name))
                    specs.add(dev.rsl.history.WorldCopy.freeze(c.compileTest(name,entry,Map.of(),meter,Map.of(),Map.of()).scenario(),p.root()).specId());
            }
            result.add("specs",specs);
            result.add("unchecked",b.metadata().get("unchecked"));
            result.add("obligations",b.metadata().get("obligations"));
        }
        return result;
    }
    private static JsonElement syntax(Object value) {
        if (value instanceof dev.rsl.lang.Ast.Node node) {
            var result=obj("node",node.getClass().getSimpleName());
            for (var field:node.getClass().getRecordComponents()) try {
                var child=field.getAccessor().invoke(node);
                if (child!=null) result.add(field.getName(),syntax(child));
            } catch (ReflectiveOperationException err) {
                throw new IllegalStateException(err);
            }
            return result;
        }
        if (value instanceof Map<?,?> map) {
            var fields=new JsonObject();
            map.forEach((name,item)->fields.add((String)name,syntax(item)));
            return fields;
        }
        if (value instanceof List<?> list) {
            var items=new JsonArray();
            list.forEach(item->items.add(syntax(item)));
            return items;
        }
        return Json.GSON.toJsonTree(value);
    }

    /** Compile the logical contract and test stimulus without constructing or registering a candidate. */
    static JsonObject preview(JsonObject args,WorkBudget budget) throws IOException {
        require(args,"project");
        String test=require(args,"test");
        for(String key:args.keySet()) if (!Set.of("project","test","testParameters",ParameterSource.key("testParameters"),"revision","profileId",
                "rootJobId","budget","jobsDir","background").contains(key))
            throw new IllegalArgumentException("INVALID_SELECTOR logic_preview 不接受 "+key);
        var project=project(args);
        var sources=project.sources(null,test);
        var profile=Compile.targetProfile(project);
        String revision=Compile.revision(project,sources);
        Compile.requireSelection(args,revision,profile.id());
        var compiler=new RslCompiler(sources,profile,project.lock(),project.writePolicy(),project.editableParameters());
        var plan=compiler.logicPlan(test,parameters(args.getAsJsonObject("testParameters")),budget,
                ParameterSource.origins(args,"testParameters"));
        var result=LogicPreview.evaluate(plan,budget);
        Semantics.stamp(result);
        result.addProperty("revision",revision);
        result.addProperty("profileId",profile.id());
        result.add("testParameters",plan.testParameters());
        result.addProperty("viewVersion",1);
        return result;
    }
    static Compile.Product build(JsonObject a,WorkBudget budget) throws IOException {
        a=Acceptance.normalized(a,true);
        var p=project(a);
        if (a.has("group") || a.has("bindings"))
            throw new IllegalArgumentException("多项验收请对所选候选使用 freeze 或 test --group");
        Path frozen=null;
        if (a.has("spec") || a.has("spec-from-run")) {
            var group=Acceptance.frozen(a,p.root(),null);
            if (a.has("spec") && !require(a,"spec").matches("[a-zA-Z0-9_-]+")) frozen=path(a,"spec");
            else frozen=Acceptance.register(p.root(),group);
        }
        return Compile.build(p,str(a,"entry",null),str(a,"test",null),
                parameters(a.getAsJsonObject("parameters")),optional(a,"out"),Map.of(),null,frozen,budget,
                ParameterSource.origins(a),parameters(a.getAsJsonObject("testParameters")),ParameterSource.origins(a,"testParameters"),a);
    }
    static WorkBudget budget(JsonObject a,Jobs.Context job) {
        if (WorkBudget.current()!=null) return WorkBudget.current();
        var options=a.has("budget")?a.getAsJsonObject("budget").deepCopy():new JsonObject();
        if(!options.has("work"))options.addProperty("work",WorkBudget.DEFAULT_WORK);
        var budget=new WorkBudget(Json.GSON.fromJson(options,WorkBudget.Limits.class));
        if(job!=null)budget.onProgress(progress->{job.checkpoint();job.event(obj("event","work","progress",progress));});
        return budget;
    }
    static JsonObject optimize(JsonObject a,Jobs.Context job) throws Exception {
        return new RouteOptimization(a,job).run();
    }
    static Map<String,String> edits(Path blueprint) throws IOException {
        var result=new TreeMap<String,String>();
        Path snapshot=sidecars(blueprint).resolve("edits.json");
        if(Files.isRegularFile(snapshot))Json.read(snapshot).entrySet().forEach(e->result.put(e.getKey(),e.getValue().getAsString()));
        return result;
    }
    static JsonObject patch(JsonObject a,WorkBudget budget) throws IOException {
        return PatchPlan.execute(a,budget,true);
    }
    static JsonArray diff(Blueprint a,Blueprint b) {
        return BlueprintDiff.physicalChanges(a,b);
    }
}

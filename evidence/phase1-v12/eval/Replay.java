package dev.rsl.compiler;

import dev.rsl.lang.Ast.*;
import dev.rsl.lang.Eval;
import dev.rsl.lang.JsonInput;
import dev.rsl.core.Json;
import dev.rsl.core.Aggregates;
import dev.rsl.core.Numbers;
import dev.rsl.lang.Parser;
import dev.rsl.lang.SyntaxError;
import dev.rsl.profile.TargetProfile;
import dev.rsl.route.WorkBudget;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Replay the public compilation first. Read a successful expression back in its original checked scope. */
public final class Replay {
    public static void main(String[] args) throws Exception {
        var inputs=Path.of(args[0]);
        var output=Path.of(args[1]);
        var profile=TargetProfile.read(Path.of("examples/twin/profiles/lab-fabric.json"));
        var files=new TreeMap<String,String>();
        for (String name : List.of("alpha.rsl","beta.rsl")) files.put(name,Files.readString(inputs.resolve(name)));
        String definitions=Files.readString(inputs.resolve("main.rsl"));
        var rows=new ArrayList<String>();
        rows.add("status\tinput\tvalue or diagnostic\truntime type\tcells");
        int accepted=0, rejected=0;
        for (String input : Files.readAllLines(inputs.resolve("expr.txt"))) {
            if (input.isBlank()) continue;
            String statement=input.startsWith("let ") || input.startsWith("var ") ? input : "let answer="+input;
            files.put("main.rsl",definitions+"machine Start {\n"+statement+"\nself[1,0,0] = mc.stone\n}");
            RslCompiler.Output result;
            try {
                result=new RslCompiler(files,profile).compile("sample.Start");
            } catch (SyntaxError error) {
                rows.add("REJECT\t"+input+"\t"+error.getMessage()+"\t\t");
                rejected++;
                continue;
            }
            var sources=new Sources(files);
            Decl root=sources.find("sample.Start");
            SemanticChecks.check(sources,root);
            var eval=new Eval(sources.visible(root),root.span().file(),sources::visible);
            Object value=eval.binding((Binding)root.body().getFirst(),new LinkedHashMap<>());
            rows.add("OK\t"+input+"\t"+value+"\t"+Eval.typeOf(value)+"\t"+result.blueprint().cells().size());
            accepted++;
        }
        Files.write(output.resolve("results.tsv"),rows);
        Files.write(output.resolve("bindings.txt"),bindingTrace(profile));
        Files.write(output.resolve("boundaries.txt"),boundaries(inputs,profile));
        System.out.println("Compiled "+accepted+", rejected "+rejected);
    }

    private static List<String> boundaries(Path inputs, TargetProfile profile) throws Exception {
        var compiler=new RslCompiler(Map.of("precise.rsl",Files.readString(inputs.resolve("precise.rsl"))),profile);
        var rows=new ArrayList<String>();
        for (String name:List.of("Inferred","Counting","Distinct")) {
            try {
                var result=compiler.compile("precise."+name).blueprint();
                rows.add(name+" cells="+result.cells().stream().map(c -> c.pos().key()).toList());
            } catch (SyntaxError err) {
                if (!name.equals("Distinct")) throw err;
                rows.add(name+" REJECT "+err.getMessage());
            }
        }
        var input=Json.read(inputs.resolve("parameters.json")).get("cfg");
        for (String data:List.of("[true,false]","[1,2]")) {
            var rowsArg=new JsonInput(com.google.gson.JsonParser.parseString(data));
            var result=compiler.compile("precise.Batch",Map.of("rows",rowsArg),new WorkBudget()).blueprint();
            rows.add("Batch "+data+" inferred="+result.metadata().get("typeArguments"));
        }
        for (String name:List.of("Survey","Meadow")) {
            String target="precise."+name;
            var initial=compiler.compile(target,Map.of("cfg",new JsonInput(input)),new WorkBudget()).blueprint();
            var frozen=initial.metadata().getAsJsonObject("parameters").get("cfg");
            var rebound=compiler.compile(target,Map.of("cfg",new JsonInput(frozen)),new WorkBudget()).blueprint();
            rows.add(name+" cells="+initial.cells().stream().map(c -> c.pos().key()).toList()+
                    " rebound="+rebound.cells().stream().map(c -> c.pos().key()).toList()+
                    " stable="+frozen.equals(rebound.metadata().getAsJsonObject("parameters").get("cfg")));
            if (name.equals("Survey")) rows.add("frozen="+frozen);
        }
        var invalid=input.deepCopy().getAsJsonObject();
        invalid.getAsJsonArray("samples").set(1,new com.google.gson.JsonPrimitive(128));
        try {
            compiler.compile("precise.Survey",Map.of("cfg",new JsonInput(invalid)),new WorkBudget());
            throw new AssertionError("accepted 128 as Int8");
        } catch (SyntaxError error) {
            rows.add("Int8 REJECT "+error.getMessage());
        }
        for (var range:List.of(Aggregates.range(2147483648L,2147483650L,true,null),
                Aggregates.range(Numbers.duration(0),Numbers.duration(1),true,Numbers.duration("0.5","gt")))) {
            var json=Aggregates.encode(range);
            rows.add(range.type()+" values="+range+" decoded="+Aggregates.decode(json));
        }
        return rows;
    }

    private static List<String> bindingTrace(TargetProfile profile) {
        String text="""
                module sample.traces
                fn assign(a: Int, b: Int, c: Int = a - b) -> Int { return c }
                machine Rack(x: Int, y: Int, z: Int = x - y) {
                    let r = assign(b = y, a = x)
                    self[r,0,z] = mc.stone
                }
                environment Lab { world = empty(mc.overworld)
                  chunks = loaded
                  mount = Pos(32, 74, 96) }
                testbench Trial(delay: Int = 10, count: Int = 4) for Rack(y = count, x = delay) in Lab() {
                    timeline { wait 2gt }
                }
                """;
        var files=Map.of("trace.rsl",text);
        var src=new Sources(files);
        var trial=src.find("sample.traces.Trial");
        var rack=src.find("sample.traces.Rack");
        SemanticChecks.check(src,trial);
        var rows=new ArrayList<String>();
        var reads=new ArrayList<String>();
        var eval=new Eval(src.visible(trial),trial.span().file(),src::visible)
                .reads((e,s,v) -> { if (e instanceof Name n) reads.add(n.name()+"@"+n.span().location()); });
        var origins=new LinkedHashMap<String,Span>();
        var defaults=eval.bind(trial,List.of(),Map.of(),List.of(),trial.span(),origins);
        var call=(Call)trial.target();
        var values=eval.bind(rack,call.args(),defaults,List.of(),call.span(),origins);
        rows.add("values="+values);
        rows.add("read-order="+reads);
        rows.add("source="+origins.entrySet().stream().map(e ->
                e.getKey()+"="+e.getValue().text(text)+" @ "+e.getValue().location()).toList());
        var compiler=new RslCompiler(files,profile);
        for (var params : List.<Map<String,Object>>of(Map.of(),Map.of("delay",14L))) {
            var test=compiler.compileTest("sample.traces.Trial",null,Map.of(),new WorkBudget(),Map.of(),params);
            var cells=test.output().blueprint().cells().stream().map(c -> c.pos().key()).toList();
            rows.add("test args="+params+" cells="+cells);
        }
        reads.clear();
        var expr=Parser.parseExpression("read.rsl","choose ? count : delay");
        rows.add(eval.eval(expr,Map.of("choose",true,"count",4L,"delay",10L))+" reads="+reads);
        return rows;
    }
}

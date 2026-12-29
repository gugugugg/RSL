package dev.rsl.compiler;
import dev.rsl.lang.Ast.*;
import dev.rsl.lang.ModuleScope;
import dev.rsl.lang.SyntaxError;
import dev.rsl.profile.TargetProfile;
import dev.rsl.project.Project;
import dev.rsl.route.WorkBudget;
import java.nio.file.*;
import java.util.*;

public class Verify {
    static TargetProfile profile;
    static int count;
    static RslCompiler project(String src) {
        return new RslCompiler(Map.of("entry.rsl","module app\n"+src),profile);
    }
    static void pass(String label, String result) {
        System.out.println("OK "+label+" "+result);
        count++;
    }
    static void expectError(String label, String expected, Runnable action) {
        try { action.run(); }
        catch (SyntaxError e) {
            if (!e.getMessage().contains(expected) || e.span().line()<1 || e.span().column()<1) throw e;
            pass(label,e.getMessage());
            return;
        }
        throw new AssertionError(label+" expected "+expected);
    }
    static void sources(Path file) throws Exception {
        for (String group:Files.readString(file).split("(?m)^--- ")) {
            if (group.isBlank()) continue;
            int start=group.indexOf('\n');
            String[] header=group.substring(0,start).strip().split(" ",2);
            String body=group.substring(start+1);
            if (header[0].startsWith("neg-")) expectError(header[0],header[1],()->project(body).check(null));
            else {
                project(body).check(null);
                pass(header[0],"check");
            }
        }
    }
    static void generate(String label,String body,String block) {
        var output=project(body).compile("app.Top").blueprint();
        if (output.cells().size()!=1 || !output.cells().getFirst().block().equals("minecraft:"+block))
            throw new AssertionError(label+" "+output.cells());
        pass(label,output.cells().getFirst().block()+" "+output.cells().getFirst().pos());
    }
    static void compilation() {
        String defaults="""
            machine Top(n: Int) { self[n,0,0] = mc.stone }
            environment E { world = empty(mc.overworld)
                mount = (0,70,0) }
            testbench T for Top() in E() { timeline { wait 1gt } }
            """;
        var compiler=project(defaults);
        expectError("standalone-check","MISSING_ARGUMENT",()->compiler.check(null));
        var product=compiler.compileTest("T",null,Map.of("n",3L),new WorkBudget(),Map.of(),Map.of());
        var cell=product.output().blueprint().cells().getFirst();
        if (cell.pos().x()!=3) throw new AssertionError(cell.pos());
        pass("test-parameter",cell.block()+" "+cell.pos());
        expectError("standalone-check-after","MISSING_ARGUMENT",()->compiler.check(null));

        String ordinary="""
            fn safe(x:Int)->Bool { return x > 0 && 10 div x > 1 }
            machine Top {
                let chosen = false ? (1 div 0) : 2
                self[chosen,0,0] = safe(0) ? mc.glass : mc.stone
            }
            """;
        generate("short-circuit",ordinary,"stone");
        expectError("selected-arithmetic","zero",()->project(ordinary.replace("false ?","true ?")).compile("Top"));
        expectError("selected-right","zero",()->project(ordinary.replace("x > 0 &&","x == 0 &&")).compile("Top"));
        expectError("unselected-name","UNKNOWN_OR_PRIVATE",()->project(ordinary.replace("1 div 0","unresolved")).compile("Top"));
        generate("unused-decl",ordinary+"\nfn broken() -> Int { return unknown }","stone");
        expectError("whole-project","UNKNOWN_OR_PRIVATE",()->project(ordinary+"\nfn broken() -> Int { return unknown }").check(null));
        generate("unit-reduction","machine Top { self[0,0,0] = 1 * unit.item / 3gt * 3gt == 1 * unit.item ? mc.glass : mc.stone }","glass");
        generate("generic-and-matching","""
            fn cap<T,N: PositiveInt>(a:Array<T,N>) -> Int { return N }
            machine Top {
                let value = match tryAs<UInt8>(256) { Ok(n) => n, Err(e) => 1 }
                let xs = Map((3,"C"),(1,"A"),(2,"B"))[1..=0 step -1]
                self[value,0,0] = cap([true,false]) == len(xs) && xs[0] == 1 ? mc.glass : mc.stone
            }
            ""","glass");
        generate("typed-empty-collections","""
            fn sizeOf<T>(items:List<T>, value:T, n:Int) -> Int {
                let filtered = items.filter(v => false)
                let mapped = filtered.map(v => v)
                let generated = array(n, i => value)
                return len(mapped) + len(generated)
            }
            machine Top {
                let empty = sizeOf(List<Bool>(),true,0)
                let full = sizeOf(List<Bool>(true),false,3)
                self[full,0,0] = empty == 0 && full == 3 ? mc.glass : mc.stone
            }
            ""","glass");
        generate("character-slice","""
            machine Top {
                let text = "中文"
                let c: Char = text[1]
                let reverse: String = text[1..=0 step -1]
                self[0,0,0] = c == '文' && reverse == "文中" ? mc.glass : mc.stone
            }
            ""","glass");
        generate("zero-constructions","""
            structure Pad { self[0,0,0] = mc.stone }
            machine Top {
                let pads = array(0,Pad())
                let resources = array(0,mc.stone)
                let more = List<Int>().map(i => mc.stone)
                self[0,0,0] = len(pads) + len(resources) + len(more) == 0 ? mc.glass : mc.stone
            }
            ""","glass");
        generate("fixed-size","""
            structure Pad { self[0,0,0] = mc.stone }
            machine Top {
                let p = Pad()
                place p at (0,0,0)
                let width = p.size.x
                if width != 1 { self[1,0,0] = mc.glass }
            }
            ""","stone");
    }

    static void calls() {
        Sources s=new Sources(Map.of("entry.rsl","""
            module app
            import std.math as m
            record Pair<T> { left:T
                right:T }
            fn sample<T,N:PositiveInt>(xs:Array<T,N>, limit:PositiveInt=1) -> T { return xs[0] }
            machine Top {
                let x = sample(limit=3, xs=[true,false])
                let y = Pair<Int>(right=2,left=1)
                let z = m.ceilDiv((15 as Int),(3 as Int))
                let r = tryAs<UInt8>(256)
            }
            """));
        Decl top=s.find("Top");
        SemanticChecks.check(s,top);
        for (Stmt st:top.body()) {
            Call c=(Call)((Binding)st).value();
            var info=ModuleScope.call(s.visible(top),c);
            if (info==null) throw new AssertionError(s.text(c));
            if (Sources.key(c).equals("sample") &&
                    !(info.types().equals(List.of("Bool","2")) && info.params().equals(List.of("Array<Bool,2>","Int[1..]"))
                      && "Bool".equals(info.result()))) throw new AssertionError(info);
            if (Sources.key(c).equals("m.ceilDiv") &&
                    !(info.params().equals(List.of("Int","Int")) && "Int".equals(info.result()))) throw new AssertionError(info);
            if (Sources.key(c).equals("Pair") &&
                    !(info.types().equals(List.of("Int")) && info.result().endsWith(".Pair<Int>"))) throw new AssertionError(info);
            if (Sources.key(c).equals("tryAs") &&
                    !(info.types().equals(List.of("UInt8")) && info.result().equals("Result<UInt8,String>"))) throw new AssertionError(info);
            pass("binding",s.text(c)+" -> "+info);
        }
    }
    static void examples() throws Exception {
        Path library=Path.of("library/official/rsl/std/0.1.0");
        try (var projects=Files.list(Path.of("examples"))) {
            for (Path project:projects.sorted().toList()) {
                Path src=project.resolve("src");
                if (!Files.isDirectory(src)) continue;
                var p=Project.open(project);
                new RslCompiler(p.sources(),TargetProfile.read(p.profilePath()),p.lock(),
                        p.writePolicy(),p.editableParameters()).check(null);
                pass("example",project.getFileName().toString());
            }
        }
        var files=readSources(library);
        new RslCompiler(files,profile).check(null);
        pass("library",files.size()+" sources");
    }
    static Map<String,String> readSources(Path root) throws Exception {
        var files=new TreeMap<String,String>();
        try (var paths=Files.walk(root)) {
            for (Path file:paths.filter(p->p.toString().endsWith(".rsl")).toList())
                files.put(root.relativize(file).toString().replace('\\','/'),Files.readString(file));
        }
        return files;
    }
    public static void main(String[] args) throws Exception {
        profile=TargetProfile.read(Path.of(args[0]));
        sources(Path.of(args[1]));
        compilation();
        calls();
        examples();
        System.out.println("pass "+count);
    }
}

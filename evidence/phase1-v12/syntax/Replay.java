import dev.rsl.compiler.RslCompiler;
import dev.rsl.core.Semantics;
import dev.rsl.lang.*;
import dev.rsl.lang.Ast.*;
import dev.rsl.profile.TargetProfile;
import dev.rsl.project.Project;
import dev.rsl.route.WorkBudget;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

/** Source replay for the first-stage grammar and diagnostics. */
public class Replay {
    static int sources, tokens;

    static void require(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    static void parse(String name, String source, boolean fragment) {
        int offset = 0;
        for (var token : Lexer.lex(name, source)) {
            require(token.span().start() == offset && token.span().text(source).equals(token.text()),
                    name + " bad source span at " + offset);
            offset = token.span().end();
            tokens++;
        }
        require(offset == source.length(), name + " missing source text");
        if (fragment) Parser.parseStatements(name, source);
        else Parser.parse(name, source);
        sources++;
    }

    static void corpus(Path root, String label) throws Exception {
        int before = sources;
        try (var files = Files.walk(root)) {
            for (Path file : files.filter(x -> x.toString().endsWith(".rsl")).sorted().toList())
                parse(root.relativize(file).toString(), Files.readString(file), false);
        }
        System.out.println(label + " " + (sources-before));
    }

    static void document(String name) throws Exception {
        var m = Pattern.compile("(?ms)^\\x60{3}rsl\\R(.*?)^\\x60{3}").matcher(Files.readString(Path.of(name)));
        int n = 0, modules = 0, fragments = 0;
        while (m.find()) {
            String s = m.group(1);
            boolean fragment = s.matches("(?s)^(requires|expect|let) .*");
            if (fragment) fragments++;
            else if (!s.startsWith("module ")) {
                s = "module standalone\n" + s;
                modules++;
            }
            parse(name + "#" + ++n, s, fragment);
        }
        System.out.printf("%s %d (file %d, added module %d, statements %d)%n", name, n, n-modules-fragments, modules, fragments);
    }

    static void script() throws Exception {
        String src = Files.readString(Path.of("examples/implementation/src/pair.rsl"));
        String script = Files.readString(Path.of("scripts/verify_implementation.ps1"));
        var block = Pattern.compile("(?ms)^\\s*@'\\R(.*?)^'@ \\| Add-Content").matcher(script);
        require(block.find() && src.contains("using Slow"), "implementation fixture changed");
        parse("screening", src + "\n" + block.group(1), false);
        parse("repair", src.replace("using Slow", "using Fast"), false);
        System.out.println("verify_implementation.ps1 source variants 2");
    }

    static void evaluate() throws Exception {
        String file = "examples/twin/src/twin.rsl";
        String source = Files.readString(Path.of(file));
        var visible = new LinkedHashMap<String, Decl>();
        for (var d : Parser.parse(file, source).declarations()) visible.put(d.name(), d);
        var eval = new Eval(visible, file);
        for (int i=0; i<2; i++) {
            var lane = (Place) visible.get("TwinDelay").body().get(i);
            var args = ((Call) lane.instance()).args();
            int ticks = Values.ticks(eval.bind(visible.get("Lane"), args, Map.of()).get("tail"));
            require(ticks == (i == 0 ? 4 : 6), lane.alias());
            var origin = i == 0 ? visible.get("Lane").params().getFirst().defaultValue() : args.getFirst().value();
            require(origin.span().text(source).equals(i == 0 ? "2rt" : "3rt"), "parameter source");
            System.out.printf("%s.tail = %dgt at %s [%s]%n", lane.alias(), ticks, origin.span().location(), origin.span().text(source));
        }
        var expected = new LinkedHashMap<String, String>();
        expected.put("-X", "-X");
        expected.put("-(X)", "-3");
        expected.put("- X", "-3");
        expected.put("1+X", "4");
        expected.put("'\\u{1F600}'", "😀");
        expected.put("-2 ** 2", "-4");
        expected.put("2 ** 3 ** 2", "512");
        expected.put("1 << 1 + 1", "4");
        expected.put("true ^ false & false", "true");
        expected.put("(true ^ false) & false", "false");
        expected.put("[0,1,2,3][3..=0 step -1]", "[3, 2, 1, 0]");
        expected.put("[1,2,3].filter(x => x % 2 == 0).map(x => x * 2).fold(0,(a,b) => a+b)", "4");
        expected.put("array(4, i => i * 2)", "[0, 2, 4, 6]");
        expected.put("match tryAs<Int>(4) { Ok(v) => v, Err(e) => 0 }", "4");
        for (var e : expected.entrySet()) {
            Object result = eval.eval(Parser.parseExpression(file, e.getKey()), Map.of("X", 3L));
            System.out.println(e.getKey() + " -> " + result);
            require(e.getValue().equals(String.valueOf(result)), "expected " + e.getValue());
        }
        System.out.println("Eval checks " + (2 + expected.size()));
    }

    static String tree(Expr e) {
        if (e instanceof Binary b) return b.op() + "(" + tree(b.left()) + "," + tree(b.right()) + ")";
        return ((Literal) e).text();
    }

    static void boundary(SyntaxError e, String code, int line, int column) {
        System.out.println("  " + e.getMessage());
        require(e.getMessage().contains(code) && e.span().line() == line && e.span().column() == column,
                "expected " + code + " at " + line + ":" + column);
    }

    static void project(Path cases, String name, int count) throws Exception {
        var p = Project.open(name.startsWith("examples/") ? Path.of(name) : cases.resolve(name));
        var inputs = p.sources();
        var c = new RslCompiler(inputs, TargetProfile.read(p.profilePath()), p.lock(), p.writePolicy(), p.editableParameters());
        c.check(null);
        System.out.println(name + " static OK");
        if (name.equals("map")) {
            try { c.compile(p.entry()); throw new AssertionError("expected PART_MAPPING"); }
            catch (SyntaxError e) { boundary(e, "PART_MAPPING", 8, 5); }
            return;
        }
        var cells = c.compile(p.entry()).blueprint().cells();
        require(cells.size() == count, name + " unexpected cell count " + cells.size());
        System.out.println("  cells " + cells.size());
        if (name.equals("impl") || name.equals("policy")) {
            String block = cells.getFirst().block();
            System.out.println("  block " + block);
            require(block.equals("minecraft:stone"), block);
        }
        if (name.equals("rank") || name.equals("bracket")) {
            var program = Parser.parse("src/rack.rsl", inputs.get("src/rack.rsl"));
            var assignment = (Assign) program.declarations().getFirst().body().getFirst();
            String ast = tree(((Conditional) assignment.value()).condition());
            String block = cells.getFirst().block();
            System.out.println("  " + ast + " -> " + block);
            boolean rank = name.equals("rank");
            require(ast.equals(rank ? "^(true,&(false,false))" : "&(^(true,false),false)"), ast);
            require(block.equals(rank ? "minecraft:glass" : "minecraft:stone"), block);
        }
        if (name.equals("together")) {
            String bench = c.entries("testbench").getFirst();
            try {
                c.compileTest(bench, p.entry(), Map.of(), new WorkBudget(), Map.of(), Map.of());
                throw new AssertionError("expected PARALLEL_WAIT");
            } catch (SyntaxError e) { boundary(e, "PARALLEL_WAIT", 32, 9); }
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("Java " + Runtime.version() + "   " + Semantics.REVISION + "   " + Semantics.BUILD);
        Path cases = Path.of(args[0]);
        corpus(Path.of("examples"), "examples");
        corpus(Path.of("library"), "library");
        corpus(cases, "archived cases");
        for (String doc : List.of("RSL-总体设计方案-v1.2.md", "RSL-v1.2-核心文法.md", "docs/language.md", "docs/packages.md"))
            document(doc);
        script();
        System.out.printf("Accepted %d sources, verified %d raw tokens%n", sources, tokens);
        Boundary.main(args);
        evaluate();
        project(cases, "examples/twin", 16);
        project(cases, "examples/space", 273);
        project(cases, "examples/validation", 8);
        project(cases, "examples/implementation", 16);
        project(cases, "rank", 1);
        project(cases, "bracket", 1);
        project(cases, "newrows", 48);
        project(cases, "together", 8);
        project(cases, "impl", 1);
        project(cases, "policy", 1);
        project(cases, "map", 0);
        System.out.println("R102 PASS");
    }
}

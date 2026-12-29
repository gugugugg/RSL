import dev.rsl.lang.*;
import dev.rsl.lang.Ast.*;
import java.util.*;

public class Boundary {
    enum Entry { EXPRESSION, STATEMENTS, MODULE }
    static int n, failed, invalid, located;
    static Expr expr(String s) { return Parser.parseExpression("expr", s); }
    static List<Stmt> statements(String s) { return Parser.parseStatements("stmt", s); }

    static void parse(String s, Entry mode) {
        switch (mode) {
            case EXPRESSION -> expr(s);
            case STATEMENTS -> statements(s);
            case MODULE -> Parser.parse("file", s);
        }
    }

    static void test(boolean valid, String s) {
        n++;
        if (!valid) {
            failed++;
            System.out.println("Failed: " + s);
        }
    }
    static void reject(String s, Entry mode) {
        invalid++;
        try {
            parse(s, mode);
            test(false, "Unexpected acceptance "+s);
        } catch(SyntaxError e) {
            test(e.span().start() >= 0 && e.span().end() <= s.length(), "Bad diagnostic location "+s);
        }
    }
    static void locate(String s, String token, int line, int column) {
        located++;
        try { statements(s); test(false,s); }
        catch(SyntaxError e) {
            var span=e.span();
            System.out.println("  "+e.getMessage()+"  ["+span.text(s)+"]");
            test(span.line()==line && span.column()==column && span.text(s).equals(token),
                 "diagnostic "+e+" selected "+span.text(s)+" in "+s);
        }
    }
    static void accept(String s, Entry mode) {
        try {
            parse(s, mode);
            test(true,s);
        } catch(SyntaxError e) {test(false,"Rejected "+s+" "+e);}
    }
    public static void main(String[] args) {
        test(expr("a ^ b & b") instanceof Binary b && b.op().equals("^") && b.right() instanceof Binary r && r.op().equals("&"),"xor then and");
        test(expr("(a ^ b) & b") instanceof Binary b && b.op().equals("&") && b.left() instanceof Binary l && l.op().equals("^"),"and then xor");
        test(expr("-2 ** 3 ** 2") instanceof Unary u && u.value() instanceof Binary b && b.right() instanceof Binary, "right-associative power");
        test(expr("a << b + 1") instanceof Binary b && b.op().equals("<<") && b.right() instanceof Binary, "shift after sum");
        test(expr("p ? a : b ? c : d") instanceof Conditional c && c.ifFalse() instanceof Conditional,"choice");
        test(expr("1 ..= 4 step 2 == 1 ..< 5") instanceof Binary b && b.op().equals("==") && b.left() instanceof Binary l && l.op().equals("step") && b.right() instanceof Binary r && r.op().equals("..<"),"range before comparison");
        test(expr("-(X)") instanceof Unary && expr("- X") instanceof Unary && expr("-Xoff") instanceof Unary &&
                expr("-X") instanceof Literal d && d.kind().equals("direction") && d.text().equals("-X") &&
                expr("a+X") instanceof Binary b && b.right() instanceof Name, "direction ambiguity");
        test(expr("'\\u{1F600}'") instanceof Literal x && x.text().codePointAt(0)==0x1f600, "escaped scalar");
        test(expr("'😀'") instanceof Literal x && x.text().length()==2, "supplementary char");
        test(expr("\"\\\"\\'\\\\\\n\\t\\r///*中文*/\"") instanceof Literal x && x.text().equals("\"'\\\n\t\r///*中文*/"), "escapes");
        test(expr("1.2e+3gt") instanceof Literal l && l.kind().equals("float") && l.unit().equals("gt"),"decimal quantity");
        test(statements("let v: Signal<Bits<4>>=0").getFirst() instanceof Binding b && b.type().equals("Signal<Bits<4>>"),"nested adjacent close");
        test(statements("let v: readonly Array<readonly (Int,Int), (N div 2)>=yes").getFirst() instanceof Binding b && b.type().equals("readonly Array<readonly (Int,Int),(N div 2)>"),"type compact");
        test(statements("set self.at(p) = mc.stone").getFirst() instanceof Assign a && a.target() instanceof Index,"normalized write");
        test(statements("set(self.at(p), mc.stone)").getFirst() instanceof Assign a && a.target() instanceof Index,"normalized legacy write");
        test(statements("set(self.at(p), mc.stone) policy sameOnly").getFirst() instanceof Block b && b.kind().equals("policy"),"normalized legacy write with policy");
        test(statements("setup[1] = 4\nsetup { wait 1gt } setup = 3gt").size()==3,"contextual name");
        test(statements("report []\nreport [p,q]\nreport[i] = x").getFirst() instanceof Command c && c.args().getFirst() instanceof ArrayLiteral a && a.items().isEmpty(),"contextual array");
        test(statements("let x: Signal<Bits<(size<T,N>(v))>>=a").getFirst() instanceof Binding b && b.type().equals("Signal<Bits<(size<T,N>(v))>>"),"nested generic function in a constant");
        test(statements("expect all { eventually a\n within 5gt\n always b\n for 4gt\n c }").getFirst() instanceof Block b && b.kind().equals("expectAll") && b.body().size()==3,"expect all");
        test(statements("place A() as a parts { home into hub anchor pin at (1,2,3) up +Y forward -Z mirror X\n away as far }").getFirst() instanceof Place p && p.mode().equals("parts") && p.options().get("parts") instanceof ArrayLiteral a && a.items().size()==2,"mapping");
        test(statements("self[p] = mc.glass policy sameOnly").getFirst() instanceof Block b && b.kind().equals("policy") && b.body().getFirst() instanceof Assign,"policy");
        test(statements("let rows = array(8, i => X(i))").getFirst() instanceof Binding b && b.value() instanceof Call c && c.args().get(1).value() instanceof Lambda,"lambda");
        test(Parser.parse("file","module x\nimpl x.T for spec.Goal\nfn f() -> Bool {return true}").declarations().getFirst() instanceof Decl d && d.kind().equals("implementation") && d.name().equals("x.T") && d.returnType().equals("spec.Goal"),"registration");
        for (String s : List.of(
            "f<\nInt,\n List<Signal<Bits<4>>>\n>(x)", "tryAs<Int>(x)", "obj.a<N>(x)", "a < b", "a<b",
            "a < b >> 1", "a>=b", "a > b && b > c", "x < 1 ? y >> 2 : z", "(x as Int)",
            "(x as readonly Array<Bool,4>)", "a *\n -1", "a.\noutput", "f((i,v) => i + v, output = +X)",
            "f(x = (i,j)=>p[i,j])", "x[1, 2].at(p)", "match x { R.Ok(v) => v,\nR.Err(e) => 1 }", "[]",
            "[1,\n2,\n3]", "2 * wall.s", "00.005E-2min", "0..=15", "x[3..=0 step -1]",
            "f<Bits<(N + 1)>>(x)", "f<(N >> 1)>(x)", "f<(N < 3 ? 1 : 2)>(x)",
            "f<(Int, Signal<Bits<N>>)>(x)", "f<(size<T,N>(x))>(y)")) accept(s, Entry.EXPRESSION);

        for (String s : List.of(
            "let x = 1 /* a\r\nb */let y = 2", "if true {} \n else {} for i in [1] {} if x {}",
            "let x = match v\n{ A => 0, B => 1 }\nlet y = 1",
            "for i\nin 0..<5\n{place rows[i]\nat (0,0,i)}",
            "input\ninput:\nSignal<Bool> at self[p] face +Y", "readonly inout bus: Bus<2>",
            "state setup: Bits<4>=0",
            "logic { timing on rising(clk) { setup = 1gt } on rising(clk) {q = q} }",
            "connect left.port\n-> right[1].pin\nusing lib.Link", "wire w on a[p] via route fixed",
            "bind signal t: Signal<Power> to w[p]", "part p in mc.nether {}",
            "place m using lib.A anchor start relative to rack[i]\nat pin up -Y forward +X mirror Y flexible within region allow rotations [0,90]",
            "place m dock output to rack[i].src forward +X", "place m in region mirror X",
            "place m auto up -Z", "default anchor p = here",
            "inventory a.at(p) { slot[i] = stack(item, 1) }", "patch node[p] { facing = +X }",
            "fill a with b policy replace", "replace a with b in c policy strict",
            "clear a policy strict", "reserve a policy sameOnly", "override a = b policy replace",
            "set a[x] = b policy strict",
            "prefer weighted { minimize v()\n weight 2 scale 10\nmaximize w() weight 1 scale 1 }",
            "prefer pareto { minimize v()\n maximize a() }", "require x == 1",
            "requires environment { x\n !ready\n a == b }",
            "player observer at pos mode survival { wait 4gt }",
            "inject stack(item,2) into rack[p]\n as goods", "observe collected\n as cohort",
            "expect eventually p /*\r\n*/ within 4gt", "drive dut.input = x\nwait 1gt\nreport dummy",
            "expose x.at(i).p as port", "use Site(p)")) accept(s, Entry.STATEMENTS);

        for (String s : List.of(
            "module x\nimport mod.b as other\n type Width = Int[1..]\ntype Pair<T> = (T,T)\nrecord A<T> { x: T\n y: readonly B<T> }enum C { A, B }",
            "module x\nfn f<T,\nN: PositiveInt>(x: Bits<(N+1)>) -> Int {return N}",
            "module x\nstructure A {} redstone B {} component C {} machine D {} environment E {} testbench T(n:Int=2) for D() in E() { cases (a,b) in [(1,2)] { setup {} timeline {} teardown {} } }",
            "module x\ntype X = A[-node.min..<(N * 2)]\ntype D = Duration[0.5s..=5s]\nimpl lib.C\nfor Face")) accept(s, Entry.MODULE);

        for (String s : List.of(
            "1item", "2wall.s", "2deg", "1.2e-", "1.2e", "2sfoo", "1.2q", "'ab'", "''", "'\\u{dFaB}'",
            "'\\u{}'", "'\\u{110000}'", "'\\u{1234567}'", "'\\u{abcdz}'", "'\\u1234'", "'\\0'", "'\\b'",
            "'\\f'", "'\\e'", "/* missing", "'ac\nb'", "a +=", "a == b < c", "a < b < c", "a..<b..=d",
            "a..", "p[0..]", "x step 1", "rows[i]<T>(x)", "a<T> (x)", "a <T>(x)", "f<>(x)", "x as Int",
            "f(x=1,2)", "f(x=1,x=2)", "f(x,)", "f(,)", "[1,]", "x[]", "()", "(x,)", "x => 1", "f(()=>1)",
            "match x {}", "match x { a + b => 0 }", "match v { Some(2) => 3 }",
            "match v {None => 1\nSome(t) => t}", "match v { None => 1, }", "if", "x.for", "a\n+ b")) reject(s, Entry.EXPRESSION);

        for (String s : List.of(
            "let if = 1", "let x = 1; let y = 2", "x + 1", "-x", "a == b", "foo().x = 2", "foo() = 2",
            "let x = 1\n+ 2", "let x = match y { None => 1 } let z = 3", "let a: Bits<N+1> = 0",
            "let a: Bits<4.0> = 0", "let a: Int[1] = 1", "let a: Int[1..<] = 1", "state q = 2",
            "on falling(clk) {}", "connect a -> b", "connect a -> b using x()", "set a = b policy magic",
            "wire x on y via p auto", "place A() as a", "place a parts {}",
            "place a parts {a as b} at p", "place a auto fixed", "place a dock p",
            "place a in r flexible within x", "place a at p flexible", "place a at p up X",
            "place a at p forward +X up +Y", "place a at p mirror W", "place a relative to b",
            "expect all {}", "expect all {expect p}", "expect all { wait 1gt }",
            "prefer weighted { minimize score }", "prefer pareto {}", "inject a into b", "observe a",
            "player x at p")) reject(s, Entry.STATEMENTS);

        for (String s : List.of(
            "machine NoHeader {}", "module test testbench Bad for A() {timeline{}}",
            "module test\npub type true = Int", "module test\nrecord X { a: Int, b: Int }",
            "module x\nfn f -> Int {return 1}", "module x\nfn f() -> (Int) {return 1}",
            "module x\nenum A {}", "module x\ntestbench T for A() {setup{} teardown{}}",
            "module x\ntestbench T for A() {timeline{} timeline{}}",
            "module x\ntestbench T for A() {wait 1gt}",
            "module x\ntestbench T for A() {timeline{} setup{}}",
            "module x\ntestbench T for A() {cases(i) in [1] {timeline{}} timeline{}}")) reject(s, Entry.MODULE);

        locate("// heading\r\nlet if = 1","if",2,5);
        locate("let a = 12bad", "bad",1,11);
        locate("let c = '\\u{D800}'","\\u{D800}",1,10);
        locate("let c = 'ab'","b",1,11);
        locate("let c = \"中文\\k\"","\\k",1,12);
        locate("/*a\r\nb*/\rlet 中文 = 1","中",3,5);
        locate("let ☀ = 2","☀",1,5);
        locate("let 😀 = 2","😀",1,5);
        locate("lamp = alpha as Bits<2>","as",1,14);
        reject("prefer weighted {minimize v() weight 1 scale 10} let z = 1", Entry.STATEMENTS);
        System.out.println("Syntax checks "+n+" (positive "+(n-invalid-located)+", negative "+invalid+
                ", exact location "+located+"), failures "+failed);
        if(failed>0)System.exit(1);
    }
}

import dev.rsl.compiler.RslCompiler;
import dev.rsl.core.Pos;
import dev.rsl.lang.Eval;
import dev.rsl.lang.Parser;
import dev.rsl.profile.TargetProfile;
import dev.rsl.route.WorkBudget;
import java.nio.file.Path;
import java.util.Map;

public class StaticCases {
    static TargetProfile oldProfile, signalProfile;
    static int total, errors;

    static void check(String label,String source,String problem,int channels,boolean bench) {
        boolean logic = channels>0;
        String file = logic ? "src/layout.rsl" : "src/rack.rsl";
        var compiler = new RslCompiler(Map.of(file,source),logic ? signalProfile : oldProfile);
        String actual;
        boolean ok;
        try {
            if (bench) {
                var plan = compiler.compileTest("field.delay.Arrival",null,Map.of(),new WorkBudget(),Map.of(),Map.of()).scenario();
                var checks = plan.trials().getFirst().checks();
                actual = "checks=" + checks.size();
                ok = problem == null && checks.size() == 1;
            } else {
                var bp = compiler.compile(logic ? "checks.signals.Board" : "field.delay.PulseRack").blueprint();
                actual = logic ? "ports=" + bp.ports().size() : bp.cells().stream().map(c -> c.pos()).toList().toString();
                ok = problem == null && (logic ? bp.ports().size()==channels : bp.cells().size()==1 &&
                        bp.cells().getFirst().pos().equals(new Pos(1,0,0)) &&
                        bp.cells().getFirst().block().equals("minecraft:stone"));
            }
        } catch (IllegalArgumentException ex) {
            actual = ex.getMessage();
            ok = problem!=null && actual.contains(problem) && actual.startsWith(file + ":");
        }
        total++;
        if (!ok) errors++;
        System.out.println((ok?"OK ":"BAD ")+label+" -> "+actual);
    }

    static void rack(String label,String declarations,String body,String condition,String problem) {
        check(label,"module field.delay\n"+declarations+"\nmachine PulseRack {\n"+body+
                "\n    self[("+condition+") ? 1 : 2, 0, 0] = mc.stone\n}\n",problem,0,false);
    }
    static void pick(String label,String type,String value,String call,String condition) {
        rack(label,"fn pick<T>(a: T, b: T) -> T { return a }",
                "let other: "+type+" = "+value+"\nlet v = "+call,condition,null);
    }
    static void groupTypes() {
        String f="let f: Float32 = 0.5\n";
        String first="fn first<T,N:PositiveInt>(xs:Array<T,N>) -> T { return xs[0] }";
        for (String items:new String[]{"1,0.25,f","f,1,0.25"}) {
            String array="["+items+"]", expected=items.startsWith("1")?"1":"0.5";
            Object raw=new Eval(Map.of(),"order.rsl").eval(Parser.parseExpression("order.rsl",array),Map.of("f",0.5f));
            String shape=Eval.typeOf(raw);
            if (!shape.equals("Array<Float32,3>")) throw new AssertionError(array+" -> "+shape);
            System.out.println("OK eval "+array+" -> "+shape);
            total++;
            rack("array "+items,"",f+"let xs = "+array+"\nlet y:Float32 = xs[0]","y=="+expected,null);
            rack("first "+items,first,f+"let y:Float32 = first("+array+")","y=="+expected,null);
        }
        for (String arms:new String[]{"A => 1, B => 0.1, C => f","C => f, B => 0.1, A => 1"})
            rack("match "+arms,"enum Mode { A, B, C }",f+"let x = match Mode.B { "+arms+" }\nlet y:Float32=x","y==0.1",null);
        rack("typed-int-first","",f+"let n:Int8=1\nlet xs=[n,0.1,f]\nlet y:Float32=xs[1]","y==0.1",null);
        rack("tuple-columns","",f+"let xs=[(1,f),(0.1,0.25),(f,1)]\nlet y:Float32=xs[1][0]","y==0.1",null);
        rack("result-group","",f+"let xs=[Ok(1),Ok(0.1),Ok(f),Err(false)]\nlet y:Result<Float32,Bool>=xs[1]",
                "match y { Ok(v) => v==0.1, Err(e) => false }",null);
        rack("list-group","",f+"let xs=List(1,0.1,f)\nlet y:Float32=xs[1]","y==0.1",null);
        rack("set-group","",f+"let xs=Set(1,0.1,f)\nlet y:Float32=xs[1]","y==0.1",null);
        rack("map-group","",f+"let xs=Map((1,1),(2,0.1),(3,f))\nlet y:Float32=xs[2]","y==0.1",null);
        rack("contextual-literals","","let xs:Array<Float32,2>=[1,0.1]","xs[1]==0.1",null);
        rack("default-precision","","let xs=[1,0.1]\nlet y:Float32=xs[1]","true","TYPE_MISMATCH");
        rack("late-wider","",f+"let n:Int32=7\nlet w:Float=0.1\nlet xs=[n,f,w]","xs[0]==7",null);
        rack("lossy-group","",f+"let n:Int32=7\nlet xs=[n,f]","true","TYPE_MISMATCH");
    }
    static void signal(String label,String type,String local,String logic,String problem) {
        check(label,"""
                module checks.signals


                component Board {
                    input word: Signal<Bits<3>>
                    input gate: Signal<Bool>
                    output result: Signal<%s>
                    logic {
                        %s
                        %s
                    }
                }
                """.formatted(type,local,logic),problem,3+1+(type.equals("Bit")?1:3),false);
    }
    static void trial(String label,String helper,String timeline,String problem) {
        check(label,"""
                module field.delay

                component Spur(width: Duration) {
                    self[0..=3, 0, 0] = mc.stone
                    self[0, 1, 0] = mc.redstone_wire
                    self[1, 1, 0] = repeater(output = +X, delay = 1rt)
                    self[2, 1, 0] = repeater(output = +X, delay = width)
                    self[3, 1, 0] = mc.redstone_wire
                    input touch: Signal<Bool> at self[0, 1, 0] face -X
                    output tip: Signal<Bool> at self[3, 1, 0] face +X
                }

                machine PulseRack(span: Duration = 2rt) {
                    place Spur(width = span) as gate at (3, 0, 2)
                    expose gate.touch as start
                    expose gate.tip as arrival
                }

                environment Court {
                    world = empty(mc.overworld)
                    chunks = loaded
                    mount = Pos(32, 74, 96)
                }

                %s
                testbench Arrival for PulseRack() in Court() {
                    setup {
                        drive dut.start = false
                        wait 12gt
                    }
                    timeline {
                        drive dut.start = false
                        wait 2gt
                        %s
                    }
                }
                """.formatted(helper,timeline),problem,0,true);
    }

    public static void main(String[] args) throws Exception {
        oldProfile=TargetProfile.read(Path.of(args[0]));
        signalProfile=TargetProfile.read(Path.of(args[1]));
        String size="fn size<N: PositiveInt>() -> Int { return N }";
        String f="fn f<N: PositiveInt>(x: Array<Int,N>) -> Int { return N }";
        rack("deadsize",size,"","true || size<0>() == 0","VALUE_RANGE");
        rack("deadpair","record Box<N: PositiveInt> { x: Int }","if false { let x = Box<0>(1) }","true","VALUE_RANGE");
        rack("deadconstr",f,"","true || f([]) == 0","VALUE_RANGE");
        rack("deadint","","if false { let x: Int8 = 200 }","true","VALUE_RANGE");
        rack("deadcount","type Count = Int[2..=3]\nfn bad(x: Count) -> Int { return x }","","true || bad(1) == 1","VALUE_RANGE");
        rack("deadlit","fn nope(x: Int8) -> Int { return x }","","true || nope(130) == 0","VALUE_RANGE");
        rack("goodsize",size,"","size<1>() == 1",null);
        rack("shortsize",size,"","true || size<(1 div 0)>() == 0",null);
        rack("unselected-overflow","","if false { let a: Int8 = 100\nlet b: Int8 = a + a }","true",null);
        rack("selected-overflow","","if true { let a: Int8 = 100\nlet b: Int8 = a + a }","true","overflow");
        rack("operand-range","","let a: Int8 = 1","true || a == 216","VALUE_RANGE");
        rack("conditional-range","","let a: Int8 = 1\nlet b = true ? a : 200","b == 1","VALUE_RANGE");
        rack("generic-default","fn f<N: PositiveInt>(x: Int[0..=N]=3) -> Int { return x }","","true || f<2>() == 3","VALUE_RANGE");
        rack("scoperet","fn score(x: Int) -> Int { for i in 0..<2 { return x + i } }","","score(3) == 3",null);
        rack("staticidx","fn at(xs: Array<Int,2>) -> Int { for x in xs { return x } }","","at([1,2]) == 1",null);
        rack("empty-return","fn first() -> Int { for i in 0..<0 { return i } }","","first() == 1","MISSING_RETURN");
        rack("empty-array","fn first(xs: Array<Int,0>) -> Int { for i in xs { return i } }","","first([]) == 1","MISSING_RETURN");
        rack("unknown-count","fn first(n:Int) -> Int { for i in 0..<n { return i } }","","first(1) == 0","MISSING_RETURN");
        rack("descending","fn first() -> Int { let r=3..=0 step -2\nfor i in r { return i } }","","first() == 3",null);
        rack("positive-length","fn first<N:PositiveInt>(xs:Array<Int,N>) -> Int { for i in xs { return i } }","","first([5,6]) == 5",null);

        pick("nestedopt","Optional<Int8>","Some(4)","pick(other,Some(3))","v==Some(4)");
        pick("nestedlit","Array<Int8,2>","[3,4]","pick([1,2],other)","v[0]==1");
        pick("nestedlitr","Array<Int8,2>","[3,4]","pick(other,[1,2])","v[0]==3");
        pick("nestedtuple","(Int8,Int8)","(3,4)","pick((1,2),other)","v[0]==1");
        pick("nestedfloat","Optional<Float32>","Some(4.0)","pick(other,Some(3.0))","v==Some(4.0)");
        pick("nestedoptexplicit","Optional<Int8>","Some(4)","pick<Optional<Int8>>(other,Some(3))","v==Some(4)");
        pick("nestedlitexplicit","Array<Int8,2>","[3,4]","pick<Array<Int8,2>>([1,2],other)","v[0]==1");
        rack("nested-outside","fn pick<T>(a:T,b:T) -> T { return a }",
                "let xs: Array<Int8,2> = [3,4]\nif false { let x = pick([1,200],xs) }","true","VALUE_RANGE");
        groupTypes();

        String index="result = true ? word[0] : word[shift]";
        String shift="result = true ? word : (word << shift)";
        signal("namedindex","Bit","const shift = 3",index,"LOGIC_INDEX");
        signal("letshift","Bits<3>","const shift = 3",shift,"LOGIC_SHIFT");
        signal("ifshift","Bits<3>","const shift = 3","if false { let x = word << shift }\n        result = word","LOGIC_SHIFT");
        signal("goodindex","Bit","",index.replace("shift","3"),"LOGIC_INDEX");
        signal("goodshift","Bits<3>","",shift.replace("shift","3"),"LOGIC_SHIFT");
        signal("valid-index","Bit","const shift = 2",index,null);
        signal("valid-shift","Bits<3>","const shift = 2",shift,null);

        String capture="fn capture(x: Bool) -> Bool { const known = x\n return known }";
        String use="expect !capture(dut.start.value)";
        trial("directconst","","const known = dut.start.value\nexpect !known","PHASE");
        trial("consthelper",capture,use,"PHASE");
        trial("constarray","fn capture(xs: Array<Bool,1>) -> Bool { const known = xs[0]\nreturn known }",
                "expect !capture([dut.start.value])","PHASE");
        trial("constrecord","record CaseValue { v: Bool }\nfn capture(x: CaseValue) -> Bool { const known = x.v\n return known }",
                "expect !capture(CaseValue(dut.start.value))","PHASE");
        trial("indirect",capture+"\nfn helper(x: Bool) -> Bool { return capture(x) }","expect !helper(dut.start.value)","PHASE");
        trial("deadhelper",capture,"expect true || !capture(dut.start.value)","PHASE");
        trial("inlinedname",capture,"let temp = dut.start.value\nexpect !capture(temp)","PHASE");
        trial("defaultparam","fn capture(x: Bool, y: Bool=x) -> Bool { const k=y\n return k }",use,"PHASE");
        trial("control","fn capture(x: Bool) -> Bool { var v=false\n if x {v=true}\n const known=v\n return known }",use,"PHASE");
        trial("constlegal",capture,"expect !capture(false)",null);
        trial("lethelper",capture.replace("const","let"),use,null);
        trial("constparam", "fn capture(x: Bool) -> Bool { const known = false\n return known || x }",use,null);
        trial("timegen","fn helper(x: Bool) -> Int { let n = x ? 2 : 1\n let values: Array<Int,n> = array(n, 7)\n return values.length }",
                "expect helper(dut.start.value) == 1","PHASE");

        System.out.println(total+" static cases, "+errors+" failed");
        if (errors!=0) throw new AssertionError("Static checks failed");
    }
}

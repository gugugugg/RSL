import com.google.gson.JsonObject;
import dev.rsl.core.ValueProgram;
import dev.rsl.profile.TargetProfile;
import java.nio.file.Path;

/** Evaluate each pure condition during generation and again from its serialized test expression. */
final class DeepValues {
    static int count,failed;
    static final String PAIR="record Pair<T> { left:T\nright:T }\n";
    static final String ENUM="enum Mode { _, Open, Closed }\nenum Other { Open, Closed }\n";
    static final ValueProgram values=new ValueProgram() {
        @Override protected Object observation(JsonObject e,int gt,String phase) {
            throw new AssertionError("Unexpected observation "+e);
        }
    };
    static String generate(String defs,String condition) {
        String source=defs+"\nmachine Rack { self[0,0,0] = ("+condition+") ? mc.glass : mc.stone }";
        try {
            var cells=GenerationCases.compiler(source).compile("Rack").blueprint().cells();
            return Boolean.toString(cells.size()==1 && cells.getFirst().block().equals("minecraft:glass"));
        } catch (Exception error) { return error.toString(); }
    }
    static String frozen(String defs,String condition) {
        try {
            var check=GenerationCases.plan(defs,"expect "+condition).trials().getFirst().checks().getFirst();
            return values.evaluate(check.expression(),check.gt(),"post").toString();
        } catch (Exception error) { return error.toString(); }
    }
    static void check(String name,String defs,String condition) { check(name,defs,condition,"true"); }
    static void check(String name,String defs,String condition,String wanted) {
        String a=generate(defs,condition), b=frozen(defs,condition);
        boolean ok=wanted.equals("true") ? a.equals("true") && b.equals("true") : a.contains(wanted) && b.contains(wanted);
        System.out.println((ok?"OK ":"FAIL ")+name+" generation="+a+" frozen="+b);
        count++;
        if (!ok) failed++;
    }
    static void sampled(String name,String definitions,String expression,boolean input,String expected,int reads) {
        int[] seen={0};
        var program=new ValueProgram() {
            @Override protected Object observation(JsonObject e,int gt,String phase) {
                if (!e.get("op").getAsString().equals("value")) throw new AssertionError(e);
                seen[0]++;
                return input;
            }
        };
        String result;
        String timeline=expression.startsWith("let ")?expression:"expect "+expression;
        var assertion=GenerationCases.plan(definitions,timeline).trials().getFirst().checks().getFirst();
        try { result=program.evaluate(assertion.expression(),assertion.gt(),"post").toString(); }
        catch (Exception error) { result=error.toString(); }
        boolean ok=(expected.equals("true") || expected.equals("false") ?
                result.equals(expected) : result.contains(expected)) && seen[0]==reads;
        System.out.println((ok?"OK ":"FAIL ")+name+" input="+input+" reads="+seen[0]+" result="+result);
        count++;
        if (!ok) failed++;
    }
    public static void main(String[] args) throws Exception {
        GenerationCases.profile=TargetProfile.read(Path.of(args[0]));
        check("nested-array-record",PAIR+"""
            fn modify(xs:Array<Pair<Int>,2>) -> Bool {
                var copy = xs
                for i in 0..<2 { copy[i].left = copy[i].left + 1 }
                return copy[0].left==3 && copy[1].left==6 && xs[0].left==2 && xs[1].left==5
            }
            ""","modify([Pair<Int>(2,4),Pair<Int>(5,7)])");
        check("nested-map-array","""
            fn modify(a:Map<Int,Array<Int,2>>) -> Bool {
                var copy = a
                copy[1][1] = copy[1][1] + 3
                copy[4] = [3,4]
                var order = 0
                for k in copy { order = 10 * order + k }
                return order==214 && copy[1][1]==5 && a[1][1]==2 && len(a)==2
            }
            ""","modify(Map((2,[3,4]),(1,[1,2])))");
        check("nested-map-record",PAIR+"""
            fn change(x:Pair<Map<String,List<Int>>>) -> Bool {
                var y = x
                y.right["p"][0] = 11
                return y.right["p"][0]==11 && x.right["p"][0]==7
            }
            ""","change(Pair<Map<String,List<Int>>>(Map((\"p\",List(1))),Map((\"p\",List(7)))))");
        check("nested-tuple","""
            fn swap(pair:(Int,Int)) -> Bool {
                var x = pair
                x[0] = pair[1]
                x[1] = pair[0]
                return x==(2,1) && pair==(1,2)
            }
            ""","swap((1,2))");
        check("branch-and-shadow","""
            fn change(a:Array<Int,2>) -> Bool {
                var copy = a
                if true {
                    copy[1] = 7
                    let copy = [3,4]
                    if copy[1]!=4 { return false }
                } else { copy[1 div 0] = 3 }
                return a[1]==2 && copy[1]==7
            }
            ""","change([1,2])");
        check("nested-field-bounds","""
            record Limit { value:Int[0..=3] }
            fn change(a:Limit) -> Bool {
                var b = a
                b.value = 4
                return true
            }
            ""","change(Limit(3))","outside");
        check("nested-bit-overflow","""
            fn overflow(xs:Array<Int8,2>) -> Bool {
                var copy=xs
                copy[0] = 128
                return false
            }
            ""","overflow([2,4])","outside");
        check("optional-fail","","match tryAs<Optional<Int8>>(Some(128)) { Ok(n)=>false, Err(e)=>true }");
        check("variant-family","","match tryAs<Result<Int,String>>(Some(1)) { Ok(n)=>false, Err(e)=>true }");
        check("optional-pass","","match tryAs<Optional<Int8>>(Some(127)) { Ok(n)=>n==Some(127), Err(e)=>false }");
        check("enum-type",ENUM,"match tryAs<Mode>(Other.Open) { Ok(_)=>false, Err(_)=>true }");
        check("enum-ok",ENUM,"match tryAs<Mode>(Mode.Open) { Ok(v)=>v==Mode.Open, Err(_)=>false }");
        check("exact-underscore",ENUM,"match Mode._ { Open=>false, _=>true, Closed=>false }");
        check("nominal-arg",PAIR,"match tryAs<Pair<Bool>>(Pair<Int>(2,4)) { Ok(_)=>false, Err(_)=>true }");
        check("record-ok",PAIR,"match tryAs<Pair<Int>>(Pair<Int>(2,4)) { Ok(v)=>v.right==4, Err(_)=>false }");
        check("short-circuit","","true || (1 div 0==0)");
        check("index-read","","true || [1,2][8]==1");
        check("pos-args","","Pos(z=7,x=2,y=4).z==7");
        check("size","","Size(3,4,5).y==4");
        check("spatial-parameter","fn height(p:Pos)->Int { return p.y }","height((1,4,7))==4");
        check("point","","Point(1.5,2.25,3).y==2.25");
        check("vec","","(Pos(5,2,3) - Pos(1,1,1)).x==4 && (Vec(1,-2,3)*2).y == -4");
        check("box","","box((0,0,0),(1,1,1)).size==8");
        check("translation","","box((0,0,0),(1,1,1)).translate(Vec(1,0,0)).contains((2,0,0))");
        check("unicode-length","","\"文😀\".length==2");
        check("len-set","","Set(1,3,1).count==2");
        check("len-map","","Map((3,4),(5,6)).size==2");
        check("alias-guard","type Width=Int[1..=4]","match tryAs<Width>(0) { Ok(_)=>false, Err(_)=>true }");
        check("generic-callback","fn keep<T>(a:T)->T { return a }","[1,2,3].map(keep)[2]==3");
        check("generic-transform","fn keep<T>(a:T)->T { let b:T=a\nreturn b }","[true,false].map(keep)[0]");
        check("generic-filter","fn accept<T>(v:T)->Bool {return true}","len([true,false].filter(accept))==2");
        check("generic-fold","fn first<T>(acc:T,v:T)->T{return acc}","[false,true].fold(true,first)");
        check("generic-capacity","fn cap<T,N:PositiveInt>(xs:Array<T,N>)->Int {return N}","[[true,false]].map(cap)[0]==2");
        check("generic-call","fn keep<T>(a:T)->T { let b:T=a\nreturn b }\nfn wrap<T>(x:T)->T {return keep(x)}","wrap(true)");
        check("var-from-restricted","fn next(n:Int[1..=3])->Int {var x=n\nx=x+1\nreturn x}","next(3)==4");
        check("nested-generic","""
            fn wrap<T,N:PositiveInt>(a:Array<T,N>)->Array<T,N> {
                var b=a
                b[0]=b[1]
                return b
            }
            ""","wrap([true,false])==[false,false]");
        String method="""
            record Limit { value:Int[0..=3] }
            fn change(original:Limit, high:Bool, n:Int=3) -> Bool {
                var copy=original
                copy.value=high ? n+1 : n-1
                return original.value==1 && copy.value==2
            }
            """;
        sampled("record-entry-ok",method,"change(Limit(1), dut.start.value)",false,"true",1);
        sampled("record-entry-bounds",method,"change(Limit(1), dut.start.value)",true,"outside",1);
        sampled("saved-record-bounds",method,"let saved=Limit(1)\nexpect change(saved,dut.start.value)",true,"outside",1);
        sampled("saved-pos","","let origin = Pos(1,2,3)\nexpect origin.x==1",false,"true",0);
        sampled("saved-point","","let origin = Point(1.5,2,3)\nexpect origin.x==1.5",false,"true",0);
        sampled("saved-vec","","let offset = Vec(1,-3,3)\nexpect offset.y == -3",false,"true",0);
        sampled("saved-region","","let region=box((0,0,0),(1,1,1))\nexpect region.size==8",false,"true",0);
        sampled("enum-shadow",ENUM+"record State { Open:Int }",
                "let Mode=State(7)\nexpect Mode.Open==7",false,"true",0);
        sampled("unused-observation",method,"true || change(Limit(1), dut.start.value)",true,"true",0);
        sampled("selected-arithmetic","","!dut.start.value || 1 div 0 == 3",true,"zero",1);
        sampled("lazy-arithmetic","","!dut.start.value || 1 div 0 == 3",false,"true",1);
        sampled("pos-sampled","","Pos(x=2, z=dut.start.value ? 1 : 0, y=3).z==1",true,"true",1);
        sampled("variant-sampled","","match tryAs<Int8>(dut.start.value ? 256 : 3) {Ok(v)=>v==3,Err(e)=>false}",false,"true",1);
        sampled("variant-sampled-fail","","match tryAs<Int8>(dut.start.value ? 256 : 3) {Ok(v)=>v==3,Err(e)=>false}",true,"false",1);
        if(failed!=0) throw new AssertionError(failed+" failed / "+count);
        System.out.println("pass "+count);
    }
}

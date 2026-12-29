import java.util.*;
import java.nio.file.*;
import dev.rsl.core.*;
import dev.rsl.profile.*;
class ProbeFx {
 static void check(String defs, String t) {
   var program = new ValueProgram() {
     @Override protected Object observation(com.google.gson.JsonObject expr,int gt,String phase) {throw new AssertionError("Observation "+expr);}
   };
   String expr = "";
   try {
     var checks = GenerationCases.plan(defs,t).trials().getFirst().checks();
     var e = checks.getFirst().expression();
     expr = e.toString();
     Object actual=program.evaluate(e,0,"post");
     System.out.println(t.replace('\n',' ')+" -> "+actual+(Boolean.TRUE.equals(actual)?"":" "+e));
   } catch(Exception ex) {if (t.contains("wrapCapacity")) ex.printStackTrace(System.out);System.out.println(t.replace('\n',' ')+" -> "+ex+" "+expr);}
 }
 public static void main(String[] args) throws Exception {
   GenerationCases.profile = TargetProfile.read(Path.of("dist/RSL-0.1.0/examples/twin/profiles/lab-fabric.json"));
   String id = "fn keep<T>(x:T) -> T {return x}";
   String cap= "fn cap<T,N: PositiveInt>(xs:Array<T,N>) -> Int {return N}";
   String len= "fn span(xs: Range<Int>) -> Int {return len(xs)}";
   String time="fn span(xs: Range<Duration>) -> Duration {return xs.fold(0gt,(a,b)=>a+b)}";
   String generic="fn head<T>(xs: Range<T>) -> T {return xs[0]}";
   String array="fn make<T,N: PositiveInt>(x:T) -> Array<T,N> {let a: Array<T,N> = array(N,x)\nreturn a}";
   check(id,"expect keep(true) == true");
   check(id,"let n: Int8 = 12\nexpect keep(n) == 12");
   check(id,"expect keep<UInt16>(255) == 255");
   check(id,"expect keep((7 as Bits<4>)) == 7");
   check(id,"let a: Array<Int,2> = [4,5]\nexpect keep(a)[1] == 5");
   check(id,"expect keep(0..=2)[2] == 2");
   check(cap,"expect cap([true,false,true]) == 3");
   check(cap,"let a: Array<Int,3> = [1,2,3]\nexpect cap(a) == 3");
   check(cap,"expect cap<Int,3>([1,2,3]) == 3");
   check(len,"expect span(1..=5 step 2) == 3");
   check(len,"let r = 1..=5 step 2\nexpect span(r) == 3");
   check(time,"let r = 0gt..=4gt step 2gt\nexpect span(r) == 6gt");
   check(time,"expect span(0gt..=4gt step 2gt) == 6gt");
   check(generic,"expect head(2..=4) == 2");
   check(generic,"let r: Range<Duration> = 4gt..=0gt step -2gt\nexpect head(r) == 4gt");
   check(array,"expect make<Int8,2>(12)[1] == 12");
   check("fn calc<N: PositiveInt>(x:Bits<N>) -> Int { return N }","expect calc((1 as Bits<4>)) == 4");
   check("fn echo<T>(a:T,b:T) -> T {let c:T=a\nreturn c}","let n: Int8 = 7\nexpect echo(2,n) == 2");
   check(id+"\nfn wrap<T>(v:T) -> T { return keep(v) }","let x: Int8 = 7\nexpect wrap(x) == 7");
   check(id+"\nfn wrap<T>(v:T) -> T { return keep<T>(v) }","let x: Int8 = 7\nexpect wrap(x) == 7");
   check(cap+"\nfn wrapCapacity<T,N:PositiveInt>(v:Array<T,N>) -> Int { return cap(v) }","expect wrapCapacity([true,false,true]) == 3");
   check(cap+"\nfn wrapCapacity<T,N:PositiveInt>(v:Array<T,N>) -> Int { return cap<T,N>(v) }","expect wrapCapacity([true,false,true]) == 3");
   check("fn pick<T,N:PositiveInt>(v:Array<T,N>, idx:Int=N-1) -> T {return v[idx]}","let nums: Array<Int8,3> = [5,8,13]\nexpect pick(nums) == 13");
   check("fn echo<T>(v:T) -> T {let t:T=v\nreturn t}","let m: Map<Int,Duration> = Map((1,2gt),(2,4gt))\nexpect echo(m)[2] == 4gt");
   check("fn use<T>(v:Range<T>) -> T {let t:Range<T>=v\nreturn t[1]}","expect use(2gt..=4gt) == 3gt");
   String record="record Pair {\nleft: Int\nright: Int\n}";
   String enumeration="enum Mode {Open,Closed}";
   check(record,"let m = Map((1,Pair(3,4)))\nexpect m[1].right == 4");
   check(record,"let s = Set(Pair(3,4))\nexpect contains(s,Pair(3,4))");
   check(record,"let xs = [Pair(3,4)]\nexpect xs[0].right == 4");
   check(enumeration,"let m = Map((Mode.Open,4))\nexpect m[Mode.Open] == 4");
   check(enumeration,"let s = Set(Mode.Open,Mode.Closed)\nexpect contains(s,Mode.Open)");
   check("", "let m = Map(((1,2),7))\nexpect m[(1,2)] == 7");
   check("", "let s = Set((1,2))\nexpect len(s) == 1");
   check("", "let t: Range<Int> = 1..=4\nexpect len(t) == 4");
 }
}





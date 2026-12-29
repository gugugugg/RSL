import dev.rsl.compiler.*;
import dev.rsl.core.*;
import dev.rsl.profile.*;
import dev.rsl.logic.*;
import java.nio.file.*;
import java.util.*;
public class ContractReview {
  record Check(String name,String want,String contains){}
  public static void main(String[] args) throws Exception {
    var dir=Path.of(args[0]);
    var profile=TargetProfile.read(Path.of("examples/twin/profiles/lab-fabric.json"));
    var cases=Json.read(dir.resolve("spec.json"),Check[].class);
    var rows=new ArrayList<Object>();
    int failures=0;
    for(var test:cases) {
      var name=test.name();
      var file=name+".rsl";
      var src=Files.readString(dir.resolve(file));
      String actual;
      Object evidence=null;
      boolean ok;
      try {
        var compile=new RslCompiler(Map.of(file,src),profile);
        var out=compile.compile("Top");
        var bp=out.blueprint();
        var pins=String.join("|",bp.ports().stream().map(p->p.name()+"@"+p.pos().key()).toList());
        String choice="";
        if(bp.metadata().has("implementations")){
          var decision=bp.metadata().getAsJsonArray("implementations").get(0).getAsJsonObject();
          choice=decision.get("using").getAsString();
          evidence=decision;
        }
        if(name.equals("manual"))evidence=out.ir().get("logic").getAsJsonArray("networks");
        if(name.equals("bus")||name.equals("bidirectional"))evidence=bp.metadata().get("layout");
        actual="cells="+bp.cells().size()+" pins="+pins+" using="+choice;
        ok=test.want.equals("PASS") && (test.contains==null||actual.contains(test.contains));
      } catch(IllegalArgumentException e){
        actual=e.getMessage();
        ok=!test.want.equals("PASS")&&actual.contains(test.want);
      }
      rows.add(Json.obj("source",file,"expected",test.want,"mustContain",test.contains,"actual",actual,"match",ok,"evidence",evidence));
      if(!ok){System.err.println(test.name+" : "+actual);failures++;}
    }
    for(var test:List.of(new int[]{104,2,0,0,0},new int[]{106,2,0,0,0},new int[]{106,2,0,0,1},new int[]{106,2,2,0,0})){
        var window=new ClockContracts.Window(104,107);
        String expectation=(test[0]==104||test[4]!=0)?"SETUP":test[2]==2?"HOLD":"PASS";
        String result="PASS";
        try {ClockContracts.transfer("clk","clk",window,test[0],test[1],test[2],test[3],test[4]);}
        catch(IllegalArgumentException e){result=e.getMessage();}
        rows.add(Json.obj("source","ClockContracts.transfer","edgeSetupHoldDelayMinMax",test,"expected",expectation,"actual",result,"match",result.contains(expectation)));
        if(!result.contains(expectation))failures++;
    }
    Json.write(dir.resolve("results.json"),Json.obj("profile",profile.id(),"total",rows.size(),"mismatches",failures,"checks",rows));
    System.out.println(rows.size()+" contracts / "+failures+" mismatches");
    if(failures!=0)System.exit(1);
  }
}

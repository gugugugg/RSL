import com.google.gson.JsonObject;
import dev.rsl.compiler.RslCompiler;
import dev.rsl.core.*;
import dev.rsl.profile.TargetProfile;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Collectors;

/** Recompile each measured circuit, then independently derive the expected result from the observed input dust. */
public final class ReviewLogic {
    record Row(long gameTime, int gt, Map<String,Integer> raw) {
        int bit(String name) { return raw.get(name)>0?1:0; }
        int bits(String name,int n) {
            int out=0;
            for(int i=0;i<n;i++)out+=bit(name+"["+i+"]")<<i;
            return out;
        }
    }

    private static void require(boolean condition,String reason) {
        if(!condition)throw new IllegalStateException(reason);
    }

    private static NavigableMap<Integer,Row> waveform(Path dir) throws Exception {
        var lines=Files.readAllLines(dir.resolve("waveform.tsv"));
        var names=lines.getFirst().split("\t");
        var result=new TreeMap<Integer,Row>();
        for(var line:lines.subList(1,lines.size())) {
            var fields=line.split("\t");
            var raw=new LinkedHashMap<String,Integer>();
            for(int i=2;i<fields.length;i++)raw.put(names[i],Integer.parseInt(fields[i]));
            var row=new Row(Long.parseLong(fields[0]),Integer.parseInt(fields[1]),raw);
            if(!result.isEmpty()) {
                var prev=result.lastEntry().getValue();
                require(row.gameTime==prev.gameTime+1 && row.gt==prev.gt+1,"Missing tick "+row.gt);
            }
            result.put(row.gt,row);
        }
        return result;
    }

    private static JsonObject review(Path dir,TargetProfile profile) throws Exception {
        var bp=BlueprintIO.read(dir.resolve("candidate.rsbp"));
        var actual=Json.read(dir.resolve("circuit.json"),JsonObject.class);
        var summary=Json.read(dir.resolve("summary.json"),JsonObject.class);
        var test=Json.read(dir.resolve("test.json"),JsonObject.class);
        var logic=Json.read(dir.resolve("logic.json"),JsonObject.class);
        var compiler=new RslCompiler(Map.of("source.rsl",Files.readString(dir.resolve("source.rsl"))),profile);
        var fresh=compiler.compile(bp.name()).blueprint();
        require(fresh.cells().equals(bp.cells())&&fresh.ports().equals(bp.ports()),bp.name()+" changed physical candidate");
        require(fresh.designId().equals(bp.designId())&&bp.profileId().equals(profile.id()),"Changed design or target");
        require(summary.get("result").getAsString().equals("PASS")&&!summary.get("published").getAsBoolean()&&
                !summary.get("redstoneExperiments").getAsBoolean(),"Unexpected world or result");
        var cells=bp.cells().stream().filter(Blueprint.Cell::material).map(c->
                Json.obj("block",c.block(),"pos",c.pos(),"state",c.state())).toList();
        var ports=new LinkedHashMap<String,Object>();
        var inputs=new LinkedHashSet<String>();
        for(var p:bp.ports()) {
            ports.put(p.name(),Json.obj("pos",p.pos(),"outside",p.outside(),"direction",p.direction()));
            if(p.direction().equals("input"))inputs.add(p.name());
        }
        require(actual.equals(Json.obj("candidateId",bp.candidateId(),"designId",bp.designId(),"name",bp.name(),
                "cells",cells,"ports",ports)),"Mismatch between archive and vanilla placement");
        require(summary.getAsJsonObject("circuit").get("candidateId").getAsString().equals(bp.candidateId()),"Wrong test result");
        var wave=waveform(dir);
        require(wave.lastKey()==test.get("end").getAsInt(),"Recording ended early");
        var toggles=new TreeMap<Integer,String>();
        int checks=0;
        for(var item:test.getAsJsonArray("actions")) {
            var action=item.getAsJsonObject();
            int tick=action.get("gt").getAsInt();
            if(action.has("click"))toggles.put(tick,action.get("click").getAsString());
            if(action.has("expect")) {
                for(var pin:action.getAsJsonObject("expect").entrySet())
                    require(wave.get(tick).bit(pin.getKey())==pin.getValue().getAsInt(),"Test mismatch "+pin.getKey()+" at "+tick);
                checks++;
            }
        }
        var observed=Json.read(dir.resolve("interactions.json"),JsonObject[].class);
        require(observed.length==toggles.size() && checks==summary.get("checks").getAsInt(),"Action count");
        for(var click:observed) {
            int tick=(int)(click.get("gameTime").getAsLong()-wave.get(0).gameTime);
            String port=click.get("port").getAsString();
            require(port.equals(toggles.get(tick))&&click.get("before").getAsBoolean()!=click.get("after").getAsBoolean(),
                    "Unexpected click "+tick);
        }
        int lastChange=wave.firstKey(),lastEdge=Integer.MIN_VALUE,state=0,verified=0;
        var expected=new HashSet<String>();
        var patterns=new HashSet<String>();
        var edges=new ArrayList<Object>();
        var timing=logic.getAsJsonObject("timingGt");
        int period=timing==null?0:timing.get("minPeriod").getAsInt();
        for(var r:wave.values()) {
            int t=r.gt;
            if(toggles.containsKey(t)) {
                var key=toggles.get(t);
                if(!expected.add(key))expected.remove(key);
                lastChange=t;
            }
            for(String name:inputs)require(r.raw.get(name)==(expected.contains(name)?15:0),"Actual input "+name+" at "+t);
            if(t<0)continue;
            if(bp.name().equals("Pair")) {
                require(r.bit("p.direct")==0 && r.bit("q.direct")==0,"Directly powered piston "+t);
                if(t-lastChange<5)continue;
                for(var pair:Map.of("a","p","b","q").entrySet()) {
                    int input=r.bit(pair.getKey());
                    String piston=pair.getValue();
                    require(r.raw.get(piston)>=0 && r.bit(piston)==input && r.bit(piston+".above")==input &&
                            r.bit(piston+".head")==input,"Quasi-connectivity mismatch "+piston+" at "+t);
                }
                patterns.add(""+r.bit("a")+r.bit("b"));
            } else if(timing==null) {
                if(t-lastChange<logic.get("estimatedSettleGt").getAsInt())continue;
                patterns.add(inputs.stream().map(name->String.valueOf(r.bit(name))).collect(Collectors.joining()));
                if(bp.name().equals("Gates")) {
                    int a=r.bits("a",1),b=r.bits("b",1);
                    require(r.bits("result",2)==a+b && r.bit("chosen")==(r.bit("sel")==1?a:b) &&
                            r.bit("less")== (a<b?1:0),"Gate mismatch "+t);
                } else {
                    int sum=r.bits("a",2)+r.bits("b",2);
                    require(r.bits("sum",2)==(sum&3) && r.bits("carry",1)==(sum>>2) &&
                            r.bits("sat",2)==Math.min(sum,3) && r.bits("wrap",2)==(sum&3) &&
                            r.bits("wide",3)==sum,"Adder mismatch "+t);
                }
            } else {
                boolean pair=bp.name().equals("StatePair");
                if(r.bit("clk")==1 && wave.get(t-1).bit("clk")==0) {
                    if(lastEdge!=Integer.MIN_VALUE)require(t-lastEdge>=period,"Too short a period");
                    int lo=t-timing.get("setup").getAsInt(),hi=t+timing.get("hold").getAsInt();
                    require(wave.containsKey(lo)&&wave.containsKey(hi),"Missing input history");
                    for(int i=lo;i<=hi;i++)for(var name:inputs)if(!name.equals("clk"))
                        require(wave.get(i).bit(name)==r.bit(name),"Setup or hold violation "+i);
                    for(int i=1;i<=timing.get("minLow").getAsInt();i++)require(wave.get(t-i).bit("clk")==0,"Low pulse");
                    for(int i=0;i<timing.get("minHigh").getAsInt();i++)require(wave.get(t+i).bit("clk")==1,"High pulse");
                    int old=state;
                    state=r.bit("reset")==1?0:pair?(old+1)%4:r.bit("data");
                    edges.add(Json.obj("edge",t,"old",old,"new",state,"inputsStableFrom",lo,"inputsStableTo",hi));
                    lastEdge=t;
                }
                if(lastEdge!=Integer.MIN_VALUE && t-lastEdge<timing.get("validAfter").getAsInt())continue;
                int result=pair?r.bit("low")+2*r.bit("high"):r.bit("out");
                require(result==state,"State mismatch "+t);
            }
            verified++;
        }
        if(timing!=null)require(lastEdge!=Integer.MIN_VALUE && wave.lastKey()>=lastEdge+period,"Missing final hold");
        else require(patterns.size()==1<<inputs.size(),"Missing input combinations");
        return Json.obj("name",bp.name(),"candidateId",bp.candidateId(),"designId",bp.designId(),
                "cells",cells.size(),"ports",ports.size(),"samples",wave.size(),"clicks",toggles.size(),
                "testChecks",checks,"independentlyCheckedOutputTicks",verified,"patterns",new TreeSet<>(patterns),
                "clockEdges",edges,"result","PASS");
    }

    public static void main(String[] args) throws Exception {
        var root=Path.of("evidence/03");
        var profile=TargetProfile.read(Path.of("examples/twin/profiles/lab-fabric.json"));
        var records=new ArrayList<Object>();
        for(String folder:List.of("gates","addcarry","register","state","quasi")) {
            var record=review(root.resolve(folder),profile);
            records.add(record);
            System.out.println(record.get("name")+" "+record.get("result")+" "+record.get("independentlyCheckedOutputTicks"));
        }
        Json.write(root.resolve("logic-review.json"),Json.obj("profile",profile.id(),"runs",records));
    }
}

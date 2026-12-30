package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Json;
import dev.rsl.logic.LogicOrigins;
import dev.rsl.logic.LogicOrigins.*;
import java.math.BigInteger;
import java.util.*;

import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.str;

/** A disposable reverse index over one frozen template. Registers terminate combinational walks. */
final class LogicBindings {
    record Name(Symbol symbol,String ref) {}
    record Lane(Name name,Word word,Integer bit,int id,String pin) {
        boolean state() { return name.symbol.kind().equals("state"); }
        boolean folded() { return id<0 || id<2 && name.symbol.kind().equals("let"); }
        String replacement() {
            if(id>=0)return Integer.toString(id);
            String literal=word.folded();
            if(literal==null || bit==null || literal.equals("true") || literal.equals("false"))return literal;
            return new BigInteger(literal).testBit(bit)?"1":"0";
        }
    }
    record Use(Lane lane,int node,String role,int busY) {
        boolean direct() { return node==lane.id; }
        int priority() {
            if(!direct())return 2;
            return lane.name.symbol.kind().equals("output")?1:0;
        }
    }
    record Hit(Use use,String path,String stage) {}

    final String instance,part,candidate;
    final List<Name> names=new ArrayList<>();
    private final List<Lane> lanes=new ArrayList<>();
    private final Map<Integer,Register> registers=new HashMap<>();
    private final Map<Integer,Integer> planes=new HashMap<>();
    private final Map<String,List<Use>> paths=new HashMap<>();
    private final LogicOrigins data;
    private final String prefix;
    private final JsonObject declaration;
    private int clock=-1;

    LogicBindings(JsonObject template,String instance,String part,String candidate,String binding,JsonObject declaration) {
        this.instance=instance;
        this.part=part;
        this.candidate=candidate;
        this.declaration=declaration;
        data=Json.GSON.fromJson(template.get("origins"),LogicOrigins.class);
        if(data.version()!=1)throw new IllegalArgumentException("ORIGIN_VERSION "+data.version());
        String display=str(template,"instance",instance);
        prefix=display.isEmpty()?"":display+".";
        for(var reg:data.registers())registers.put(reg.read(),reg);
        if(template.has("planes") && !template.has("fabric") && template.has("nodes"))for(var element:template.getAsJsonArray("nodes")) {
            var node=element.getAsJsonObject();
            if(node.has("busY") && node.has("id") && registers.containsKey(node.get("id").getAsInt()))
                planes.put(node.get("id").getAsInt(),node.get("busY").getAsInt());
        }
        for(var symbol:data.symbols()) {
            var name=new Name(symbol,RunIndex.id("symbol",binding+"\n"+part+"\n"+instance+"\n"+names.size()));
            names.add(name);
            for(var word:symbol.words()) {
                if(word.nodes().isEmpty()) {
                    if(word.width()==0)lanes.add(new Lane(name,word,null,-1,null));
                    for(int i=0;i<word.width();i++)lanes.add(new Lane(name,word,i,-1,null));
                }
                for(int i=0;i<word.nodes().size();i++) {
                    int id=word.nodes().get(i);
                    if(symbol.kind().equals("input") && symbol.name().equals(data.clock()))clock=id;
                    lanes.add(new Lane(name,word,i,id,word.pins()==null?null:word.pins().get(i)));
                }
            }
        }
    }

    List<Lane> select(Name name,Integer word,Integer bit) {
        var matching=lanes.stream().filter(lane->lane.name==name &&
                (word==null || word.equals(lane.word.word())) && (bit==null || bit.equals(lane.bit))).toList();
        if(matching.isEmpty())throw new IllegalArgumentException("LOGIC_INDEX 请核对声明的 word 与 bit 范围");
        return matching;
    }

    JsonObject describe(Name name) {
        var s=name.symbol;
        var row=obj("candidateId",candidate,"partId",part,"instance",instance,
                "symbol",s.name(),"symbolRef",name.ref,"kind",s.kind(),"type",s.type(),"source",s.source());
        if(!s.indices().isEmpty())row.add("indices",Json.GSON.toJsonTree(s.indices()));
        if(declaration!=null) {
            if(declaration.has("definition"))row.add("definition",declaration.get("definition"));
            if(declaration.has("definitionSpan"))row.add("definitionSource",declaration.get("definitionSpan"));
            if(declaration.has("indices") && !declaration.getAsJsonArray("indices").isEmpty())
                row.add("instanceIndices",declaration.get("indices"));
        }
        return row;
    }

    JsonObject describe(Lane lane) {
        var row=describe(lane.name);
        if(lane.word.word()!=null)row.addProperty("word",lane.word.word());
        if(lane.bit!=null)row.addProperty("bit",lane.bit);
        if(lane.id>=0)row.addProperty("node",lane.id);
        if(lane.state()) {
            var register=registers.get(lane.id);
            row.addProperty("nextNode",register.next());
            row.addProperty("inhibitNode",register.inhibit());
            row.add("updateSource",Json.GSON.toJsonTree(register.update()));
            if(register.read()==register.next())row.addProperty("holds",true);
        }
        return row;
    }

    private void walk(int root,BitSet visited) {
        var todo=new ArrayDeque<Integer>();
        todo.push(root);
        while(!todo.isEmpty()) {
            int id=todo.pop();
            if(visited.get(id))continue;
            visited.set(id);
            var gate=data.gates().get(id);
            if(gate.kind().equals("nand")) {
                todo.push(gate.a());
                todo.push(gate.b());
            }
        }
    }

    /** The counter and half-adder use the same stage labels as the generic templates' ports. */
    void index(List<Lane> selected) {
        for(var lane:selected==null?lanes:selected) {
            if(lane.folded())continue;
            var write=new BitSet();
            var all=new BitSet();
            if(lane.state()) {
                var reg=registers.get(lane.id);
                walk(reg.next(),write);
                all.or(write);
                walk(reg.inhibit(),all);
                if(clock>=0)all.set(clock);
            }
            walk(lane.id,all);
            int plane=planes.getOrDefault(lane.id,0);
            for(int id=all.nextSetBit(0);id>=0;id=all.nextSetBit(id+1)) {
                var gate=data.gates().get(id);
                String role;
                if(lane.state() && id!=lane.id)role=write.get(id)?"write":"enable";
                else role=switch(gate.kind()) {
                    case "register","input" -> "read";
                    default -> "combinational";
                };
                paths.computeIfAbsent(prefix+gate.name(),key->new ArrayList<>()).add(new Use(lane,id,role,plane));
            }
            if(lane.pin!=null && lane.name.symbol.kind().equals("output"))
                paths.computeIfAbsent(prefix+lane.pin,key->new ArrayList<>()).add(new Use(lane,lane.id,"wire",plane));
        }
    }

    /** Summarize named cones by declaration and word, without crossing a state edge twice. */
    void dependencies(List<Lane> selected,JsonObject out) {
        var roots=new BitSet();
        var predecessors=new BitSet();
        for(var lane:selected)if(!lane.folded() && lane.id>=2) {
            roots.set(lane.id);
            if(lane.state()) {
                walk(registers.get(lane.id).next(),predecessors);
                if(clock>=0)predecessors.set(clock);
            } else walk(lane.id,predecessors);
        }
        var upstream=new Summary();
        var downstream=new Summary();
        var aliases=new Summary();
        var chosen=Collections.newSetFromMap(new IdentityHashMap<Lane,Boolean>());
        chosen.addAll(selected);
        for(var other:lanes) {
            if(other.id<2 || chosen.contains(other))continue;
            if(roots.get(other.id))aliases.add(other);
            else if(predecessors.get(other.id))upstream.add(other);
            var cone=new BitSet();
            if(other.state()) {
                walk(registers.get(other.id).next(),cone);
                if(clock>=0)cone.set(clock);
            } else if(!roots.get(other.id))walk(other.id,cone);
            if(roots.intersects(cone) && downstream.add(other) && other.state()) {
                var register=registers.get(other.id);
                var example=obj("bit",other.bit,"readNode",other.id);
                if(clock>=0 && roots.get(clock))example.addProperty("clock",data.clock());
                else {
                    example.add("toNext",Json.GSON.toJsonTree(path(roots,register.next())));
                    example.add("toInhibit",Json.GSON.toJsonTree(path(roots,register.inhibit())));
                }
                downstream.example(other,example);
            }
        }
        out.add("dependsOn",upstream.json());
        out.add("usedBy",downstream.json());
        out.add("sharedWith",aliases.json());
    }

    /** One witness per destination word. Stop at a register read instead of chaining multiple cycles. */
    private List<Integer> path(BitSet roots,int target) {
        var queue=new ArrayDeque<Integer>();
        var toward=new HashMap<Integer,Integer>();
        queue.add(target);
        toward.put(target,-1);
        while(!queue.isEmpty()) {
            int id=queue.removeFirst();
            if(roots.get(id)) {
                var edges=new ArrayList<Integer>();
                for(int n=id;n!=-1;n=toward.get(n))edges.add(n);
                return edges;
            }
            var gate=data.gates().get(id);
            if(!gate.kind().equals("nand"))continue;
            if(toward.putIfAbsent(gate.a(),id)==null)queue.addLast(gate.a());
            if(toward.putIfAbsent(gate.b(),id)==null)queue.addLast(gate.b());
        }
        return List.of();
    }

    private static final class Summary {
        private record Key(Name name,Integer word) {}
        final Map<Key,List<Integer>> bits=new LinkedHashMap<>();
        final Map<Key,JsonObject> examples=new HashMap<>();
        boolean add(Lane lane) {
            var indices=bits.computeIfAbsent(new Key(lane.name,lane.word.word()),k->new ArrayList<>());
            indices.add(lane.bit);
            return indices.size()==1;
        }
        void example(Lane lane,JsonObject example) {
            examples.put(new Key(lane.name,lane.word.word()),example);
        }
        JsonArray json() {
            var rows=new JsonArray();
            bits.forEach((key,indices)->{
                var row=obj("symbol",key.name.symbol.name(),"symbolRef",key.name.ref,"kind",key.name.symbol.kind(),"bits",indices);
                if(key.word!=null)row.addProperty("word",key.word);
                if(examples.containsKey(key))row.add("examplePath",examples.get(key));
                rows.add(row);
            });
            return rows;
        }
    }

    List<Hit> resolve(Blueprint.Source source) {
        if(source==null || !source.reason().startsWith("logic.") || !source.path().startsWith(prefix))return List.of();
        String stage=source.reason().substring("logic.".length());
        var hits=new ArrayList<Hit>();
        int plane=1;
        for(String token:source.chain())if(token.startsWith("busY="))plane=Integer.parseInt(token.substring(5));
        String path=source.path();
        if(!path.contains("|"))match(hits,source,path,stage,plane);
        else for(String name:path.substring(prefix.length()).split("\\|"))match(hits,source,prefix+name,stage,plane);
        hits.sort(Comparator.comparingInt(hit->hit.use.priority()));
        return hits;
    }

    private void match(List<Hit> hits,Blueprint.Source source,String path,String stage,int plane) {
        var uses=paths.get(path);
        if(uses==null)return;
        for(var use:uses) {
            if(use.busY!=0 && use.busY!=plane && !stage.endsWith(".feed"))continue;
            var gate=data.gates().get(use.node);
            if((stage.equals("fanout") || stage.equals("nand")) && gate.sourceStart()!=source.start())continue;
            if(stage.equals("clock.rising") || stage.equals("register.inhibit") || stage.startsWith("toggle.")
                    || stage.equals("clock.compensate") && gate.kind().equals("register")) {
                if(!use.lane.state() || use.node!=use.lane.id && use.node!=registers.get(use.lane.id).inhibit())continue;
            }
            hits.add(new Hit(use,path,stage));
        }
    }
}

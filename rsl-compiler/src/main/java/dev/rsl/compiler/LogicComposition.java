package dev.rsl.compiler;

import com.google.gson.*;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Pos;
import dev.rsl.lang.Ast;

import java.util.*;

import static dev.rsl.compiler.Sources.error;
import static dev.rsl.core.Json.obj;

/** Resolve named connections before template selection. Cut every path at
 * register reads, build one topologically ordered combinational network, then
 * bind the D inputs. This makes one edge atomic across component boundaries. */
final class LogicComposition {
    private record Bit(String instance,int index) {}
    private final Map<String,JsonObject> components=new TreeMap<>();
    private final Map<String,Bit> outputs=new HashMap<>();
    private final Map<String,String> links=new HashMap<>(),external=new HashMap<>();
    private final Map<String,Integer> inputIds=new LinkedHashMap<>();
    private final Map<Bit,Integer> lowered=new HashMap<>();
    private final Set<Bit> visiting=new HashSet<>();
    private final JsonArray gates=new JsonArray(),registers=new JsonArray(),receivers=new JsonArray();
    private final Ast.Node where;
    private String clock;

    private LogicComposition(Ast.Node where) { this.where=where; }

    static JsonObject compose(Expansion.Frame root,JsonArray models,Ast.Node location) {
        if(models==null || models.isEmpty())throw error(location,"LOGIC_UNSUPPORTED","找不到可求值的逻辑模型");
        if(root.pieces.isEmpty() && root.program!=null)return models.get(0).getAsJsonObject();
        var net=new LogicComposition(location);
        for(var row:models) {
            var model=row.getAsJsonObject();
            String path=model.get("instance").getAsString();
            net.components.putIfAbsent(path,model);
        }
        net.wire(root);
        return net.combine(root);
    }

    private static String local(String path,String pin) {
        return path.isEmpty()?pin:path+"."+pin;
    }
    private String pin(Expansion.Frame f,String name) {
        var exposure=f.expose.get(name);
        if(exposure!=null)return pin(f,exposure.source());
        String instance=f.containingPiece(name);
        if(instance!=null && instance.length()<name.length())
            return pin(f.pieces.get(instance).frame(),name.substring(instance.length()+1));
        return local(f.path,name);
    }

    private void wire(Expansion.Frame f) {
        for(var child:f.pieces.values())wire(child.frame());
        for(var edge:f.edges) {
            var from=pin(f,edge.get("from").getAsString());
            var to=pin(f,edge.get("to").getAsString());
            if(links.putIfAbsent(to,from)!=null)throw error(f.decl,"MULTI_DRIVER",to);
        }
        if(f.pieces.isEmpty() && !components.containsKey(f.path) && !f.ports.isEmpty() && !clockRelay(f))
            throw error(f.decl,"LOGIC_UNSUPPORTED","没有行为模型，无法确认传递关系 "+f.path);
    }

    /** A manually declared clock buffer is transparent only when the complete
     * signal path is a single isolated straight run. No inference from names,
     * tested values, delays or the mere presence of two Clock declarations. */
    private boolean clockRelay(Expansion.Frame frame) {
        if(frame.ports.size()!=2 || !frame.entities.isEmpty() || !frame.blockEntities.isEmpty())return false;
        Blueprint.Port in=null,out=null;
        for(var port:frame.ports.values()) {
            if(!port.type().equals("Clock") || port.pos()==null)return false;
            if(port.direction().equals("input"))in=port;
            else if(port.direction().equals("output"))out=port;
        }
        if(in==null || out==null || !in.part().equals(out.part()))return false;
        Pos step=Pos.dir(out.face()),back=Pos.dir(in.face());
        if(step.y()!=0 || !step.add(back).equals(Pos.ZERO))return false;
        int dust=0;
        for(int i=0;2*i<frame.cells.size();i++) {
            Pos at=in.pos().add(i*step.x(),0,i*step.z());
            var element=frame.cells.get(new Expansion.Address(in.part(),at));
            var base=frame.cells.get(new Expansion.Address(in.part(),at.add(0,-1,0)));
            if(element==null || base==null || !base.block().equals("minecraft:stone"))return false;
            if(element.block().equals("minecraft:redstone_wire")) {
                if(++dust>15)return false;
            } else if(i>0 && element.block().equals("minecraft:repeater") &&
                    element.state().containsKey("facing") && Pos.dir(element.state().get("facing")).equals(back)) {
                dust=0;
            } else return false;
            if(at.equals(out.pos())) {
                if(dust==0 || 2*(i+1)!=frame.cells.size())return false;
                links.put(local(frame.path,out.name()),local(frame.path,in.name()));
                return true;
            }
        }
        return false;
    }

    private String source(String pin) {
        String at=pin;
        var visited=new HashSet<String>();
        while(links.containsKey(at)) {
            if(!visited.add(at))throw error(where,"LOGIC_UNSUPPORTED","未建模的反馈 "+pin);
            at=links.get(at);
        }
        return at;
    }
    private int append(String kind,String name) {
        int id=gates.size();
        gates.add(obj("kind",kind,"name",name));
        return id;
    }
    private int value(String contact) {
        String pin=source(contact);
        if(external.containsKey(pin))return inputIds.get(external.get(pin));
        var output=outputs.get(pin);
        if(output==null)throw error(where,"LOGIC_UNSUPPORTED","未连接或没有模型的引脚 "+contact);
        return lower(output);
    }
    private int lower(Bit bit) {
        var result=lowered.get(bit);
        if(result!=null)return result;
        if(!visiting.add(bit))throw error(where,"LOGIC_CYCLE","组合环 "+bit.instance);
        var gate=components.get(bit.instance).getAsJsonArray("gates").get(bit.index).getAsJsonObject();
        var name=gate.get("name").getAsString();
        int index=switch(gate.get("kind").getAsString()) {
            case "input" -> value(name);
            case "constant" -> append("constant",name);
            case "nand" -> {
                int a=lower(new Bit(bit.instance,gate.get("a").getAsInt()));
                int b=lower(new Bit(bit.instance,gate.get("b").getAsInt()));
                int id=append("nand",local(bit.instance,name));
                var row=gates.get(id).getAsJsonObject();
                row.addProperty("a",a);
                row.addProperty("b",b);
                yield id;
            }
            default -> throw error(where,"LOGIC_UNSUPPORTED","状态来源缺失 "+name);
        };
        visiting.remove(bit);
        lowered.put(bit,index);
        return index;
    }

    private JsonObject combine(Expansion.Frame root) {
        for(var p:root.ports.values())if(p.direction().equals("input")) {
            String name=p.name(),destination=pin(root,name);
            if(links.containsKey(destination) || external.putIfAbsent(destination,name)!=null)
                throw error(where,"MULTI_DRIVER",destination);
            inputIds.put(name,append("input",name));
        }
        for(var component:components.entrySet()) {
            var path=component.getKey();
            var model=component.getValue();
            if(model.has("clock")) {
                String contact=model.get("clock").getAsString();
                String active=external.get(source(contact));
                if(active==null || !root.ports.get(active).type().equals("Clock") || clock!=null && !clock.equals(active))
                    throw error(where,"LOGIC_UNSUPPORTED","不能证明同一个公开时钟沿 "+contact);
                clock=active;
                receivers.add(obj("clock",contact,"windowGt",model.get("windowGt")));
            }
            for(var pair:model.getAsJsonObject("outputBits").entrySet())
                outputs.put(pair.getKey(),new Bit(path,pair.getValue().getAsInt()));
            for(var entry:model.getAsJsonArray("registers")) {
                int read=entry.getAsJsonObject().get("read").getAsInt();
                String name=model.getAsJsonArray("gates").get(read).getAsJsonObject().get("name").getAsString();
                lowered.put(new Bit(path,read),append("register",local(path,name)));
            }
        }
        for(var component:components.entrySet()) {
            var path=component.getKey();
            for(var entry:component.getValue().getAsJsonArray("registers")) {
                var r=entry.getAsJsonObject();
                registers.add(obj("read",lower(new Bit(path,r.get("read").getAsInt())),
                        "next",lower(new Bit(path,r.get("next").getAsInt())),"initial",r.get("initial")));
            }
        }
        var bits=new LinkedHashMap<String,Integer>();
        for(var p:root.ports.values())if(p.direction().equals("output"))bits.put(p.name(),value(pin(root,p.name())));
        var inputs=new ArrayList<>(inputIds.keySet());
        if(clock!=null)inputs.remove(clock);
        var result=obj("instance",root.path,"gates",gates,"registers",registers,"inputs",inputs,
                "outputs",bits.keySet(),"outputBits",bits,"instances",components.keySet());
        if(clock!=null) {
            result.addProperty("clock",clock);
            result.add("receivers",receivers);
        }
        return result;
    }
}

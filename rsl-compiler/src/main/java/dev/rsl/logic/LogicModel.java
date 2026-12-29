package dev.rsl.logic;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.rsl.core.Json;
import java.util.*;

/** Frozen bit equations from the specification, before choosing a template or implementation. */
public final class LogicModel {
    private LogicModel() {}

    private static String qualify(String instance,String name) {
        return instance.isEmpty()?name:instance+"."+name;
    }

    public static JsonObject describe(Synthesizer.Prepared program,String instance) {
        var inputs=new ArrayList<String>();
        var outputs=new LinkedHashMap<String,Integer>();
        var registers=new JsonArray();
        var gates=new JsonArray();
        var state=program.state();
        for(var n:program.nodes()) {
            boolean input=n.kind().equals("input");
            String name=input?qualify(instance,n.name()):n.name();
            if(input && (state==null || !n.name().equals(state.clock())))inputs.add(name);
            var gate=Json.obj("kind",n.kind(),"name",name);
            if(n.kind().equals("nand")) {
                gate.addProperty("a",n.a());
                gate.addProperty("b",n.b());
            }
            gates.add(gate);
        }
        for(var output:program.outputs())outputs.put(qualify(instance,output.name()),output.id());
        if(state!=null)for(var r:state.registers())
            registers.add(Json.obj("read",r.read(),"next",r.next(),"initial",r.initial()));
        var result=Json.obj("instance",instance,"gates",gates,"registers",registers,
                "inputs",inputs,"outputs",outputs.keySet(),"outputBits",outputs);
        if(state!=null) {
            result.addProperty("clock",qualify(instance,state.clock()));
            result.add("windowGt",Json.GSON.toJsonTree(state.timing()));
        }
        return result;
    }

    /** Walk only combinational predecessors. A separate register in the circuit cuts no other path. */
    public static Set<String> dependencies(Synthesizer.Prepared program,int bit) {
        var stack=new ArrayDeque<Integer>();
        var visited=new BitSet();
        var inputs=new LinkedHashSet<String>();
        stack.add(bit);
        while(!stack.isEmpty()) {
            int id=stack.pop();
            if(visited.get(id))continue;
            visited.set(id);
            var n=program.nodes().get(id);
            switch(n.kind()) {
                case "input" -> inputs.add(n.name());
                case "nand" -> { stack.push(n.a()); stack.push(n.b()); }
            }
        }
        return inputs;
    }
}

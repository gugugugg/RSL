package dev.rsl.core;

import com.google.gson.JsonObject;
import java.util.*;

/** Bit-level oracle for checking sampled hardware. No blocks or test inputs are written here. */
public final class LogicReference {
    private record Gate(String kind,String name,int a,int b) {}
    private record Register(int bit,int next,boolean initial) {}

    private final List<Gate> gates=new ArrayList<>();
    private final Map<String,Integer> outputs=new LinkedHashMap<>();
    private final List<Register> registers=new ArrayList<>();
    private final boolean[] state;
    private final String clock;

    public LogicReference(JsonObject model) {
        clock=model.has("clock")?model.get("clock").getAsString():null;
        for(var item:model.getAsJsonArray("gates")) {
            var node=item.getAsJsonObject();
            String kind=node.get("kind").getAsString();
            gates.add(new Gate(kind,node.get("name").getAsString(),
                    node.has("a")?node.get("a").getAsInt():-1,node.has("b")?node.get("b").getAsInt():-1));
        }
        for(var item:model.getAsJsonArray("registers")) {
            var row=item.getAsJsonObject();
            registers.add(new Register(row.get("read").getAsInt(),row.get("next").getAsInt(),
                    row.get("initial").getAsBoolean()));
        }
        model.getAsJsonObject("outputBits").entrySet().forEach(e->outputs.put(e.getKey(),e.getValue().getAsInt()));
        state=new boolean[gates.size()];
        for(var r:registers)state[r.bit]=r.initial;
    }

    public boolean stateful() { return !registers.isEmpty(); }

    public Map<String,Boolean> outputs(Map<String,Boolean> actualInputs) {
        var values=evaluate(actualInputs);
        var result=new LinkedHashMap<String,Boolean>();
        outputs.forEach((name,id)->result.put(name,values[id]));
        return Collections.unmodifiableMap(result);
    }

    /** Evaluate the complete previous bank before updating any register. */
    public void rise(Map<String,Boolean> actualInputs) {
        var values=evaluate(actualInputs);
        for(var register:registers)state[register.bit]=values[register.next];
    }

    private boolean[] evaluate(Map<String,Boolean> actualInputs) {
        var values=state.clone();
        for(int i=0;i<gates.size();i++) {
            var g=gates.get(i);
            values[i]=switch(g.kind) {
                case "constant" -> g.name.equals("1");
                case "register" -> state[i];
                case "nand" -> !(values[g.a] && values[g.b]);
                case "input" -> {
                    Boolean input=actualInputs.get(g.name);
                    if(input==null && !g.name.equals(clock))
                        throw new IllegalArgumentException("LOGIC_MISSING_INPUT "+g.name);
                    yield input==null || input;
                }
                default -> throw new IllegalArgumentException("LOGIC_NODE "+g.kind);
            };
        }
        return values;
    }
}

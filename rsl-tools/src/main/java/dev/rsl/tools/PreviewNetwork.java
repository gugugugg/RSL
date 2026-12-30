package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.Numbers;
import dev.rsl.route.WorkBudget;

import java.math.BigInteger;
import java.util.*;

/** LogicModel equations with an explicit unknown level. All reads of a bank precede its commit. */
final class PreviewNetwork {
    private record Gate(String kind,String name,int a,int b) {}
    private record Register(int read,int next,boolean initial) {}
    private record Signal(Boolean level,String missing) {
        static final Signal HIGH=new Signal(true,null), LOW=new Signal(false,null);
        static Signal known(boolean value) { return value?HIGH:LOW; }
        static Signal unknown(String reason) { return new Signal(null,reason); }
        static Signal nand(Signal x,Signal y) {
            if(x==LOW || y==LOW)return HIGH;
            if(x.missing!=null)return x;
            if(y.missing!=null)return y;
            return LOW;
        }
    }
    static final class Missing extends RuntimeException {
        Missing(String reason) { super(reason); }
    }

    final String clock;
    private final WorkBudget budget;
    private final List<Gate> gates=new ArrayList<>();
    private final List<Register> registers=new ArrayList<>();
    private final Map<String,Signal> inputs=new LinkedHashMap<>();
    private final Map<String,Integer> outputs=new LinkedHashMap<>();
    private final Map<String,Integer> widths=new LinkedHashMap<>();
    private final Set<String> singleBits=new HashSet<>(), sampled=new HashSet<>();
    private final Signal[] bank;
    private Signal[] stable;

    PreviewNetwork(JsonObject model,JsonObject types,WorkBudget budget) {
        this.budget=budget;
        clock=model.has("clock")?model.get("clock").getAsString():null;
        for(var entry:types.entrySet()) {
            String type=entry.getValue().getAsString();
            if(type.equals("Signal<Bit>") || type.equals("Bit"))singleBits.add(entry.getKey());
        }
        for(var item:model.getAsJsonArray("gates")) {
            var g=item.getAsJsonObject();
            String kind=g.get("kind").getAsString(),name=g.get("name").getAsString();
            gates.add(new Gate(kind,name,g.has("a")?g.get("a").getAsInt():-1,g.has("b")?g.get("b").getAsInt():-1));
            if(kind.equals("input"))inputs.put(name,null);
        }
        for(var item:model.getAsJsonArray("registers")) {
            var r=item.getAsJsonObject();
            registers.add(new Register(r.get("read").getAsInt(),r.get("next").getAsInt(),r.get("initial").getAsBoolean()));
        }
        model.getAsJsonObject("outputBits").entrySet().forEach(e->outputs.put(e.getKey(),e.getValue().getAsInt()));
        inputs.keySet().forEach(this::channel);
        outputs.keySet().forEach(this::channel);
        bank=new Signal[gates.size()];
        // A clock used as data, including through an intermediate NAND, needs another model.
        var used=new BitSet();
        for(var r:registers)used.set(r.next);
        collectInputs(used,sampled);
        outputs.values().forEach(used::set);
        var data=new HashSet<String>();
        collectInputs(used,data);
        for(String pin:data)if(pin.equals(clock) || new JsonPrimitive("Clock").equals(types.get(pin)))
            throw new IllegalArgumentException("LOGIC_UNSUPPORTED clock used as data: "+pin);
    }

    private void collectInputs(BitSet used,Set<String> names) {
        for(int i=used.length()-1;i>=0;i=used.previousSetBit(i-1)) {
            var g=gates.get(i);
            if(g.kind.equals("input"))names.add(g.name);
            if(g.kind.equals("nand")) { used.set(g.a); used.set(g.b); }
        }
    }
    private void channel(String name) {
        int start=name.lastIndexOf('[');
        if(start<0)return;
        int lane=Integer.parseInt(name.substring(start+1,name.length()-1));
        widths.merge(name.substring(0,start),lane+1,Math::max);
        singleBits.add(name);
    }
    void reset() {
        inputs.replaceAll((pin,old)->Signal.unknown("LOGIC_UNDRIVEN dut."+pin));
        for(var r:registers)bank[r.read]=Signal.known(r.initial);
        stable=null;
    }
    boolean sampled(String name) { return sampled.contains(name); }
    Boolean drive(String name,boolean high) {
        if(!inputs.containsKey(name))throw new IllegalArgumentException("LOGIC_INPUT "+name);
        var value=Signal.known(high);
        var before=inputs.put(name,value);
        if(before!=value)stable=null;
        return before.level;
    }
    void uncertainClock(String reason) {
        var lost=Signal.unknown(reason);
        for(var r:registers)bank[r.read]=lost;
        stable=null;
    }
    void rise(Set<String> simultaneous) {
        var before=simultaneous.isEmpty()?settled():evaluate(simultaneous);
        for(var r:registers)bank[r.read]=before[r.next];
        stable=null;
    }
    private Signal[] settled() {
        if(stable==null)stable=evaluate(Set.of());
        return stable;
    }
    private Signal[] evaluate(Set<String> simultaneous) {
        budget.spend(WorkBudget.Kind.VERIFY,gates.size(),"logic preview gates");
        var values=new Signal[gates.size()];
        for(int i=0;i<gates.size();i++) {
            var g=gates.get(i);
            values[i]=switch(g.kind) {
                case "constant" -> Signal.known(g.name.equals("1"));
                case "register" -> bank[i];
                case "input" -> simultaneous.contains(g.name)?
                        Signal.unknown("LOGIC_SIMULTANEOUS_DATA dut."+g.name):inputs.get(g.name);
                case "nand" -> Signal.nand(values[g.a],values[g.b]);
                default -> throw new IllegalArgumentException("LOGIC_NODE "+g.kind);
            };
        }
        return values;
    }

    private Signal signal(String pin) {
        if(inputs.containsKey(pin))return inputs.get(pin);
        var id=outputs.get(pin);
        if(id==null)throw new IllegalArgumentException("LOGIC_PORT "+pin);
        return settled()[id];
    }
    private boolean level(String pin) {
        var value=signal(pin);
        if(value.missing!=null)throw new Missing(value.missing);
        return value.level;
    }
    /** ValueProgram resolves a single selector to a pin and a slice to the requested lane order. */
    Object read(String port,JsonArray lanes) {
        if(lanes==null && !widths.containsKey(port)) {
            boolean value=level(port);
            if(!singleBits.contains(port))return value;
            return new Numbers.Bits(1,value?BigInteger.ONE:BigInteger.ZERO);
        }
        int width=lanes==null?widths.get(port):lanes.size();
        var value=BigInteger.ZERO;
        for(int i=0;i<width;i++) {
            int lane=lanes==null?i:lanes.get(i).getAsInt();
            if(level(port+"["+lane+"]"))value=value.setBit(i);
        }
        return new Numbers.Bits(width,value);
    }
    static JsonElement display(Object value) {
        if(value instanceof Numbers.Bits b)return new JsonPrimitive(b.value());
        if(value instanceof Number n)return new JsonPrimitive(n);
        if(value instanceof Boolean b)return new JsonPrimitive(b);
        return dev.rsl.core.Json.GSON.toJsonTree(value);
    }
    void snapshot(JsonObject edge) {
        var unknown=new JsonObject();
        snapshot(edge,inputs.keySet(),"input",unknown);
        snapshot(edge,outputs.keySet(),"output",unknown);
        if(!unknown.isEmpty())edge.add("unknown",unknown);
    }
    private void snapshot(JsonObject edge,Set<String> pins,String direction,JsonObject unknown) {
        var bits=new JsonObject();
        var words=new JsonObject();
        for(String pin:pins) {
            var s=signal(pin);
            bits.addProperty(pin,s.level);
            if(s.missing!=null)unknown.addProperty(pin,s.missing);
            int bracket=pin.lastIndexOf('[');
            String name=bracket<0?pin:pin.substring(0,bracket);
            if(words.has(name))continue;
            try { words.add(name,display(read(name,null))); }
            catch(Missing gap) { words.add(name,JsonNull.INSTANCE); }
        }
        edge.add(direction+"Bits",bits);
        edge.add(direction+"s",words);
    }
}

package dev.rsl.core;

import com.google.gson.JsonObject;
import java.math.BigInteger;
import java.util.function.ToIntFunction;
import java.util.*;
import static dev.rsl.core.Numbers.*;

/** Convert physical dust strengths at the boundary. Bit zero is always the least significant lane. */
public final class Signals {
    private Signals() {}

    public static String payload(Blueprint.Port p) {
        return switch(p.type()) {
            case "Signal<Bool>", "Clock", "Pulse" -> "Bool";
            case "Signal<Power>" -> "Power";
            case "Signal<Bit>" -> "Bit";
            default -> throw new IllegalArgumentException("PORT_ENCODING "+p.name()+" "+p.type());
        };
    }

    public static int strength(Blueprint.Port port,Object value) {
        return switch (payload(port)) {
            case "Power" -> integer(check(value,"Power"));
            case "Bit" -> ((Bits)check(value,"Bit")).value().signum()==0?0:15;
            default -> bool(check(value,"Bool"))?15:0;
        };
    }

    public static Object sample(Blueprint.Port port,int level) {
        if (level<0 || level>15) throw new IllegalArgumentException("POWER "+level);
        return switch (payload(port)) {
            case "Power" -> (long)level;
            case "Bit" -> new Bits(1,level==0?BigInteger.ZERO:BigInteger.ONE);
            default -> level!=0;
        };
    }

    public static List<Blueprint.Port> channels(Blueprint bp,String name) {
        for (var port:bp.ports()) if (port.name().equals(name)) return List.of(port);
        var lanes=bp.ports().stream().filter(p->p.lane()!=null && p.aggregate()!=null
                && p.name().equals(name+"["+p.lane()+"]")).sorted(Comparator.comparingInt(Blueprint.Port::lane)).toList();
        if (lanes.isEmpty()) throw new IllegalArgumentException("PORT "+name);
        String aggregate=lanes.getFirst().aggregate();
        if (!aggregate.equals("Bus<"+lanes.size()+">") && !aggregate.equals("Signal<Bits<"+lanes.size()+">>"))
            throw new IllegalArgumentException("PORT_MAPPING 端口位序不完整 "+name+" "+aggregate);
        for (int i=0;i<lanes.size();i++) if (lanes.get(i).lane()!=i || !aggregate.equals(lanes.get(i).aggregate()))
            throw new IllegalArgumentException("PORT_MAPPING 端口位序不一致 "+name);
        return lanes;
    }

    public static boolean aggregate(String name,List<Blueprint.Port> ports) {
        return !ports.getFirst().name().equals(name);
    }

    public static List<Blueprint.Port> select(List<Blueprint.Port> ports,Iterable<?> indices) {
        var selected=new ArrayList<Blueprint.Port>();
        for (var index:indices) selected.add(ports.get(integer(index)));
        if (selected.isEmpty()) throw new IllegalArgumentException("EMPTY_SLICE");
        return List.copyOf(selected);
    }

    /** Physical order is selected at the boundary. Logical bit i is the i-th requested lane. */
    public static Object read(Blueprint bp,JsonObject request,ToIntFunction<String> level) {
        String name=request.get("port").getAsString();
        var ports=channels(bp,name);
        if (request.has("lanes"))
            ports=select(ports,request.getAsJsonArray("lanes").asList().stream().map(v->v.getAsInt()).toList());
        else if (!aggregate(name,ports)) return sample(ports.getFirst(),level.applyAsInt(name));
        var bits=BigInteger.ZERO;
        for (int i=0;i<ports.size();i++)
            if (level.applyAsInt(ports.get(i).name())!=0) bits=bits.setBit(i);
        return new Bits(ports.size(),bits);
    }

    public static Bits laneGroup(Object value,int width) {
        return (Bits) check(value,"Bits<"+width+">");
    }
}

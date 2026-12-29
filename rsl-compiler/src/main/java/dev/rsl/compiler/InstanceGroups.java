package dev.rsl.compiler;

import dev.rsl.core.Aggregates;
import dev.rsl.core.Blueprint.Port;
import dev.rsl.lang.Ast.Node;
import dev.rsl.lang.Eval;
import dev.rsl.lang.Eval.Handle;
import dev.rsl.lang.Values.Variant;
import java.util.*;
import java.util.function.Function;
import static dev.rsl.compiler.Sources.error;

/** Recheck homogeneous collection slots against the ports actually produced by their instances. */
final class InstanceGroups {
    private record Pair(Handle first,Handle next) {}
    private record Lane(String direction,String type,Integer lane,boolean readonly) {}
    private final Map<Pair,Node> peers=new LinkedHashMap<>();
    private final Map<Handle,Map<String,Lane>> interfaces=new HashMap<>();

    void observe(Object value,Node site) {
        if(value instanceof List<?> || value instanceof Map<?,?> || value instanceof Set<?>)
            observe(value,"",site,new HashMap<>());
    }

    private void observe(Object value,String slot,Node site,Map<String,Handle> first) {
        switch(value) {
            case Handle h -> {
                var previous=first.putIfAbsent(slot,h);
                if(previous!=null && !previous.equals(h))peers.putIfAbsent(new Pair(previous,h),site);
            }
            case List<?> items -> {
                boolean tuple=items instanceof Aggregates.Typed typed && typed.type().startsWith("Tuple");
                for(int i=0;i<items.size();i++)observe(items.get(i),slot+(tuple?"."+i:"[]"),site,first);
            }
            case Map<?,?> map -> map.forEach((k,v)->{
                observe(k,slot+".key",site,first);
                observe(v,slot+".value",site,first);
            });
            case Set<?> items -> items.forEach(item->observe(item,slot+"[]",site,first));
            case Eval.Struct record -> record.fields().forEach((k,v)->observe(v,slot+"."+k,site,first));
            case Variant variant -> variant.items().forEach(item->observe(item,slot+"."+variant.tag(),site,first));
            default -> {}
        }
    }

    void placed(Handle handle,Collection<Port> ports) {
        var shape=new TreeMap<String,Lane>();
        for(var port:ports)shape.put(port.name(),new Lane(port.direction(),
                port.aggregate()==null?port.type():port.aggregate(),port.lane(),port.readonly()));
        interfaces.put(handle,shape);
    }

    void addAll(InstanceGroups trial) {
        trial.peers.forEach(peers::putIfAbsent);
        interfaces.putAll(trial.interfaces);
    }

    void check(Function<Handle,String> path) {
        for(var entry:peers.entrySet()) {
            var pair=entry.getKey();
            var a=interfaces.get(pair.first);
            var b=interfaces.get(pair.next);
            // A trial implementation can refer to a handle the caller will place later.
            if(a==null || b==null || a.equals(b))continue;
            var names=new TreeSet<>(a.keySet());
            names.addAll(b.keySet());
            for(var name:names)if(!Objects.equals(a.get(name),b.get(name)))
                throw error(entry.getValue(),"INCOMPATIBLE_TYPES",path.apply(pair.first)+"."+name+" "+describe(a.get(name))+
                        " 与 "+path.apply(pair.next)+"."+name+" "+describe(b.get(name))+" 的实际公开类型不同");
        }
    }

    private String describe(Lane lane) {
        return lane==null?"未公开":(lane.readonly?"readonly ":"")+lane.direction+" "+lane.type;
    }
}

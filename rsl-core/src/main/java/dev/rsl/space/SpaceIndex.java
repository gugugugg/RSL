package dev.rsl.space;

import com.google.gson.*;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import java.util.*;

/** Map a local instance partition through its ancestors and, optionally, a site mounting. */
public final class SpaceIndex {
    /** The original declaring instance and its local part, independent of forwarded public aliases. */
    public record Identity(String instance,String sourcePart) {}
    public record Binding(String path,String sourcePart,String destinationPart,Transform transform,
                          String mode,JsonObject source) {}
    private final List<Binding> bindings=new ArrayList<>();
    private final Map<String,Blueprint.Part> parts=new LinkedHashMap<>();
    private final Map<String,Identity> identities=new LinkedHashMap<>();
    private final Map<String,Map<String,Pos>> named=new LinkedHashMap<>();

    private SpaceIndex(Blueprint bp) {
        var sections=bp.metadata().getAsJsonObject("partBindings");
        for(var part:bp.parts()) {
            String id=part.id();
            parts.put(id,part);
            identities.put(id,new Identity("",id));
            var names=new LinkedHashMap<String,Pos>();
            named.put(id,names);
            if(sections!=null && sections.has(id)) {
                var entry=sections.getAsJsonObject(id);
                if(entry.has("identity"))identities.put(id,Json.GSON.fromJson(entry.get("identity"),Identity.class));
                entry.getAsJsonObject("named").entrySet().forEach(item->
                        names.put(item.getKey(),Json.GSON.fromJson(item.getValue(),Pos.class)));
                for(var row:entry.getAsJsonArray("mappings"))
                    bindings.add(Json.GSON.fromJson(row,Binding.class));
            } else bindings.add(new Binding("",id,id,Transform.IDENTITY,"root",null));
        }
        if(sections==null && bp.metadata().has("traceData")) {
            var trace=bp.metadata().getAsJsonObject("traceData");
            if(trace.has("transforms"))for(var value:trace.getAsJsonArray("transforms")) {
                var row=value.getAsJsonObject();
                if(!row.has("worldTransform") || !row.has("part"))continue;
                String id=row.get("part").getAsString();
                bindings.add(new Binding(row.get("instance").getAsString(),id,id,
                        Json.GSON.fromJson(row.get("worldTransform"),Transform.class),"fixed",row.getAsJsonObject("source")));
            }
        }
    }

    public static SpaceIndex of(Blueprint blueprint) { return new SpaceIndex(blueprint); }
    public List<Binding> bindings() { return List.copyOf(bindings); }

    public Binding resolve(String path,String sourcePart) { return resolve(path,sourcePart,null); }

    public Binding resolve(String path,String sourcePart,String destinationPart) {
        var matches=bindings.stream().filter(b->b.path.equals(path)
                && (sourcePart==null || sourcePart.equals(b.sourcePart))
                && (destinationPart==null || destinationPart.equals(b.destinationPart))).toList();
        if(matches.isEmpty())throw new IllegalArgumentException("UNKNOWN_PART "+path+" "+sourcePart+" -> "+destinationPart);
        if(matches.size()>1)throw new IllegalArgumentException("AMBIGUOUS_PART "+path+" 请指定 partId 和 sourcePart "
                +matches.stream().map(b->b.sourcePart+" -> "+b.destinationPart).toList());
        return matches.getFirst();
    }

    public Identity identity(String partId) {
        var section=identities.get(partId);
        if(section==null)throw new IllegalArgumentException("UNKNOWN_PART "+partId);
        return section;
    }

    public Pos anchor(String id,String name) {
        if(!parts.containsKey(id))throw new IllegalArgumentException("UNKNOWN_PART "+id);
        if(name==null)return parts.get(id).anchor();
        var p=named.get(id).get(name);
        if(p==null)throw new IllegalArgumentException("ANCHOR "+id+"."+name);
        return p;
    }

    public Pos world(String path,String sourcePart,Pos local,Transform mount) {
        return mount.compose(resolve(path,sourcePart).transform).at(local);
    }
    public double[] worldPoint(String path,String sourcePart,double x,double y,double z,Transform mount) {
        return mount.compose(resolve(path,sourcePart).transform).point(x,y,z);
    }
    public double[] localPoint(String path,String sourcePart,double x,double y,double z,Transform mount) {
        return mount.compose(resolve(path,sourcePart).transform).inverse().point(x,y,z);
    }

    public Pos local(String path,String sourcePart,Pos world,Transform mount) {
        return mount.compose(resolve(path,sourcePart).transform).local(world);
    }
}

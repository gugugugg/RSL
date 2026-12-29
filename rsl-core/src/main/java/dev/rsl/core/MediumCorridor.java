package dev.rsl.core;

import com.google.gson.*;
import java.util.*;

/** Endpoints and the cells in a selected native non-electrical channel, in the final part frame. */
public record MediumCorridor(String from,String to,String medium,String part,Pos direction,List<Pos> points,
                             int receiver,boolean connection) {
    private static final Set<String> SUPPORTED=Set.of("ITEM","FLUID","MECHANICAL","ENTITY","SPACE");

    public static boolean applies(JsonObject check) {
        String op=check.get("operation").getAsString();
        if(!op.equals("connection") && !op.equals("transfer"))return false;
        // SceneAudit binds the paired portal and follows the UUID across both worlds.
        // Earlier frozen contracts used the generic entity relation for this same connector.
        if(op.equals("connection") && check.has("connector") && "PortalLink".equals(check.get("connector").getAsString()))
            return false;
        var rule=check.getAsJsonObject("protocol");
        return rule!=null && rule.has("medium") && SUPPORTED.contains(rule.get("medium").getAsString()) &&
                !"entityPortal".equals(rule.get("relation").getAsString());
    }
    public static Map<String,JsonObject> terminals(Blueprint bp) {
        var result=new LinkedHashMap<String,JsonObject>();
        var trace=bp.metadata().getAsJsonObject("traceData");
        if(trace!=null && trace.has("ports"))for(var item:trace.getAsJsonArray("ports")) {
            var port=item.getAsJsonObject();
            if(port.has("name") && port.has("part") && port.has("pos") && port.has("face"))
                result.put(port.get("name").getAsString(),port);
        }
        for(var port:bp.ports())result.putIfAbsent(port.name(),Json.GSON.toJsonTree(port).getAsJsonObject());
        return result;
    }
    public static MediumCorridor bind(Map<String,JsonObject> ports,JsonObject check) {
        if(!applies(check))return null;
        var rule=check.getAsJsonObject("protocol");
        String medium=rule.get("medium").getAsString();
        boolean connection="connection".equals(check.get("operation").getAsString());
        String a=connection?check.get("sourcePath").getAsString():rule.getAsJsonArray("sources").get(0).getAsString();
        String b=connection?check.get("destinationPath").getAsString():rule.getAsJsonArray("destinations").get(0).getAsString();
        var src=ports.get(a);
        var dst=ports.get(b);
        if(src==null || dst==null || !src.get("part").equals(dst.get("part")))return null;
        String part=src.get("part").getAsString();
        var origin=Json.GSON.fromJson(src.get("pos"),Pos.class);
        var end=Json.GSON.fromJson(dst.get("pos"),Pos.class);
        var axis=Pos.dir(dst.get("face").getAsString()).scale(-1);
        var exit=Pos.dir(src.get("face").getAsString());
        if(!connection) {
            // A declared transfer travels into the source face and out through the destination.
            axis=axis.scale(-1);
            exit=exit.scale(-1);
        }
        var path=new ArrayList<Pos>();
        path.add(origin);
        if(connection || medium.equals("SPACE") && rule.has("clearance")) {
            if(!exit.equals(axis) && !medium.equals("ITEM"))return null;
            var outside=origin.add(exit);
            var span=end.sub(outside);
            int length=span.dot(axis);
            if(length<0 || !span.equals(axis.scale(length)))return null;
            for(int i=0;i<length;i++)path.add(outside.add(axis.scale(i)));
        }
        int receiver=path.size();
        path.add(end);
        if(medium.equals("MECHANICAL"))path.add(end.add(axis));
        return new MediumCorridor(a,b,medium,part,axis,List.copyOf(path),receiver,connection);
    }
}

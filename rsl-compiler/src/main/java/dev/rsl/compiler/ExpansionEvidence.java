package dev.rsl.compiler;

import com.google.gson.*;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import dev.rsl.lang.Ast.Span;
import dev.rsl.lang.SyntaxError;
import dev.rsl.space.PortOffset;
import dev.rsl.space.Transform;
import java.util.*;

import static dev.rsl.compiler.Sources.child;
import static dev.rsl.core.Json.obj;

/** Resolve local records once the winner and every ancestor pose are known. */
final class ExpansionEvidence {
    private final Expansion expansion;
    private final Expansion.Frame root;
    private final AssemblyIndex index;
    private final Map<String,JsonObject> ports=new LinkedHashMap<>();
    private final Map<String,JsonObject> conditions=new LinkedHashMap<>();
    private final Map<String,List<Blueprint.Cell>> routes=new LinkedHashMap<>();
    private final JsonObject data=new JsonObject();

    ExpansionEvidence(Expansion expansion,Expansion.Frame root,AssemblyIndex index) {
        this.expansion=expansion;
        this.root=root;
        this.index=index;
    }

    private static String text(JsonObject row,String key) {
        return row.has(key) && !row.get(key).isJsonNull()?row.get(key).getAsString():"";
    }

    void complete() {
        var meta=expansion.metadata;
        meta.add("operations",Json.GSON.toJsonTree(expansion.operations));
        data.add("instances",Json.GSON.toJsonTree(expansion.instances));
        data.add("chains",meta.has("originChains")?meta.remove("originChains"):new JsonArray());
        for(var element:meta.getAsJsonArray("obligations")) {
            var check=element.getAsJsonObject();
            conditions.put(text(check,"id"),check);
            var binding=index.project(check,text(check,"path"));
            var pose=binding==null?Transform.IDENTITY:binding.transform();
            if(check.has("pos"))check.add("worldPos",Json.GSON.toJsonTree(pose.at(Json.GSON.fromJson(check.get("pos"),Pos.class))));
            if(check.has("face"))check.addProperty("worldFace",pose.direction(text(check,"face")));
            if("port".equals(text(check,"operation")))port(check);
        }
        data.add("ports",Json.GSON.toJsonTree(ports.values()));
        if(meta.has("requires"))for(var item:meta.getAsJsonArray("requires")) {
            var group=item.getAsJsonObject();
            if(!group.has("obligations") || !group.has("regions"))continue;
            for(var id:group.getAsJsonArray("obligations")) {
                var check=conditions.get(id.getAsString());
                if(check!=null)check.add("regions",group.get("regions"));
            }
        }
        var transformations=new JsonArray();
        for(var placement:expansion.placements) {
            if(!placement.has("instance"))continue;
            var record=placement.deepCopy();
            record.addProperty("automatic",!Set.of("fixed","as","into").contains(text(record,"mode")));
            transformations.add(record);
            var check=conditions.get(text(record,"obligation"));
            if(check!=null) {
                check.add("transform",record.get("transform"));
                check.addProperty("status","PASS");
            }
        }
        data.add("transforms",transformations);
        bindEndpoints();
        if(meta.has("pendingChecks")) {
            var pending=meta.getAsJsonArray("pendingChecks");
            for(int i=0;i<pending.size();i++) {
                var check=pending.get(i).getAsJsonObject();
                var complete=conditions.get(text(check,"id"));
                if(complete!=null)pending.set(i,complete);
            }
        }
        if(!root.exportedAreas.isEmpty()) {
            var areas=new JsonObject();
            root.exportedAreas.forEach((name,view)->areas.add(name,obj("part",view.part(),"owner",view.owner(),
                    "readonly",view.readonly(),"region",root.resolvedArea(view),
                    "source",Sources.source(view.declaration(),view.owner(),"expose"))));
            meta.add("publicAreas",areas);
        }
        networks();
        attachments();
        meta.add("traceData",data);
    }

    private void port(JsonObject check) {
        var row=check.deepCopy();
        if(row.has("worldPos"))row.add("pos",row.remove("worldPos"));
        if(row.has("worldFace"))row.add("face",row.remove("worldFace"));
        String name=text(row,"name");
        if("IMPLEMENTATION".equals(text(row,"scope")))ports.putIfAbsent(name,row);
        else ports.put(name,row);
    }

    private void bindContacts(JsonObject check) {
        for(String side:List.of("source","destination")) {
            var port=ports.get(text(check,side+"Path"));
            if(port==null)continue;
            var endpoint=new JsonObject();
            for(String key:List.of("name","part","owner","direction","type","aggregate","lane","readonly","pos","face","source"))
                if(port.has(key))endpoint.add(key,port.get(key));
            check.add(side+"Contact",endpoint);
        }
    }

    private void bindEndpoints() {
        for(var check:conditions.values()) {
            if(check.has("measurements"))for(var observation:check.getAsJsonArray("measurements")) {
                var measurement=observation.getAsJsonObject();
                bindContacts(measurement);
                if(!PortOffset.isOffset(measurement))continue;
                var frame=index.find(text(measurement,"path"),text(measurement,"part"));
                if(frame!=null)measurement.addProperty("installedAxis",frame.transform().direction(text(measurement,"axis")));
                if(frame==null || PortOffset.read(measurement)==null ||
                        !frame.destinationPart().equals(text(measurement.getAsJsonObject("sourceContact"),"part"))) {
                    var source=Json.GSON.fromJson(check.get("source"),Blueprint.Source.class);
                    var site=new Span(source.file(),source.start(),source.end(),source.line(),source.column(),
                            source.line(),source.column()+source.end()-source.start());
                    throw new SyntaxError(site,"PORT_CONTACT "+check.get("text").getAsString()+"，"+
                            text(measurement,"sourcePath")+" 与 "+text(measurement,"destinationPath")+" 缺少同一分区的物理触点");
                }
            }
            if(!check.has("sourcePath") || !check.has("destinationPath"))continue;
            bindContacts(check);
            if(text(check,"operation").equals("connection") && check.has("sourceContact") && check.has("destinationContact")) {
                var from=check.getAsJsonObject("sourceContact");
                var to=check.getAsJsonObject("destinationContact");
                if(text(from,"part").equals(text(to,"part")))check.addProperty("status","PASS");
            }
        }
    }

    private void networks() {
        var rows=new JsonArray();
        for(var cell:root.cells.values())if(cell.owner().startsWith("connect[") || cell.owner().contains(".connect["))
            routes.computeIfAbsent(cell.owner(),ignored->new ArrayList<>()).add(cell);
        for(var net:expansion.networks) {
            String ownerPath=net.has("wire")?text(net,"owner"):net.has("instance")?text(net,"instance"):text(net,"path");
            var binding=net.has("part")?index.project(net,ownerPath):null;
            var pose=binding==null?Transform.IDENTITY:binding.transform();
            if(net.has("wire")) {
                String path=text(net,"owner"), name=child(path,text(net,"wire"));
                var points=new JsonArray();
                for(var point:net.getAsJsonArray("points"))
                    points.add(Json.GSON.toJsonTree(pose.at(Json.GSON.fromJson(point,Pos.class))));
                var row=obj("name",name,"path",path,"kind","wire","points",points,"part",net.get("part"),
                        "source",origin(net,name,"wire"),"indices",net.get("indices"),
                        "minimumPower",net.get("minimumPower"),"terminalPowerAtFullInput",net.get("terminalPowerAtFullInput"));
                rows.add(row);
            } else if(net.has("position") && net.has("name")) {
                String path=text(net,"path"),name=child(path,text(net,"name"));
                var pos=pose.at(Json.GSON.fromJson(net.get("position"),Pos.class));
                rows.add(obj("name",name,"path",path,"kind","bind","points",List.of(pos),
                        "part",net.get("part"),"source",net.get("source")));
            } else if(net.has("from") && net.has("to") && net.has("instance")) {
                String path=text(net,"instance");
                String from=child(path,text(net,"from")),to=child(path,text(net,"to"));
                String owner=child(path,"connect["+text(net,"from")+"]");
                var points=new LinkedHashSet<Pos>();
                var generated=new JsonArray();
                var source=origin(net,path,"connect");
                addPort(points,from,text(net,"part"));
                for(var cell:routes.getOrDefault(owner,List.of())) {
                    if(!cell.part().equals(text(net,"part")))continue;
                    points.add(cell.pos());
                    generated.add(obj("pos",cell.pos(),"block",cell.block(),"source",cell.origin()));
                }
                addPort(points,to,text(net,"part"));
                rows.add(obj("name",owner,"kind","connect","path",path,"from",from,"to",to,"part",net.get("part"),
                        "toPart",net.get("toPart"),"using",net.get("using"),"points",points,"generated",generated,
                        "source",source,"indices",net.get("indices"),"protocol",net.get("protocol")));
            } else if(net.has("publicName") && net.has("sourceName")) {
                String path=text(net,"instance"),name=child(path,text(net,"publicName"));
                var port=ports.get(name);
                if(port!=null && port.has("pos"))rows.add(obj("name",name,"kind","expose","path",path,
                        "from",child(path,text(net,"sourceName")),"to",name,"part",port.get("part"),
                        "points",List.of(port.get("pos")),"source",origin(net,path,"expose")));
            }
        }
        data.add("networks",rows);
    }

    private void addPort(Set<Pos> points,String key,String part) {
        var port=ports.get(key);
        if(port!=null && port.has("pos") && part.equals(text(port,"part")))
            points.add(Json.GSON.fromJson(port.get("pos"),Pos.class));
    }

    private static Blueprint.Source origin(JsonObject row,String path,String kind) {
        if(!row.has("source"))return null;
        var s=Json.GSON.fromJson(row.get("source"),Span.class);
        return new Blueprint.Source(s.file(),s.line(),s.column(),s.start(),s.end(),path,kind,List.of(path));
    }

    private void attachments() {
        var slots=new JsonArray();
        var holders=new ArrayList<JsonObject>(root.blockEntities);
        holders.addAll(root.entities);
        for(var attachment:holders) {
            if(!attachment.has("slotSources"))continue;
            for(var record:attachment.remove("slotSources").getAsJsonArray()) {
                var slot=record.getAsJsonObject();
                slot.add("part",attachment.get("part"));
                slot.add("pos",attachment.get("pos"));
                if(attachment.has("name"))slot.add("entityName",attachment.get("name"));
                if(slot.has("obligation")) {
                    var check=conditions.get(text(slot,"obligation"));
                    check.add("part",attachment.get("part"));
                    var point=attachment.getAsJsonObject("pos");
                    var position=attachment.has("name")?Json.GSON.toJsonTree(dev.rsl.space.Region.floor(
                            point.get("x").getAsDouble(),point.get("y").getAsDouble(),point.get("z").getAsDouble())):point;
                    check.add("pos",position);
                    check.add("worldPos",position);
                }
                slots.add(slot);
            }
        }
        data.add("slots",slots);
        var entities=new JsonArray();
        for(int i=0;i<root.entities.size();i++) {
            var entity=root.entities.get(i);
            var record=obj("index",i,"part",entity.get("part"),"pos",entity.get("pos"),"name",entity.get("name"));
            for(String key:List.of("source","sources","indices","owner"))
                if(entity.has(key))record.add(key,entity.remove(key));
            entities.add(record);
        }
        data.add("entities",entities);
    }
}

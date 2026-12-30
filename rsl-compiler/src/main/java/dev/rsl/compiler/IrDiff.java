package dev.rsl.compiler;

import com.google.gson.*;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import dev.rsl.lang.Ast.Decl;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Compare the expanded objects, then follow both the previous and next reverse dependency graphs.
 * A removed connection can invalidate a retained receiver just as a new connection can. */
final class IrDiff {
    private IrDiff() {}
    private static final String ROOT="$root";

    private static String string(JsonObject o,String key) {
        var value=o.get(key);
        return value==null || value.isJsonNull()?"":value.getAsString();
    }
    private static String path(String value) { return value.isEmpty()?ROOT:value; }

    private static JsonElement semantic(JsonElement e) {
        if(e.isJsonArray()) {
            var list=new JsonArray();
            e.getAsJsonArray().forEach(item->list.add(semantic(item)));
            return list;
        }
        if(!e.isJsonObject())return e;
        var o=e.getAsJsonObject();
        if(o.has("file") && o.has("start") && o.has("end") && o.has("line") && o.has("column"))return JsonNull.INSTANCE;
        var out=new JsonObject();
        o.entrySet().forEach(entry->{
            var key=entry.getKey();
            if(key.equals("id") && o.has("operation") && o.has("scope"))return;
            if(key.equals("obligation") && o.has("instance"))return;
            if(o.has("definitionSpan") && Set.of("origins","defaults","parameterDeclarations","definitionSpan","stack").contains(key))return;
            var source=o.get("source");
            if(source!=null && source.isJsonObject() && source.getAsJsonObject().has("start")
                    && Set.of("ordinal","source","captureOrigins","dependencySources","measurementSources").contains(key))return;
            out.add(key,semantic(entry.getValue()));
        });
        return out;
    }

    private static final class Graph {
        final Map<String,JsonObject> values=new LinkedHashMap<>();
        final Map<String,Set<String>> dependents=new LinkedHashMap<>();
        final Map<String,Integer> serial=new HashMap<>();
        final Set<String> instances=new LinkedHashSet<>();

        void edge(String input,String result) {
            if(!input.equals(result))dependents.computeIfAbsent(input,k->new LinkedHashSet<>()).add(result);
        }
        String add(String group,String name,JsonObject value) {
            String prefix=group+":"+name;
            int sequence=serial.merge(prefix,1,Integer::sum);
            String id=prefix+(sequence==1?"":"#"+sequence);
            values.put(id,value);
            return id;
        }
        String owner(String name) {
            while(!name.isEmpty()) {
                if(instances.contains(name))return name;
                int last=name.lastIndexOf('.');
                if(last<0)break;
                name=name.substring(0,last);
            }
            return ROOT;
        }

        final JsonObject archive;
        Sources definitions;
        final Map<String,String> aliases=new LinkedHashMap<>();
        final Map<String,Map<String,Decl>> implementationDependencies=new HashMap<>();

        private static String coordinate(JsonElement pos) {
            return Json.GSON.fromJson(pos,Pos.class).key();
        }

        void content(String group,String frame,JsonObject cell,JsonElement at) {
            var owner=owner(string(cell,"owner"));
            String location=(frame==null?owner:frame)+"/"+string(cell,"part")+"/"+coordinate(at);
            var value=obj("block",cell.get("block"),"state",cell.get("state"),"owner",cell.get("owner"),
                    "part",cell.get("part"),"pos",at);
            String key=add(group,location,value);
            edge(key,(group.equals("physicalCell")?"physical:":"layout:")+owner);
            edge(key,"check:"+owner);
            if(group.equals("layoutCell"))edge(key,"physicalCell:"+location);
        }

        void contents(JsonObject stage) {
            if(stage.has("cells"))for(var entry:stage.getAsJsonArray("cells")) {
                var cell=entry.getAsJsonObject();
                content("physicalCell",null,cell,cell.get("pos"));
            }
            if(stage.has("stamps")) {
                // Compare the selected template at its placement, independently of palette numbering.
                var templates=stage.getAsJsonArray("templates");
                for(var entry:stage.getAsJsonArray("stamps")) {
                    var stamp=entry.getAsJsonObject();
                    var template=templates.get(stamp.get("template").getAsInt()).getAsJsonObject();
                    content("layoutCell",null,template,stamp.get("at"));
                }
            }
        }

        private static Set<Integer> inherited(JsonObject frame,String key) {
            var indices=new HashSet<Integer>();
            if(frame.has(key))for(var n:frame.getAsJsonArray(key))indices.add(n.getAsInt());
            return indices;
        }

        void attachments(JsonObject container,JsonObject trace) {
            // Local inherited objects are projections of an already indexed child, not new initializations.
            var inheritedBlocks=inherited(container,"inheritedInventories");
            var blocks=container.getAsJsonArray("blockEntities");
            for(int i=0;i<blocks.size();i++) {
                if(inheritedBlocks.contains(i))continue;
                var block=blocks.get(i).getAsJsonObject();
                String name=owner(string(block,"owner"));
                String place=name+"/"+string(block,"part")+"/"+coordinate(block.get("pos"));
                var data=block.deepCopy();
                data.remove("slotSources");
                var inventory=data.remove("inventory");
                String key=add("blockEntities",place,data);
                edge(key,"layout:"+name);
                edge(key,"check:"+name);
                if(inventory==null)continue;
                for(var entry:inventory.getAsJsonArray()) {
                    var stack=entry.getAsJsonObject();
                    for(String field:List.of("owner","part","pos"))stack.add(field,block.get(field));
                    var slot=add("slot",place+"/"+stack.get("slot").getAsInt(),stack);
                    edge(slot,key);
                }
            }

            var inheritedEntities=inherited(container,"inheritedEntities");
            var entities=container.getAsJsonArray("entities");
            var origins=new HashMap<Integer,JsonObject>();
            if(trace!=null && trace.has("entities"))for(var value:trace.getAsJsonArray("entities")) {
                var row=value.getAsJsonObject();
                origins.put(row.get("index").getAsInt(),row);
            }
            for(int i=0;i<entities.size();i++) {
                if(inheritedEntities.contains(i))continue;
                var data=entities.get(i).getAsJsonObject().deepCopy();
                var origin=origins.get(i);
                if(origin!=null)for(String field:List.of("owner","source"))
                    if(origin.has(field))data.add(field,origin.get(field));
                String label=string(data,"name");
                String name=owner(data.has("owner")?string(data,"owner"):label);
                String key=add("entities",name+"/"+string(data,"part")+"/"+label,data);
                edge(key,"layout:"+name);
                edge(key,"check:"+name);
            }
        }

        void implementations(JsonObject frame,String name) {
            if(!frame.get("selecting").getAsBoolean())return;
            if(definitions==null)definitions=IrState.definitions(archive);
            var choices=new LinkedHashSet<String>();
            boolean explicit=frame.has("implementation");
            if(explicit)choices.add(string(frame,"implementation"));
            for(var option:frame.getAsJsonArray("alternatives"))choices.add(option.getAsString());
            // Structure precedes eligibility checks. Only discover the available declarations here.
            var contract=definitions.defs.get(string(frame,"definition"));
            if(choices.isEmpty() && contract!=null)for(var declaration:definitions.visible(contract).values()) {
                if(!Set.of("impl","implementation").contains(declaration.kind()))continue;
                var scope=definitions.visible(declaration);
                if(scope.get(declaration.returnType())!=contract)continue;
                var body=declaration.kind().equals("implementation")?scope.get(declaration.name()):declaration;
                if(body!=null)choices.add(definitions.canonicalName(body));
            }
            for(String id:choices) {
                var candidate=definitions.defs.get(id);
                if(candidate==null || candidate==contract)continue;
                String item=name+"/"+definitions.name(candidate);
                String key=add("implementation",item,obj("name",definitions.name(candidate),"explicit",explicit,
                        "source",candidate.span(),"text",definitions.text(candidate)));
                edge(key,"logic:"+name);
                edge(key,"check:"+name);
                var dependencies=implementationDependencies.computeIfAbsent(id,
                        ignored->definitions.dependencies(candidate,RslCompiler.BUILD_KINDS,false));
                for(var dependency:dependencies.values()) {
                    if(dependency==candidate || dependency==contract)continue;
                    String input=add("implementationDependency",item+"/"+definitions.name(dependency),
                            obj("kind",dependency.kind(),"text",definitions.text(dependency),"source",dependency.span()));
                    edge(input,key);
                }
            }
        }

        void frame(JsonObject f) {
            String name=path(string(f,"path"));
            for(var entry:f.getAsJsonArray("localWrites")) {
                var cell=entry.getAsJsonObject();
                content("fixed",name,cell,cell.get("pos"));
            }
            var bounds=add("bounds",name,obj("fixedSize",f.get("fixedSize"),"origin",f.get("origin"),
                    "lowerBound",f.get("knownBounds"),"running",f.get("running"),"unresolved",f.get("unresolved")));
            edge(bounds,"layout:"+name);
            attachments(f,null);
            implementations(f,name);
            for(var child:f.getAsJsonObject("children").entrySet())
                frame(child.getValue().getAsJsonObject().getAsJsonObject("frame"));
        }

        void subject(String key,String subject) {
            var seen=new HashSet<String>();
            while(!subject.isEmpty() && seen.add(subject)) {
                String name=owner(subject);
                edge(key,"check:"+name);
                edge("logic:"+name,"check:"+subject);
                edge(key,"check:"+subject);
                subject=aliases.getOrDefault(subject,"");
            }
        }

        void measurement(String key,String name,String kind,JsonObject row) {
            if(Set.of("latency","timing","size","wireLength").contains(kind))edge(key,"routing:"+name);
            if(kind.equals("latency") || kind.equals("timing")) {
                subject(key,string(row,"sourcePath"));
                subject(key,string(row,"destinationPath"));
            }
        }

        void constraint(JsonObject row) {
            String name=owner(row.has("path")?string(row,"path"):string(row,"instance"));
            String kind=string(row,"operation");
            String key=add("constraint",name+"/"+string(row,"scope")+"/"+kind,row);
            edge(key,"check:"+name);
            edge(key,"layout:"+name);
            if(kind.equals("placement") && row.has("target"))edge(key,"layout:"+owner(string(row,"target")));
            if(kind.equals("connection"))edge(key,"network:"+string(row,"sourcePath")+"->"+string(row,"destinationPath"));
            measurement(key,name,kind,row);
            if(row.has("measurements"))for(var entry:row.getAsJsonArray("measurements")) {
                var sample=entry.getAsJsonObject();
                measurement(key,name,string(sample,"kind"),sample);
            }
            if(row.has("awaits"))for(var awaited:row.getAsJsonArray("awaits"))
                measurement(key,name,awaited.getAsString(),row);
            if(kind.equals("port") || kind.equals("timing"))edge(key,"logic:"+name);
            edge("instance:"+name,"check:"+name);
        }

        Graph(JsonObject archive) {
            this.archive=archive;
            for(var item:archive.getAsJsonArray("instances")) {
                var row=item.getAsJsonObject();
                String name=path(string(row,"path"));
                instances.add(name);
                String key=add("instance",name,row);
                edge(key,"logic:"+name);
                edge("logic:"+name,"layout:"+name);
                edge("layout:"+name,"physical:"+name);
                if(!name.equals(ROOT)) {
                    int last=name.lastIndexOf('.');
                    String parent=last<0?ROOT:owner(name.substring(0,last));
                    edge("layout:"+name,"layout:"+parent);
                }
                edge("physical:"+name,"partition:"+string(row,"part"));
            }
            for(var entry:archive.getAsJsonObject("anchors").entrySet()) {
                String name=path(entry.getKey());
                edge(add("anchors",name,entry.getValue().getAsJsonObject()),"layout:"+name);
            }
            if(archive.has("parts"))for(var entry:archive.getAsJsonArray("parts")) {
                var part=entry.getAsJsonObject();
                String name=string(part,"id");
                edge(add("bounds",name,part),"partition:"+name);
            }
            for(var item:archive.getAsJsonArray("ports")) {
                var port=item.getAsJsonObject();
                String name=owner(string(port,"owner"));
                var key=add("port",string(port,"name"),port);
                edge(key,"logic:"+name);
                edge(key,"check:"+name);
            }
            var metadata=archive.getAsJsonObject("metadata");
            if(archive.has("frame"))frame(archive.getAsJsonObject("frame"));
            else {
                contents(archive);
                attachments(archive,metadata.getAsJsonObject("traceData"));
            }
            for(var item:archive.getAsJsonArray("placements")) {
                var row=item.getAsJsonObject();
                if(!row.has("instance"))continue;
                String name=path(string(row,"instance"));
                String key=add("placement",name,row);
                edge(key,"layout:"+name);
                edge("instance:"+name,key);
            }
            for(var item:archive.getAsJsonArray("operations")) {
                var row=item.getAsJsonObject();
                String name=path(string(row,"path")),kind=string(row,"kind");
                // Grouping statements contain child source text. The executed children are indexed separately.
                if(Set.of("generate","for","if","part","place","connect","requires","require","expose").contains(kind))continue;
                String key=add("operation",name+"/"+kind,row);
                edge(key,"instance:"+name);
            }

            for(var item:archive.getAsJsonArray("networks")) {
                var row=item.getAsJsonObject();
                String scope=string(row,"instance");
                String name=path(scope);
                if(row.has("from") && row.has("to")) {
                    String from=Sources.child(scope,string(row,"from")),to=Sources.child(scope,string(row,"to"));
                    String key=add("network",from+"->"+to,row);
                    for(String endpoint:List.of(owner(from),owner(to))) {
                        edge("logic:"+endpoint,key);
                        edge("layout:"+endpoint,key);
                        edge(key,"check:"+endpoint);
                    }
                    edge(key,"layout:"+name);
                    edge(key,"wire:"+from+"->"+to);
                    edge("routing:"+name,key);
                    // Branches share their driver's material. Arrival changes also reach the
                    // receiver's output networks even if the receiver itself has not moved.
                    edge(key,"driver:"+from);
                    edge("driver:"+from,key);
                    if(!ROOT.equals(owner(to)))edge(key,"arrival:"+owner(to));
                    if(!ROOT.equals(owner(from)))edge("arrival:"+owner(from),key);
                } else if(row.has("publicName")) {
                    String exposed=Sources.child(scope,string(row,"publicName"));
                    String internal=Sources.child(scope,string(row,"sourceName"));
                    aliases.put(exposed,internal);
                    String key=add("alias",exposed,row);
                    edge("logic:"+owner(internal),key);
                    edge(key,"logic:"+name);
                    edge("driver:"+internal,"driver:"+exposed);
                    if(!ROOT.equals(owner(exposed)))edge("arrival:"+owner(exposed),"arrival:"+owner(internal));
                } else if(row.has("kind") || row.has("interface")) {
                    String key=add("circuit",name,row);
                    edge(key,"logic:"+name);
                }
            }
            var indexed=new HashSet<String>();
            for(String group:List.of("obligations","pendingChecks")) {
                if(!metadata.has(group))continue;
                for(var element:metadata.getAsJsonArray(group)) {
                    var row=element.getAsJsonObject();
                    if(group.equals("pendingChecks") && indexed.contains(string(row,"id")))continue;
                    if(row.has("id"))indexed.add(string(row,"id"));
                    constraint(row);
                }
            }
            add("profile","target",obj("profileId",archive.get("profileId")));
            for(String name:instances)edge("profile:target","layout:"+name);
        }
    }

    static JsonObject compare(JsonObject before,JsonObject after) {
        return compare(before,after,null);
    }

    /** A streamed layout has already compared the typed placements. All changed cells
     * of an owner invalidate the same layout and checks. Use one witness per owner
     * rather than building a second full pair of dependency graphs for the cells. */
    static JsonObject compare(JsonObject before,JsonObject after,Map<String,String> layoutChanges) {
        String stage=IrPipeline.check(before,layoutChanges!=null);
        if(!stage.equals(IrPipeline.check(after,layoutChanges!=null)))throw new IllegalArgumentException("IR_COMPARE_STAGE 两份存档需在相同阶段");
        var previous=new Graph(before);
        var next=new Graph(after);
        var names=new LinkedHashSet<String>(previous.values.keySet());
        names.addAll(next.values.keySet());
        var changed=new JsonArray();
        var affected=new LinkedHashSet<String>();
        var causes=new JsonObject();
        for(String name:names) {
            var a=previous.values.get(name);
            var b=next.values.get(name);
            if(a!=null && b!=null && (a.equals(b) || semantic(a).equals(semantic(b))))continue;
            if(layoutChanges==null)
                changed.add(obj("key",name,"change",a==null?"added":b==null?"removed":"modified","before",a,"after",b));
            affected.add(name);
        }
        if(layoutChanges!=null)layoutChanges.forEach((name,where)->{
            for(var graph:List.of(previous,next)) {
                var owner=graph.owner(name);
                String key="layoutCell:"+owner+"/"+where;
                affected.add(key);
                graph.edge(key,"layout:"+owner);
                graph.edge(key,"check:"+owner);
                graph.edge(key,"physicalCell:"+owner+"/"+where);
            }
        });
        var work=new ArrayDeque<>(affected);
        while(!work.isEmpty()) {
            String key=work.removeFirst();
            for(var graph:List.of(previous,next))
                for(String target:graph.dependents.getOrDefault(key,Set.of()))if(affected.add(target)) {
                    causes.addProperty(target,key);
                    work.addLast(target);
                }
        }
        if(layoutChanges!=null)return obj("invalidated",affected,"causes",causes);
        var drivers=new LinkedHashSet<String>();
        var instances=new LinkedHashSet<String>();
        for(var key:affected) {
            if(key.startsWith("driver:"))drivers.add(key.substring("driver:".length()));
            int split=key.indexOf(':');
            if(split<0)continue;
            String name=key.substring(split+1);
            if(previous.instances.contains(name)||next.instances.contains(name))instances.add(name);
        }
        return obj("stage",stage,"scope","dependency-preview","requiresWholeMachineCheck",true,
                "affectedInstances",instances,"affectedDrivers",drivers,
                "beforeDesignId",before.get("designId"),"afterDesignId",after.get("designId"),
                "changed",changed,"invalidated",affected,"causes",causes);
    }
}

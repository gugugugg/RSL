package dev.rsl.compiler;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.compiler.Expansion.Frame;
import dev.rsl.lang.Ast;
import dev.rsl.logic.ImplSelector;
import dev.rsl.logic.Synthesizer;
import dev.rsl.profile.TargetProfile;
import dev.rsl.route.WorkBudget;
import dev.rsl.space.*;
import java.io.*;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;
import static dev.rsl.compiler.Expansion.*;

/** A portable expansion snapshot. Only data crosses the boundary, never an evaluator or a running solver. */
final class IrState {
    private IrState() {}

    // The only valid polymorphic values are the grammar's finite sets of statements and expressions.
    private static final class Syntax implements JsonSerializer<Ast.Node>,JsonDeserializer<Ast.Node> {
        public JsonElement serialize(Ast.Node node,Type type,JsonSerializationContext context) {
            var encoded=context.serialize(node,node.getClass()).getAsJsonObject();
            encoded.addProperty("node",node.getClass().getSimpleName());
            return encoded;
        }
        public Ast.Node deserialize(JsonElement value,Type type,JsonDeserializationContext context) {
            String name=value.getAsJsonObject().get("node").getAsString();
            for(var candidate:Ast.class.getDeclaredClasses())
                if(candidate.isRecord() && ((Class<?>)type).isAssignableFrom(candidate) && candidate.getSimpleName().equals(name))
                    return context.deserialize(value,candidate);
            throw new IllegalArgumentException("IR_NODE "+name);
        }
    }

    static final Gson CODEC=new GsonBuilder().disableHtmlEscaping().enableComplexMapKeySerialization()
            .registerTypeAdapter(Ast.Stmt.class,new Syntax()).registerTypeAdapter(Ast.Expr.class,new Syntax())
            .registerTypeAdapter(Ast.Node.class,new Syntax()).create();
    private static final Map<TargetProfile,String> catalogs=Collections.synchronizedMap(new WeakHashMap<>());

    static String profile(TargetProfile profile) {
        return catalogs.computeIfAbsent(profile,p->pack(p.catalogSnapshot()));
    }

    static TargetProfile.Catalog catalog(JsonObject archive) {
        return unpack(archive.get("catalog").getAsString(),TargetProfile.Catalog.class);
    }

    static TargetProfile profile(JsonObject archive) {
        String encoded=archive.get("catalog").getAsString();
        var catalog=catalog(archive);
        var profile=TargetProfile.capture(catalog);
        if(!profile.id().equals(archive.get("profileId").getAsString()))throw new IllegalArgumentException("IR_PROFILE_ID");
        catalogs.put(profile,encoded);
        return profile;
    }

    static String pack(Object value) {
        try {
            var buffer=new ByteArrayOutputStream();
            try(var writer=new OutputStreamWriter(new GZIPOutputStream(buffer),StandardCharsets.UTF_8)) {
                CODEC.toJson(value,writer);
            }
            return Base64.getEncoder().encodeToString(buffer.toByteArray());
        } catch(IOException ex) { throw new UncheckedIOException(ex); }
    }

    private static <T> T unpack(String encoded,Class<T> type) {
        var buffer=new ByteArrayInputStream(Base64.getDecoder().decode(encoded));
        try(var reader=new InputStreamReader(new GZIPInputStream(buffer),StandardCharsets.UTF_8)) {
            return CODEC.fromJson(reader,type);
        } catch(IOException | JsonParseException ex) { throw new IllegalArgumentException("IR_CONTEXT "+ex.getMessage(),ex); }
    }

    private record Symbols(Map<String,Ast.Program> modules,Map<String,String> excerpts,
                           Map<String,List<String>> references) {}
    static String symbols(Sources definitions,Collection<Ast.Decl> used) {
        var modules=new TreeMap<String,Ast.Program>();
        var excerpts=new TreeMap<String,String>();
        var selected=Collections.newSetFromMap(new IdentityHashMap<Ast.Decl,Boolean>());
        selected.addAll(used);
        definitions.programs.forEach((file,p)->{
            var declarations=p.declarations().stream().filter(selected::contains).toList();
            modules.put(file,new Ast.Program(p.module(),p.imports(),declarations,p.span()));
            // Keep the original offsets for diagnostics and for the text of deferred implementation expressions.
            var source=new StringBuilder();
            for(var d:declarations) {
                source.append(" ".repeat(d.span().start()-source.length()));
                source.append(definitions.text(d));
            }
            excerpts.put(file,source.toString());
        });
        return pack(new Symbols(modules,excerpts,definitions.referenceIndex(selected)));
    }

    record Context(Expansion expansion,Frame root) {}
    record Child(Transform transform,String part,Ast.Place placement,Map<String,PartPose> mapping,Local frame) {}
    record Local(String definition,String path,String part,JsonObject bindings,JsonObject circuitBindings,
                 Map<String,Blueprint.Source> origins,Map<String,Child> children,
                 Map<String,Arrangement> arrangements,Map<String,Orientation> orientations,
                 Map<Address,String> inherited,List<Integer> inheritedEntities,List<Integer> inheritedInventories,
                 List<Blueprint.Cell> localWrites,List<JsonObject> entities,List<JsonObject> blockEntities,
                 Map<String,Blueprint.Port> ports,Map<String,Ast.Port> contactSites,Map<String,Blueprint.Port> internal,
                 Map<String,Frame.Exposure> aliases,Map<String,AreaView> exportedAreas,
                 Map<String,Pos> anchors,Map<String,Region> knownBounds,Map<String,Region> structural,
                 Map<String,Region> running,List<Ast.Connect> connect,List<JsonObject> edges,
                 List<Ast.Command> goals,List<JsonObject> rankings,List<Frame.Latency> latencies,
                 Map<Address,Blueprint.Source> probes,Map<String,JsonObject> portDetails,
                 Pos fixedSize,Pos origin,Pos anchor,boolean explicitOrigin,String up,String forward,String policy,
                 boolean layout,boolean unresolved,boolean logic,boolean selecting,
                 String implementation,String implementationScope,List<String> alternatives,
                 ImplSelector.Site site,Crossbar crossbar,Assembly assembly) {}

    static JsonObject capture(Expansion e,Frame root) {
        return capture(e,root,false);
    }

    static JsonObject capture(Expansion e,Frame root,boolean streamWrites) {
        return CODEC.toJsonTree(capture(e,root,new IrValues(e),streamWrites)).getAsJsonObject();
    }

    private static List<Integer> indices(Frame f,List<JsonObject> objects) {
        var positions=new ArrayList<Integer>();
        for(int i=0;i<objects.size();i++)if(f.inheritedObjects.contains(objects.get(i)))positions.add(i);
        return positions;
    }
    private static Local capture(Expansion e,Frame f,IrValues values,boolean streamWrites) {
        var children=new LinkedHashMap<String,Child>();
        f.pieces.forEach((name,p)->children.put(name,new Child(p.transform(),p.part(),p.placement(),p.mapping(),capture(e,p.frame(),values,false))));
        return new Local(e.definitions.canonicalName(f.decl),f.path,f.part,
                values.freeze(f.vars,f.selecting || f.logic),f.circuitArgs==null?null:values.freeze(f.circuitArgs,true),
                f.argSources,children,f.arrangements,f.orientations,f.inheritedCells,indices(f,f.entities),indices(f,f.blockEntities),
                streamWrites?List.of():List.copyOf(f.cells.values()),f.entities,f.blockEntities,f.ports,f.contactSites,f.internal,f.expose,f.exportedAreas,
                f.named,f.occupied,f.structural,f.running,f.connect,f.edges,f.goals,f.rankings,f.latencies,f.probes,f.portDetails,
                f.size,f.origin,f.anchor,f.explicitOrigin,f.up,f.forward,f.writePolicy,f.layout,f.unresolved,f.logic,f.selecting,
                e.definitions.canonicalName(f.implementation),e.definitions.canonicalName(f.implementationScope),
                f.alternatives.stream().map(e.definitions::canonicalName).toList(),f.site,f.crossbar,f.assembly);
    }

    static Sources definitions(JsonObject archive) {
        var context=archive.getAsJsonObject("context");
        var symbols=unpack(context.get("symbols").getAsString(),Symbols.class);
        var definitions=new Sources(symbols.excerpts,context.get("lock").getAsString(),symbols.modules);
        if(symbols.references!=null)definitions.restoreReferences(symbols.references);
        return definitions;
    }

    static Context restore(JsonObject archive,TargetProfile profile,WorkBudget budget) {
        var context=archive.getAsJsonObject("context");
        var definitions=definitions(archive);
        var e=new Expansion(definitions,profile,context.get("definitions").getAsString(),budget,context.get("writePolicy").getAsString());
        append(e.instances,archive,"instances");
        append(e.operations,archive,"operations");
        append(e.networks,archive,"networks");
        append(e.placements,archive,"placements");
        append(e.links,archive,"links");
        archive.getAsJsonObject("metadata").entrySet().forEach(k->e.metadata.add(k.getKey(),k.getValue().deepCopy()));
        archive.getAsJsonObject("dimensions").entrySet().forEach(k->e.dimensions.put(k.getKey(),k.getValue().getAsString()));
        archive.getAsJsonObject("anchors").entrySet().forEach(k->e.anchors.put(k.getKey(),k.getValue().getAsJsonObject().deepCopy()));
        for(var id:archive.getAsJsonArray("unchecked"))e.unchecked.add(id.getAsString());
        var local=CODEC.fromJson(archive.get("frame").deepCopy(),Local.class);
        return new Context(e,restore(e,local,new IrValues(e)));
    }

    private static void append(List<JsonObject> out,JsonObject archive,String key) {
        for(var item:archive.getAsJsonArray(key))out.add(item.getAsJsonObject().deepCopy());
    }

    private static Frame restore(Expansion e,Local s,IrValues values) {
        var defs=e.definitions.defs;
        var decl=defs.get(s.definition);
        if(decl==null)throw new IllegalArgumentException("IR_DECLARATION "+s.definition);
        var f=e.new Frame(decl,s.path,s.part);
        f.vars.putAll(values.read(s.bindings));
        if(s.circuitBindings!=null)f.circuitArgs=values.read(s.circuitBindings);
        f.argSources.putAll(s.origins);
        s.children.forEach((name,c)->f.pieces.put(name,new Piece(restore(e,c.frame,values),c.transform,c.part,c.placement,c.mapping==null?Map.of():c.mapping)));
        f.arrangements.putAll(s.arrangements);
        f.orientations.putAll(s.orientations);
        f.inheritedCells.putAll(s.inherited);
        for(var cell:s.localWrites) {
            var address=new Address(cell.part(),cell.pos());
            if(f.cells.putIfAbsent(address,cell)!=null)throw new IllegalArgumentException("IR_DUPLICATE_WRITE "+address);
        }
        f.entities.addAll(s.entities);
        f.blockEntities.addAll(s.blockEntities);
        for(int i:s.inheritedEntities)f.inheritedObjects.add(f.entities.get(i));
        for(int i:s.inheritedInventories)f.inheritedObjects.add(f.blockEntities.get(i));
        f.ports.putAll(s.ports);
        f.contactSites.putAll(s.contactSites);
        f.internal.putAll(s.internal);
        f.expose.putAll(s.aliases);
        f.exportedAreas.putAll(s.exportedAreas);
        f.named.putAll(s.anchors);
        f.occupied.putAll(s.knownBounds);
        f.structural.putAll(s.structural);
        f.running.putAll(s.running);
        f.connect.addAll(s.connect);
        f.edges.addAll(s.edges);
        f.goals.addAll(s.goals);
        f.rankings.addAll(s.rankings);
        f.latencies.addAll(s.latencies);
        f.probes.putAll(s.probes);
        f.portDetails.putAll(s.portDetails);
        f.size=s.fixedSize;
        f.origin=s.origin;
        f.anchor=s.anchor;
        f.explicitOrigin=s.explicitOrigin;
        f.up=s.up;
        f.forward=s.forward;
        f.writePolicy=s.policy;
        f.layout=s.layout;
        f.unresolved=s.unresolved;
        f.logic=s.logic;
        if(f.logic)for(var graph:e.networks) {
            if(graph.has("kind") && graph.get("kind").getAsString().equals("logic")
                    && graph.get("instance").getAsString().equals(f.path)) {
                f.program=CODEC.fromJson(graph,Synthesizer.Prepared.class);
                break;
            }
        }
        f.selecting=s.selecting;
        if(s.implementation!=null)f.implementation=defs.get(s.implementation);
        if(s.implementationScope!=null)f.implementationScope=defs.get(s.implementationScope);
        s.alternatives.forEach(id->f.alternatives.add(defs.get(id)));
        f.site=s.site;
        f.crossbar=s.crossbar;
        if(s.assembly!=null)f.assembly=s.assembly;
        else f.assembly.complete(f);
        return f;
    }
}

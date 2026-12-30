package dev.rsl.compiler;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.lang.Ast;
import dev.rsl.lang.SyntaxError;
import dev.rsl.profile.TargetProfile;
import dev.rsl.route.WorkBudget;
import dev.rsl.space.SpatialRules;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.compiler.Sources.id;

/** The same lowering steps serve a full build and an independently resumed stage. */
final class IrPipeline {
    private static final String FORMAT="rsl-ir-1.2.1";
    private static final List<String> STAGES=List.of("structure","logic","layout","physical");
    private final Expansion expansion;
    private final Expansion.Frame root;
    private final String design;
    private final JsonObject context;
    private boolean streaming;
    private PhysicalSlices.Layout packed;
    private final Map<String,List<Blueprint.Cell>> localWrites=new HashMap<>();

    IrPipeline(Expansion expansion,Expansion.Frame root,String design,JsonObject context) {
        this.expansion=expansion;
        this.root=root;
        this.design=design;
        expansion.layoutDesign=design;
        this.context=context;
    }

    static int stage(String name) {
        int i=STAGES.indexOf(name);
        if(i<0)throw new IllegalArgumentException("IR_STAGE "+name+" "+STAGES);
        return i;
    }

    static String check(JsonObject archive) { return check(archive,false); }

    static String check(JsonObject archive,boolean streamedLayout) {
        if(!archive.has("format") || !FORMAT.equals(archive.get("format").getAsString()))
            throw new IllegalArgumentException("IR_FORMAT 需要 "+FORMAT+" 独立阶段存档");
        if(!Semantics.current().equals(Semantics.revision(archive)))throw new IllegalArgumentException("IR_SEMANTICS");
        if(!archive.has("stage"))throw new IllegalArgumentException("IR_MISSING stage");
        String stage=archive.get("stage").getAsString();
        int level=stage(stage);
        for(String field:List.of("irId","metadata","instances","operations","designId","profileId","entry","networks","placements","budget"))
            if(!archive.has(field))throw new IllegalArgumentException("IR_MISSING "+field);
        if(!archive.has("catalog"))throw new IllegalArgumentException("IR_MISSING catalog");
        var metadata=archive.getAsJsonObject("metadata");
        if(!Semantics.current().equals(Semantics.revision(metadata)) ||
                metadata.has("lock") && !Semantics.current().equals(Semantics.revision(metadata.getAsJsonObject("lock"))))
            throw new IllegalArgumentException("IR_SEMANTICS metadata");
        if(level<2 && (!archive.has("frame") || !archive.has("context")))throw new IllegalArgumentException("IR_MISSING frame/context");
        var operations=archive.getAsJsonArray("operations");
        for(int i=0;i<operations.size();i++) {
            var operation=operations.get(i).getAsJsonObject();
            if(!operation.has("ordinal") || operation.get("ordinal").getAsInt()!=i)
                throw new IllegalArgumentException("IR_OPERATION_ORDER "+i);
        }
        if(level==1)checkLogic(archive.getAsJsonObject("frame"),new HashSet<>());
        if(level==2 && !streamedLayout) {
            if(!archive.has("stamps") || !archive.has("templates"))throw new IllegalArgumentException("IR_MISSING stamps/templates");
            var templates=archive.getAsJsonArray("templates");
            for(var entry:archive.getAsJsonArray("stamps")) {
                var stamp=entry.getAsJsonObject();
                int index=stamp.get("template").getAsInt();
                if(index<0 || index>=templates.size())throw new IllegalArgumentException("IR_TEMPLATE "+index);
            }
        }
        if(level==3 && !archive.has("cells"))throw new IllegalArgumentException("IR_MISSING cells");
        return stage;
    }

    private static void checkLogic(JsonObject frame,Set<String> receivers) {
        for(var child:frame.getAsJsonObject("children").entrySet())
            checkLogic(child.getValue().getAsJsonObject().getAsJsonObject("frame"),receivers);
        for(var row:frame.getAsJsonArray("edges")) {
            var edge=row.getAsJsonObject();
            if(!edge.has("sourcePin") || !edge.has("receiverPin"))
                throw new IllegalArgumentException("IR_UNBOUND_CONNECTION "+edge.get("from")+" -> "+edge.get("to"));
            String receiver=edge.get("receiverPin").getAsString();
            if(!receivers.add(receiver))throw new IllegalArgumentException("MULTI_DRIVER "+receiver);
        }
    }

    RslCompiler.Output build() {
        streaming=true;
        var results=run("layout");
        var layout=results.get("layout");
        if(packed==null)packed=PhysicalSlices.Layout.read(layout);
        try {
            var lowered=lowerPhysical(layout,expansion.profile,expansion.budget,packed);
            results.put("physical",lowered.header());
            var bp=lowered.blueprint();
            return new RslCompiler.Output(bp,new IrStages(results,packed,bp.cells(),localWrites));
        } catch(SyntaxError e) { throw e.atStage("physical"); }
    }

    Map<String,JsonObject> run(String until) {
        int end=stage(until);
        var results=new LinkedHashMap<String,JsonObject>();
        var current=snapshot("structure",null);
        results.put("structure",current);
        for(int next=1;next<=end;next++) {
            current=advance(next,current);
            results.put(STAGES.get(next),current);
        }
        return results;
    }

    static JsonObject resume(JsonObject archive,String until,WorkBudget budget) {
        int from=stage(check(archive)),to=stage(until);
        if(to<from)throw new IllegalArgumentException("IR_REWIND "+STAGES.get(from)+" -> "+until);
        if(to==from)return archive.deepCopy();
        budget.resume(Json.GSON.fromJson(archive.get("budget"),WorkBudget.Progress.class));
        var profile=IrState.profile(archive);
        if(from==2)return physical(archive,profile,budget);
        var saved=IrState.restore(archive,profile,budget);
        var pipeline=new IrPipeline(saved.expansion(),saved.root(),archive.get("designId").getAsString(),
                archive.getAsJsonObject("context"));
        var current=archive;
        for(int next=from+1;next<=to;next++)current=pipeline.advance(next,current);
        return current;
    }

    private JsonObject advance(int next,JsonObject previous) {
        try { return lower(next,previous); }
        catch(SyntaxError error) { throw error.atStage(STAGES.get(next)); }
    }

    private JsonObject lower(int next,JsonObject previous) {
        return switch(next) {
            case 1 -> {
                root.checkLogic(new LinkedHashMap<>());
                yield snapshot("logic",previous);
            }
            case 2 -> layout(previous);
            case 3 -> physical(previous,expansion.profile,expansion.budget);
            default -> throw new IllegalArgumentException("IR_STAGE "+next);
        };
    }

    private JsonObject layout(JsonObject previous) {
        IncrementalLayout.prepare(previous);
        var attempt=this;
        try(var search=new ImplementationBacktrack()) {
            while(true) {
                try(var grids=new dev.rsl.logic.GridRoutes(IncrementalLayout.gridRoutes())) {
                    long charged=expansion.budget.count(WorkBudget.Kind.CANDIDATE);
                    var frame=attempt.root;
                    frame.lowerLayout();
                    var parts=frame.finishLayout();
                    var metrics=new dev.rsl.route.PlacementMetrics(parts,frame.cells.values(),"");
                    metrics.check(attempt.expansion.metadata,false);
                    search.report(attempt.expansion.metadata);
                    var result=attempt.snapshot("layout",previous);
                    grids.publish(result);
                    result.addProperty("candidateId",LayoutFrontier.candidateId());
                    result.addProperty("candidateCharged",LayoutFrontier.charged() || expansion.budget.count(WorkBudget.Kind.CANDIDATE)>charged);
                    result.add("parts",Json.GSON.toJsonTree(parts));
                    result.add("entities",Json.GSON.toJsonTree(frame.entities));
                    result.add("blockEntities",Json.GSON.toJsonTree(frame.blockEntities));
                    var table=PhysicalSlices.Layout.pack(frame.cells.values());
                    if(!streaming || IncrementalLayout.comparing())table.expand(result);
                    var selected=LayoutFrontier.selectLayout(previous,result,metrics,expansion.budget);
                    if(streaming && selected==result)packed=table;
                    return selected;
                } catch(SyntaxError failure) {
                    if(LayoutFrontier.replaying())throw failure;
                    search.advance(failure,expansion.budget);
                    var writes=localWrites.remove("logic");
                    if(writes!=null)previous.getAsJsonObject("frame").add("localWrites",Json.GSON.toJsonTree(writes));
                    var clean=IrState.restore(previous,expansion.profile,expansion.budget);
                    attempt=new IrPipeline(clean.expansion(),clean.root(),design,context);
                }
            }
        }
    }

    private JsonObject snapshot(String stage,JsonObject previous) {
        var e=expansion;
        var result=obj("format",FORMAT,"stage",stage,"irId",Json.id("ir"),"designId",design,
                "entry",e.definitions.name(root.decl),"name",root.decl.name(),"profileId",e.profile.id(),
                "instances",e.instances,"operations",e.operations,"placements",e.placements,"networks",e.networks,
                "dimensions",e.dimensions,"links",e.links,"anchors",e.anchors,"ports",root.ports.values(),
                "metadata",e.metadata,"unchecked",e.unchecked,"budget",e.budget.progress());
        Semantics.stamp(result);
        if(previous!=null)link(result,previous);
        if(!stage.equals("layout")) {
            result.add("context",context.deepCopy());
            boolean defer=streaming && root.pieces.isEmpty() && !root.cells.isEmpty() &&
                    !root.unresolved && !root.layout && !root.selecting && !root.logic;
            if(defer)localWrites.put(stage,List.copyOf(root.cells.values()));
            result.add("frame",IrState.capture(e,root,defer));
        }
        result.addProperty("catalog",IrState.profile(e.profile));
        return result;
    }

    private static void link(JsonObject result,JsonObject previous) {
        var lineage=previous.has("lineage")?previous.getAsJsonArray("lineage").deepCopy():new JsonArray();
        var reference=reference(previous);
        lineage.add(reference);
        result.add("previous",reference);
        result.add("lineage",lineage);
        for(String key:List.of("revision","rootJobId"))
            if(previous.has(key))result.add(key,previous.get(key));
    }

    private static JsonObject reference(JsonObject previous) {
        return obj("stage",previous.get("stage"),"irId",previous.get("irId"),"designId",previous.get("designId"));
    }

    /** The layout holds selected templates and ordered placements, not a materialized blueprint. */
    record Template(String part,String block,Map<String,String> state,String owner,Map<String,Blueprint.Source> sources) {}
    record Stamp(int template,Pos at) {}

    private static Set<SpatialRules.ExternalSupport> externalSupports(JsonObject layout,TargetProfile profile,
                                                                           List<Blueprint.Cell> cells) {
        var declared=layout.getAsJsonObject("metadata").getAsJsonArray("supportFaces");
        if(declared==null || declared.isEmpty())return Set.of();
        var parts=new HashMap<String,Blueprint.Part>();
        for(var part:Json.GSON.fromJson(layout.get("parts"),Blueprint.Part[].class))parts.put(part.id(),part);
        var placed=new HashMap<Expansion.Address,Blueprint.Cell>();
        for(var cell:cells)placed.put(new Expansion.Address(cell.part(),cell.pos()),cell);
        var fixtures=new HashSet<SpatialRules.ExternalSupport>();
        for(var entry:declared) {
            var row=entry.getAsJsonObject();
            var face=Json.GSON.fromJson(row,SpatialRules.ExternalSupport.class);
            var part=parts.get(face.part());
            var at=placed.get(new Expansion.Address(face.part(),face.pos()));
            var offset=Pos.dir(row.get("face").getAsString());
            String error=null;
            if(at==null || !face.pos().add(offset).equals(face.outside()) || !SpatialRules.needsSupport(profile,at,offset))
                error="指定安装格不依赖该支撑面";
            else if(placed.containsKey(new Expansion.Address(face.part(),face.outside()))
                    || dev.rsl.space.Region.box(part.min(),part.max()).contains(face.outside()))
                error="独测夹具不能补齐或替换初装边界内的支撑";
            if(error!=null)throw new SyntaxError(Json.GSON.fromJson(row.get("source"),Ast.Span.class),
                    "SUPPORT_FACE "+face.part()+"/"+face.pos().key()+" "+offset.axis()+" "+error).atStage("physical");
            fixtures.add(face);
        }
        return fixtures;
    }

    private record Physical(JsonObject header,Blueprint blueprint) {}

    private static JsonObject physical(JsonObject layout,TargetProfile profile,WorkBudget budget) {
        var lowered=lowerPhysical(layout,profile,budget,PhysicalSlices.Layout.read(layout));
        var result=lowered.header();
        result.add("cells",Json.GSON.toJsonTree(lowered.blueprint().cells()));
        return result;
    }

    private static Physical lowerPhysical(JsonObject layout,TargetProfile profile,WorkBudget budget,
                                          PhysicalSlices.Layout packed) {
        var reuse=IncrementalLayout.plan(layout,packed,budget);
        var product=PhysicalSlices.materialize(packed,reuse,budget,layout.get("entry").getAsString(),Semantics.isV4());
        var cells=product.cells();
        var installation=layout.getAsJsonObject("metadata").getAsJsonArray("installation");
        if(installation!=null)for(var record:installation) {
            var row=record.getAsJsonObject();
            if(row.get("unknown").getAsBoolean())continue;
            String where=row.get("part").getAsString()+"/"+Json.GSON.fromJson(row.get("pos"),Pos.class).key();
            throw new SyntaxError(Json.GSON.fromJson(row.get("source"),Ast.Span.class),
                    "ORIENTATION "+row.get("owner").getAsString()+" "+where+" "+row.get("message").getAsString()).atStage("physical");
        }
        var issue=SpatialRules.validateStructure(profile,cells,externalSupports(layout,profile,cells));
        if(issue!=null) {
            var cell=issue.cell();
            String detail=issue.code()+" "+cell.part()+" "+cell.pos().key()+" "+cell.block()+" "+issue.detail();
            var src=cell.origin();
            if(src==null)throw new IllegalArgumentException(detail);
            throw new SyntaxError(new Ast.Span(src.file(),src.start(),src.end(),src.line(),src.column(),
                    src.line(),src.column()+src.end()-src.start()),detail).atStage("physical");
        }
        var result=new JsonObject();
        for(var field:layout.entrySet())if(!Set.of("templates","stamps","metadata","gridRoutes","reusedGrids").contains(field.getKey()))
            result.add(field.getKey(),field.getValue().deepCopy());
        result.addProperty("stage","physical");
        result.addProperty("irId",Json.id("ir"));
        link(result,layout);
        if(Semantics.isV4())result.add("materialization",product.scheduling());
        var metadata=layout.getAsJsonObject("metadata").deepCopy();
        result.add("metadata",metadata);
        collectUnchecked(profile,cells,metadata);
        var networkAudit=dev.rsl.route.PhysicalNetworks.inspect(cells,metadata,budget);
        if(!networkAudit.getAsJsonArray("manualWires").isEmpty() || !networkAudit.getAsJsonArray("automaticSignals").isEmpty())
            metadata.add("networkAudit",networkAudit);
        if(reuse.report()!=null)metadata.add("incremental",reuse.report());
        new dev.rsl.route.PlacementMetrics(List.of(Json.GSON.fromJson(layout.get("parts"),Blueprint.Part[].class)),
                cells,"").check(metadata,true);
        result.add("unchecked",metadata.get("unchecked"));
        var generation=metadata.getAsJsonObject("generation");
        if(generation!=null) {
            generation.addProperty("method",metadata.has("implementations")?"implementation-selection":
                    metadata.has("crossbar")?"crossbar":metadata.has("layout") || metadata.has("partLayouts")?"layout":
                    metadata.has("logic")?"synthesis":"fixed");
            if(metadata.has("implementations"))generation.add("implementations",metadata.get("implementations"));
        }
        var blueprint=new Blueprint(result.get("candidateId").getAsString(),result.get("designId").getAsString(),
                result.get("profileId").getAsString(),result.get("name").getAsString(),
                List.of(Json.GSON.fromJson(result.get("parts"),Blueprint.Part[].class)),cells,
                List.of(Json.GSON.fromJson(result.get("ports"),Blueprint.Port[].class)),
                List.of(Json.GSON.fromJson(result.get("entities"),JsonObject[].class)),
                List.of(Json.GSON.fromJson(result.get("blockEntities"),JsonObject[].class)),metadata);
        Semantics.requireCurrent(blueprint,null);
        metadata.add("capabilities",profile.capabilities(blueprint));
        if(!layout.get("candidateCharged").getAsBoolean())
            budget.spend(WorkBudget.Kind.CANDIDATE,"physical "+layout.get("entry").getAsString());
        result.addProperty("candidateCharged",true);
        result.add("budget",Json.GSON.toJsonTree(budget.progress()));
        return new Physical(result,blueprint);
    }

    static Blueprint materialize(JsonObject archive) {
        if(!check(archive).equals("physical"))throw new IllegalArgumentException("IR_STAGE 请先继续到 physical");
        var blueprint=Json.GSON.fromJson(archive,Blueprint.class);
        Semantics.requireCurrent(blueprint,null);
        return blueprint;
    }

    private static void collectUnchecked(TargetProfile profile,List<Blueprint.Cell> cells,JsonObject metadata) {
        var checks=new LinkedHashMap<String,JsonObject>();
        var unchecked=new LinkedHashSet<String>();
        for(var block:metadata.getAsJsonArray("unchecked"))unchecked.add(block.getAsString());
        if(metadata.has("installation"))for(var record:metadata.getAsJsonArray("installation")) {
            var row=record.getAsJsonObject();
            var check=row.deepCopy();
            unchecked.add(row.get("block").getAsString());
            String key=row.get("part")+"/"+row.get("owner")+"/"+row.get("pos")+"/transform";
            check.addProperty("id",id("requirement",key));
            check.addProperty("operation","transform");
            check.addProperty("scope","IMPLEMENTATION");
            check.addProperty("instance",row.get("owner").getAsString());
            check.addProperty("rule","UNSUPPORTED");
            check.addProperty("status","UNKNOWN");
            check.addProperty("count",1);
            checks.put(key,check);
        }
        for(var cell:cells) {
            if(!cell.material())continue;
            for(String operation:List.of("support","behavior")) {
                var rule=profile.rule(cell.block(),operation);
                if(rule==TargetProfile.Rule.STATIC || operation.equals("behavior") && rule==TargetProfile.Rule.WORLD)continue;
                unchecked.add(cell.block());
                String key=cell.part()+"/"+cell.owner()+"/"+cell.block()+"."+operation;
                var check=checks.computeIfAbsent(key,k->obj("block",cell.block(),"operation",operation,
                        "rule",rule,"part",cell.part(),"position",cell.pos(),"instance",cell.owner(),"owner",cell.owner(),
                        "source",cell.origin(),"count",0,"scope","IMPLEMENTATION","status","UNKNOWN","id",id("requirement",k)));
                check.addProperty("count",check.get("count").getAsInt()+1);
            }
        }
        if(!metadata.has("pendingChecks"))metadata.add("pendingChecks",new JsonArray());
        checks.values().forEach(check->{
            metadata.getAsJsonArray("pendingChecks").add(check);
            metadata.getAsJsonArray("obligations").add(check);
        });
        metadata.add("unchecked",Json.GSON.toJsonTree(unchecked));
    }
}

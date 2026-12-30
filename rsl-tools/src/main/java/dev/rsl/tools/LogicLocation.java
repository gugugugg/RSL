package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.bridge.ReadTools;
import dev.rsl.core.*;
import dev.rsl.tools.LogicBindings.*;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

/** Read frozen declaration-to-stage associations and actual, already transformed section cells. */
public final class LogicLocation {
    private LogicLocation() {}
    private static final Set<String> KEYS=Set.of("project","blueprint","candidateId","view","partId","pos",
            "instance","symbol","symbolRef","word","bit","offset","limit","pageRef");

    public static JsonObject read(JsonObject args)throws IOException {
        if(!"logic".equals(str(args,"view","")))throw new IllegalArgumentException("INVALID_VIEW source_locate 只支持 view=logic");
        for(String key:args.keySet())if(!KEYS.contains(key))
            throw new IllegalArgumentException("SELECTOR_CONFLICT "+key+" 不能用于逻辑来源");
        if(args.has("candidateId")==args.has("blueprint"))
            throw new IllegalArgumentException("SELECTOR_CONFLICT 请用 blueprint 或 candidateId 选择一个候选");
        String part=string(args,"partId",false);
        Pos pos=null;
        String instance=null;
        if(args.has("pos")) {
            for(String key:List.of("instance","symbol","symbolRef","word","bit"))if(args.has(key))
                throw new IllegalArgumentException("SELECTOR_CONFLICT pos 是机器坐标，不能与 "+key+" 一起选择");
            try { pos=ReadTools.position(args.get("pos")); }
            catch(RuntimeException invalid) { throw new IllegalArgumentException("INVALID_POSITION pos 需要三个整数坐标"); }
        } else {
            instance=string(args,"instance",true);
            if(args.has("symbol")==args.has("symbolRef"))
                throw new IllegalArgumentException("SELECTOR_CONFLICT 请用 symbol 或 symbolRef 选择一个声明");
            string(args,args.has("symbol")?"symbol":"symbolRef",false);
        }
        Integer word=integer(args,"word",null),bit=integer(args,"bit",null);
        Path root=Acceptance.root(obj("project",string(args,"project",false)),null).toRealPath();
        String requested=string(args,args.has("candidateId")?"candidateId":"blueprint",false);
        boolean byId=args.has("candidateId") || requested.matches("[a-zA-Z0-9_-]+") && !Files.exists(Path.of(requested));
        Path selected=byId?Acceptance.lookup(root,"candidates",requested):Path.of(requested);
        if(selected==null || !Files.isRegularFile(selected))throw new IOException("MISSING_CANDIDATE "+requested);
        Path file=selected.toRealPath();
        String stamp=RunIndex.stamp(file);
        try(var archive=BlueprintIO.open(file)) {
            var manifest=archive.manifest();
            if(byId && !manifest.candidateId().equals(requested))
                throw new IllegalArgumentException("CANDIDATE_MISMATCH "+requested);
            verifyOwner(root,file,manifest.candidateId());
            if(manifest.parts().stream().noneMatch(p->part.equals(p.id())))throw new IllegalArgumentException("UNKNOWN_PART "+part);
            var binding=RunIndex.id("logic",root+"\n"+file+"\n"+stamp+"\n"+manifest.candidateId()+"\n"+manifest.designId());
            var result=obj("view","logic","viewVersion",1,"candidateId",manifest.candidateId(),"designId",manifest.designId(),
                    "profileId",manifest.profileId(),"semanticRevision",manifest.semanticRevision(),"partId",part,
                    "coordinateSpace","machine","sourceStatus","KNOWN");
            var filter=obj("partId",part,"pos",pos,"instance",instance,"symbol",args.get("symbol"),
                    "symbolRef",args.get("symbolRef"),"word",word,"bit",bit);
            var page=new Page(args,result,binding,filter);
            var templates=templates(manifest,part,instance,binding);
            if(pos!=null) {
                var location=pos;
                var cell=archive.readSection(part,BlueprintIO.sectionOf(pos)).cells().stream()
                        .filter(c->c.pos().equals(location)).findFirst()
                        .orElseThrow(()->new IllegalArgumentException("UNKNOWN_CELL "+part+" "+args.get("pos")));
                result.add("machinePos",Json.GSON.toJsonTree(pos));
                result.add("cell",Json.GSON.toJsonTree(cell));
                result.add("sources",Json.GSON.toJsonTree(cell.sources()));
                if(cell.origin()!=null)result.add("source",Json.GSON.toJsonTree(cell.origin()));
                var shared=sharedSources(manifest.metadata(),part);
                for(var template:templates) {
                    template.index(null);
                    var scan=new Scan(template,page,shared);
                    scan.visit(cell);
                }
                if(page.count==0)missing(result);
            } else {
                result.addProperty("instance",instance);
                if(templates.isEmpty()) {
                    if(args.has("symbolRef"))throw new IllegalArgumentException("REFERENCE_MISMATCH 声明不属于所选候选与实例");
                    missing(result);
                } else forward(args,word,bit,archive,manifest,templates,page);
            }
            if(!stamp.equals(RunIndex.stamp(file)))throw new IllegalArgumentException("STALE_PAGE 原件已变化，请重新选择");
            return page.finish();
        }
    }

    private static void verifyOwner(Path root,Path file,String candidate)throws IOException {
        Path owner=file.getParent();
        while(owner!=null && !Files.isRegularFile(owner.resolve("rsl.toml")))owner=owner.getParent();
        if(owner!=null && !owner.equals(root))throw new IllegalArgumentException("PROJECT_MISMATCH 蓝图属于另一工程");
        if(!file.startsWith(root)) {
            Path registered=Acceptance.lookup(root,"candidates",candidate);
            if(registered==null || !Files.isSameFile(file,registered))
                throw new IllegalArgumentException("PROJECT_MISMATCH 所选工程未登记该候选");
        }
    }

    private static void missing(JsonObject result) {
        result.addProperty("sourceStatus","NOT_RECORDED");
        result.addProperty("reason","未记录逻辑来源");
    }

    private static List<LogicBindings> templates(BlueprintIO.Manifest manifest,String part,String selected,String binding) {
        var metadata=manifest.metadata();
        var result=new ArrayList<LogicBindings>();
        if(!metadata.has("logicTemplates"))return result;
        var instances=new LinkedHashMap<String,JsonObject>();
        var traces=metadata.getAsJsonObject("traceData");
        if(traces!=null && traces.has("instances"))for(var item:traces.getAsJsonArray("instances")) {
            var row=item.getAsJsonObject();
            instances.put(str(row,"path",""),row);
        }
        var sections=metadata.getAsJsonObject("partBindings");
        for(var entry:metadata.getAsJsonArray("logicTemplates")) {
            var template=entry.getAsJsonObject();
            if(!template.has("origins"))continue;
            var origins=template.getAsJsonObject("origins");
            if(!origins.has("instance") || !origins.has("partId"))continue;
            String instance=origins.get("instance").getAsString();
            if(selected!=null && !selected.equals(instance))continue;
            String local=origins.get("partId").getAsString();
            boolean belongs=part.equals(local);
            if(sections!=null && sections.has(part)) {
                belongs=false;
                for(var mapping:sections.getAsJsonObject(part).getAsJsonArray("mappings")) {
                    var row=mapping.getAsJsonObject();
                    if(instance.equals(str(row,"path","")) && local.equals(str(row,"sourcePart",""))) {
                        belongs=true;
                        break;
                    }
                }
            }
            if(!belongs) {
                if(selected!=null)throw new IllegalArgumentException("PART_MISMATCH "+instance+" 不属于 "+part);
                continue;
            }
            result.add(new LogicBindings(template,instance,part,manifest.candidateId(),binding,instances.get(instance)));
        }
        if(selected!=null && result.isEmpty() && !instances.isEmpty() && !instances.containsKey(selected))
            throw new IllegalArgumentException("UNKNOWN_INSTANCE "+selected);
        return result;
    }

    private static void forward(JsonObject args,Integer word,Integer bit,BlueprintIO.Reader archive,BlueprintIO.Manifest manifest,
                                List<LogicBindings> templates,Page page)throws IOException {
        var result=page.result;
        var matches=new LinkedHashMap<Name,LogicBindings>();
        for(var template:templates)for(var name:template.names) {
            if(args.has("symbolRef")?name.ref().equals(require(args,"symbolRef")):
                    name.symbol().name().equals(require(args,"symbol")))matches.put(name,template);
        }
        if(matches.isEmpty())throw new IllegalArgumentException(args.has("symbolRef")?
                "REFERENCE_MISMATCH 声明不属于所选候选与实例":"UNKNOWN_SYMBOL "+require(args,"symbol"));
        if(matches.size()>1) {
            result.addProperty("sourceStatus","AMBIGUOUS");
            result.addProperty("reason","同名声明请用 symbolRef 唯一选择");
            matches.forEach((name,template)->{ if(page.include())page.items.add(template.describe(name)); });
            return;
        }
        var name=matches.keySet().iterator().next();
        var template=matches.get(name);
        var lanes=template.select(name,word,bit);
        result.add("declaration",template.describe(name));
        result.addProperty("selectedBits",lanes.size());
        template.dependencies(lanes,result);
        template.index(lanes);
        var scan=new Scan(template,page,sharedSources(manifest.metadata(),template.part));
        if(lanes.stream().anyMatch(l->!l.folded())) {
            for(var section:manifest.sections())if(section.partId().equals(template.part) && section.blocks()!=null)
                for(var cell:archive.readSection(template.part,section.section()).cells())scan.visit(cell);
        }
        result.addProperty("physicalCells",scan.cells);
        for(var lane:lanes)if(!scan.found.contains(lane) && page.include()) {
            var row=template.describe(lane);
            row.addProperty("role","combinational");
            if(lane.folded()) {
                row.addProperty("noCellReason","CONSTANT_FOLDED");
                if(lane.replacement()!=null)row.addProperty("replacement",lane.replacement());
            } else row.addProperty("noCellReason","NO_PHYSICAL_STAGE");
            page.items.add(row);
        }
    }

    private static Map<Pos,Set<Blueprint.Source>> sharedSources(JsonObject metadata,String part) {
        if(!metadata.has("shared"))return Map.of();
        var shared=new LinkedHashMap<Pos,Set<Blueprint.Source>>();
        for(var element:metadata.getAsJsonArray("shared")) {
            var row=element.getAsJsonObject();
            if(!part.equals(str(row,"part","")) || !row.has("sources"))continue;
            var at=Json.GSON.fromJson(row.get("pos"),Pos.class);
            for(var source:row.getAsJsonArray("sources"))if(source.getAsJsonObject().has("block"))
                shared.computeIfAbsent(at,k->new LinkedHashSet<>()).add(
                        Json.GSON.fromJson(source.getAsJsonObject().get("block"),Blueprint.Source.class));
        }
        return shared;
    }

    /** Materialize a response only for the requested page. Never retain the full candidate. */
    private static final class Scan {
        final LogicBindings template;
        final Page page;
        final Map<Pos,Set<Blueprint.Source>> shared;
        final Map<Blueprint.Source,List<Hit>> matches=new HashMap<>();
        final Set<Lane> found=Collections.newSetFromMap(new IdentityHashMap<>());
        int cells;
        Scan(LogicBindings template,Page page,Map<Pos,Set<Blueprint.Source>> shared) {
            this.template=template;
            this.page=page;
            this.shared=shared;
        }
        void visit(Blueprint.Cell cell) {
            var sources=shared.get(cell.pos());
            boolean hit=visit(cell,cell.origin());
            if(sources!=null)for(var source:sources)if(!source.equals(cell.origin()))hit|=visit(cell,source);
            if(hit)cells++;
        }
        boolean visit(Blueprint.Cell cell,Blueprint.Source source) {
            if(source==null || !source.reason().startsWith("logic."))return false;
            var hits=matches.computeIfAbsent(source,template::resolve);
            if(hits.isEmpty())return false;
            String physical=switch(cell.block()) {
                case "minecraft:stone","minecraft:glass" -> "support";
                case "minecraft:redstone_wire","minecraft:repeater" -> "wire";
                case "minecraft:redstone_block" -> "constant";
                default -> cell.block().endsWith("_bulb")?"storage":"gate";
            };
            for(var hit:hits) {
                var use=hit.use();
                if(use.direct())found.add(use.lane());
                String role=switch(hit.stage()) {
                    case "clock.rising","clock.compensate","register.inhibit","toggle.ifSet","toggle.ifCarry" -> "enable";
                    default -> use.role();
                };
                page.add(physical,role,cell,hit);
                if(page.include()) {
                    var row=template.describe(use.lane());
                    row.addProperty("role",role);
                    row.addProperty("physical",physical);
                    row.addProperty("direct",use.direct());
                    row.addProperty("network",hit.path());
                    row.addProperty("stage",hit.stage());
                    row.addProperty("physicalNode",use.node());
                    row.addProperty("block",cell.block());
                    row.add("machinePos",Json.GSON.toJsonTree(cell.pos()));
                    row.add("physicalSource",Json.GSON.toJsonTree(source));
                    page.items.add(row);
                }
            }
            return true;
        }
    }

    private static final class Page {
        final int offset,limit;
        final JsonObject result,first=new JsonObject(),firstByRole=new JsonObject();
        final JsonArray items=new JsonArray();
        final Map<String,Integer> counts=new LinkedHashMap<>();
        int count,direct;
        Page(JsonObject args,JsonObject result,String binding,JsonObject filter) {
            this.result=result;
            offset=integer(args,"offset",0);
            limit=integer(args,"limit",20);
            if(limit==0)throw new IllegalArgumentException("INVALID_PAGE limit 须为正整数");
            String ref=RunIndex.id("page","logic/1/section-cell-direct\n"+binding+"\n"+filter+"\n"+limit);
            if(args.has("pageRef")?!ref.equals(string(args,"pageRef",false)):offset!=0)
                throw new IllegalArgumentException("STALE_PAGE 请重新选择候选、筛选与页长");
            result.addProperty("pageRef",ref);
        }
        boolean include() { return count++>=offset && items.size()<limit; }
        void add(String physical,String role,Blueprint.Cell cell,Hit hit) {
            counts.merge(physical,1,Integer::sum);
            var use=hit.use();
            if(use.direct())direct++;
            boolean sample=!first.has(physical) || use.direct() && !first.getAsJsonObject(physical).get("direct").getAsBoolean();
            boolean roleSample=!firstByRole.has(role) || (physical.equals("gate") || physical.equals("storage")) &&
                    !Set.of("gate","storage").contains(firstByRole.getAsJsonObject(role).get("physical").getAsString());
            if(sample || roleSample) {
                var point=obj("machinePos",cell.pos(),"block",cell.block(),"network",hit.path(),"physical",physical,
                        "role",role,"stage",hit.stage(),"direct",use.direct(),"physicalNode",use.node());
                if(sample)first.add(physical,point);
                if(roleSample)firstByRole.add(role,point);
            }
        }
        JsonObject finish() {
            if(offset>count)throw new IllegalArgumentException("INVALID_PAGE offset 超出结果范围");
            result.addProperty("total",count);
            result.addProperty("offset",offset);
            result.addProperty("limit",limit);
            result.addProperty("returned",items.size());
            result.add("next",offset+items.size()<count?new JsonPrimitive(offset+items.size()):JsonNull.INSTANCE);
            result.add("items",items);
            if(!counts.isEmpty()) {
                result.add("relationCounts",Json.GSON.toJsonTree(counts));
                result.addProperty("directRelations",direct);
                result.add("firstByPhysical",first);
                result.add("firstByRole",firstByRole);
            }
            return result;
        }
    }

    private static String string(JsonObject args,String key,boolean empty) {
        var raw=args.get(key);
        if(raw==null || !raw.isJsonPrimitive() || !raw.getAsJsonPrimitive().isString() ||
                !empty && raw.getAsString().isBlank())throw new IllegalArgumentException("INVALID_SELECTOR "+key+" 需要字符串");
        return raw.getAsString();
    }

    private static Integer integer(JsonObject args,String key,Integer fallback) {
        if(!args.has(key))return fallback;
        try {
            var raw=args.getAsJsonPrimitive(key);
            if(!raw.isNumber())throw new IllegalArgumentException();
            int value=raw.getAsBigDecimal().intValueExact();
            if(value>=0)return value;
        } catch(RuntimeException ignored) {}
        throw new IllegalArgumentException("INVALID_SELECTOR "+key+" 需要非负整数");
    }
}

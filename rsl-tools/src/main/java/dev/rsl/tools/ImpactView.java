package dev.rsl.tools;

import com.google.gson.*;
import com.google.gson.stream.JsonReader;
import dev.rsl.compiler.IrFiles;
import dev.rsl.compiler.RslCompiler;
import dev.rsl.core.*;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

/** Read-only comparison. A dependency path is not a record of work performed by the compiler. */
final class ImpactView {
    private static final Set<String> KEYS=Set.of("project","parent","child","view","spec","role","pageRef","offset","limit");
    private static final String POST="POSTHOC", RECEIPT="BUILD_RECEIPT";
    private final JsonObject result=obj("view","impact","viewVersion",1);
    private final JsonArray items=new JsonArray();
    private final JsonObject first=new JsonObject();
    private final Map<String,Integer> counts=new LinkedHashMap<>();
    private final int offset,limit;
    private final Set<String> affectedPorts=new TreeSet<>(), affectedOwners=new HashSet<>();
    private final Map<String,Integer> firstOffset=new LinkedHashMap<>();
    private int total;

    static JsonObject read(JsonObject args)throws IOException {
        if(!"impact".equals(str(args,"view","")))throw new IllegalArgumentException("INVALID_VIEW design_diff 只支持 view=impact");
        for(var key:args.keySet())if(!KEYS.contains(key))throw new IllegalArgumentException("SELECTOR_CONFLICT impact "+key);
        if(args.has("role")&&!args.has("spec"))throw new IllegalArgumentException("SELECTOR_CONFLICT role 需要 spec");
        return new ImpactView(args).compare(args);
    }

    private ImpactView(JsonObject args) {
        offset=number(args,"offset",0);
        limit=number(args,"limit",20);
        if(limit==0)throw new IllegalArgumentException("INVALID_PAGE limit 须为正整数");
        for(String kind:List.of("direct","transitive","unknown","physical","recompute","trial"))counts.put(kind,0);
    }

    private static int number(JsonObject args,String key,int fallback) {
        if(!args.has(key))return fallback;
        var value=args.get(key);
        if(value.isJsonPrimitive()&&value.getAsJsonPrimitive().isNumber()&&value.getAsString().matches("[0-9]+"))
            try{return Integer.parseInt(value.getAsString());}catch(NumberFormatException ignored){}
        throw new IllegalArgumentException("INVALID_PAGE "+key+" 须为非负整数");
    }

    private static String text(JsonObject args,String key) {
        var value=args.get(key);
        if(value==null||!value.isJsonPrimitive()||!value.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException("INVALID_SELECTOR "+key);
        return require(args,key);
    }

    private static void owner(Path root,Path file,String id)throws IOException {
        Path project=file.getParent();
        while(project!=null&&!Files.isRegularFile(project.resolve("rsl.toml")))project=project.getParent();
        if(project!=null&&!project.equals(root))throw new IllegalArgumentException("PROJECT_MISMATCH 蓝图属于另一工程");
        if(!file.startsWith(root)) {
            Path saved=Acceptance.lookup(root,"candidates",id);
            if(saved==null||!Files.isSameFile(file,saved))throw new IllegalArgumentException("PROJECT_MISMATCH 所选工程未登记该候选");
        }
    }

    private static String stamp(List<Path> sources)throws IOException {
        var out=new StringBuilder();
        for(Path file:sources)out.append(file).append('=').append(RunIndex.stamp(file)).append('\n');
        return out.toString();
    }

    private static JsonObject identity(Path file,BlueprintIO.Manifest m) {
        return obj("blueprint",file.toString(),"candidateId",m.candidateId(),"designId",m.designId(),
                "profileId",m.profileId(),"semanticRevision",m.semanticRevision(),"revision",m.metadata().get("revision"),
                "entry",m.metadata().get("entry"),"cells",m.cellCount(),
                "buildParentCandidateId",m.metadata().get("parentCandidateId"));
    }

    private JsonObject compare(JsonObject args)throws IOException {
        Path root=Acceptance.root(obj("project",text(args,"project")),null).toRealPath();
        Path parent=path(args,"parent").toRealPath(),child=path(args,"child").toRealPath();
        var sources=new ArrayList<Path>();
        for(Path file:List.of(parent,child)) {
            sources.add(file);
            sources.add(sidecars(file).resolve("ir/logic.json"));
            sources.add(sidecars(file).resolve("ir/physical.json"));
            sources.add(sidecars(file).resolve("ir/physical.json.gz"));
        }
        sources.add(sidecars(child).resolve("compile.json"));
        String spec=args.has("spec")?text(args,"spec"):null;
        String role=args.has("role")?text(args,"role"):null;
        if(spec!=null) {
            Path selected=spec.matches("[a-zA-Z0-9_-]+")?Acceptance.indexDirectory(root,"specs").resolve(spec+".json"):path(args,"spec");
            sources.add(selected);
            sources.add(selected.resolveSibling("acceptance.json"));
        }
        String before=stamp(sources);
        try(var left=open(parent,true);var right=open(child,false)) {
            var a=left.manifest();
            var b=right.manifest();
            owner(root,parent,a.candidateId());
            owner(root,child,b.candidateId());
            result.add("parent",identity(parent,a));
            result.add("child",identity(child,b));
            var binding=obj("view","impact/1/inputs-ir-section-trial-build","project",root.toString(),
                    "parent",result.get("parent"),"child",result.get("child"),"spec",spec,"role",role,"limit",limit);
            String ref=RunIndex.id("page",binding+"\n"+before);
            if(args.has("pageRef")?!ref.equals(text(args,"pageRef")):offset!=0)
                throw new IllegalArgumentException("STALE_PAGE 请重新选择父子候选、规格、角色与页长");
            result.addProperty("pageRef",ref);
            inputs(a,b);
            dependencies(parent,a,child,b);
            var group=spec==null?null:Acceptance.frozen(obj("spec",spec),root,null);
            var contract=physical(left,right,group);
            if(group!=null) {
                var inc=object(b.metadata(),"incremental");
                if(a.candidateId().equals(str(inc,"parentCandidateId",null))) {
                    var routes=object(inc,"routes");
                    for(String kind:List.of("rerouted","removed"))
                        for(var net:array(routes,kind))affectedPorts.add(net.getAsString());
                }
                regression(root,child,spec,role,group,contract);
            }
            receipt(a,b,child);
        }
        if(!before.equals(stamp(sources)))throw new IOException("STALE_PAGE 查询期间原件已变化");
        result.add("counts",Json.GSON.toJsonTree(counts));
        result.add("first",first);
        result.add("firstOffset",Json.GSON.toJsonTree(firstOffset));
        result.addProperty("total",total);
        result.addProperty("offset",offset);
        result.addProperty("limit",limit);
        result.addProperty("returned",items.size());
        result.add("next",offset+items.size()<total?new JsonPrimitive(offset+items.size()):JsonNull.INSTANCE);
        result.add("items",items);
        return result;
    }

    // Reader owns a fresh, in-memory manifest. Drop large, unused graph replicas before opening the
    // second archive. Section reads use the zip index only. Neither archive nor any sidecar is written.
    private static BlueprintIO.Reader open(Path file,boolean parent)throws IOException {
        var reader=BlueprintIO.open(file);
        try {
            var metadata=reader.manifest().metadata();
            for(String field:List.of("logicTemplates","logic","logicContracts","logicDependencies","layout","networkAudit","spaceUsage"))
                metadata.remove(field);
            if(parent)metadata.remove("incremental");
            return reader;
        } catch(IOException|RuntimeException failure) {
            reader.close();
            throw failure;
        }
    }

    // Only the current page and one example per category stay resident, even with cell-level invalidations.
    private boolean wanted(String kind) {
        counts.merge(kind,1,Integer::sum);
        return total++>=offset&&items.size()<limit || !first.has(kind);
    }

    private JsonObject row(String kind,String start,String dependency,String target,String reason,String evidence,String source,String coverage) {
        var item=obj("kind",kind,"start",start,"dependency",dependency,"target",target,"reason",reason,
                "evidence",evidence,"source",source,"coverage",coverage);
        if(!first.has(kind)) {
            first.add(kind,item);
            firstOffset.put(kind,total-1);
        }
        if(total>offset&&items.size()<limit)items.add(item);
        return item;
    }

    private void unknown(String start,String target,String reason,String source) {
        if(wanted("unknown"))row("unknown",start,"unresolved",target,reason,POST,source,"没有记录不能认定未受影响");
    }

    private static JsonObject object(JsonObject data,String name) {
        return data.has(name)&&data.get(name).isJsonObject()?data.getAsJsonObject(name):new JsonObject();
    }
    private static JsonArray array(JsonObject data,String name) {
        return data.has(name)&&data.get(name).isJsonArray()?data.getAsJsonArray(name):new JsonArray();
    }

    private void inputs(BlueprintIO.Manifest a,BlueprintIO.Manifest b) {
        var x=a.metadata();
        var y=b.metadata();
        for(String field:List.of("sourceRevisions","parameters")) {
            var left=object(x,field);
            var right=object(y,field);
            var keys=new TreeSet<>(left.keySet());
            keys.addAll(right.keySet());
            for(String key:keys)difference(field,key,left.get(key),right.get(key));
        }
        for(String field:List.of("entry","profileId","compilerBuild","semanticRevision","lock","typeArguments","anchors","partBindings","targetRules","site"))
            difference(field,field,x.get(field),y.get(field));
        if(!a.parts().equals(b.parts()))difference("parts","bounds",Json.GSON.toJsonTree(a.parts()),Json.GSON.toJsonTree(b.parts()));
    }

    private void difference(String field,String name,JsonElement a,JsonElement b) {
        if(Objects.equals(a,b))return;
        if(a!=null&&b!=null&&a.isJsonArray()&&b.isJsonArray()) {
            var x=a.getAsJsonArray();
            var y=b.getAsJsonArray();
            for(int i=0;i<Math.max(x.size(),y.size());i++)
                difference(field,name+"["+i+"]",i<x.size()?x.get(i):null,i<y.size()?y.get(i):null);
            return;
        }
        if(wanted("direct")) {
            var item=row("direct",field,"archive-field",name,a==null?"added":b==null?"removed":"modified",POST,
                    "manifest.json/"+("parts".equals(field)?"":"metadata/")+field,"归档字段变化，单凭此项不能认定功能改变或实际重算");
            if(a!=null&&(a.isJsonPrimitive()||field.equals("parameters")))item.add("before",a);
            if(b!=null&&(b.isJsonPrimitive()||field.equals("parameters")))item.add("after",b);
        }
    }

    // Physical IR can contain hundreds of thousands of cell records. Only its lineage header is needed.
    private static JsonObject header(Path file,Set<String> fields)throws IOException {
        var out=new JsonObject();
        try(var reader=new JsonReader(IrFiles.reader(file))) {
            reader.beginObject();
            while(reader.hasNext()) {
                String key=reader.nextName();
                // Older physical archives put cells here and have no materialization counters.
                if(key.equals("cells")&&fields.contains("materialization")&&out.has("candidateId"))break;
                if(fields.contains(key))out.add(key,JsonParser.parseReader(reader));
                else reader.skipValue();
                if(out.size()==fields.size())break;
            }
        }
        return out;
    }

    private static boolean matches(BlueprintIO.Manifest m,JsonObject doc) {
        return m.designId().equals(str(doc,"designId",null))&&m.profileId().equals(str(doc,"profileId",null))&&
                Objects.equals(m.metadata().get("entry"),doc.get("entry"))&&Objects.equals(m.metadata().get("revision"),doc.get("revision"))&&
                Objects.equals(m.semanticRevision(),str(doc,"semanticRevision",null));
    }

    private record LinkedIr(JsonObject logic,JsonObject physical) {}

    private static LinkedIr logic(Path file,Path physicalFile,BlueprintIO.Manifest m)throws IOException {
        Path ir=sidecars(file).resolve("ir");
        var physical=header(physicalFile,Set.of("stage","designId","profileId","lineage","candidateId","budget","materialization"));
        var logic=Json.read(ir.resolve("logic.json"));
        if(!"physical".equals(str(physical,"stage",null))||!m.candidateId().equals(str(physical,"candidateId",null))||
                !m.designId().equals(str(physical,"designId",null))||!m.profileId().equals(str(physical,"profileId",null))||
                !matches(m,logic)||!"logic".equals(str(logic,"stage",null)))
            throw new IOException("IR_BINDING_MISMATCH "+m.candidateId());
        for(var element:array(physical,"lineage")) {
            var link=element.getAsJsonObject();
            if("logic".equals(str(link,"stage",null))&&m.designId().equals(str(link,"designId",null))&&
                    require(logic,"irId").equals(str(link,"irId",null)))return new LinkedIr(logic,physical);
        }
        throw new IOException("IR_LINEAGE_MISMATCH "+m.candidateId());
    }

    private void dependencies(Path parent,BlueprintIO.Manifest a,Path child,BlueprintIO.Manifest b) {
        Path leftFile=IrFiles.stored(sidecars(parent).resolve("ir/physical.json"));
        Path rightFile=IrFiles.stored(sidecars(child).resolve("ir/physical.json"));
        String source="ir/logic.json + ir/"+leftFile.getFileName()+"#lineage";
        if(!leftFile.getFileName().equals(rightFile.getFileName()))source+=" → ir/"+rightFile.getFileName()+"#lineage";
        JsonObject diff,oldLogic,newLogic;
        try {
            if(!Objects.equals(a.semanticRevision(),b.semanticRevision()))throw new IOException("SEMANTIC_REVISION_MISMATCH");
            try(var scope=Semantics.bind(b.semanticRevision())) {
                var left=logic(parent,leftFile,a);
                var right=logic(child,rightFile,b);
                oldLogic=left.logic();
                newLogic=right.logic();
                diff=RslCompiler.affected(oldLogic,newLogic);
                result.getAsJsonObject("parent").add("workSnapshot",workSnapshot(left.physical(),leftFile));
                result.getAsJsonObject("child").add("workSnapshot",workSnapshot(right.physical(),rightFile));
            }
        }catch(IOException|RuntimeException unavailable) {
            result.add("dependencies",obj("status","UNAVAILABLE","reason",unavailable.getMessage(),"source",source));
            unknown("logic","dependencies","缺少可核对的前后依赖材料 "+unavailable.getMessage(),source);
            return;
        }
        var causes=object(diff,"causes");
        var changed=array(diff,"changed");
        result.add("dependencies",obj("status","AVAILABLE","source",source,"scope",diff.get("scope"),
                "beforeIrId",oldLogic.get("irId"),"afterIrId",newLogic.get("irId"),
                "changed",changed.size(),"transitive",causes.size(),"affectedInstances",array(diff,"affectedInstances").size(),
                "affectedDrivers",array(diff,"affectedDrivers").size(),"requiresWholeMachineCheck",true));
        for(var entry:array(diff,"affectedInstances"))affectedOwners.add(entry.getAsString());
        for(var entry:array(diff,"affectedDrivers"))affectedPorts.add(entry.getAsString());
        declarations(oldLogic,newLogic);
        for(var entry:changed) {
            var change=entry.getAsJsonObject();
            String key=require(change,"key");
            if(wanted("direct")) {
                var item=row("direct",key,"logic-ir",key,require(change,"change"),POST,source,"归档中间表示变化，不证明实际执行了哪个构建步骤");
                for(String field:List.of("before","after")) {
                    var value=object(change,field);
                    var summary=new JsonObject();
                    for(String k:List.of("source","definitionSpan","definition","indices","parameters","path","instance","from","to"))
                        if(value.has(k))summary.add(k,value.get(k));
                    if(!summary.isEmpty())item.add(field,summary);
                }
            }
        }
        for(String key:causes.keySet()) {
            if(key.startsWith("alias:"))affectedPorts.add(key.substring("alias:".length()));
            if(wanted("transitive"))chain("transitive",key,causes,POST,source,"前后依赖图中的一条传播路径，不能排除其他接触、环境或时序影响");
        }
        if(!changed.isEmpty())unknown("logic","environment","逻辑依赖图不覆盖所有邻接接触、机械及外部时序行为",source);
    }

    private static JsonObject workSnapshot(JsonObject physical,Path file) {
        var budget=object(physical,"budget");
        var snapshot=obj("source","ir/"+file.getFileName(),"evidence",RECEIPT,
                "coverage","候选完成物理阶段时的账本快照，不是本次父子比较的增量收益");
        for(String key:List.of("meteringVersion","action","used","counts"))
            if(budget.has(key))snapshot.add(key,budget.get(key));
        if(physical.has("materialization"))snapshot.add("materialization",physical.get("materialization"));
        return snapshot;
    }

    private static JsonElement expression(JsonElement raw) {
        if(raw.isJsonArray()) {
            var values=new JsonArray();
            for(var value:raw.getAsJsonArray())values.add(expression(value));
            return values;
        }
        if(!raw.isJsonObject())return raw;
        var result=new JsonObject();
        for(var field:raw.getAsJsonObject().entrySet())
            if(!field.getKey().equals("span"))result.add(field.getKey(),expression(field.getValue()));
        return result;
    }

    private static Map<String,JsonObject> declarations(JsonObject ir) {
        var rows=new LinkedHashMap<String,JsonObject>();
        var serial=new HashMap<String,Integer>();
        for(var item:array(ir,"networks")) {
            var network=item.getAsJsonObject();
            if(!"logic".equals(str(network,"kind",null)))continue;
            String instance=str(network,"instance","");
            for(var element:array(object(network,"logic"),"body")) {
                var statement=element.getAsJsonObject();
                String name=str(statement,"name",str(object(statement,"target"),"name",""));
                String kind=str(statement,"kind",str(statement,"node","statement"));
                String key=(instance.isEmpty()?"$root":instance)+"/"+kind+(name.isEmpty()?"":"/"+name);
                int n=serial.merge(key,1,Integer::sum);
                rows.put(n==1?key:key+"#"+n,statement);
            }
        }
        return rows;
    }

    private void declarations(JsonObject before,JsonObject after) {
        var a=declarations(before);
        var b=declarations(after);
        var keys=new LinkedHashSet<>(a.keySet());
        keys.addAll(b.keySet());
        for(var key:keys) {
            var x=a.get(key);
            var y=b.get(key);
            if(x!=null&&y!=null&&expression(x).equals(expression(y)))continue;
            if(!wanted("direct"))continue;
            var item=row("direct",key,"logic-declaration",key,x==null?"added":y==null?"removed":"modified",
                    POST,"ir/logic.json/networks/logic/body","按实例和声明对比语法树，忽略源码跨度变化");
            if(x!=null)item.add("before",x.get("span"));
            if(y!=null)item.add("after",y.get("span"));
        }
    }

    private void chain(String kind,String target,JsonObject causes,String evidence,String source,String coverage) {
        var path=new ArrayDeque<String>();
        var seen=new HashSet<String>();
        String current=target;
        while(current!=null&&seen.add(current)) {
            path.addFirst(current);
            current=str(causes,current,null);
        }
        var item=row(kind,path.getFirst(),target.split(":",2)[0],target,path.size()==1?"构建回执标记直接失效":
                "依赖 "+require(causes,target)+" 可能需要重新计算",evidence,source,coverage);
        item.add("path",Json.GSON.toJsonTree(path));
    }

    private void receipt(BlueprintIO.Manifest a,BlueprintIO.Manifest b,Path file) {
        var inc=object(b.metadata(),"incremental");
        String saved=str(inc,"parentCandidateId",null);
        boolean match=a.candidateId().equals(saved);
        var work=obj("evidence",saved==null?"NOT_RECORDED":RECEIPT,"source","manifest.json/metadata/incremental","parentCandidateId",saved,
                "status",saved==null?"NOT_RECORDED":match?"MATCHED":"DIFFERENT_PARENT");
        result.add("recomputation",work);
        var check=obj("status","UNKNOWN","source","compile.json","scope","whole-machine");
        result.add("wholeMachineRecheck",check);
        try {
            var doc=header(sidecars(file).resolve("compile.json"),Set.of("status","entry","revision","semanticRevision","designId","candidateId","profileId","cells"));
            if(!matches(b,doc)||!b.candidateId().equals(str(doc,"candidateId",null))||!doc.has("cells")||doc.get("cells").getAsInt()!=b.cellCount())
                throw new IOException("COMPILE_BINDING_MISMATCH");
            check.addProperty("status",require(doc,"status"));
            check.addProperty("evidence",RECEIPT);
            check.addProperty("pendingChecks",array(b.metadata(),"pendingChecks").size());
            check.addProperty("unchecked",array(b.metadata(),"unchecked").size());
            check.addProperty("coverage","新候选静态构建结果，未核对原版运行");
            if(inc.has("checks"))check.add("checks",inc.get("checks"));
        }catch(IOException|RuntimeException unavailable) {
            unknown(b.candidateId(),"whole-machine","缺少可核实的整机静态回执 "+unavailable.getMessage(),"compile.json");
        }
        if(!match) {
            work.add("fallback",JsonNull.INSTANCE);
            unknown(a.candidateId(),b.candidateId(),saved==null?"没有相对于所选父件的增量回执":"回执对应其他父件 "+saved,
                    "manifest.json/metadata/incremental");
            return;
        }
        String source="manifest.json/metadata/incremental";
        for(String key:List.of("scope","checks","reuseBasis","reusedCells","rebuiltCells"))if(inc.has(key))work.add(key,inc.get(key));
        work.addProperty("fallback",str(inc,"fallback",null)!=null);
        if(inc.has("fallback"))work.add("fallbackReason",inc.get("fallback"));
        work.addProperty("coverage","按节复用格位的记录不能证明跳过了展开、综合或布线");
        var changed=array(inc,"invalidated");
        var causes=object(inc,"causes");
        var reused=array(inc,"reusedSections");
        var rebuilt=object(inc,"rebuiltSections");
        if(inc.has("invalidated"))work.addProperty("invalidated",changed.size());
        if(inc.has("reusedSections"))work.addProperty("reusedSections",reused.size());
        if(inc.has("rebuiltSections"))work.addProperty("rebuiltSections",rebuilt.size());
        if(str(inc,"fallback",null)!=null&&wanted("recompute"))
            row("recompute",saved,"fallback",b.candidateId(),require(inc,"fallback"),RECEIPT,source,"回退范围以回执为准");
        if(inc.has("routes"))routes(work,object(inc,"routes"));
        for(var entry:rebuilt.entrySet())if(wanted("recompute"))
            row("recompute",saved,"rebuiltSection",entry.getKey(),entry.getValue().getAsString(),RECEIPT,source,"仅格位重建");
        for(var section:reused)if(wanted("recompute"))
            row("recompute",saved,"reusedSection",section.getAsString(),str(inc,"reuseBasis","回执记录该节复用"),RECEIPT,source,"仅格位复用");
        for(var key:changed)if(wanted("recompute"))
            chain("recompute",key.getAsString(),causes,RECEIPT,source,"布局失效记录，实际工作量另见阶段统计");
    }

    private void routes(JsonObject work,JsonObject routes) {
        var summary=obj("source","manifest.json/metadata/incremental/routes");
        work.add("routes",summary);
        for(String key:List.of("format","work","fallback","replayable"))if(routes.has(key))summary.add(key,routes.get(key));
        var decisions=new HashMap<String,JsonObject>();
        for(var record:array(routes,"decisions")) {
            var decision=record.getAsJsonObject();
            if(decision.has("driver"))decisions.put(require(decision,"driver"),decision);
        }
        var causes=object(routes,"causes");
        var affected=object(routes,"affected");
        for(String kind:List.of("rerouted","removed","reused","rechecked")) {
            if(!routes.has(kind))continue;
            JsonArray rows=array(routes,kind);
            summary.addProperty(kind,rows.size());
            for(var entry:rows) {
                String net=entry.getAsString();
                if(!wanted("recompute"))continue;
                String reason=switch(kind) {
                    case "reused" -> "回执记录驱动树复用";
                    case "rechecked" -> "整机复查包含该驱动树";
                    case "removed" -> "新布局不再包含该驱动树";
                    default -> "回执记录重新布线";
                };
                var item=row("recompute",net,"routes."+kind,net,reason,RECEIPT,require(summary,"source"),"布线记录，不含运行覆盖");
                if(causes.has(net))item.add("cause",causes.get(net));
                if(affected.has(net))item.add("endpoints",affected.get(net));
                if(decisions.containsKey(net)&&(kind.equals("rerouted")||kind.equals("reused"))) {
                    item.add("decision",decisions.get(net));
                    item.addProperty("decisionBasis",kind.equals("reused")?"从父件复用的搜索记录":"本次重新选路的记录");
                }
            }
        }
    }

    private record Section(String part,Pos pos) {}

    private Blueprint physical(BlueprintIO.Reader left,BlueprintIO.Reader right,Acceptance.Group group)throws IOException {
        var sections=new TreeSet<>(Comparator.comparing(Section::part).thenComparing(Section::pos));
        for(var m:List.of(left.manifest(),right.manifest())) {
            for(var section:m.sections())sections.add(new Section(section.partId(),section.section()));
            if(m.unlocatedEntities()!=null||m.unlocatedBlockEntities()!=null)
                unknown(m.candidateId(),"unlocated","无节坐标的实体没有纳入分节差异","manifest.json");
        }
        // Scenario.requireCompatible reads every contact and part, and only the cells and inventories
        // named by fixedHolders. Preserve those exact sections from the same scan, not a live rebuild.
        var required=new HashSet<Section>();
        if(group!=null)for(var member:group.members())for(var element:array(member.scenario().dependencies(),"fixedHolders")) {
            var holder=element.getAsJsonObject();
            required.add(new Section(require(holder,"part"),BlueprintIO.sectionOf(pos(holder.get("pos")))));
        }
        var holders=new ArrayList<Blueprint.Cell>();
        var tiles=new ArrayList<JsonObject>();
        var ports=new ArrayList<Blueprint.Port>();
        int added=0,removed=0,modified=0,sourceOnly=0,contacts=0,entities=0;
        for(var section:sections) {
            var a=left.readSection(section.part,section.pos);
            var b=right.readSection(section.part,section.pos);
            if(required.contains(section)) {
                holders.addAll(b.cells());
                tiles.addAll(b.blockEntities());
            }
            var old=new HashMap<Pos,Blueprint.Cell>();
            for(var cell:a.cells())old.put(cell.pos(),cell);
            int plus=0,minus=0,replace=0,origin=0;
            for(var cell:b.cells()) {
                var prior=old.remove(cell.pos());
                if(cell.equals(prior))continue;
                if(prior==null)plus++;
                else if(prior.block().equals(cell.block())&&prior.state().equals(cell.state())&&Objects.equals(prior.owner(),cell.owner())) {
                    origin++;
                    continue;
                } else replace++;
                if(prior!=null)affectedOwners.add(prior.owner());
                affectedOwners.add(cell.owner());
            }
            for(var prior:old.values()) {
                affectedOwners.add(prior.owner());
                minus++;
            }
            boolean pins=!a.ports().equals(b.ports());
            boolean inventory=!a.blockEntities().equals(b.blockEntities())||!a.entities().equals(b.entities());
            ports.addAll(b.ports());
            if(pins) {
                contacts++;
                for(var port:b.ports())if(!a.ports().contains(port))affectedPorts.add(port.name());
                for(var port:a.ports())if(!b.ports().contains(port))affectedPorts.add(port.name());
            }
            if(inventory)entities++;
            added+=plus;
            removed+=minus;
            modified+=replace;
            sourceOnly+=origin;
            if(plus+minus+replace+origin==0&&!pins&&!inventory)continue;
            if(wanted("physical")) {
                var item=row("physical",left.manifest().candidateId(),"section",section.part+"/"+section.pos.key(),
                        "比较同一分区和节内的机器坐标、接点与实体",POST,"parent + child .rsbp","格位差异不证明复用或运行影响");
                item.addProperty("added",plus);
                item.addProperty("removed",minus);
                item.addProperty("modified",replace);
                item.addProperty("sourceOnly",origin);
                item.addProperty("portsChanged",pins);
                item.addProperty("entitiesChanged",inventory);
            }
        }
        for(var port:ports)if(affectedOwners.contains(port.owner())||affectedOwners.contains("$root")&&"".equals(port.owner()))
            affectedPorts.add(port.name());
        result.add("physical",obj("evidence",POST,"comparedSections",sections.size(),"changedSections",counts.get("physical"),
                "added",added,"removed",removed,"modified",modified,"sourceOnly",sourceOnly,
                "portSectionsChanged",contacts,"entitySectionsChanged",entities));
        if(added+removed+modified+contacts+entities>0)
            unknown("physical","world","静态差异无法确定相邻方块、实体、区块及运行时环境的实际影响","parent + child .rsbp");
        var m=right.manifest();
        return group==null?null:new Blueprint(m.candidateId(),m.designId(),m.profileId(),m.name(),m.parts(),
                holders,ports,List.of(),tiles,m.metadata());
    }

    private static void references(JsonElement element,Set<String> names) {
        if(element==null||element.isJsonNull())return;
        if(element.isJsonArray())for(var child:element.getAsJsonArray())references(child,names);
        if(element.isJsonObject())for(var field:element.getAsJsonObject().entrySet()) {
            if(field.getKey().equals("port")&&field.getValue().isJsonPrimitive())names.add(field.getValue().getAsString());
            else references(field.getValue(),names);
        }
    }

    private void regression(Path root,Path child,String spec,String requestedRole,Acceptance.Group group,Blueprint bp) {
        var roles=new LinkedHashSet<String>();
        for(var member:group.members())roles.add(member.role());
        if(roles.size()>1&&requestedRole==null)throw new IllegalArgumentException("ROLE_REQUIRED "+roles);
        String role=requestedRole==null?roles.getFirst():requestedRole;
        if(!roles.contains(role))throw new IllegalArgumentException("ROLE_MISMATCH "+role);
        try(var scope=Semantics.bind(group.semanticRevision())) {
            for(int i=0;i<group.members().size();i++)if(role.equals(group.members().get(i).role()))group.plan(i).requireCompatible(bp);
        }
        var summary=obj("specId",group.specId(),"role",role,"candidateId",bp.candidateId(),"binding","COMPATIBLE",
                "coverage","仅按冻结计划静态关联，实际覆盖须另选成员 report 核实");
        result.add("regression",summary);
        var cases=new JsonArray();
        String trialSource="spec + parent/child .rsbp";
        if("AVAILABLE".equals(str(object(result,"dependencies"),"status","")))trialSource+=" + ir/logic.json";
        int members=0,possible=0,unknown=0;
        boolean independent=group.members().size()==1&&group.specId().equals(group.members().getFirst().scenario().specId());
        for(int i=0;i<group.members().size();i++) {
            if(!role.equals(group.members().get(i).role()))continue;
            members++;
            var plan=group.plan(i);
            String planId=plan.planId();
            for(int j=0;j<plan.trials().size();j++) {
                var trial=plan.trials().get(j);
                var referenced=new TreeSet<String>();
                for(var action:trial.actions()) {
                    if(action.port()!=null&&!action.port().isBlank())referenced.add(action.port());
                    references(action.data(),referenced);
                }
                for(var check:trial.checks())references(check.expression(),referenced);
                var matched=new TreeSet<String>();
                for(String name:referenced)for(String contact:affectedPorts)
                    if(name.equals(contact)||contact.startsWith(name+"[")||name.startsWith(contact+"["))matched.add(name);
                if(!matched.isEmpty()) {
                    possible++;
                    if(independent)cases.add(obj("trial",trial.id()));
                } else unknown++;
                if(wanted("trial")) {
                    var item=row("trial",matched.isEmpty()?bp.candidateId():matched.getFirst(),"frozen-plan",
                            i+"/"+j,matched.isEmpty()?"暂无可核对的端口传播路径":"冻结试次引用变化端口、驱动或受影响实例的端口",
                            POST,trialSource,"静态可能影响或未知，不推断历史覆盖");
                    item.addProperty("status",matched.isEmpty()?"UNKNOWN":"POSSIBLE");
                    item.addProperty("memberIndex",i);
                    item.addProperty("role",role);
                    item.addProperty("test",plan.name());
                    item.addProperty("entry",plan.target());
                    item.addProperty("planId",planId);
                    item.addProperty("trialIndex",j);
                    item.addProperty("trial",trial.id());
                    item.add("ports",Json.GSON.toJsonTree(matched));
                }
            }
        }
        summary.addProperty("members",members);
        summary.addProperty("possible",possible);
        summary.addProperty("unknown",unknown);
        if(independent&&!cases.isEmpty())
            summary.add("recommendation",obj("operation","sim_batch","arguments",obj("project",root.toString(),
                    "blueprint",child.toString(),"spec",spec,"cases",cases)));
        if(!independent) {
            summary.addProperty("requiredOperation","sim_run");
            summary.addProperty("requiredBinding",roles.size()==1?"完整新候选按原组复验":"分别编译全部角色，再用 bindings 绑定完整原组");
            summary.add("requiredRoles",Json.GSON.toJsonTree(roles));
        }
    }
}

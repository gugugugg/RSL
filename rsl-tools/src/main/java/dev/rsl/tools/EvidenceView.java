package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.tools.Arguments.*;
import static dev.rsl.core.Json.obj;

/** Read-only, member-scoped explanations for both live jobs and imported projects. */
public final class EvidenceView {
    private EvidenceView() {}
    private static final List<String> ID=List.of("runId","candidateId","fixtureId","designId","specId","planId",
        "test","role","profileId","semanticRevision","groupRunId","member","rootJobId","specRevision");
    private static final Set<String> EXPLAIN=Set.of("project","report","role","candidateId","blueprint","view",
            "problemRef","section","trial","planCheckIndex","offset","limit","pageRef");
    private static final Set<String> EVIDENCE=Set.of("project","report","view","evidenceRef","from","to","offset","limit","pageRef");

    private record Selection(Path root,Path dir,JsonObject report,String version,String binding) {
        String ref(String type,int n) { return type+"."+version+"."+n; }
        int parse(String key,String type) {
            String[] parts=key.split("\\.",-1);
            if(parts.length!=3||!type.equals(parts[0]))throw mismatch(key);
            if(!version.equals(parts[1])) {
                if(parts[1].startsWith(version.substring(0,version.indexOf('~')+1)))
                    throw new IllegalArgumentException("STALE_REFERENCE 归档已变化，请重新读取");
                throw mismatch(key);
            }
            try {
                int n=Integer.parseInt(parts[2]);
                if(n>=0&&key.equals(ref(type,n)))return n;
            } catch(NumberFormatException ignored) {}
            throw mismatch(key);
        }
        private IllegalArgumentException mismatch(String key) {
            return new IllegalArgumentException("REFERENCE_MISMATCH 引用不属于选中的记录或类型 "+key);
        }
        JsonObject envelope() {
            var result=obj("report",dir.resolve("report.json").toString(),"measurementOnly",yes(report,"measurementOnly",false));
            fields(result,report,ID);
            fields(result,report,List.of("complete","advancedGt","assertions","reservedGt"));
            for(String key:List.of("uncovered","unexecuted"))
                if(report.has(key))result.addProperty(key,count(report.get(key)));
            result.add("verdict",report.has("status")?report.get("status"):JsonNull.INSTANCE);
            if(report.has("branch")) {
                var branch=report.getAsJsonObject("branch");
                fields(result,branch,List.of("comparison","inheritVerdict","recoveryStatus","parentRunId","baseSpecId"));
                if(Diagnosis.diverged(report)) {
                    result.add("observationStatus",result.get("verdict"));
                    if("PASS".equals(str(result,"verdict","")))result.addProperty("verdict","INCONCLUSIVE");
                    result.addProperty("verdictReason","RECOVERY_DIVERGED");
                }
            }
            return result;
        }
        void check()throws IOException {
            var prior=lastReport;
            var actual=readReport(dir.resolve("report.json"),prior!=null&&prior.data==report);
            if(!version.equals(selection(root,dir,actual).version))
                throw new IOException("STALE_REFERENCE 查询期间记录已变更");
        }
    }

    // Only the active comparison member is reused. Check every byte before reusing its parsed report.
    private record PageReport(Path file,byte[] bytes,JsonObject data,String inputs,String binding) {
        boolean unchanged()throws IOException {
            if(Files.size(file)!=bytes.length)return false;
            try(var input=Files.newInputStream(file)) {
                var buffer=new byte[65536];
                int offset=0;
                for(int n;(n=input.read(buffer))!=-1;offset+=n)
                    if(n>bytes.length-offset||!Arrays.equals(bytes,offset,offset+n,buffer,0,n))return false;
                return offset==bytes.length;
            }
        }
    }
    private static volatile PageReport lastReport;
    private static JsonObject readReport(Path file,boolean compare)throws IOException {
        if(!compare)return Json.read(file);
        var prior=lastReport;
        if(prior!=null&&prior.file.equals(file)&&prior.unchanged())return prior.data;
        var bytes=Files.readAllBytes(file);
        try(var reader=new InputStreamReader(new ByteArrayInputStream(bytes),java.nio.charset.StandardCharsets.UTF_8.newDecoder())) {
            var data=Json.GSON.fromJson(reader,JsonObject.class);
            lastReport=new PageReport(file,bytes,data,null,null);
            return data;
        }
    }
    private static String binding(Path dir,JsonObject report)throws IOException {
        var prior=lastReport;
        if(prior==null||prior.data!=report)return RunIndex.binding(dir,report);
        String inputs=RunIndex.inputStamp(dir,report);
        if(inputs.equals(prior.inputs))return prior.binding;
        String binding=RunIndex.binding(inputs,report);
        lastReport=new PageReport(prior.file,prior.bytes,report,inputs,binding);
        return binding;
    }

    private static int count(JsonElement v) {
        if(v==null||v.isJsonNull())return 0;
        if(v.isJsonArray())return v.getAsJsonArray().size();
        if(v.isJsonObject())return v.getAsJsonObject().size();
        return v.getAsInt();
    }

    private static void fields(JsonObject out,JsonObject from,List<String> names) {
        for(String key:names)if(from.has(key))out.add(key,from.get(key).deepCopy());
    }
    private static Selection selection(Path root,Path dir,JsonObject report)throws IOException {
        dir=dir.toRealPath();
        String binding=binding(dir,report);
        String version=RunIndex.id("member",root.toRealPath()+"\n"+dir+"\n"+str(report,"runId",""))+"~"+
                RunIndex.id("v","evidence/1.5\n"+binding+"\n"+RunIndex.stamp(dir.resolve("report.json")));
        return new Selection(root,dir,report,version,binding);
    }

    static int priority(JsonObject row) {
        return switch(str(row,"status","")) {
            case "ERROR" -> 0;
            case "FAIL" -> 1;
            case "INCONCLUSIVE" -> 2;
            default -> 3;
        };
    }
    private static long step(JsonObject d) {
        if(d.has("time") && d.get("time").isJsonObject())d=d.getAsJsonObject("time");
        for(String key:List.of("firstViolationGt","gt","evaluatedGt"))
            if(d.has(key)&&!d.get(key).isJsonNull())return d.get(key).getAsLong();
        return Long.MAX_VALUE;
    }
    static Comparator<JsonObject> order() {
        return Comparator.comparingInt(EvidenceView::priority)
                .thenComparingInt(d->d.has("trialIndex")?d.get("trialIndex").getAsInt():Integer.MAX_VALUE)
                .thenComparingLong(EvidenceView::step);
    }

    /** Summaries never load the observation archive. References are verified at dereference. */
    static JsonObject head(Path project,Path reportFile,JsonObject report)throws IOException {
        Path folder=reportFile.toAbsolutePath().getParent();
        Selection s=selection(project==null?Acceptance.root(obj(),folder):project,folder,report);
        var out=s.envelope();
        out.addProperty("_archiveVersion",s.version);
        if(!report.has("diagnostics")||report.getAsJsonArray("diagnostics").isEmpty())return out;
        var trials=new LinkedHashMap<String,Integer>();
        Path frozen=folder.resolve("scenario.json");
        if(Files.isRegularFile(frozen)) {
            var plans=Json.read(frozen).getAsJsonArray("trials");
            if(plans!=null)for(int i=0;i<plans.size();i++) {
                String id=str(plans.get(i).getAsJsonObject(),"id",null);
                if(id!=null)trials.merge(id,i,(a,b)->-1);
            }
        }
        JsonObject chosen=null;
        int i=0;
        for(var a:report.getAsJsonArray("diagnostics")) {
            int n=i++;
            var d=a.getAsJsonObject();
            if("PASS".equals(str(d,"status","")))continue;
            var finding=obj("problemRef",s.ref("p",n),"priority",priority(d));
            fields(finding,out,List.of("report","runId","role","member","groupRunId"));
            fields(finding,d,List.of("code","trial","trialIndex","firstViolationGt","evaluatedGt","gt","status","responsibility","stage"));
            Integer ti=trials.get(str(d,"trial",""));
            if(ti!=null&&ti>=0)finding.addProperty("trialIndex",ti);
            if(chosen==null||order().compare(finding,chosen)<0)chosen=finding;
        }
        if(chosen!=null)out.add("firstProblem",chosen);
        return out;
    }

    private static Selection select(JsonObject args,boolean evidence)throws IOException {
        var keys=evidence?EVIDENCE:EXPLAIN;
        for(var key:args.keySet())if(!keys.contains(key))
            throw new IllegalArgumentException("SELECTOR_CONFLICT "+key+" 不能与当前视图组合");
        var root=Acceptance.root(obj("project",require(args,"project")),null).toRealPath();
        var requested=require(args,"report");
        Path dir=runDir(args).toRealPath();
        boolean compare=evidence?str(args,"evidenceRef","").startsWith("c."):"comparison".equals(str(args,"section",""));
        var report=reportAt(root,dir,compare);
        if(requested.matches("[a-zA-Z0-9_-]+")&&!requested.equals(str(report,"runId",""))&&
                !requested.equals(str(report,"groupRunId","")))throw new IOException("REFERENCE_MISMATCH "+requested);
        if(report.has("members")) {
            if(evidence)throw new IllegalArgumentException("MEMBER_REQUIRED 证据页只接受成员报告");
            var matches=new ArrayList<JsonObject>();
            for(var m:report.getAsJsonArray("members")) {
                var member=m.getAsJsonObject();
                if(!args.has("role")||Objects.equals(member.get("role"),args.get("role")))matches.add(member);
            }
            if(matches.isEmpty())throw new IllegalArgumentException("ROLE_MISMATCH 未找到对应成员");
            if(matches.size()!=1)throw new IllegalArgumentException("MEMBER_REQUIRED 请用具体成员运行号选择报告");
            var row=matches.getFirst();
            String id=require(row,"runId");
            if(!id.matches("[a-zA-Z0-9_-]+"))throw new IOException("INVALID_REFERENCE 组成员号");
            Path child=dir.resolveSibling(id);
            if(!Files.isDirectory(child))child=runDir(obj("project",root.toString(),"report",id));
            dir=child.toRealPath();
            var actual=reportAt(root,dir,compare);
            for(String key:ID)if(row.has(key)&&!row.get(key).equals(actual.get(key)))
                throw new IOException("GROUP_RUN_MISMATCH "+key);
            if(!Objects.equals(actual.get("groupRunId"),report.get("groupRunId"))||
                    !Objects.equals(actual.get("specId"),report.get("specId")))
                throw new IOException("GROUP_RUN_MISMATCH "+id);
            report=actual;
        }
        if(args.has("role")&&!Objects.equals(args.get("role"),report.get("role")))
            throw new IllegalArgumentException("ROLE_MISMATCH "+args.get("role"));
        String expected=str(report,"candidateId",str(report,"fixtureId",""));
        if(args.has("candidateId")&&!expected.equals(require(args,"candidateId")))
            throw new IllegalArgumentException("CANDIDATE_MISMATCH "+expected);
        if(args.has("blueprint")) {
            var file=Acceptance.candidate(args,require(args,"blueprint"));
            if(!BlueprintIO.readManifest(file).candidateId().equals(expected))
                throw new IllegalArgumentException("CANDIDATE_MISMATCH "+expected);
        }
        return selection(root,dir,report);
    }

    static void requireOwner(Path root,Path dir)throws IOException {
        reportAt(root.toRealPath(),dir.toRealPath());
    }

    static JsonObject reportAt(Path root,Path dir)throws IOException {
        return reportAt(root,dir,false);
    }
    private static JsonObject reportAt(Path root,Path dir,boolean compare)throws IOException {
        Path file=dir.resolve("report.json");
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))throw new IOException("MISSING_REPORT "+file);
        var report=readReport(file,compare);
        Path project=dir;
        while(project!=null&&!Files.isRegularFile(project.resolve("rsl.toml")))project=project.getParent();
        if(project!=null&&!project.equals(root))
            throw new IOException("PROJECT_MISMATCH 报告属于另一个工程");
        if(!dir.startsWith(root)) {
            String id=str(report,"runId",str(report,"groupRunId",""));
            if(!id.matches("[a-zA-Z0-9_-]+"))throw new IOException("INVALID_REFERENCE 运行号");
            Path registered=Acceptance.lookup(root,"runs",id);
            if(registered==null||!Files.isSameFile(registered,dir))
                throw new IOException("PROJECT_MISMATCH 报告未归入所选工程");
        }
        return report;
    }

    private record Page(int offset,int limit,int end) {}
    /** One directly recorded event or sample. Synthetic references never enter this list. */
    record Fact(int trialIndex,String trial,String recordKind,JsonObject record) {}
    private static Page page(JsonObject args,JsonObject result,Selection s,String filter,int total) {
        int offset=integer(args,"offset",0),limit=integer(args,"limit",20);
        if(limit<=0||offset<0||offset>total)throw new IllegalArgumentException("INVALID_PAGE 请核对 offset 与 limit");
        String ref=RunIndex.id("page",s.version+"\n"+filter+"\n"+limit);
        if(args.has("pageRef")&&!ref.equals(require(args,"pageRef"))||offset!=0&&!args.has("pageRef"))
            throw new IllegalArgumentException("STALE_PAGE 请选择原记录、页长和筛选，或刷新第一页");
        int end=(int)Math.min(total,(long)offset+limit);
        result.addProperty("pageRef",ref);
        result.addProperty("total",total);
        result.addProperty("offset",offset);
        result.addProperty("limit",limit);
        result.addProperty("returned",end-offset);
        result.add("next",end==total?JsonNull.INSTANCE:new JsonPrimitive(end));
        return new Page(offset,limit,end);
    }

    private static int integer(JsonObject args,String key,int fallback) {
        if(!args.has(key))return fallback;
        try {
            var n=args.get(key).getAsJsonPrimitive();
            if(!n.isNumber())throw new IllegalArgumentException();
            return n.getAsBigDecimal().intValueExact();
        }
        catch(RuntimeException invalid){throw new IllegalArgumentException("INVALID_WINDOW "+key+" 需要整数");}
    }

    private static JsonObject header(Selection s,String name) {
        var result=s.envelope();
        result.addProperty("view",name);
        result.addProperty("viewVersion",1);
        return result;
    }
    private static JsonObject access(RunIndex.Open opened,long bytes) {
        return obj("source",opened.data().source(),"cacheHit",opened.hit(),
            "fullDecodes",opened.hit()?0:1,"observationBytes",opened.verificationBytes(),
            "indexReadBytes",bytes,"indexVerificationBytes",opened.verifiedIndexBytes(),
            "indexBytes",opened.data().bytes());
    }

    // Pages bound the selected objects. Secondary lists are a preview with their
    // complete size and position, never a second set of implicitly paged results.
    private static void preview(JsonObject row,String section,int ordinal) {
        var cuts=new JsonArray();
        // Traces can be longer than the final evaluation. Keep operand and fact
        // references in their original numbering even when earlier reads fold.
        if(row.has("readSet")&&row.get("readSet").isJsonArray()&&row.getAsJsonArray("readSet").size()>16) {
            var original=row.getAsJsonArray("readSet");
            var shown=new TreeSet<Integer>();
            if(row.has("comparison")&&row.get("comparison").isJsonObject()) {
                var comparison=row.getAsJsonObject("comparison");
                for(String key:List.of("leftReads","rightReads")) {
                    if(!comparison.has(key)||!comparison.get(key).isJsonObject())continue;
                    var group=comparison.getAsJsonObject(key);
                    int start=integer(group,"offset",0),count=integer(group,"count",0);
                    for(int i=0;i<count&&shown.size()<12&&start+i<original.size();i++)shown.add(start+i);
                }
            }
            if(row.has("facts"))for(var item:row.getAsJsonArray("facts")) {
                if(shown.size()>=16)break;
                int i=integer(item.getAsJsonObject(),"readIndex",-1);
                if(i>=0&&i<original.size())shown.add(i);
            }
            for(int i=original.size()-1;shown.size()<16&&i>=0;i--)shown.add(i);
            var selected=new JsonArray();
            for(int i:shown) {
                var record=original.get(i).getAsJsonObject();
                record.addProperty("readIndex",i);
                selected.add(record);
            }
            cuts.add(obj("field","/readSet","total",original.size(),"indices",shown,"returned",shown.size(),
                    "basis","EVALUATION_READS","source","observations.json#/trials"));
            row.add("readSet",selected);
        }
        shorten(row,"",cuts);
        if(cuts.isEmpty())return;
        String path=switch(section) {
            case "problems" -> row.has("reportCheckIndex")?"report.json#/checks/"+integer(row,"reportCheckIndex",0):
                    "report.json#/diagnostics/"+integer(row,"diagnosticIndex",ordinal);
            case "metrics" -> row.has("reportMetricIndex")?"report.json#/metrics/"+integer(row,"reportMetricIndex",ordinal):
                    str(row,"reportPosition",str(row,"basis","observations.json#/trials"));
            case "gaps" -> "observations.json#/trials/"+integer(row,"trialIndex",0)+"/history/gaps";
            case "requirements" -> "report.json#/unverifiedRequirements/"+ordinal;
            case "comparison" -> "subscription".equals(str(row,"kind",""))?
                    "scenario.json#/dependencies/logicObservationPlan/subscriptions/"+str(row,"channel",""):
                    "observations.json#/trials/"+integer(row,"trialIndex",0);
            case "flow" -> "observations.json#/trials/"+integer(row,"trialIndex",0);
            default -> str(row,"basis","report.json#/environment");
        };
        row.add("preview",obj("source",path,"ranges",cuts));
    }
    private static void shorten(JsonElement node,String pointer,JsonArray cuts) {
        if(node.isJsonArray()) {
            var array=node.getAsJsonArray();
            int size=array.size();
            int limit=pointer.endsWith("/readSet")||pointer.endsWith("/facts")?16:12;
            if(size>limit) {
                boolean tail=pointer.equals("/comparisons")||pointer.equals("/branches");
                cuts.add(obj("field",pointer,"total",size,"offset",tail?size-limit:0,"returned",limit));
                if(tail)array.asList().subList(0,size-limit).clear();
                else array.asList().subList(limit,size).clear();
            }
            for(int i=0;i<array.size();i++)shorten(array.get(i),pointer+"/"+i,cuts);
        } else if(node.isJsonObject()) {
            var value=node.getAsJsonObject();
            if(value.size()>16&&(pointer.endsWith("/byInput")||pointer.endsWith("/byHolder")||
                    pointer.endsWith("/byKind")||pointer.endsWith("/counts"))) {
                cuts.add(obj("field",pointer,"total",value.size(),"offset",0,"returned",16));
                int i=0;
                var keys=value.keySet().iterator();
                while(keys.hasNext()) {keys.next();if(++i>16)keys.remove();}
            }
            for(var entry:value.entrySet())shorten(entry.getValue(),pointer+"/"+
                    entry.getKey().replace("~","~0").replace("/","~1"),cuts);
        }
    }

    private static JsonObject unavailable(JsonObject args,Selection s,JsonObject result,String section,JsonArray missing) {
        if(args.has("pageRef")&&!"requirements".equals(section))throw new IllegalArgumentException("STALE_REFERENCE 原件缺失 "+missing);
        result.addProperty("historicalOnly",true);
        result.add("historicalStatus",result.remove("verdict"));
        result.add("missing",missing);
        if(Files.isRegularFile(s.dir.resolve("history.rsev")))result.addProperty("historyTool","history_show");
        result.add(section,new JsonArray());
        result.addProperty("verified",false);
        return result;
    }

    private static void render(JsonElement item,Selection s) {
        if(item.isJsonArray()) {
            for(var v:item.getAsJsonArray())render(v,s);
        } else if(item.isJsonObject()) {
            var out=item.getAsJsonObject();
            if(out.has("_evidenceIndex"))
                out.addProperty("evidenceRef",s.ref("e",out.remove("_evidenceIndex").getAsInt()));
            if(out.has("_comparisonIndex"))
                out.addProperty("evidenceRef",s.ref("c",out.remove("_comparisonIndex").getAsInt()));
            if(out.has("_flowIndex"))
                out.addProperty("evidenceRef",s.ref("f",out.remove("_flowIndex").getAsInt()));
            for(var entry:out.entrySet())render(entry.getValue(),s);
        }
    }

    static JsonObject explain(JsonObject args)throws IOException {
        var s=select(args,false);
        String section=str(args,"section","problems");
        if(!Set.of("problems","metrics","conditions","gaps","requirements","comparison","flow").contains(section))
            throw new IllegalArgumentException("INVALID_SECTION "+section);
        if((args.has("trial")||args.has("planCheckIndex"))&&!"flow".equals(section))
            throw new IllegalArgumentException("SELECTOR_CONFLICT trial 和 planCheckIndex 只用于 flow");
        if(args.has("problemRef")&&!"problems".equals(section))
            throw new IllegalArgumentException("SELECTOR_CONFLICT problemRef 只用于 problems");
        var result=header(s,"explain");
        result.addProperty("section",section);
        int selected=args.has("problemRef")?s.parse(require(args,"problemRef"),"p"):-1;
        var missing=new JsonArray();
        if(!Files.isRegularFile(s.dir.resolve("scenario.json")))missing.add("scenario.json");
        if(!ObservationArchive.hasOriginal(s.dir))missing.add("observations.json");
        if(!Files.isRegularFile(BlueprintIO.forEvidence(s.dir)))missing.add("candidate.rsbp");
        if(!Semantics.supported(str(s.report,"semanticRevision",null)))missing.add("semanticRevision");
        if("comparison".equals(section)||"flow".equals(section))return referencePage(args,s,result,section,missing);
        RunIndex.Open opened=null;
        if(missing.isEmpty())try { opened=RunIndex.open(s.root,s.dir,s.report,s.binding); }
        catch(IOException ex) {
            String message=Objects.toString(ex.getMessage(),"");
            if(!message.startsWith("HISTORICAL_ONLY")&&!message.startsWith("UNSUPPORTED_REQUIRED_EVENT")&&
                    !message.startsWith("MISSING_REQUIRED_EVENT"))throw ex;
            missing.add(message);
        }
        var counts=new JsonObject();
        if(opened==null) {
            unavailable(args,s,result,section,missing);
            if(!"requirements".equals(section))return result;
            for(String name:List.of("problems","metrics","conditions","gaps"))counts.add(name,JsonNull.INSTANCE);
        } else {
            result.addProperty("verified",true);
            for(var e:opened.data().sections().entrySet())counts.addProperty(e.getKey(),e.getValue().getAsJsonArray().size());
        }
        result.add("counts",counts);
        String selection=section+"|"+selected+"|"+str(args,"role","")+"|"+str(args,"candidateId","")+"|"+
                str(args,"blueprint","")+"|"+require(args,"report");
        if(opened!=null)result.add("access",access(opened,0));
        if("requirements".equals(section)) {
            var range=page(args,result,s,"explain/v2|"+selection,RequirementReview.size(s.report));
            var items=RequirementReview.explain(result,s.report,opened==null?null:opened.data().requirements(),range.offset,range.end);
            for(int i=0;i<items.size();i++)preview(items.get(i).getAsJsonObject(),section,range.offset+i);
            result.add(section,items);
            s.check();
            return result;
        }
        var all=opened.data().sections().getAsJsonArray(section);
        if(selected>=0) {
            var found=new JsonArray();
            for(var row:all)if(integer(row.getAsJsonObject(),"diagnosticIndex",-1)==selected)found.add(row);
            if(found.size()!=1)throw new IllegalArgumentException("REFERENCE_MISMATCH 未找到唯一问题");
            all=found;
        }
        if(all.isEmpty())result.addProperty("emptyReason",switch(section) {
            case "metrics" -> "NO_RECORDED_METRICS";
            case "gaps" -> "NO_RECORDED_GAPS";
            case "conditions" -> "NO_RECORDED_CONDITIONS";
            default -> "NO_DIAGNOSTICS";
        });
        var range=page(args,result,s,selection,all.size());
        var items=new JsonArray();
        for(int i=range.offset;i<range.end;i++) {
            var row=all.get(i).getAsJsonObject().deepCopy();
            if("problems".equals(section)&&row.has("diagnosticIndex"))
                row.addProperty("problemRef",s.ref("p",row.get("diagnosticIndex").getAsInt()));
            preview(row,section,i);
            render(row,s);
            items.add(row);
        }
        result.add(section,items);
        s.check();
        return result;
    }

    private static JsonObject referencePage(JsonObject args,Selection s,JsonObject result,String section,JsonArray missing)throws IOException {
        result.addProperty("viewVersion",2);
        JsonObject summary=null;
        JsonArray rows=null;
        String trial=args.has("trial")?require(args,"trial"):null;
        Integer planCheckIndex=args.has("planCheckIndex")?integer(args,"planCheckIndex",-1):null;
        if(planCheckIndex!=null&&trial==null)throw new IllegalArgumentException("SELECTOR_CONFLICT planCheckIndex 需要 trial");
        if(planCheckIndex!=null&&planCheckIndex<0)throw new IllegalArgumentException("UNKNOWN_CHECK "+planCheckIndex);
        if(missing.isEmpty())try {
            if("flow".equals(section)) {
                var flow=FlowView.open(s.dir,s.report,s.binding);
                summary=flow.summary(trial,planCheckIndex);
                rows=flow.rows(trial,planCheckIndex);
            } else {
                var comparison=ComparisonView.open(s.dir,s.report,s.binding);
                summary=comparison.summary();
                rows=comparison.rows();
            }
        } catch(IOException ex) {
            String message=Objects.toString(ex.getMessage(),"");
            if(!message.startsWith("HISTORICAL_ONLY")&&!message.startsWith("UNSUPPORTED_REQUIRED_EVENT")&&
                    !message.startsWith("MISSING_REQUIRED_EVENT"))throw ex;
            missing.add(message);
        }
        if(rows==null) {
            unavailable(args,s,result,section,missing);
            result.add(section+"Summary",obj("status","UNAVAILABLE","missing",missing));
            return result;
        }
        result.addProperty("verified",true);
        result.add(section+"Summary",summary.deepCopy());
        String filter="explain/v2|"+section+"|"+str(args,"role","")+"|"+str(args,"candidateId","")+"|"+
                str(args,"blueprint","")+"|"+require(args,"report")+"|"+obj("trial",trial,"planCheckIndex",planCheckIndex);
        var range=page(args,result,s,filter,rows.size());
        var items=new JsonArray();
        for(int i=range.offset;i<range.end;i++) {
            var row=rows.get(i).getAsJsonObject().deepCopy();
            preview(row,section,i);
            items.add(row);
        }
        result.add(section,items);
        render(result,s);
        s.check();
        return result;
    }

    private static JsonObject factPage(JsonObject args,Selection s,String type)throws IOException {
        int index=s.parse(require(args,"evidenceRef"),type);
        int from=integer(args,"from",Integer.MIN_VALUE),to=integer(args,"to",Integer.MAX_VALUE);
        if(from>to)throw new IllegalArgumentException("INVALID_WINDOW 起点晚于终点");
        var facts="f".equals(type)?FlowView.open(s.dir,s.report,s.binding).facts():
                ComparisonView.open(s.dir,s.report,s.binding).facts();
        if(index>=facts.size())throw new IllegalArgumentException("REFERENCE_MISMATCH 证据引用无效");
        var fact=facts.get(index);
        var raw=fact.record();
        var result=header(s,"evidence");
        result.addProperty("verified",true);
        result.add("evidenceRef",args.get("evidenceRef"));
        result.addProperty("trialIndex",fact.trialIndex());
        result.addProperty("trial",fact.trial());
        result.addProperty("recordKind",fact.recordKind());
        result.addProperty("sourceCount",1);
        result.addProperty("coverage","REFERENCED_RECORD");
        result.addProperty("order",raw.has("seq")?"NATIVE_SEQUENCE":raw.has("gt")&&raw.has("phase")?
                "ORIGINAL_BOUNDARIES":"RECORDED_POSITION");
        if(args.has("from"))result.addProperty("from",from);
        if(args.has("to"))result.addProperty("to",to);
        boolean match=(!args.has("from")&&!args.has("to"))||
                raw.has("gt")&&integer(raw,"throughGt",raw.get("gt").getAsInt())>=from&&raw.get("gt").getAsInt()<=to;
        if(!match)result.addProperty("emptyReason",raw.has("gt")?"EMPTY_FILTER":"NO_TIME_COORDINATE");
        var range=page(args,result,s,type+"|"+index+"|"+from+"|"+to,match?1:0);
        var records=new JsonArray();
        if(range.offset<range.end)records.add(raw.deepCopy());
        result.add("records",records);
        s.check();
        return result;
    }

    static JsonObject evidence(JsonObject args)throws IOException {
        var s=select(args,true);
        if(require(args,"evidenceRef").startsWith("c."))return factPage(args,s,"c");
        if(require(args,"evidenceRef").startsWith("f."))return factPage(args,s,"f");
        int selected=s.parse(require(args,"evidenceRef"),"e");
        if(!ObservationArchive.hasOriginal(s.dir))throw new IOException("STALE_REFERENCE 原始观测不可用");
        int from=integer(args,"from",Integer.MIN_VALUE),to=integer(args,"to",Integer.MAX_VALUE);
        if(from>to)throw new IllegalArgumentException("INVALID_WINDOW 起点晚于终点");
        var opened=RunIndex.open(s.root,s.dir,s.report,s.binding);
        var snapshot=opened.data();
        if(selected>=snapshot.table().size())throw new IllegalArgumentException("REFERENCE_MISMATCH 证据引用无效");
        var series=snapshot.table().get(selected);
        var rows=series.rows();
        if(args.has("from")||args.has("to"))
            rows=rows.stream().filter(r->r.inRange(from,to)).toList();
        var result=header(s,"evidence");
        result.addProperty("verified",true);
        result.add("evidenceRef",args.get("evidenceRef"));
        result.addProperty("trialIndex",series.trial());
        result.addProperty("trial",series.trialId());
        if(args.has("from"))result.addProperty("from",from);
        if(args.has("to"))result.addProperty("to",to);
        result.addProperty("recordKind",series.name());
        result.addProperty("coverage",series.coverage());
        if(series.name().equals("samples")||series.name().equals("setupSamples"))
            result.addProperty("projection","REFERENCED_PORTS");
        if(series.coverageDetail()!=null)result.add("coverageDetail",series.coverageDetail().deepCopy());
        result.addProperty("sourceCount",series.rows().size());
        if(rows.isEmpty())result.addProperty("emptyReason",series.rows().stream().noneMatch(r->r.gt()!=Integer.MIN_VALUE)
                ?"NO_TIME_COORDINATE":"EMPTY_FILTER");
        var range=page(args,result,s,selected+"|"+from+"|"+to,rows.size());
        var records=new JsonArray();
        long bytes=RunIndex.read(s.dir,snapshot,rows.subList(range.offset,range.end),records);
        boolean timed=!records.isEmpty(),ordered=timed;
        for(var rec:records) {
            var row=rec.getAsJsonObject();
            ordered&=row.has("seq");
            timed&=row.has("gt")&&row.has("phase");
        }
        result.addProperty("order",ordered?"NATIVE_SEQUENCE":timed?"ORIGINAL_BOUNDARIES":"RECORDED_POSITION");
        if(!ordered&&!timed&&!records.isEmpty())result.addProperty("temporalOrder","UNKNOWN");
        if(List.of("setupSpatial","setupSamples").contains(series.name()))result.addProperty("stage","setup");
        result.add("records",records);
        result.add("access",access(opened,bytes));
        s.check();
        return result;
    }
}

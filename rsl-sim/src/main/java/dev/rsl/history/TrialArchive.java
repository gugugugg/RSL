package dev.rsl.history;

import com.google.gson.*;
import dev.rsl.core.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import static dev.rsl.core.Json.obj;

/** Read-only, self-contained event archive. No server, compiler or project access is needed to inspect it. */
public final class TrialArchive {
    private static final String FORMAT="rsl.events/2";
    private static final String OPERATIONS="rsl.events/3";
    private static final List<String> CAPABILITIES=List.of("inventory.operations/1","inventory.flows/1");
    private static final String FILE="history.rsev";
    private static final List<String> TOP=List.of("injections","spatialSamples","players","chunkCommands","transfers");
    private static final List<String> PERIODS=List.of("playerParticipation","chunkActivity");
    private static final List<String> TRIAL=List.of("samples","events","driveReadbacks","evaluations","feedback","skipped","uncovered");
    private static final List<String> TRACK=List.of("events","operations","facts","motion","gaps");
    private TrialArchive() {}
    private static String text(JsonObject o,String key,String d) {
        return o!=null && o.has(key) && !o.get(key).isJsonNull()?o.get(key).getAsString():d;
    }
    private static int num(JsonObject o,String key,int d) {
        return o!=null && o.has(key) && !o.get(key).isJsonNull()?o.get(key).getAsInt():d;
    }
    private static JsonArray array(JsonObject o,String key) {
        return o!=null && o.has(key) && o.get(key).isJsonArray()?o.getAsJsonArray(key):new JsonArray();
    }
    private static Path archiveFile(Path run) {
        return Files.isRegularFile(run) && run.getFileName().toString().endsWith(".rsev")?run:run.resolve(FILE);
    }
    public static boolean exists(Path run) throws IOException {
        if(Files.isRegularFile(run.resolve("observations.json")))return true;
        Path file=archiveFile(run);
        if(!Files.isRegularFile(file))return false;
        try(var bytes=Files.newInputStream(file)) {
            // Earlier observed-world archives were line-delimited JSON, using the same suffix.
            return bytes.read()==0x1f && bytes.read()==0x8b;
        }
    }
    public static JsonObject write(Path run) throws IOException {
        return write(run,ObservationReader.read(run.resolve("observations.json")),
                Files.isRegularFile(run.resolve("branch.json"))?Json.read(run.resolve("branch.json")):null);
    }
    /** Receipt for the exact JSON stream decoded during execution. */
    public record Original(Path file,JsonObject data,long checksum) {
        public static Original read(Path file)throws IOException {
            try(var bytes=new CheckedInputStream(Files.newInputStream(file),new CRC32C());
                var input=new BufferedReader(new InputStreamReader(bytes,StandardCharsets.UTF_8),65536)) {
                var data=ObservationReader.read(input);
                if(data==null)throw new IOException("MISSING_TICK_ACCOUNTING observations.json");
                return new Original(file,data,bytes.getChecksum().getValue());
            }
        }
        private void copyTo(OutputStream output)throws IOException {
            try(var input=new CheckedInputStream(Files.newInputStream(file),new CRC32C())) {
                byte[] buffer=new byte[65536];
                int count;
                while((count=input.read(buffer))!=-1)output.write(buffer,0,count);
                if(input.getChecksum().getValue()!=checksum)
                    throw new IOException("EVIDENCE_MISMATCH observations.json changed before archiving");
            }
        }
    }
    public static JsonObject write(Path run,JsonObject raw,JsonObject branch) throws IOException {
        return write(run,raw,branch,null);
    }
    public static JsonObject write(Path run,JsonObject raw,JsonObject branch,Original original) throws IOException {
        var index=new JsonArray();
        for(var e:array(raw,"trials")) {
            var t=e.getAsJsonObject();
            var history=t.getAsJsonObject("history");
            index.add(obj("trial",t.get("id"),"samples",array(t,"samples").size(),"events",array(t,"events").size(),
                    "duration",t.get("duration"),"snapshots",array(history,"snapshots")));
        }
        String revision=text(raw,"semanticRevision",null);
        boolean modern=Semantics.isV3(revision);
        var summary=obj("format",modern?OPERATIONS:FORMAT,"runId",raw.get("runId"),"file",FILE,"trials",index);
        if(modern) {
            summary.addProperty("semanticRevision",revision);
            summary.add("capabilities",Json.GSON.toJsonTree(CAPABILITIES));
            summary.add("requiredCapabilities",Json.GSON.toJsonTree(CAPABILITIES));
        }
        describeScope(summary,raw);
        validate(raw,summary);
        Path staging=run.resolve(FILE+".partial");
        try(var compressed=new GZIPOutputStream(Files.newOutputStream(staging),65536) {
                { def.setLevel(Deflater.BEST_SPEED); }
            };
            var output=new BufferedWriter(new OutputStreamWriter(compressed,StandardCharsets.UTF_8),65536)) {
            output.write("{\"index\":");
            Json.GSON.toJson(summary,output);
            output.write(",\"observations\":");
            if(original!=null && original.data()==raw && original.file().equals(run.resolve("observations.json"))) {
                // Preserve the native stream without a second traversal of every sample.
                output.flush();
                original.copyTo(compressed);
            } else {
                Json.GSON.toJson(raw,output);
            }
            if(branch!=null) {
                output.write(",\"branch\":");
                Json.GSON.toJson(branch,output);
            }
            output.write('}');
        }
        Files.move(staging,run.resolve(FILE),StandardCopyOption.REPLACE_EXISTING);
        return summary;
    }
    public static JsonObject read(Path run) throws IOException {
        if(Files.isRegularFile(run.resolve("observations.json"))) {
            var raw=ObservationReader.read(run.resolve("observations.json"));
            validate(raw,null);
            return raw;
        }
        return compressed(run).getAsJsonObject("observations");
    }
    private static void required(JsonObject record) throws IOException {
        if(record==null || !record.has("requiredCapabilities"))return;
        if(!record.get("requiredCapabilities").isJsonArray())throw new IOException("HISTORY_CAPABILITIES");
        for(var capability:record.getAsJsonArray("requiredCapabilities"))
            if(!CAPABILITIES.contains(capability.getAsString()))
                throw new IOException("UNSUPPORTED_REQUIRED_EVENT "+capability);
    }
    public static void validate(JsonObject raw,JsonObject index) throws IOException {
        required(raw);
        required(index);
        String revision=text(raw,"semanticRevision",Semantics.V2);
        if(!Semantics.supported(revision))throw new IOException("SEMANTIC_REVISION "+revision);
        boolean modern=Semantics.isV3(revision);
        if(index!=null) {
            if(!(modern?OPERATIONS:FORMAT).equals(text(index,"format","")))throw new IOException("HISTORY_FORMAT");
            if(!Objects.equals(index.get("runId"),raw.get("runId")))throw new IOException("HISTORY_RUN_MISMATCH");
            if(!revision.equals(text(index,"semanticRevision",Semantics.V2)))
                throw new IOException("SEMANTIC_REVISION history index");
            if(modern && (!supportsOperations(index,"capabilities") || !supportsOperations(index,"requiredCapabilities")))
                throw new IOException("HISTORY_CAPABILITIES");
        }
        for(var item:array(raw,"trials")) {
            var history=item.getAsJsonObject().getAsJsonObject("history");
            required(history);
            if(!revision.equals(text(history,"semanticRevision",Semantics.V2)))
                throw new IOException("SEMANTIC_REVISION trial history");
            if(modern && (history==null || !supportsOperations(history,"capabilities") ||
                    !history.has("operations") || !history.get("operations").isJsonArray()))
                throw new IOException("MISSING_REQUIRED_EVENT inventory.operations/1");
        }
    }
    private static boolean supportsOperations(JsonObject record,String key) {
        var capabilities=array(record,key);
        return CAPABILITIES.stream().allMatch(name->capabilities.contains(new JsonPrimitive(name)));
    }
    private static JsonObject compressed(Path run) throws IOException {
        try(var input=new InputStreamReader(new GZIPInputStream(Files.newInputStream(archiveFile(run)),65536),StandardCharsets.UTF_8)) {
            var data=ObservationReader.read(input);
            if(!data.has("index") || !data.has("observations"))throw new IOException("HISTORY_FORMAT");
            validate(data.getAsJsonObject("observations"),data.getAsJsonObject("index"));
            return data;
        }
    }

    private static void describeScope(JsonObject target,JsonObject raw) {
        if(!raw.has("logicTrace"))return;
        var scope=raw.getAsJsonObject("logicTrace");
        var internal=scope.getAsJsonObject("internal");
        target.add("eventScope",scope.get("eventScope"));
        target.add("internalEvents",internal.get("count"));
        target.addProperty("internalEventsEmbedded",internal.has("payload"));
    }

    public static JsonObject show(Path run,int gt,String phase) throws IOException {
        return show(run,gt,phase,null);
    }
    public static JsonObject show(Path run,int gt,String phase,String selected) throws IOException {
        if(!Set.of("pre","post","tick","action","any").contains(phase))throw new IllegalArgumentException("Unknown phase "+phase);
        Path folder=Files.isDirectory(run)?run:run.toAbsolutePath().getParent();
        boolean original=Files.isRegularFile(folder.resolve("observations.json"))
                &&(Files.isDirectory(run)||run.getFileName().toString().equals(FILE));
        var archive=original?null:compressed(run);
        var raw=original?read(folder):archive.getAsJsonObject("observations");
        if(Files.isRegularFile(folder.resolve("report.json"))&&
                (Files.isDirectory(run)||run.getFileName().toString().equals(FILE))) {
            var manifest=Json.read(folder.resolve("report.json"));
            if(!text(manifest,"semanticRevision",Semantics.V2).equals(text(raw,"semanticRevision",Semantics.V2)))
                throw new IOException("SEMANTIC_REVISION report.json");
            for(String name:List.of("runId","candidateId","fixtureId","profileId","specId","planId"))
                if(manifest.has(name)&&!Objects.equals(manifest.get(name),raw.get("fixtureId".equals(name)?"candidateId":name)))
                    throw new IOException("HISTORY_RUN_MISMATCH "+name);
        }
        var result=obj("level","L1","runId",raw.get("runId"),"candidateId",raw.get("candidateId"),
                "specId",raw.get("specId"),"gt",gt,"phase",phase);
        for(String k:List.of("profileId","minecraft","seed","dimensions","mounts","planId","semanticRevision"))
            if(raw.has(k))result.add(k,raw.get(k));
        var installed=new JsonObject();
        for(String k:List.of("cells","ports","dimension","dimensions","mounts"))
            if(raw.has(k))installed.add(k,raw.get(k));
        if(!installed.isEmpty())result.add("installation",installed);
        result.addProperty("evidenceSource",original?"observations.json":FILE);
        describeScope(result,raw);
        if(archive!=null && archive.has("branch"))result.add("branch",archive.get("branch"));
        else if(original&&Files.isRegularFile(folder.resolve("branch.json")))
            result.add("branch",Json.read(folder.resolve("branch.json")));
        var rows=new JsonArray();
        for(var entry:array(raw,"trials")) {
            var trial=entry.getAsJsonObject();
            if(selected!=null && !selected.equals(text(trial,"id","")))continue;
            var row=obj("id",trial.get("id"),"duration",trial.get("duration"),"warmup",trial.get("warmup"));
            for(String k:TRIAL)row.add(k,at(trial,k,gt,phase));
            var samples=array(trial,"samples");
            if(!samples.isEmpty()) {
                int start=num(samples.get(0).getAsJsonObject(),"gt",0);
                int end=num(samples.get(samples.size()-1).getAsJsonObject(),"gt",0);
                row.add("sampleRange",obj("fromGt",start,"toGt",end));
                row.addProperty("inRange",start<=gt && gt<=end);
            }
            String support=switch(phase) {case "tick"->"pre";case "action"->"post";default->phase;};
            if(at(trial,"samples",gt,support).isEmpty()) {
                row.addProperty("reason","MISSING_SAMPLE");
                row.addProperty("status","INCONCLUSIVE");
                result.addProperty("status","INCONCLUSIVE");
                result.addProperty("reason","MISSING_SAMPLE");
            }
            var history=trial.getAsJsonObject("history");
            if(history!=null) {
                var flow=new JsonObject();
                for(String k:TRACK)flow.add(k,at(history,k,gt,phase));
                flow.add("snapshots",snapshotFiles(run,at(history,"snapshots",gt,phase)));
                var boundaries=new JsonArray();
                for(var cut:at(history,"samples",gt,phase))
                    boundaries.add(atBoundary(history,cut.getAsJsonObject()));
                flow.add("boundaries",boundaries);
                for(String k:List.of("observed","completedGt","worldSeed","trialSeed","randomSource"))
                    if(history.has(k))flow.add(k,history.get(k));
                row.add("history",flow);
            }
            rows.add(row);
        }
        if(rows.isEmpty())throw new IllegalArgumentException("找不到已记录的试次 "+selected);
        result.add("trials",rows);
        for(var keys:List.of(TOP,PERIODS))for(String name:keys) {
            var observed=at(raw,name,gt,phase);
            if(selected!=null)observed.asList().removeIf(e->!selected.equals(text(e.getAsJsonObject(),"trial",selected)));
            result.add(name,observed);
        }
        return result;
    }
    private static JsonArray snapshotFiles(Path run,JsonArray saved) {
        var snapshots=saved.deepCopy();
        Path folder=archiveFile(run).toAbsolutePath().normalize().getParent();
        for(var value:snapshots) {
            var entry=value.getAsJsonObject();
            if(!entry.has("path"))continue;
            String reason=null;
            try {
                Path relative=Path.of(text(entry,"path",""));
                Path target=folder.resolve(relative).normalize();
                if(relative.isAbsolute() || !target.startsWith(folder))reason="SNAPSHOT_OUTSIDE_RUN";
                else if(!Files.isRegularFile(target))reason="SNAPSHOT_FILE_MISSING";
                else if(!target.toRealPath().startsWith(folder.toRealPath()))reason="SNAPSHOT_OUTSIDE_RUN";
                else if(!Files.isReadable(target))reason="SNAPSHOT_FILE_UNREADABLE";
            } catch(InvalidPathException invalid) {
                reason="SNAPSHOT_PATH_INVALID";
            } catch(IOException unavailable) {
                reason="SNAPSHOT_FILE_UNREADABLE";
            }
            entry.addProperty("available",reason==null);
            if(reason!=null)entry.addProperty("availabilityReason",reason);
        }
        return snapshots;
    }
    private record Slot(String holder,String item) {}
    private static JsonObject atBoundary(JsonObject history,JsonObject cut) {
        int through=num(cut,"seq",-1);
        int gt=num(cut,"gt",-1);
        var prefix=new LinkedHashMap<Slot,Integer>();
        var result=cut.deepCopy();
        var gaps=new JsonArray();
        for(var e:array(history,"gaps")) {
            var gap=e.getAsJsonObject();
            if(gap.has("phase") && "pre".equals(text(cut,"phase","")) && !included(gap,gt))continue;
            if(num(gap,"seq",0)<=through && num(gap,"gt",0)<=gt)gaps.add(gap);
        }
        for(var e:array(history,"events")) {
            var event=e.getAsJsonObject();
            if(num(event,"seq",Integer.MAX_VALUE)>through)break;
            var item=text(event,"item","");
            int n=num(event,"count",0);
            if(event.has("from")) {
                var key=new Slot(text(event,"from",""),item);
                int left=prefix.getOrDefault(key,0)-n;
                if(left<0)gaps.add(obj("reason","INVENTORY_CONFLICT","event",event));
                if(left==0)prefix.remove(key);else prefix.put(key,left);
            }
            if(event.has("to"))prefix.merge(new Slot(text(event,"to",""),text(event,"outputItem",item)),
                    num(event,"outCount",n),Math::addExact);
        }
        if(gaps.isEmpty()) {
            var stacks=new JsonArray();
            prefix.forEach((slot,count)->stacks.add(obj("holder",slot.holder,"item",slot.item,"count",count)));
            result.add("inventory",stacks);
        } else result.add("gaps",gaps);
        var latest=new LinkedHashMap<String,JsonObject>();
        for(var e:array(history,"motion")) {
            var position=e.getAsJsonObject();
            if(num(position,"gt",Integer.MAX_VALUE)>gt)break;
            if("pre".equals(text(cut,"phase","")) && !included(position,gt))continue;
            latest.put(text(position,"uuid",text(position,"at","")),position);
        }
        result.add("lastObservedPositions",Json.GSON.toJsonTree(latest.values()));
        return result;
    }
    public static String samplePhase(JsonObject row,String fallback) {
        if(row.has("samplePhase"))return text(row,"samplePhase",fallback);
        if(row.has("data") && row.get("data").isJsonObject()) {
            var data=row.getAsJsonObject("data");
            if(data.has("phase") && data.get("phase").isJsonPrimitive()) {
                String phase=text(data,"phase","");
                if(phase.equals("pre") || phase.equals("post"))return phase;
            }
        }
        return switch(text(row,"phase",fallback)) {
            case "tick" -> "pre";
            case "action" -> "post";
            default -> text(row,"phase",fallback);
        };
    }
    private static JsonArray at(JsonObject raw,String field,int gt,String phase) {
        var rows=new JsonArray();
        for(var e:array(raw,field)) {
            var row=e.getAsJsonObject();
            if(row.has("fromGt") && row.has("toGt") && !row.has("gt")) {
                if(gt<num(row,"fromGt",0) || gt>num(row,"toGt",0))continue;
            } else if(num(row,"gt",Integer.MIN_VALUE)!=gt)continue;
            String fallback=switch(field) {
                case "injections","chunkCommands","driveReadbacks","players" -> "action";
                case "feedback","uncovered","skipped" -> "post";
                case "transfers" -> "tick";
                default -> "";
            };
            if(!phase.equals("any")) {
                String slice=phase.equals("pre") || phase.equals("post")?
                        samplePhase(row,fallback):text(row,"phase",fallback);
                if(!slice.isEmpty() && !phase.equals(slice))continue;
            }
            rows.add(row);
        }
        return rows;
    }

    private static JsonObject find(JsonObject raw,String name) {
        for(var e:array(raw,"trials"))if(name.equals(text(e.getAsJsonObject(),"id","")))return e.getAsJsonObject();
        return null;
    }
    public static JsonObject trial(JsonObject raw,String name) {
        if(name==null && array(raw,"trials").size()==1)return array(raw,"trials").get(0).getAsJsonObject();
        var found=name==null?null:find(raw,name);
        if(found==null)throw new IllegalArgumentException("请选择已记录的试次 "+name);
        return found;
    }
    private static boolean included(JsonObject row,Integer boundary) {
        if(boundary==null)return true;
        int t=num(row,"gt",Integer.MAX_VALUE);
        return t<boundary || t==boundary && "pre".equals(samplePhase(row,"action"));
    }
    private static List<JsonObject> slice(JsonObject data,String key,String trial,Integer boundary) {
        var rows=new ArrayList<JsonObject>();
        for(var e:array(data,key)) {
            var row=e.getAsJsonObject();
            if(trial!=null && !trial.equals(text(row,"trial",trial)))continue;
            if(!row.has("gt") && row.has("fromGt") && row.has("toGt")) {
                int start=num(row,"fromGt",0);
                if(boundary!=null && start>boundary)continue;
                row=row.deepCopy();
                row.addProperty("gt",start);
                if(boundary!=null)row.addProperty("toGt",Math.min(boundary,num(row,"toGt",0)));
            } else if(boundary!=null && "transfers".equals(key) && !row.has("phase")) {
                if(num(row,"gt",Integer.MAX_VALUE)>boundary)continue;
            } else if(!included(row,boundary))continue;
            if(boundary!=null && row.has("throughGt") && point(row,true)>2L*boundary) {
                row=row.deepCopy();
                row.addProperty("throughGt",boundary);
                if(row.has("throughPhase"))row.addProperty("throughPhase","pre");
            }
            if(key.equals("events") && row.has("phase") && row.has("kind")) {
                row=row.deepCopy();
                row.addProperty("samplePhase",samplePhase(row,""));
            }
            if(row.has("nativeTime") || row.has("effectiveNativeTime") || row.has("nativeGt")) {
                row=row.deepCopy();
                for(String k:List.of("nativeTime","effectiveNativeTime","nativeGt"))row.remove(k);
            }
            rows.add(row);
        }
        return rows;
    }
    private static JsonObject earlier(JsonObject a,JsonObject b) {
        if(a==null)return b;
        if(b==null)return a;
        int x=num(a,"gt",Integer.MIN_VALUE),y=num(b,"gt",Integer.MIN_VALUE);
        if(x!=y)return x<y?a:b;
        var phases=List.of("tick","pre","action","post");
        return phases.indexOf(text(a,"phase",""))<=phases.indexOf(text(b,"phase",""))?a:b;
    }
    private static JsonObject difference(JsonObject a,JsonObject b,String path,String key,String trial,Integer boundary) {
        var x=slice(a,key,trial,boundary);
        var y=slice(b,key,trial,boundary);
        for(int i=0;i<Math.max(x.size(),y.size());i++) {
            var before=i<x.size()?x.get(i):null;
            var after=i<y.size()?y.get(i):null;
            if(Objects.equals(before,after))continue;
            var at=earlier(before,after);
            return obj("trial",trial,"path",path+key+"/"+i,"gt",at.get("gt"),"phase",at.get("phase"),
                    "expected",before,"observed",after);
        }
        return null;
    }

    private static long point(JsonObject row,boolean end) {
        return 2L*num(row,end?"throughGt":"gt",num(row,"gt",0))+
                ("post".equals(text(row,end?"throughPhase":"phase",text(row,"phase","pre")))?1:0);
    }
    /** Compare run-length encoded channels in phase order. A branch owns the
     * suffix after pre(boundary), even when an interval spans both sides. */
    private static JsonObject contacts(JsonObject a,JsonObject b,String prefix,String trial,Integer boundary) {
        var left=array(a,"contactEvidence");
        var right=array(b,"contactEvidence");
        String path=prefix+"contactEvidence/";
        if(left.size()!=right.size())return obj("path",path+"length","trial",trial,
                "expected",left.size(),"observed",right.size());
        long cutoff=boundary==null?Long.MAX_VALUE:2L*boundary;
        JsonObject difference=null;
        for(int i=0;i<left.size();i++) {
            var x=left.get(i).getAsJsonObject();
            var y=right.get(i).getAsJsonObject();
            String p=path+i+"/";
            for(String name:List.of("from","to","part","medium","connection","dimension","world","samples")) {
                if(name.equals("samples")&&boundary!=null)continue;
                if(!Objects.equals(x.get(name),y.get(name)))return obj("path",p+name,"trial",trial,
                        "expected",x.get(name),"observed",y.get(name));
            }
            var xs=array(x,"intervals");
            var ys=array(y,"intervals");
            for(int j=0;j<Math.max(xs.size(),ys.size());j++) {
                var prior=j<xs.size()?xs.get(j).getAsJsonObject():null;
                var after=j<ys.size()?ys.get(j).getAsJsonObject():null;
                long l=prior==null?Long.MAX_VALUE:point(prior,false);
                long r=after==null?Long.MAX_VALUE:point(after,false);
                long first=Math.min(l,r);
                if(first>cutoff)break;
                if(l==r&&Objects.equals(prior.get("cells"),after.get("cells"))) {
                    long e=Math.min(point(prior,true),cutoff),f=Math.min(point(after,true),cutoff);
                    if(e==f)continue;
                    first=Math.min(e,f)+1;
                }
                difference=earlier(difference,obj("trial",trial,"path",p+"intervals/"+j,
                    "gt",Math.floorDiv(first,2),"phase",first%2==0?"pre":"post",
                    "expected",prior,"observed",after));
                break;
            }
        }
        return difference;
    }

    /** The exclusive suffix starts at the action phase of the requested boundary. */
    public static JsonObject compare(JsonObject reference,JsonObject child,String selected,Integer boundary) {
        var result=obj("reference",reference.get("runId"),"runId",child.get("runId"),
                "range",boundary==null?"complete":"through pre("+boundary+")");
        JsonObject first=null;
        String revision=text(reference,"semanticRevision",Semantics.V2);
        String observed=text(child,"semanticRevision",Semantics.V2);
        if(!revision.equals(observed))first=obj("path","semanticRevision","expected",revision,"observed",observed);
        if(reference.has("logicTrace") || child.has("logicTrace")) {
            result.addProperty("eventScope","ports+storage");
            result.addProperty("internalEventsCompared",false);
            if(first==null && reference.has("logicTrace")!=child.has("logicTrace"))
                first=obj("path","logicTrace/eventScope","reason","DIFFERENT_EVENT_SCOPE");
        }
        if(first==null)for(String field:List.of("candidateId","profileId","minecraft","seed","dimensions","mounts","cells","ports")) {
            if(!Objects.equals(reference.get(field),child.get(field))) {
                first=obj("path",field,"expected",reference.get(field),"observed",child.get(field));
                break;
            }
        }
        if(first==null && selected==null && array(reference,"trials").size()!=array(child,"trials").size())
            first=obj("path","trials.length","expected",array(reference,"trials").size(),"observed",array(child,"trials").size());
        var names=new LinkedHashSet<String>();
        if(selected!=null)names.add(selected);
        else for(var t:array(reference,"trials"))names.add(text(t.getAsJsonObject(),"id",""));
        if(names.isEmpty() && first==null)first=obj("path","trials","reason","NO_TRIAL_EVIDENCE");
        for(String trial:names) {
            if(first!=null)break;
            var a=find(reference,trial);
            var b=find(child,trial);
            if(a==null || b==null || array(a,"samples").isEmpty() || array(b,"samples").isEmpty()) {
                first=obj("path","trials/"+trial,"reason","MISSING_SAMPLES");
                break;
            }
            if(boundary!=null && (at(a,"samples",boundary,"pre").isEmpty() || at(b,"samples",boundary,"pre").isEmpty())) {
                first=obj("path","trials/"+trial+"/pre","gt",boundary,"reason","MISSING_PRE");
                break;
            }
            String prefix="trials/"+trial+"/";
            first=earlier(first,contacts(a,b,prefix,trial,boundary));
            for(String key:TRIAL)first=earlier(first,difference(a,b,prefix,key,trial,boundary));
            for(String key:TOP)first=earlier(first,difference(reference,child,"",key,trial,boundary));
            for(String key:PERIODS)first=earlier(first,difference(reference,child,"",key,trial,boundary));
            var ah=a.getAsJsonObject("history");
            var bh=b.getAsJsonObject("history");
            if((ah==null)!=(bh==null)) {
                first=earlier(first,obj("path",prefix+"history","reason","MISSING_HISTORY"));
            } else if(ah!=null) {
                for(String key:TRACK)first=earlier(first,difference(ah,bh,prefix+"history/",key,trial,boundary));
                for(String key:List.of("worldSeed","trialSeed","randomSource","observed"))
                    if(!Objects.equals(ah.get(key),bh.get(key)))
                        first=earlier(first,obj("path",prefix+"history/"+key,"expected",ah.get(key),"observed",bh.get(key)));
                if(boundary==null && !Objects.equals(ah.get("endingInventory"),bh==null?null:bh.get("endingInventory")))
                    first=earlier(first,obj("path",prefix+"history/endingInventory","gt",a.get("duration"),"phase","post",
                            "expected",ah.get("endingInventory"),"observed",bh==null?null:bh.get("endingInventory")));
            }
        }
        result.addProperty("identical",first==null);
        if(first!=null)result.add("firstDifference",first);
        return result;
    }
}

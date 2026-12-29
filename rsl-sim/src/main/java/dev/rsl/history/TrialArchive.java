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
    private static final String FILE="history.rsev";
    private static final List<String> TOP=List.of("injections","spatialSamples","players","chunkCommands","transfers");
    private static final List<String> PERIODS=List.of("playerParticipation","chunkActivity");
    private static final List<String> TRIAL=List.of("samples","events","driveReadbacks","evaluations","feedback","skipped","uncovered");
    private static final List<String> TRACK=List.of("events","facts","motion","gaps");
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
        var raw=Json.read(run.resolve("observations.json"));
        var index=new JsonArray();
        for(var e:array(raw,"trials")) {
            var t=e.getAsJsonObject();
            var history=t.getAsJsonObject("history");
            index.add(obj("trial",t.get("id"),"samples",array(t,"samples").size(),"events",array(t,"events").size(),
                    "duration",t.get("duration"),"snapshots",array(history,"snapshots")));
        }
        var summary=obj("format",FORMAT,"runId",raw.get("runId"),"file",FILE,"trials",index);
        try(var compressed=new GZIPOutputStream(Files.newOutputStream(run.resolve(FILE)));
            var output=new OutputStreamWriter(compressed,StandardCharsets.UTF_8)) {
            var contents=new JsonObject();
            contents.add("index",summary);
            contents.add("observations",raw);
            if(Files.isRegularFile(run.resolve("branch.json")))contents.add("branch",Json.read(run.resolve("branch.json")));
            Json.GSON.toJson(contents,output);
        }
        return summary;
    }
    public static JsonObject read(Path run) throws IOException {
        if(Files.isRegularFile(run.resolve("observations.json")))return Json.read(run.resolve("observations.json"));
        return compressed(run).getAsJsonObject("observations");
    }
    private static JsonObject compressed(Path run) throws IOException {
        try(var input=new InputStreamReader(new GZIPInputStream(Files.newInputStream(archiveFile(run))),StandardCharsets.UTF_8)) {
            var data=Json.GSON.fromJson(input,JsonObject.class);
            if(!FORMAT.equals(text(data.getAsJsonObject("index"),"format","")))throw new IOException("HISTORY_FORMAT");
            return data;
        }
    }

    public static JsonObject show(Path run,int gt,String phase) throws IOException {
        return show(run,gt,phase,null);
    }
    public static JsonObject show(Path run,int gt,String phase,String selected) throws IOException {
        if(!Set.of("pre","post","tick","action","any").contains(phase))throw new IllegalArgumentException("Unknown phase "+phase);
        var archive=Files.isRegularFile(archiveFile(run))?compressed(run):null;
        var raw=archive==null?read(run):archive.getAsJsonObject("observations");
        var result=obj("level","L1","runId",raw.get("runId"),"candidateId",raw.get("candidateId"),
                "specId",raw.get("specId"),"gt",gt,"phase",phase);
        for(String k:List.of("profileId","minecraft","seed","dimensions","mounts","planId"))
            if(raw.has(k))result.add(k,raw.get(k));
        var installed=new JsonObject();
        for(String k:List.of("cells","ports","dimension","dimensions","mounts"))
            if(raw.has(k))installed.add(k,raw.get(k));
        if(!installed.isEmpty())result.add("installation",installed);
        if(archive!=null && archive.has("branch"))result.add("branch",archive.get("branch"));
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

    /** The exclusive suffix starts at the action phase of the requested boundary. */
    public static JsonObject compare(JsonObject reference,JsonObject child,String selected,Integer boundary) {
        var result=obj("reference",reference.get("runId"),"runId",child.get("runId"),
                "range",boundary==null?"complete":"through pre("+boundary+")");
        JsonObject first=null;
        for(String field:List.of("candidateId","profileId","minecraft","seed","dimensions","mounts","cells","ports")) {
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

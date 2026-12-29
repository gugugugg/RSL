package dev.rsl.engine;

import com.google.gson.*;
import dev.rsl.core.Json;
import java.io.*;
import java.nio.file.*;
import java.util.concurrent.locks.LockSupport;
import static dev.rsl.core.Json.obj;
import static java.nio.file.StandardCopyOption.*;

/** Optional, process-local controller for an isolated simulation. Publication happens at end of tick. */
final class LiveDebug {
    private final Path directory;
    private final JsonArray breakpoints;
    private final JsonArray history=new JsonArray();
    private final java.util.List<Object> fresh=new java.util.ArrayList<>();
    private final String id;
    private boolean paused,oneTick;
    private double speed;
    private int events,lastSeq;
    private long boundary;
    private JsonObject pending,lastStop;
    private LiveDebug(Path directory,JsonObject config) {
        this.directory=directory;
        id=directory.getFileName().toString();
        breakpoints=config.has("breakpoints")?config.getAsJsonArray("breakpoints"):new JsonArray();
        paused=config.has("paused")&&config.get("paused").getAsBoolean();
        speed=config.has("speed")?config.get("speed").getAsDouble():1;
    }
    static LiveDebug open(Path dir,Path source) throws IOException {
        Path cfg=source.resolve("debug.json");
        return Files.isRegularFile(cfg)?new LiveDebug(dir,Json.read(cfg)):null;
    }
    void event(Object e) {
        var event=e instanceof JsonObject row?row:Json.GSON.toJsonTree(e).getAsJsonObject();
        events++;
        if(event.has("seq"))lastSeq=event.get("seq").getAsInt();
        fresh.add(e);
        if(pending!=null||breakpoints.isEmpty())return;
        for(var cut:breakpoints) {
            if(matches(cut.getAsJsonObject(),event)) {
                pending=event;break;
            }
        }
    }
    private static boolean matches(JsonObject cut,JsonObject observed) {
        for(var condition:cut.entrySet()) {
            String key=condition.getKey();
            if(key.equals("edge")) {
                if(!observed.has("before") || !observed.has("after")
                        || "drive".equals(observed.get("kind").getAsString()))return false;
                boolean prior=observed.get("before").getAsInt()!=0;
                boolean current=observed.get("after").getAsInt()!=0;
                if(prior==current || !(current?"rise":"fall").equals(condition.getValue().getAsString()))return false;
            } else if(!condition.getValue().equals(observed.get(key)))return false;
        }
        return true;
    }
    void sample(String trial,Object value) throws IOException {
        var row=Json.GSON.toJsonTree(value).getAsJsonObject();
        row.addProperty("trial",trial);
        if(pending==null)for(var cut:breakpoints) {
            var rule=cut.getAsJsonObject();
            if(rule.has("phase") && matches(rule,row)) { pending=row.deepCopy();break; }
        }
        row.add("events",Json.GSON.toJsonTree(fresh));
        Files.writeString(directory.resolve("samples.jsonl"),Json.GSON.toJson(row)+"\n",
                StandardOpenOption.CREATE,StandardOpenOption.APPEND);
        fresh.clear();
    }
    private void publish(String file,JsonObject data) throws IOException,InterruptedException {
        Path tmp=directory.resolve(file+".part");
        Json.write(tmp,data);
        Path target=directory.resolve(file);
        for(;;) {
            try {Files.move(tmp,target,ATOMIC_MOVE,REPLACE_EXISTING);return;}
            catch(AtomicMoveNotSupportedException e){ Files.move(tmp,target,REPLACE_EXISTING);return; }
            catch(AccessDeniedException openReader) {
                // Windows Python clients can hold the previous snapshot without FILE_SHARE_DELETE.
                if(!Files.isRegularFile(target)||!Files.isWritable(target))throw openReader;
                Thread.sleep(15);
            }
        }
    }
    private void command(String trial,int gt) throws IOException {
        Path file=directory.resolve("control.json");
        if(!Files.isRegularFile(file))return;
        JsonObject cmd=Json.read(file);
        Files.delete(file);
        String action=cmd.get("action").getAsString();
        switch(action) {
            case "step" -> {paused=false;oneTick=true;}
            case "pause" -> paused=true;
            case "resume" -> {paused=false;oneTick=false;}
            case "speed" -> speed=cmd.get("speed").getAsDouble();
            case "cancel" -> throw new IOException("Debug run cancelled");
            default -> throw new IOException("Unknown debug action "+action);
        }
        history.add(obj("trial",trial,"gt",gt,"phase","post","action",action,"speed",speed));
    }
    void after(String trial,int gt,Object sample,boolean last) throws IOException,InterruptedException {
        boolean stepped=oneTick;
        if(stepped){paused=true;oneTick=false;}
        if(pending!=null)paused=true;
        var cursor=obj("runId",id,"trial",trial,"stage","timeline","gt",gt,"phase","post");
        var trigger=pending==null?null:pending.deepCopy();
        var state=obj("runId",id,"trial",trial,"gt",gt,"phase","post","sample",sample,
                "trigger",trigger,"cursor",cursor,"eventCount",events,"lastEventSeq",lastSeq);
        pending=null;
        boolean changed=true,logged=false;
        do {
            if(Files.isRegularFile(directory.resolve("control.json"))) {
                command(trial,gt);changed=true;
            }
            if(changed) {
                if((paused||last) && !logged) {
                    String reason=trigger!=null?"breakpoint":stepped?"step":last?"end":"pause";
                    lastStop=obj("trial",trial,"gt",gt,"phase","post","trigger",trigger,"cursor",cursor,"reason",reason);
                    history.add(lastStop);
                    logged=true;
                }
                if(lastStop!=null)state.add("safeStop",lastStop);
                state.addProperty("speed",speed);
                state.addProperty("status",last?"COMPLETE":paused?"PAUSED":"RUNNING");
                publish("live.json",state);
                if(!history.isEmpty()||last)publish("breakpoints.json",obj("runId",id,"actions",history,"final",last));
                changed=false;
            }
            if(paused&&!last)Thread.sleep(15);
        } while(paused&&!last);
        if(speed>0&&boundary!=0) {
            long wait=(long)(50_000_000/speed)-(System.nanoTime()-boundary);
            if(wait>0)LockSupport.parkNanos(wait);
        }
        boundary=System.nanoTime();
        if(last)lastSeq=0;
    }
}

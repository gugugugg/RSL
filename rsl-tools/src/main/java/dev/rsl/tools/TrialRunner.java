package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.bridge.Jobs;
import dev.rsl.core.*;
import dev.rsl.route.WorkBudget;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.*;

import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

/** The coordinator owns admission and receipts. Each game process sees the unchanged full plan. */
final class TrialRunner {
    private final Path release;
    private final boolean direct,offline;
    private NativeEngine engine;
    dev.rsl.history.TrialArchive.Original original;
    private final Map<Path,Long> childrenRead=new LinkedHashMap<>();
    private final List<Path> scratch=new ArrayList<>();

    TrialRunner(JsonObject request) {
        this(home(),yes(request,"offline",true),File.separatorChar=='/' ||
                (!"0".equals(System.getenv("RSL_DIRECT_ENGINE")) && Files.isDirectory(home().resolve("tools/lib"))
                        && !Files.isRegularFile(home().resolve("gradlew.bat"))));
    }
    private TrialRunner(Path release,boolean offline,boolean direct) {
        this.release=release;
        this.offline=offline;
        this.direct=direct;
    }

    static final class Account implements AutoCloseable {
        private final WorkBudget budget;
        private final List<WorkBudget.Reservation> tickets;
        private int dispatched;
        Account(WorkBudget budget,String id,int attempt,Scenario spec,JsonObject reservation) {
            this.budget=budget;
            tickets=budget.reserveTrials(id,attempt,spec.trials().stream().map(t->InputPolicy.maxTicks(spec,t)).toList());
            var rows=new JsonArray();
            for (int i=0;i<tickets.size();i++) {
                var ticket=tickets.get(i);
                rows.add(obj("allocation",ticket.id(),"trialIndex",i,"trial",spec.trials().get(i).id(),"reservedGt",ticket.amount()));
            }
            reservation.addProperty("allocation",tickets.getFirst().id());
            reservation.add("allocations",rows);
            reservation.addProperty("attempt",attempt);
        }
        void started(int index) { dispatched=index+1; }
        void checkpoint(int index) { budget.checkpoint("dispatch trial "+index); }
        void charge(int index,long ticks) { tickets.get(index).settle(ticks); }
        @Override public void close() {
            // A dispatched world with no matching receipt stays reserved, even if a sibling completed.
            for(int i=dispatched;i<tickets.size();i++) tickets.get(i).settle(0);
        }
    }

    static void standalone(Path release,Path runs,Path input,String id) throws Exception {
        var dir=runs.toAbsolutePath().resolve(id);
        var spec=Json.read(input.resolve("scenario.json"),Scenario.class);
        var reservation=Files.isRegularFile(input.resolve("reservation.json"))?Json.read(input.resolve("reservation.json")):null;
        try(var timing=new RunTiming(dir,"standalone")) {
            new TrialRunner(release,true,true).run(dir,input.toAbsolutePath(),spec,null,null,reservation,timing,null);
        }
    }

    JsonObject run(Path dir,Path input,Scenario spec,Jobs.Context job,Account account,JsonObject reservation,
                   RunTiming timing,Blueprint physical) throws Exception {
        original=null;
        childrenRead.clear();
        scratch.clear();
        String id=dir.getFileName().toString();
        boolean multi=spec.trials().size()>1;
        var children=new ArrayList<TrialArchive.Isolated>();
        var suite=new StringBuilder("<testsuite>\n");
        for(int i=0;i<spec.trials().size();i++) {
            if(job!=null)job.checkpoint();
            var trial=spec.trials().get(i);
            var row=timing.trial(i,trial.id());
            Path target=multi?dir.resolve("trials/"+i):dir.getParent();
            Path child=Files.createDirectories(target.resolve(id));
            var log=dir.resolve("server.log");
            ProcessBuilder command;
            if(direct) {
                boolean hit=engine!=null && engine.current();
                if(!hit)engine=new NativeEngine(release);
                row.addProperty("preparedReuse",hit);
                row.addProperty("runner","java");
                row.addProperty("tier1",NativeEngine.tier1());
                timing.mark(row,"dependenciesReady");
                command=engine.command(target,input,id,spec);
                scratch.add(command.directory().toPath());
                timing.mark(row,"worldPrepared");
            } else {
                Path script=release.resolve("scripts/Run-World.ps1");
                if(!Files.isRegularFile(script))throw new IOException("缺少原生运行器 "+script);
                var args=new ArrayList<>(List.of("pwsh","-NoProfile","-File",script.toString(),"-Mode","execute",
                        "-Id",id,"-Results",target.toString(),"-InputPath",input.toString(),"-JavaHome",System.getProperty("java.home")));
                if(offline)args.add("-Offline");
                command=new ProcessBuilder(args);
                String batch=UUID.randomUUID().toString().replace("-","");
                command.environment().put("RSL_EXECUTION_BATCH",batch);
                scratch.add(Files.isRegularFile(release.resolve("gradlew.bat"))?
                        release.resolve(".lab/runs").resolve(batch).resolve(id):target.resolve(".engine").resolve(batch));
                row.addProperty("runner","powershell");
            }
            if(multi)command.environment().put("RSL_TRIAL_INDEX",Integer.toString(i));
            else command.environment().remove("RSL_TRIAL_INDEX");
            if(job!=null)job.checkpoint();
            else if(account!=null)account.checkpoint(i);
            var process=command.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).start();
            if(account!=null)account.started(i);
            timing.mark(row,"processStarted");
            row.addProperty("launcherPid",process.pid());
            if(job!=null)job.event(obj("event","trial_started","runId",id,"attempt",job.attempt(),"trialIndex",i,
                    "trial",trial.id(),"allocation",reservation.getAsJsonArray("allocations").get(i).getAsJsonObject().get("allocation")));
            boolean requested=false;
            while(!process.waitFor(1,TimeUnit.SECONDS)) {
                if(job!=null && !requested && job.cancelled()) {
                    requested=true;
                    if(Files.exists(input.resolve("debug.json")))Json.write(child.resolve("control.json"),obj("action","cancel"));
                    job.event(obj("event","stopping_after_world","runId",id,"trialIndex",i));
                }
            }
            timing.mark(row,"processExited");
            row.addProperty("exitCode",process.exitValue());
            boolean success=process.exitValue()==0 && Files.isRegularFile(child.resolve("execution.json"))
                    && Files.isRegularFile(child.resolve("gametest.xml")) && Files.isRegularFile(child.resolve("observations.json"));
            Readback read=null;
            Exception invalidBill=null;
            try {
                read=readback(child,spec,physical,reservation,i,success,timing,row);
            } catch(IOException | RuntimeException invalid) {
                String reason=Objects.toString(invalid.getMessage(),"");
                String code=reason.startsWith("MISSING_TICK_ACCOUNTING")?"MISSING_TICK_ACCOUNTING":"RECEIPT_MISMATCH";
                row.addProperty("accountingStatus","PENDING_ACCOUNTING");
                row.addProperty("accountingIssue",code);
                if(success)throw new IOException(code+" PENDING_ACCOUNTING "+id+"/"+i+" "+reason,invalid);
                invalidBill=invalid;
            }
            // Never release a successful trial's reservation before both receipts and identities agree.
            JsonObject bill=read==null?null:read.bill();
            if(bill!=null) {
                if(account!=null)account.charge(i,read.ticks());
                timing.mark(row,"metered");
                row.addProperty("advancedGt",read.ticks());
                row.add("tickUsage",bill.get("tickUsage"));
            }
            if(multi)for(var name:List.of("native-started.json","profile-check.json","active-profile.json","world.json","site.json")) {
                Path file=child.resolve(name);
                if(Files.exists(file) && (!success || !Files.exists(dir.resolve(name))))
                    Files.copy(file,dir.resolve(name),StandardCopyOption.REPLACE_EXISTING);
            }
            Path launcher=child.resolve("launcher-timing.json");
            if(!direct && Files.isRegularFile(launcher)) {
                var script=Json.read(launcher);
                row.add("launcher",script);
                if(!success && bill==null && Files.notExists(child.resolve("tick-usage.json")) &&
                        new JsonPrimitive(false).equals(script.get("dispatched")) &&
                        Files.notExists(child.resolve("native-started.json")) && Files.notExists(child.resolve("observations.json"))) {
                    if(account!=null)account.charge(i,0);
                    throw new IOException("ENGINE_NOT_STARTED 原生世界未开始，见 "+log);
                }
            } else if(!direct) row.add("missing",Json.GSON.toJsonTree(List.of("dependenciesReady","worldPrepared")));
            if(!success) {
                var reason=failure(child,input,log,account,row,bill);
                if(invalidBill!=null)reason.addSuppressed(invalidBill);
                throw reason;
            }
            var data=read.data();
            var execution=read.execution();
            row.add("execution",execution);
            if(Files.isRegularFile(child.resolve("native-timing.json")))
                row.add("native",Json.read(child.resolve("native-timing.json")));
            else row.addProperty("nativeTimingMissing",true);
            if(!multi)return data;
            // The merger keeps one installation for identical physical
            // layouts. Share it as soon as a sibling receipt has been checked.
            if(!children.isEmpty()) {
                var first=children.getFirst().observations().get("cells");
                if(first!=null && first.equals(data.get("cells")))data.add("cells",first);
            }
            children.add(new TrialArchive.Isolated(child,data,execution));
            suite.append(Files.readString(child.resolve("gametest.xml")).replaceFirst("^\\s*<\\?xml.*?\\?>","")).append('\n');
        }
        timing.mark("mergeStart");
        Files.writeString(dir.resolve("gametest.xml"),suite.append("</testsuite>\n"));
        var checksum=new CRC32C();
        var raw=TrialArchive.merge(dir,children,checksum);
        original=new dev.rsl.history.TrialArchive.Original(dir.resolve(ObservationArchive.PLAIN),raw,checksum.getValue());
        timing.mark("mergeReady");
        return raw;
    }

    /** Called only after the report has committed. Never infer child paths from imported JSON. */
    void releaseCopies() {
        var raw=original.data();
        for(var entry:childrenRead.entrySet())removeUnchanged(entry.getKey(),entry.getValue());
        if(raw.has("logicTrace")) {
            var spool=original.file().resolveSibling("internal-events.jsonl.gz");
            try {
                var internal=raw.getAsJsonObject("logicTrace").getAsJsonObject("internal");
                if(Files.isRegularFile(spool,LinkOption.NOFOLLOW_LINKS) && samePayload(spool,internal))Files.delete(spool);
            } catch(IOException ex) { System.err.println("Retained internal events: "+ex); }
        }
        removeUnchanged(original.file(),original.checksum());
    }

    /** Only the generated server workspaces for this invocation. Keep logs and
     * copied world inputs. No directory scan of earlier runs or user projects. */
    void releaseScratch(Scenario plan) {
        var world=plan.conditions().getAsJsonObject("world");
        boolean empty=world!=null && "empty".equals(str(world,"kind","")) && !world.has("overlays");
        for (Path cwd:scratch) {
            if (!Files.isDirectory(cwd,LinkOption.NOFOLLOW_LINKS)) continue;
            for (String child:empty?List.of(".fabric","tmp","world"):List.of(".fabric","tmp")) {
                Path path=cwd.resolve(child);
                if (!Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS)) continue;
                try {
                    Files.walkFileTree(path,new SimpleFileVisitor<>() {
                        @Override public FileVisitResult visitFile(Path f,java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                            Files.delete(f);
                            return FileVisitResult.CONTINUE;
                        }
                        @Override public FileVisitResult postVisitDirectory(Path d,IOException error) throws IOException {
                            if (error!=null) throw error;
                            Files.delete(d);
                            return FileVisitResult.CONTINUE;
                        }
                    });
                } catch (IOException ex) { System.err.println("Retained server workspace "+path+": "+ex); }
            }
        }
        scratch.clear();
    }
    private static void removeUnchanged(Path file,long checksum) {
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))return;
        try {
            try(var in=new CheckedInputStream(Files.newInputStream(file),new CRC32C())) {
                in.transferTo(OutputStream.nullOutputStream());
                if(in.getChecksum().getValue()!=checksum)return;
            }
            Files.delete(file);
        } catch(IOException ex) { System.err.println("Retained original "+file+": "+ex); }
    }
    private static boolean samePayload(Path spool,JsonObject internal) throws IOException {
        if(internal==null || !spool.getFileName().toString().equals(str(internal,"file",""))
                || !"gzip+base64".equals(str(internal,"encoding","")) || !internal.has("payload"))return false;
        String payload=internal.get("payload").getAsString();
        var encoder=Base64.getEncoder();
        int offset=0;
        try(var stream=Files.newInputStream(spool)) {
            byte[] buffer=new byte[3*16384];
            int n;
            while((n=stream.readNBytes(buffer,0,buffer.length))!=0) {
                var part=encoder.encodeToString(n==buffer.length?buffer:Arrays.copyOf(buffer,n));
                if(!payload.startsWith(part,offset))return false;
                offset+=part.length();
            }
        }
        return offset==payload.length();
    }

    private record Readback(JsonObject bill,long ticks,JsonObject data,JsonObject execution) {}

    private static JsonObject readReceipt(Path file,boolean required) throws IOException {
        if(Files.isRegularFile(file))try {
            var value=dev.rsl.history.ObservationReader.read(file);
            if(value!=null)return value;
        } catch(JsonSyntaxException truncated) {
            // An interrupted write is not a second receipt. A decoded but conflicting record is.
            if(required)throw truncated;
        }
        if(required)throw new IOException("MISSING_TICK_ACCOUNTING "+file.getFileName());
        return null;
    }

    private Readback readback(Path child,Scenario spec,Blueprint physical,JsonObject reservation,int index,
                              boolean success,RunTiming timing,JsonObject row) throws IOException {
        Path usage=child.resolve("tick-usage.json"),file=child.resolve("observations.json");
        var bill=readReceipt(usage,success);
        long ticks=bill==null?0:receipt(spec,index,reservation,bill,success);
        if(!success && Files.notExists(file))return new Readback(bill,ticks,null,null);
        timing.mark(row,"readStart");
        JsonObject data;
        if(success) {
            var decoded=dev.rsl.history.TrialArchive.Original.read(file);
            if(spec.trials().size()==1)original=decoded;
            else childrenRead.put(file,decoded.checksum());
            data=decoded.data();
        } else data=readReceipt(file,success);
        if(data==null)return new Readback(bill,ticks,null,null);
        timing.mark(row,"observationsRead");
        row.addProperty("observationBytes",Files.size(file));
        row.addProperty("fullDecodes",1);
        String id=child.getFileName().toString();
        if(!id.equals(str(data,"runId",null)) || data.getAsJsonArray("trials").size()!=1 ||
                !spec.trials().get(index).id().equals(str(data.getAsJsonArray("trials").get(0).getAsJsonObject(),"id",null)))
            throw new IOException("RECEIPT_MISMATCH run or trial");
        if(reservation!=null)for(String field:List.of("candidateId","specId","planId"))
            if(!Objects.equals(reservation.get(field),data.get(field)))throw new IOException("RECEIPT_MISMATCH "+field);
        if(physical!=null && (!physical.candidateId().equals(str(data,"candidateId",null)) ||
                !physical.designId().equals(str(data,"designId",null)) || !physical.profileId().equals(str(data,"profileId",null))))
            throw new IOException("RECEIPT_MISMATCH blueprint");
        if(!Objects.requireNonNullElse(Semantics.revision(spec.dependencies()),Semantics.V2)
                .equals(str(data,"semanticRevision",Semantics.V2)))throw new IOException("RECEIPT_MISMATCH semanticRevision");
        long observed=receipt(spec,index,reservation,data,success);
        if(bill!=null && (ticks!=observed || !bill.get("tickUsage").equals(data.get("tickUsage")) ||
                !Objects.equals(bill.get("receipt"),data.get("receipt"))))
            throw new IOException("TICK_USAGE conflicting receipts");
        if(bill==null) {
            // An interrupted server can leave only its observation receipt. Keep the error response small.
            bill=new JsonObject();
            for(String key:List.of("receipt","trialIndex","maxGt","advancedGt","tickUsage"))
                if(data.has(key))bill.add(key,data.get(key));
        }
        var execution=success?Json.read(child.resolve("execution.json")):null;
        if(success && !id.equals(str(execution,"runId",null)))throw new IOException("RECEIPT_MISMATCH execution");
        return new Readback(bill,observed,data,execution);
    }

    static long receipt(Scenario spec,int index,JsonObject reservation,JsonObject data,boolean success) throws IOException {
        String trial=spec.trials().get(index).id();
        if(reservation!=null && !reservation.equals(data.get("receipt")) ||
                data.has("trialIndex") && data.get("trialIndex").getAsBigDecimal().intValueExact()!=index ||
                reservation!=null && reservation.has("allocations") && !data.has("trialIndex"))
            throw new IOException("RECEIPT_MISMATCH trial "+index);
        if(!data.has("advancedGt") || !data.has("maxGt") || data.get("maxGt").getAsBigDecimal().longValueExact()!=InputPolicy.maxTicks(spec) ||
                !data.has("tickUsage"))throw new IOException("MISSING_TICK_ACCOUNTING trial "+index);
        var usage=data.getAsJsonArray("tickUsage");
        long total=data.get("advancedGt").getAsBigDecimal().longValueExact();
        if(!success && total==0 && usage.isEmpty())return 0;
        if(usage.size()!=1)throw new IOException("TICK_USAGE trial "+index);
        var row=usage.get(0).getAsJsonObject();
        long setup=row.get("setupGt").getAsBigDecimal().longValueExact();
        long timeline=row.get("timelineGt").getAsBigDecimal().longValueExact();
        long teardown=row.get("teardownGt").getAsBigDecimal().longValueExact();
        long start=row.get("startNativeTime").getAsBigDecimal().longValueExact();
        if(!trial.equals(str(row,"trial",null)) || success && !yes(row,"complete",false) ||
                setup<0 || timeline<0 || teardown<0 || Math.addExact(setup,Math.addExact(timeline,teardown))!=total ||
                Math.addExact(start,setup)!=row.get("nativeT0").getAsBigDecimal().longValueExact() ||
                Math.addExact(start,total)!=row.get("endNativeTime").getAsBigDecimal().longValueExact() ||
                total!=row.get("advancedGt").getAsBigDecimal().longValueExact() ||
                total>InputPolicy.maxTicks(spec,spec.trials().get(index)))
            throw new IOException("TICK_USAGE inconsistent trial "+index);
        return total;
    }

    private static IOException failure(Path child,Path input,Path log,Account account,JsonObject row,JsonObject bill) throws IOException {
        int index=row.get("trialIndex").getAsInt();
        int exit=row.get("exitCode").getAsInt();
        Path site=child.resolve("site.json");
        if(Files.isRegularFile(site)) {
            var facts=Json.read(site);
            String verdict=str(facts,"status","");
            boolean assumed=facts.has("assumptionCase") && "PASS".equals(str(facts.getAsJsonObject("assumptionCase"),"status",""));
            if(verdict.equals("FAIL") || verdict.equals("UNKNOWN") && !assumed) {
                if(bill==null)row.addProperty("accountingStatus","PENDING_ACCOUNTING");
                return new Simulations.SiteRejection(site,facts,input,index,bill);
            }
        }
        var evidence=child.resolve("profile-check.json");
        if(Files.notExists(child.resolve("native-started.json")) && bill==null &&
                Files.notExists(child.resolve("tick-usage.json")) && Files.notExists(child.resolve("observations.json")) &&
                Files.isRegularFile(evidence)) {
            var profile=Json.read(evidence);
            if("RECOMPILE_REQUIRED".equals(str(profile,"status",""))) {
                if(account!=null)account.charge(index,0);
                var active=child.resolve("active-profile.json");
                return new IOException("RECOMPILE_REQUIRED "+profile.get("conflicts")+" "+(Files.isRegularFile(active)?active:evidence));
            }
        }
        if(bill==null)row.addProperty("accountingStatus","PENDING_ACCOUNTING");
        String issue=str(row,"accountingIssue","MISSING_TICK_ACCOUNTING");
        String code=exit!=0 || bill!=null?"ENGINE_INTERRUPTED":issue;
        return new IOException(code+" trial "+index+" exit="+exit+
                (bill==null?" PENDING_ACCOUNTING":"")+(exit!=0 && bill==null?" "+issue:"")+" 见 "+log);
    }
}

package dev.rsl.tools;

import com.google.gson.*;
import com.google.gson.stream.JsonReader;
import dev.rsl.core.Json;
import dev.rsl.core.Scenario;
import dev.rsl.core.Semantics;
import dev.rsl.history.TrialArchive;
import java.io.*;
import java.nio.file.*;
import java.util.Objects;
import java.util.zip.GZIPInputStream;
import static dev.rsl.tools.Arguments.str;
import static java.nio.charset.StandardCharsets.UTF_8;

/** A recovery verdict is separate from the assertions in the recorded observations. */
final class BranchEvidence {
    private BranchEvidence() {}

    static JsonObject importManifest(Path dir,String run) throws IOException {
        Path runs=dir.getParent();
        if(runs==null || !runs.endsWith("out/runs") || !dir.endsWith(run))return null;
        Path bundle=runs.getParent().getParent().resolve("bundle.json");
        if(!Files.isRegularFile(bundle))return null;
        var manifest=Json.read(bundle);
        return manifest.has("included") &&
                manifest.getAsJsonArray("included").contains(new JsonPrimitive("out/runs/"+run+"/report.json"))?manifest:null;
    }

    /** Old portable bundles omitted the sidecar but kept the same sanitized record in history.rsev. */
    private static boolean omitted(JsonObject manifest,String name) {
        return manifest!=null && manifest.has("omitted") &&
                !manifest.getAsJsonArray("included").contains(new JsonPrimitive("out/runs/"+name)) &&
                manifest.getAsJsonArray("omitted").contains(new JsonPrimitive(name));
    }

    private static JsonObject legacy(Path archive,String run) throws IOException {
        if(!Files.isRegularFile(archive) || !TrialArchive.exists(archive))return null;
        JsonObject branch=null,index=null;
        try(var in=new JsonReader(new BufferedReader(new InputStreamReader(
                new GZIPInputStream(Files.newInputStream(archive)),UTF_8)))) {
            in.beginObject();
            while(in.hasNext())switch(in.nextName()) {
                case "index" -> index=Json.GSON.fromJson(in,JsonObject.class);
                case "branch" -> branch=Json.GSON.fromJson(in,JsonObject.class);
                default -> in.skipValue();
            }
            in.endObject();
        } catch(JsonParseException | IllegalStateException invalid) {
            throw new IOException("BRANCH_MISMATCH history.rsev",invalid);
        }
        if(index==null || !run.equals(str(index,"runId","")))throw new IOException("HISTORY_RUN_MISMATCH "+run);
        return branch;
    }

    private static void batch(JsonObject branch,JsonObject report,Scenario spec) throws IOException {
        var diagnostic=spec.dependencies().getAsJsonObject("diagnostic");
        if(!"batch".equals(str(branch,"mode","")) || report.has("level") || report.has("snapshotAttempt")
                || branch.has("parentRunId") || branch.has("comparison") || branch.has("recoveryStatus")
                || branch.has("attemptedLevel") || branch.has("evidence") || !branch.has("case")
                || diagnostic==null || !new JsonPrimitive(0).equals(diagnostic.get("at"))
                || !branch.get("case").equals(diagnostic.get("request")) || !branch.has("baseSpecId")
                || !branch.get("baseSpecId").equals(diagnostic.get("baseSpecId")))
            throw new IOException("BRANCH_MISMATCH batch");
        // Pre-1.3 diagnostic cases have a frozen request but no ordinal.
        if(Semantics.isV3() || report.has("attempt") || report.has("caseIndex") || branch.has("caseIndex")) {
            if(!report.has("caseIndex") || !Objects.equals(report.get("caseIndex"),branch.get("caseIndex"))
                    || !Objects.equals(report.get("baseSpecId"),branch.get("baseSpecId")))
                throw new IOException("BRANCH_MISMATCH caseIndex");
        }
    }

    private static boolean fallback(Path dir,JsonObject report,Scenario spec,JsonObject manifest) throws IOException {
        String run=str(report,"runId","");
        Path file=dir.resolve("snapshot-attempt.json");
        boolean local=Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS);
        boolean portable=omitted(manifest,run+"/snapshot-attempt.json");
        if(!report.has("snapshotAttempt")) {
            if(!local && !portable)return true;
            if(!Semantics.isV3() && !report.has("attempt") && !report.has("level"))return false;
            throw new IOException("RESTORE_ATTEMPT_MISMATCH missing report.snapshotAttempt");
        }
        var link=report.getAsJsonObject("snapshotAttempt");
        String id=str(link,"runId","");
        if(!id.matches("[a-zA-Z0-9_-]+") || run.equals(id) || local && !link.equals(Json.read(file)) || !local && !portable
                || !report.has("branch") || !"L2".equals(str(report.getAsJsonObject("branch"),"attemptedLevel","")))
            throw new IOException("RESTORE_ATTEMPT_MISMATCH "+run);
        if(link.has("report") && !Path.of(str(link,"report","").replace('\\','/')).endsWith(Path.of(id,"report.json")))
            throw new IOException("RESTORE_ATTEMPT_MISMATCH report "+id);
        Path failed=dir.resolveSibling(id);
        if(!Files.isDirectory(failed,LinkOption.NOFOLLOW_LINKS) ||
                !Files.isRegularFile(failed.resolve("report.json"),LinkOption.NOFOLLOW_LINKS)) {
            if(portable && !manifest.getAsJsonArray("included").contains(new JsonPrimitive("out/runs/"+id+"/report.json")))return false;
            throw new IOException("RESTORE_ATTEMPT_MISMATCH "+id);
        }
        var prior=Json.read(failed.resolve("report.json"));
        if(!prior.has("branch"))throw new IOException("RESTORE_ATTEMPT_MISMATCH "+id);
        // checkAttempt excludes nested fallback links, so verification visits only the linked L3 attempt.
        ExchangeTools.checkAttempt(report,prior);
        return verify(failed,prior,spec);
    }

    /** False means that a known legacy import can only describe its historical result. */
    static boolean verify(Path dir,JsonObject report,Scenario spec) throws IOException {
        var file=dir.resolve("branch.json");
        if(report==null) {
            if(Files.exists(file))throw new IOException("MISSING_REPORT "+dir);
            return true;
        }
        String run=str(report,"runId","");
        JsonElement embedded=report.get("branch");
        var manifest=importManifest(dir,run);
        if(!fallback(dir,report,spec,manifest))return false;
        var request=dir.resolve("history-request.json");
        var parent=Files.isRegularFile(request)?Json.read(request).get("parentRunId"):null;
        if(Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)) {
            if(embedded==null || !embedded.equals(Json.read(file)))throw new IOException("BRANCH_MISMATCH "+file);
        } else if(omitted(manifest,run+"/branch.json")) {
            var restored=legacy(dir.resolve("history.rsev"),run);
            if(restored==null)return false;
            if(!restored.equals(embedded))throw new IOException("BRANCH_MISMATCH history.rsev "+run);
        } else if(embedded!=null || parent!=null || report.has("level") || report.has("caseIndex"))
            throw new IOException("MISSING_BRANCH_RECORD "+run);
        if(embedded==null)return true;
        if(!embedded.isJsonObject())throw new IOException("BRANCH_MISMATCH "+run);
        var branch=embedded.getAsJsonObject();
        if(parent!=null && !parent.equals(branch.get("parentRunId")))throw new IOException("BRANCH_MISMATCH parentRunId");
        if("batch".equals(str(branch,"mode","")) || report.has("caseIndex") || branch.has("caseIndex") || branch.has("case")) {
            batch(branch,report,spec);
            return true;
        }
        var evidence=branch.getAsJsonObject("evidence");
        if(evidence==null || !evidence.has("identical"))return false;
        boolean match=evidence.get("identical").getAsBoolean();
        String mode=str(branch,"mode","");
        boolean restored=mode.equals("L2") || mode.equals("L3");
        if((match ? !restored || !mode.equals(str(branch,"attemptedLevel",mode)) ||
                branch.has("firstDifference") || evidence.has("firstDifference") : !mode.equals("L1")) ||
                !run.equals(str(evidence,"runId","")) || !branch.has("parentRunId") ||
                !Objects.equals(evidence.get("reference"),branch.get("parentRunId")) ||
                !(match?"MATCH":"DIVERGED").equals(str(branch,"comparison","")) ||
                branch.has("recoveryStatus") && !(match?"PASS":"FAIL").equals(str(branch,"recoveryStatus","")) ||
                report.has("level") && !Objects.equals(report.get("level"),branch.get("mode")))
            throw new IOException("BRANCH_MISMATCH comparison "+run);
        return true;
    }
}

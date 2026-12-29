package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.sim.Judge;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

/** Compare a single attempt with prior designs and additional diagnostic observations.
 * A positive result requires the original group receipt. No evidence is written here. */
final class AcceptanceReview {
    private final Acceptance.Selection selected;
    private final Map<Integer,JsonObject> observed=new TreeMap<>();
    private final Map<Integer,JsonArray> violations=new TreeMap<>();
    private final Set<String> seen=new HashSet<>();
    private final JsonArray previous=new JsonArray(),extra=new JsonArray(),ignored=new JsonArray();
    private String attempt;

    private AcceptanceReview(Acceptance.Selection selection) { selected=selection; }

    static JsonObject review(JsonObject request) throws IOException {
        var a=Acceptance.normalized(request);
        if(!a.has("spec") && !a.has("spec-from-run")) throw new IllegalArgumentException("MISSING_SPEC 复核必须指定原规格或旧运行号");
        var review=new AcceptanceReview(Acceptance.select(a,false));
        for (var ref:strings(a,"reports")) {
            var query=obj("project",review.selected.root().toString(),"report",ref);
            var dir=runDir(query);
            var result=Simulations.verify(query);
            if(result.has("members")) {
                for(var row:result.getAsJsonArray("members")) {
                    var member=row.getAsJsonObject();
                    review.add(dir.resolveSibling(require(member,"runId")),member);
                }
            } else review.add(dir,result);
        }
        return review.summary();
    }
    private static JsonObject excerpt(JsonObject result) {
        var row=new JsonObject();
        for (var key:List.of("candidateId","fixtureId","specId","member","role","test","runId",
                "groupRunId","rootJobId","status","kind","diagnostics","unexecuted","complete","measurementOnly","branch"))
            if(result.has(key)) row.add(key,result.get(key));
        return row;
    }

    private void add(Path dir,JsonObject result) throws IOException {
        var excerpt=excerpt(result);
        String run=require(result,"runId");
        if(!seen.add(run)) {
            excerpt.addProperty("reason","DUPLICATE_RUN");
            ignored.add(excerpt);
            return;
        }
        if(result.has("historicalOnly") || result.has("branch") || !result.has("candidateId")) {
            excerpt.addProperty("reason",result.has("branch")?"BRANCH":"HISTORICAL_OR_FIXTURE");
            ignored.add(excerpt);
            return;
        }
        var actual=Json.read(dir.resolve("scenario.json"),Scenario.class);
        var trace=Json.read(dir.resolve("observations.json"));
        if(!trace.has("receipt") || !actual.timingSemantics()) {
            excerpt.addProperty("reason","NO_CURRENT_RECEIPT");
            ignored.add(excerpt);
            return;
        }
        var group=selected.group();
        String role=str(result,"role",""), id=require(result,"candidateId");
        if(group.specId().equals(actual.specId())) {
            int index=result.has("member")?result.get("member").getAsInt():-1;
            if(index<0 || index>=selected.members().size() || !actual.sameExecution(group.plan(index)))
                throw new IOException("MEMBER_PLAN_MISMATCH "+run);
            var member=selected.members().get(index);
            if(!member.role().equals(role)) throw new IOException("ROLE_MISMATCH "+run);
            if(!member.physical().candidateId().equals(id)) {
                excerpt.addProperty("reason","OTHER_CANDIDATE");
                previous.add(excerpt);
                return;
            }
            String key=str(result,"groupRunId",run);
            if(group.members().size()>1 && !result.has("groupRunId")) throw new IOException("MISSING_GROUP "+run);
            if(attempt!=null && !attempt.equals(key) || observed.putIfAbsent(index,excerpt)!=null)
                throw new IOException("MULTIPLE_ATTEMPTS 请分别复核不同批次 "+run);
            attempt=key;
            return;
        }
        var matches=new JsonArray();
        for(int i=0;i<selected.members().size();i++) {
            var member=selected.members().get(i);
            if (!member.role().equals(role) || !member.physical().candidateId().equals(id)
                    || !member.plan().sameStimulus(actual)) continue;
            var failures=Judge.counterexamples(member.physical(),member.plan(),actual,trace);
            matches.add(obj("member",i,"violations",failures));
            if(!failures.isEmpty()) violations.computeIfAbsent(i,k->new JsonArray())
                    .add(obj("runId",run,"specId",actual.specId(),"diagnostics",failures));
        }
        excerpt.add("compared",matches);
        extra.add(excerpt);
    }
    private JsonObject summary() {
        var group=selected.group();
        var members=new JsonArray();
        var verdicts=new ArrayList<String>();
        var regressions=new JsonArray();
        for(int i=0;i<selected.members().size();i++) {
            var member=selected.members().get(i);
            var report=observed.get(i);
            var row=obj("member",i,"role",member.role(),"candidateId",member.physical().candidateId(),
                    "test",member.plan().name(),"executed",report!=null);
            String verdict;
            if(report==null) {
                verdict="INCONCLUSIVE";
                row.add("unexecuted",Json.GSON.toJsonTree(List.of(obj("reason","ORIGINAL_NOT_RUN"))));
            } else {
                row.add("original",report);
                for(var field:List.of("runId","unexecuted","measurementOnly"))if(report.has(field))row.add(field,report.get(field));
                verdict=str(report,"status","MEASURE");
            }
            if(violations.containsKey(i)) {
                row.add("directCounterexamples",violations.get(i));
                if (!verdict.equals("ERROR")) verdict="FAIL";
            }
            if(verdict.equals("FAIL"))for(var e:previous) {
                var prior=e.getAsJsonObject();
                if(prior.get("member").getAsInt()==i && "PASS".equals(str(prior,"status","")))
                    regressions.add(obj("member",i,"priorRunId",prior.get("runId"),"priorCandidateId",prior.get("candidateId"),
                            "candidateId",member.physical().candidateId()));
            }
            row.addProperty("status",verdict);
            verdicts.add(verdict);
            members.add(row);
        }
        var result=obj("specId",group.specId(),"rule",group.rule(),"members",members,
                "previousCandidates",previous,"regressions",regressions,"supplemental",extra,"excluded",ignored,
                "originalRuns",observed.size(),"freshRuns",0);
        if(attempt!=null)result.addProperty("attempt",attempt);
        Simulations.complete(result,group,verdicts);
        if(!result.has("complete"))result.addProperty("complete",observed.size()==members.size());
        result.addProperty("summary",!result.get("complete").getAsBoolean()?"原验收未完成":str(result,"status","MEASURE"));
        return result;
    }
}

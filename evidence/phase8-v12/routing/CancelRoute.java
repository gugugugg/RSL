import dev.rsl.tools.RslApi;
import dev.rsl.core.Json;
import com.google.gson.*;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

public final class CancelRoute {
    private static long amount(JsonObject row,String key) { return row.get(key).getAsLong(); }
    private static void check(JsonObject row,JsonObject task) {
        var budget=row.getAsJsonObject("budget");
        if(!task.get("jobId").equals(row.get("rootJobId")) ||
                amount(budget,"allocated")+amount(budget,"used")+amount(budget,"remaining")!=amount(budget.getAsJsonObject("limits"),"work"))
            throw new IllegalStateException(row.toString());
    }
    public static void main(String[] args) throws Exception {
        try(var api=new RslApi()) {
            var project=args[0];
            var variants=new JsonArray();
            for(int i=1;i<=14;i++)variants.add(obj("n",i,"reach",i+3));
            var sites=List.of(obj("id","first"),obj("id","fog","requirements",obj("dry",true)));
            var first=api.call("design_optimize",obj("project",project,"variants",variants,"sites",sites,
                    "budget",obj("deadlineEpochMs",System.currentTimeMillis()+600_000)));
            var task=obj("jobId",first.get("jobId"));
            var active=api.call("job_status",task);
            while(amount(active,"completedCount")<2 && !active.get("done").getAsBoolean()) {
                Thread.sleep(20);
                active=api.call("job_status",task);
            }
            var paused=api.call("job_pause",task);
            while(paused.get("status").getAsString().equals("PAUSING")) {
                Thread.sleep(20);
                paused=api.call("job_status",task);
            }
            if(!paused.get("status").getAsString().equals("PAUSED"))throw new IllegalStateException(paused.toString());
            Thread.sleep(150);
            var waited=api.call("job_status",task);
            long wait=amount(waited,"elapsedMs")-amount(paused,"elapsedMs");
            if(wait<=0 || wait!=amount(paused,"remainingMs")-amount(waited,"remainingMs")
                    || !paused.get("budget").equals(waited.get("budget")))
                throw new IllegalStateException(waited.toString());
            var stop=api.call("job_cancel",task);
            var done=api.call("job_status",task);
            while(Set.of("QUEUED","RUNNING","CANCELLING").contains(done.get("status").getAsString())) {
                Thread.sleep(50);
                done=api.call("job_status",task);
            }
            if(!done.get("status").getAsString().equals("CANCELLED"))
                throw new IllegalStateException(done.toString());
            var record=api.call("job_result",task);
            var result=record.getAsJsonObject("result");
            var retained=result.getAsJsonArray("ranking").get(0).getAsJsonObject();
            if(!Files.isRegularFile(Path.of(retained.get("blueprint").getAsString()))
                    || !result.getAsJsonArray("unknown").contains(new JsonPrimitive("site.dry"))
                    || result.getAsJsonArray("unfinished").isEmpty() || !result.has("lastFeasible") || result.has("selected"))
                throw new IllegalStateException(result.toString());
            for(var row:List.of(first,active,paused,waited,stop,done,record))check(row,task);
            done.add("unknown",result.get("unknown"));
            done.add("lastFeasible",result.get("lastFeasible"));
            done.addProperty("retained",result.getAsJsonArray("ranking").size());
            done.addProperty("unassessed",result.getAsJsonArray("unassessed").size());
            Files.writeString(Path.of(args[1]),Json.GSON.toJson(obj("submitted",first,"active",active,
                    "paused",paused,"waited",waited,"stop",stop,"done",done)));
            System.out.println(done.get("status"));
        }
    }
}

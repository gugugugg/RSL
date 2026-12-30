import com.google.gson.JsonObject;
import dev.rsl.core.Json;
import dev.rsl.project.ProjectArchive;
import java.nio.file.Path;

/** Use a fresh replay of a real imported member. Mutations stay in memory. */
public class PortableOrigins {
    static boolean match(Path dir,JsonObject saved,JsonObject live) throws Exception {
        return ProjectArchive.matchesPortableOrigins(dir,saved,live);
    }
    public static void main(String[] args)throws Exception {
        var dir=Path.of(args[0]).toRealPath();
        var saved=Json.read(dir.resolve("report.json"));
        var live=Json.read(Path.of(args[1]));
        if(live.has("response"))live=live.getAsJsonObject("response");
        if(!saved.get("runId").equals(live.get("runId")) ||
                saved.get("obligations").equals(live.get("obligations")) || !match(dir,saved,live))
            throw new AssertionError("need the selected imported run with recorded local-file redactions");
        int changed=0;
        for(var item:saved.getAsJsonArray("obligations")) {
            var rule=item.getAsJsonObject();
            if(!"timing".equals(rule.get("operation").getAsString()))continue;
            var limits=rule.getAsJsonObject("windowGt");
            var setup=limits.get("setup");
            limits.addProperty("setup",setup.getAsInt()-1);
            if(match(dir,saved,live))throw new AssertionError("accepted a modified timing window");
            limits.add("setup",setup);
            var status=rule.get("status");
            rule.addProperty("status","FAIL");
            if(match(dir,saved,live))throw new AssertionError("accepted a modified result");
            rule.add("status",status);
            var src=rule.getAsJsonObject("captureOrigins").entrySet().iterator().next().getValue().getAsJsonObject();
            var line=src.get("line");
            src.addProperty("line",line.getAsInt()+1);
            if(match(dir,saved,live))throw new AssertionError("accepted a modified line number");
            src.add("line",line);
            changed+=3;
        }
        if(changed==0 || !match(dir,saved,live))throw new AssertionError("restore");
        System.out.println(Json.GSON.toJson(Json.obj("runId",saved.get("runId"),"portableOrigins","matched",
                "mutationsRejected",changed,"restored",true)));
    }
}

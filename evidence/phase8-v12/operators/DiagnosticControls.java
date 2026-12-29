import dev.rsl.core.*;
import dev.rsl.sim.Judge;
import java.nio.file.*;
import com.google.gson.JsonObject;

/** Controlled evidence copies exercise the public Judge. Never replace the original native recording. */
public final class DiagnosticControls {
    public static void main(String[] args) throws Exception {
        var origin=Path.of(args[0]);
        var dest=Path.of(args[1]);
        String kind=args[2];
        Files.createDirectories(dest);
        var trace=Json.read(origin.resolve("observations.json"));
        var trial=trace.getAsJsonArray("trials").get(0).getAsJsonObject();
        switch(kind) {
            case "blocked" -> {
                var reads=trial.getAsJsonArray("driveReadbacks");
                var row=reads.get(reads.size()-1).getAsJsonObject();
                row.addProperty("status","MISMATCH");
                row.addProperty("driver",0);
                row.addProperty("contact",0);
            }
            case "environment" -> {
                var site=trace.getAsJsonObject("site");
                site.addProperty("status","FAIL");
                site.getAsJsonArray("conflicts").add("build height");
            }
            case "missing","mixed" -> {
                for(var item:trial.getAsJsonArray("samples")) {
                    var row=item.getAsJsonObject();
                    if(row.get("gt").getAsInt()>=0) {
                        row.getAsJsonObject("values").remove("outA");
                        if(kind.equals("missing"))row.getAsJsonObject("values").remove("outB");
                    }
                }
            }
            case "interrupted" -> {
                var end=trace.getAsJsonArray("tickUsage").get(0).getAsJsonObject();
                end.addProperty("complete",false);
                end.addProperty("timelineGt",9);
                end.addProperty("advancedGt",21);
                end.addProperty("endNativeTime",end.get("nativeT0").getAsLong()+9);
                trace.addProperty("advancedGt",21);
            }
            default -> throw new IllegalArgumentException(kind);
        }
        var plan=Json.read(origin.resolve("scenario.json"),Scenario.class);
        var machine=BlueprintIO.read(origin.resolve("candidate.rsbp"));
        var review=new Judge(machine,plan,trace).evaluate();
        var recorded=Json.read(origin.resolve("report.json"));
        for(var key:new String[]{"rootJobId","member","role","specRevision","reservedGt","mapping","candidateRevision"})
            if(recorded.has(key))review.add(key,recorded.get(key));
        review.add("advancedGt",trace.get("advancedGt"));
        review.addProperty("control",kind);
        Json.write(dest.resolve("report.json"),review);
        Json.write(dest.resolve("observations.json"),trace);
        for (var file:new String[]{"scenario.json","candidate.rsbp","acceptance.json","profile.json"})
            Files.copy(origin.resolve(file),dest.resolve(file),StandardCopyOption.REPLACE_EXISTING);
    }
}

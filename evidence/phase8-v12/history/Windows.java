import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.farm.TrialReview;
import dev.rsl.history.TrialArchive;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Play an explicitly retimed copy of a native trace through the same interpreter and judge. */
public class Windows {
    static final int[] AT = {0,0,1,3,5,5,5,9};
    static JsonObject replay(Blueprint bp, Scenario scenario, JsonObject live, String mode) throws IOException {
        var plan = scenario.trials().getFirst();
        var script = new TrialScript(bp, scenario, plan, new ActionValues(bp));
        var events = new JsonArray();
        var samples = new JsonArray();
        var facts = new JsonArray();
        var history = obj("observed",true,"gaps",new JsonArray());
        history.add("events",events);
        history.add("samples",samples);
        history.add("facts",facts);
        var effects = new TrialScript.Effects() {
            public TrialScript.Position perform(Scenario.Action step) {
                if (!step.kind().equals("inject"))throw new IllegalStateException(step.kind());
                return new TrialScript.Position(0,1);
            }
            public JsonObject history(){return history;}
        };
        script.eventsComplete(true);
        for(int gt=0;gt<=plan.duration() && !script.done();gt++) {
            history.addProperty("gt",gt);
            for(var phase:List.of("pre","post")) {
                boolean post=phase.equals("post");
                for(int i=0;i<AT.length;i++) {
                    if(AT[i]!=gt || (gt==0)!=post)continue;
                    if(mode.equals("noDeath") && i>=3 || mode.equals("noSettlement") && i>=4)continue;
                    var e=live.getAsJsonArray("events").get(i).getAsJsonObject().deepCopy();
                    e.addProperty("gt",gt);
                    var data=e.getAsJsonObject("data");
                    String kind=e.get("kind").getAsString();
                    if(!kind.equals("inject")) {
                        data.addProperty("gt",gt);
                        if(mode.equals("unrelated") && kind.equals("settled"))
                            data.addProperty("uuid","00000000-0000-0000-0000-000000000006");
                        (kind.startsWith("item.")?events:facts).add(data);
                    }
                    script.event(e);
                }
                samples.add(obj("gt",gt,"seq",script.sequence(),"phase",phase));
                script.sample(gt,phase,Map.of());
                script.run(gt,post,effects);
            }
        }
        var actual=obj("feedback",script.feedback(),"skipped",script.skipped(),"history",history);
        var verdict=TrialReview.evaluate(bp,scenario,script.resolved(),actual);
        actual.add("review",verdict);
        return actual;
    }
    public static void main(String[] args) throws IOException {
        var bp=BlueprintIO.read(Path.of(args[0]));
        var scenario=Json.read(Path.of(args[0]).resolveSibling("scenario.json"),Scenario.class);
        var live=TrialArchive.trial(TrialArchive.read(Path.of(args[1])),null);
        if(live.getAsJsonArray("events").size()!=AT.length)throw new IllegalArgumentException("Unexpected source trace");
        var out=obj("source","retimed Live archive","mode","interpreter and offline review");
        for(String mode:List.of("normal","noSettlement","noDeath","unrelated"))
            out.add(mode,replay(bp,scenario,live,mode));
        var watchers=BlueprintIO.read(Path.of(args[3]));
        var observation=Json.read(Path.of(args[3]).resolveSibling("scenario.json"),Scenario.class);
        var policy=observation.trials().getFirst();
        var raw=TrialArchive.read(Path.of(args[4]));
        var actual=TrialArchive.trial(raw,null);
        var review=obj("source","NightWatch observations under CheckWatch checks");
        review.add("complete",TrialReview.evaluate(watchers,observation,policy,actual,raw));
        var participation=raw.getAsJsonArray("playerParticipation");
        var first=participation.remove(0);
        review.add("missing",TrialReview.evaluate(watchers,observation,policy,actual,raw));
        participation.add(first);
        for(var event:participation) {
            var record=event.getAsJsonObject();
            record.addProperty("status","INELIGIBLE");
            record.addProperty("eligible",false);
            record.addProperty("selectedChunks",0);
        }
        var sorted=new JsonArray();
        sorted.add(first);
        for(int i=0;i<participation.size()-1;i++)sorted.add(participation.get(i));
        raw.add("playerParticipation",sorted);
        review.add("knownAbsent",TrialReview.evaluate(watchers,observation,policy,actual,raw));
        out.add("participation",review);
        // Move only the delivery subscription to the interval between an actual
        // natural drop and its arrival. Keep all server events in their recorded order.
        var farm=Path.of(args[5]);
        var harvest=TrialArchive.trial(TrialArchive.read(farm),null).getAsJsonObject("history");
        var clauses=Json.read(farm.resolve("report.json")).getAsJsonArray("metrics").get(1)
                .getAsJsonObject().getAsJsonArray("clauses");
        var subscription=harvest.getAsJsonObject("subscriptions").getAsJsonObject("collected");
        for(var e:harvest.getAsJsonArray("samples")) {
            var cut=e.getAsJsonObject();
            if(cut.get("gt").getAsInt()==260 && cut.get("phase").getAsString().equals("post")) {
                subscription.add("fromGt",cut.get("gt"));
                subscription.add("cursorSeq",cut.get("seq"));
            }
        }
        out.add("delayedCollection",LogisticsWait.review(clauses,harvest));
        Json.write(Path.of(args[2]),out);
    }
}

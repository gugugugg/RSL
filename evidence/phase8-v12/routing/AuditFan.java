import dev.rsl.core.*;
import dev.rsl.route.Layout;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Review the final physical sections from a saved two-receiver project, independent of the search. */
public class AuditFan {
    public static void main(String[] args) throws Exception {
        Blueprint before=BlueprintIO.read(Path.of(args[0]));
        var initial=Layout.recheck(before);
        if(!initial.valid())throw new AssertionError(initial.detail());
        var cells=new ArrayList<>(before.cells());
        var dust=cells.stream().filter(c->c.block().equals("minecraft:redstone_wire")).findFirst().orElseThrow();
        var amplifier=cells.stream().filter(c->c.block().equals("minecraft:repeater")).findFirst().orElseThrow();
        cells.set(cells.indexOf(amplifier),new Blueprint.Cell(amplifier.part(),amplifier.pos(),dust.block(),
                dust.state(),amplifier.owner(),amplifier.sources()));
        var changed=new Blueprint(Json.id("candidate"),before.designId(),before.profileId(),before.name(),
                before.parts(),cells,before.ports(),before.entities(),before.blockEntities(),before.metadata().deepCopy());
        var weak=Layout.recheck(changed);
        if(weak.valid()||!weak.detail().contains("far.read"))throw new AssertionError(weak.detail());
        // A separate read-only measurement shows which of the two loads was affected by the removed repeater.
        for(var item:changed.metadata().getAsJsonObject("layout").getAsJsonArray("links")) {
            var link=item.getAsJsonObject();
            if(link.get("to").getAsString().equals("far.read"))link.getAsJsonObject("timing").addProperty("minimumPower",1);
        }
        var control=Layout.recheck(changed);
        if(!control.valid())throw new AssertionError(control.detail());
        var readings=obj();
        for(String sink:List.of("near.read","far.read")) {
            var actual=initial.physical().getAsJsonObject(sink);
            var after=control.physical().getAsJsonObject(sink);
            readings.add(sink,obj("required",actual.getAsJsonObject("protocol").get("minimumPower"),
                    "before",actual.get("power"),"withoutRepeater",after.get("power")));
        }
        var result=obj("candidateId",before.candidateId(),"baseline",initial.valid(),"changed",amplifier.pos(),
                "replace",amplifier.block(),"with",dust.block(),"review",weak,"readings",readings);
        Files.writeString(Path.of(args[1]),Json.GSON.toJson(result));
        System.out.println(result);
    }
}

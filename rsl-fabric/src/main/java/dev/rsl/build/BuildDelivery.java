package dev.rsl.build;

import com.google.gson.*;
import dev.rsl.build.BuildPlan.Step;
import dev.rsl.core.Json;
import net.minecraft.core.Direction;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.build.BuildSession.require;
import static dev.rsl.engine.NativeBlocks.blockPos;

/** Live measurements at selected coordinates, independent of static placement and initial contents. */
final class BuildDelivery {
    private final BuildSession session;
    private final Path file;
    private final JsonArray rows;
    BuildDelivery(BuildSession session) throws IOException {
        this.session=session;
        file=session.directory.resolve("checks-"+session.plan.planRevision+".json");
        rows=Files.isRegularFile(file)?Json.read(file).getAsJsonArray("readings"):new JsonArray();
    }
    JsonObject sample(String[] args) throws IOException {
        String stage=args[3],field=args[5],expected=args[6];
        require(stage.equals("startup") || stage.equals("function"),"ARGUMENTS","Expected startup or function");
        var s=session.step(Integer.parseInt(args[4]));
        require(s.physical(),"ARGUMENTS","Select a block step");
        var world=session.site.at(s.dimension());
        require(world.readable(s.dimension(),s.pos()),"UNAVAILABLE","Unable to read "+s.location());
        var point=blockPos(s.pos());
        var state=world.level.getBlockState(point);
        String actual;
        if (field.equals("signal")) {
            for(var d:Direction.values()) {
                var p=point.relative(d);
                require(world.readable(s.dimension(),dev.rsl.engine.NativeBlocks.pos(p)),
                        "UNAVAILABLE","Signal depends on an unavailable neighbor at "+p);
            }
            int power=Integer.parseInt(expected);
            require(power>=0 && power<=15,"ARGUMENTS","Expected a signal strength in 0..15");
            actual=Integer.toString(world.level.getBestNeighborSignal(point));
        } else {
            var property=state.getBlock().getStateDefinition().getProperty(field);
            require(property!=null && property.getValue(expected).isPresent(),"ARGUMENTS","Check the block property and allowed value");
            actual=WorldSite.value(state,property);
        }
        var row=session.base(expected.equals(actual)?"OBSERVED_MATCH":"OBSERVED_FAILURE");
        row.addProperty("stage",stage);
        row.addProperty("step",s.index());
        row.addProperty("condition",args.length>7?String.join(" ",Arrays.copyOfRange(args,7,args.length)):"player-selected");
        row.addProperty("profileId",session.profile.id());
        row.addProperty("actor",session.actor.toString());
        row.addProperty("gt",world.level.getGameTime());
        row.addProperty("field",field);
        row.addProperty("expected",expected);
        row.addProperty("actual",actual);
        row.addProperty("physical",state.toString());
        row.addProperty("world",s.location());
        row.addProperty("owner",s.owner());
        row.add("source",s.data().get("source"));
        rows.add(row);
        BuildLedger.write(file,Json.obj("readings",rows));
        return row;
    }
    void append(JsonObject delivery) {
        if (rows.isEmpty()) return;
        var visible=new JsonArray();
        var previous=new JsonArray();
        var last=new LinkedHashMap<String,JsonObject>();
        for(var e:rows) {
            var row=e.getAsJsonObject();
            var step=session.step(row.get("step").getAsInt());
            if (!session.allowed("view",step.part())) continue;
            if (!session.profile.id().equals(row.get("profileId").getAsString())) {
                previous.add(row);
                continue;
            }
            visible.add(row);
            last.put(row.get("stage")+" "+step.index()+" "+row.get("field")+" "+row.get("condition"),row);
        }
        for(String stage:List.of("startup","function")) {
            var readings=last.values().stream().filter(r->r.get("stage").getAsString().equals(stage)).toList();
            if (!readings.isEmpty()) delivery.addProperty(stage,readings.stream().allMatch(r->r.get("status").getAsString().equals("OBSERVED_MATCH"))
                    ?"OBSERVED_MATCH":"OBSERVED_FAILURE");
        }
        if (!previous.isEmpty()) delivery.add("priorProfileReadings",previous);
        delivery.addProperty("measurementScope","SELECTED_BLOCK_PROPERTIES");
        delivery.add("readings",visible);
    }
}

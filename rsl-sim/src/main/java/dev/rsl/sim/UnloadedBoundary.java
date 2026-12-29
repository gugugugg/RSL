package dev.rsl.sim;

import com.google.gson.*;
import dev.rsl.core.*;
import java.util.List;
import static dev.rsl.sim.TimingTrace.*;

/** An explicit, effective unload suspends the continuous fixture reading only.
 * No synthetic value enters samples, so signal checks still see the gap. */
final class UnloadedBoundary {
    private UnloadedBoundary() {}

    static boolean idle(Blueprint bp, Scenario spec, Scenario.Trial trial, List<Scenario.Action> issued,
                        JsonObject raw, String name, int tick, boolean driverMissing, boolean contactMissing) {
        if(!spec.timingSemantics() || !raw.has("chunkCommands") || !raw.has("chunkActivity"))return false;
        for(var action:issued)if(action.gt()==tick && !"chunk".equals(action.kind()))return false;
        for(var check:trial.checks())if(check.gt()==tick && !check.mode().equals("eventually"))return false;
        var port=bp.port(name);
        var placement=Installation.of(bp,spec);
        String dimension=placement.dimension(port.part());
        return (!driverMissing || absent(trial.id(),dimension,placement.world(port.part(),port.outside()),tick,issued,raw))
                && (!contactMissing || absent(trial.id(),dimension,placement.world(port.part(),port.pos()),tick,issued,raw));
    }

    private static boolean matches(JsonObject chunk,String dimension,Pos pos) {
        return chunk!=null && dimension.equals(text(chunk,"dimension")) &&
                number(chunk,"x",Integer.MIN_VALUE)==Math.floorDiv(pos.x(),16) &&
                number(chunk,"z",Integer.MIN_VALUE)==Math.floorDiv(pos.z(),16);
    }

    private static boolean absent(String trial,String dimension,Pos world,int tick,
                                  List<Scenario.Action> issued,JsonObject raw) {
        Scenario.Action requested=null;
        for(var action:issued)if(action.gt()<=tick && "chunk".equals(action.kind()) &&
                matches(action.data(),dimension,world))requested=action;
        if(requested==null || !requested.data().has("loaded") || requested.data().get("loaded").getAsBoolean())return false;
        int effective=Integer.MAX_VALUE;
        for(var item:rows(raw,"chunkCommands")) {
            var command=item.getAsJsonObject();
            if(trial.equals(text(command,"trial")) && dimension.equals(text(command,"dimension"))
                    && number(command,"gt",Integer.MIN_VALUE)==requested.gt()
                    && requested.data().equals(command.get("request"))
                    && "true".equals(text(command,"accepted")) && "false".equals(text(command,"effectiveLoaded")))
                effective=number(command,"effectiveGt",Integer.MAX_VALUE);
        }
        if(effective<requested.gt() || effective>tick)return false;
        boolean absent=false;
        for(var item:rows(raw,"chunkActivity")) {
            var sample=item.getAsJsonObject();
            int when=number(sample,"gt",Integer.MIN_VALUE);
            if(when<effective || when>tick || !trial.equals(text(sample,"trial")) ||
                    !dimension.equals(text(sample,"dimension")))continue;
            for(var current:rows(sample,"chunks")) {
                var chunk=current.getAsJsonObject();
                if(matches(chunk,dimension,world))absent="false".equals(text(chunk,"loaded"));
            }
        }
        return absent;
    }
}

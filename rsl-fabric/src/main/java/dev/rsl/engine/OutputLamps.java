package dev.rsl.engine;

import dev.rsl.core.Blueprint;
import dev.rsl.core.Pos;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import java.util.*;
import static dev.rsl.engine.NativeBlocks.*;

/** Direct world observations of lamps physically under monitored contacts.
 * A delayed switch-off is visible even when the dust is already low. */
final class OutputLamps {
    private record Target(ServerLevel level,BlockPos point) {}
    private record Position(String part,String dimension,Pos local,Pos world) {}
    private static final class Span {
        int fromGt,throughGt;
        final String fromPhase,lit;
        String throughPhase;
        Span(int gt,String phase,String state) {
            fromGt=throughGt=gt;
            fromPhase=throughPhase=phase;
            lit=state;
        }
        boolean extend(int gt,String phase,String state) {
            if(!lit.equals(state))return false;
            boolean next="post".equals(throughPhase)
                    ? gt==throughGt+1 && "pre".equals(phase)
                    : gt==throughGt && "post".equals(phase);
            if(next) { throughGt=gt; throughPhase=phase; }
            return next;
        }
    }

    private final String format="rsl.outputLamps/1";
    private final String encoding="positions order: 1 lit, 0 unlit, ? unloaded, ! not a redstone lamp";
    private final List<Position> positions=new ArrayList<>();
    private final List<Span> samples=new ArrayList<>(),setupSamples=new ArrayList<>();
    private final transient List<Target> targets=new ArrayList<>();
    private final transient Set<Target> clocks=new HashSet<>();

    static OutputLamps open(NativeWorlds worlds,Blueprint candidate) {
        var layout=candidate.metadata().getAsJsonObject("logic");
        if(layout==null)return null;
        var result=new OutputLamps();
        var contracts=candidate.metadata().getAsJsonArray("logicContracts");
        for(var section:worlds.levels.values()) {
            for(var p:section.ports.values())if("Clock".equals(p.type()))
                result.clocks.add(new Target(section.level,blockPos(p.world())));
            if(contracts!=null)for(var model:contracts) {
                var clock=model.getAsJsonObject().get("clock");
                if(clock==null || clock.isJsonNull())continue;
                var point=section.contacts.get(clock.getAsString());
                if(point!=null)result.clocks.add(new Target(section.level,point));
            }
            for(var cell:section.cells) {
                if(!"minecraft:redstone_lamp".equals(cell.block()))continue;
                var p=blockPos(cell.world());
                if(section.probes.containsKey(p.above()))
                    result.positions.add(new Position(cell.part(),section.dimension,cell.local(),cell.world()));
            }
        }
        result.positions.sort(Comparator.comparing(Position::dimension).thenComparingInt(p->p.world.x())
                .thenComparingInt(p->p.world.y()).thenComparingInt(p->p.world.z()));
        for(var p:result.positions)
            result.targets.add(new Target(worlds.parts.get(p.part).level,blockPos(p.world)));
        return result.positions.isEmpty()?null:result;
    }

    private String read() {
        var values=new StringBuilder(targets.size());
        for(var target:targets) {
            var chunk=resident(target.level,target.point);
            if(chunk==null) { values.append('?'); continue; }
            var state=chunk.getBlockState(target.point);
            values.append(!state.is(Blocks.REDSTONE_LAMP)?'!':state.getValue(BlockStateProperties.LIT)?'1':'0');
        }
        return values.toString();
    }

    void sample(int gt,String phase,boolean setup) {
        var runs=setup?setupSamples:samples;
        String bits=read();
        if(runs.isEmpty() || !runs.getLast().extend(gt,phase,bits))runs.add(new Span(gt,phase,bits));
    }

    void finishSetup(int warmup) {
        for(var span:setupSamples) { span.fromGt-=warmup; span.throughGt-=warmup; }
    }

    String onEdge(ServerLevel level,BlockPos point) {
        return clocks.contains(new Target(level,point))?read():null;
    }
}

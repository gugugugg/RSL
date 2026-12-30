import dev.rsl.core.*;
import dev.rsl.core.Blueprint.Cell;
import dev.rsl.route.Layout;
import java.nio.file.Path;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Change only physical cells on separate copies of a frozen candidate. */
public class AuditBend {
    static final String DUST="minecraft:redstone_wire";
    static final Pos DOWN=Pos.dir("down");
    static final List<String> SIDES=List.of("east","south","west","north");

    static Layout.Review review(Blueprint original, Cell removed, Cell... added) {
        var cells=new ArrayList<>(original.cells());
        if(removed!=null)cells.remove(removed);
        cells.addAll(List.of(added));
        return Layout.recheck(new Blueprint(Json.id("candidate"),original.designId(),original.profileId(),
                original.name(),original.parts(),cells,original.ports(),original.entities(),original.blockEntities(),
                original.metadata().deepCopy()));
    }

    static Cell extra(Pos p,String block,Map<String,String> state) {
        return new Cell(Blueprint.MAIN,p,block,state,"neighbor",Map.of());
    }

    public static void main(String[] args) throws Exception {
        var bp=BlueprintIO.read(Path.of(args[0]));
        var part=bp.part(Blueprint.MAIN);
        var grid=new HashMap<Pos,Cell>();
        for(var c:bp.cells())grid.put(c.pos(),c);
        for(var wire:bp.cells()) {
            if(!wire.owner().startsWith("connect[") || !DUST.equals(wire.block()))continue;
            for(int i=0;i<SIDES.size();i++) {
                Pos p=wire.pos(), side=Pos.dir(SIDES.get(i)), along=Pos.dir(SIDES.get((i+1)%4));
                Pos near=p.add(side), far=near.add(side), back=far.add(side);
                if(!List.of(p.add(along),p.sub(along)).stream().allMatch(k->grid.containsKey(k)
                        && DUST.equals(grid.get(k).block()) && grid.get(k).owner().equals(wire.owner())))continue;
                if(List.of(near,far,back,near.add(DOWN),far.add(DOWN)).stream().anyMatch(k->grid.containsKey(k)
                        || k.x()<part.min().x() || k.x()>part.max().x() || k.z()<part.min().z() || k.z()>part.max().z()))continue;
                if(grid.values().stream().anyMatch(c->DUST.equals(c.block()) && !p.equals(c.pos())
                        && List.of(near,far,back).stream().anyMatch(q->Math.abs(q.y()-c.pos().y())<=1 &&
                        Math.abs(q.x()-c.pos().x())+Math.abs(q.z()-c.pos().z())<=1)))continue;
                var line=extra(far,DUST,wire.state());
                var floor=extra(far.add(DOWN),"minecraft:stone",Map.of());
                var checks=new LinkedHashMap<String,Layout.Review>();
                checks.put("original",Layout.recheck(bp));
                checks.put("gap",review(bp,wire));
                checks.put("lineApart",review(bp,null,line,floor));
                checks.put("lineTouching",review(bp,null,line,floor,extra(near,DUST,wire.state()),
                        extra(near.add(DOWN),"minecraft:stone",Map.of())));
                checks.put("powerApart",review(bp,null,extra(far,"minecraft:redstone_block",Map.of())));
                checks.put("powerTouching",review(bp,null,extra(near,"minecraft:redstone_block",Map.of())));
                var stone=extra(near,"minecraft:stone",Map.of());
                var feed=extra(back,"minecraft:redstone_block",Map.of());
                var repeater=extra(far,"minecraft:repeater",Map.of("facing",SIDES.get(i),
                        "powered","true","locked","false","delay","1"));
                checks.put("strongGap",review(bp,null,repeater,floor,feed));
                checks.put("strongAway",review(bp,null,extra(far,"minecraft:repeater",
                        Map.of("facing",SIDES.get((i+2)%4),"powered","false","locked","false","delay","1")),
                        floor,feed,stone));
                checks.put("strongStone",review(bp,null,repeater,floor,feed,stone));
                checks.put("motionAway",review(bp,null,extra(near,"minecraft:piston",
                        Map.of("facing",SIDES.get(i),"extended","false"))));
                checks.put("motionInto",review(bp,null,extra(near,"minecraft:piston",
                        Map.of("facing",SIDES.get((i+2)%4),"extended","false"))));
                var result=obj("candidateId",bp.candidateId(),"net",wire.owner(),"wire",p,"near",near,"far",far,"back",back);
                checks.forEach((key,value)->result.add(key,obj("valid",value.valid(),"detail",value.detail())));
                System.out.println(result);
                var errors=new ArrayList<String>();
                for(var e:checks.entrySet()) {
                    var reason=switch(e.getKey()) {
                        case "gap" -> "Orphan or unpowered|Unpowered receiver|Disconnected terminal";
                        case "lineTouching" -> "WIRE_SHORT|Unintended contact";
                        case "powerTouching", "strongStone" -> "WIRE_POWER";
                        case "motionInto" -> "Motion of|piston stroke";
                        default -> null;
                    };
                    var actual=e.getValue();
                    if(actual.valid()!=(reason==null) || reason!=null && !actual.detail().matches(".*("+reason+").*"))
                        errors.add(e.getKey());
                }
                if(!errors.isEmpty())throw new AssertionError(errors);
                return;
            }
        }
        throw new AssertionError("no straight segment with space for an adjacent line");
    }
}

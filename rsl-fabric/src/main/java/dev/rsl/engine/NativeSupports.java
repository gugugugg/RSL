package dev.rsl.engine;

import com.google.gson.JsonObject;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Installation;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.io.IOException;
import java.util.*;

import static dev.rsl.engine.NativeBlocks.blockPos;

/** Explicit external bearing faces are test fixtures. Nothing inside a part can be filled here. */
final class NativeSupports {
    private final ServerLevel level;
    private final Map<BlockPos,BlockPos> contacts=new LinkedHashMap<>();
    private final Map<BlockPos,JsonObject> records=new LinkedHashMap<>();
    private final Map<BlockPos,BlockState> originals=new HashMap<>();

    NativeSupports(ServerLevel level,Blueprint bp,Installation layout,Set<BlockPos> occupied,
                   Collection<BlockPos> drivers,List<BlockPos> footprint) throws IOException {
        this.level=level;
        if(!bp.metadata().has("supportFaces"))return;
        for(var item:bp.metadata().getAsJsonArray("supportFaces")) {
            var declaration=item.getAsJsonObject();
            var name=declaration.get("part").getAsString();
            if(bp.parts().stream().noneMatch(p->p.id().equals(name)))continue;
            var part=bp.part(name);
            var cell=Json.GSON.fromJson(declaration.get("pos"),Pos.class);
            var outside=Json.GSON.fromJson(declaration.get("outside"),Pos.class);
            var direction=Pos.dir(declaration.get("face").getAsString());
            if(!outside.equals(cell.add(direction)) || (outside.x()>=part.min().x() && outside.x()<=part.max().x()
                    && outside.y()>=part.min().y() && outside.y()<=part.max().y()
                    && outside.z()>=part.min().z() && outside.z()<=part.max().z()))
                throw new IOException("SUPPORT_FACE An external face must point out of its part "+name+" "+outside);
            var point=blockPos(layout.world(name,outside));
            var contact=blockPos(layout.world(name,cell));
            if(!occupied.contains(contact) || occupied.contains(point) || drivers.contains(point))
                throw new IOException("SUPPORT_FACE Conflicting contact or occupied exterior "+point);
            contacts.put(point,contact);
            records.put(point,Json.obj("declaration",declaration,"dimension",layout.dimension(name),
                    "world",layout.world(name,outside),"contactWorld",layout.world(name,cell)));
            footprint.add(point);
        }
    }

    void install() throws IOException {
        for(var point:contacts.keySet()) {
            var row=records.get(point);
            var before=level.getBlockState(point);
            row.addProperty("before",before.toString());
            row.addProperty("temporary",before.isAir());
            if(before.isAir()) {
                originals.put(point,before);
                level.setBlockAndUpdate(point,Blocks.STONE.defaultBlockState());
                if(!level.getBlockState(point).is(Blocks.STONE))throw new IOException("SUPPORT_FACE "+point);
            }
            row.addProperty("installed",level.getBlockState(point).toString());
        }
    }

    void release(List<JsonObject> archive) {
        for(var point:contacts.keySet()) {
            var row=records.get(point);
            archive.add(row);
            if(!level.isLoaded(point) || !level.isLoaded(contacts.get(point))) {
                row.addProperty("status","UNLOADED");
                continue;
            }
            var contact=contacts.get(point);
            var supported=level.getBlockState(contact);
            row.addProperty("contactAtEnd",supported.toString());
            row.addProperty("supportAtEnd",level.getBlockState(point).toString());
            if(originals.containsKey(point) && level.getBlockState(point).is(Blocks.STONE))
                level.setBlockAndUpdate(point,originals.get(point));
            row.addProperty("after",level.getBlockState(point).toString());
            row.addProperty("contactAfter",level.getBlockState(contact).toString());
            row.addProperty("canSurviveAfter",supported.canSurvive(level,contact));
            row.addProperty("status",!originals.containsKey(point)?"RETAINED":
                    level.getBlockState(point).equals(originals.get(point))?"RESTORED":"CHANGED");
        }
    }
}

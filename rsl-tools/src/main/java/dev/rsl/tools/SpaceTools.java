package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.space.*;
import java.io.IOException;
import static dev.rsl.tools.Arguments.*;
import static dev.rsl.core.Json.obj;

final class SpaceTools {
    private SpaceTools() {}

    static JsonObject call(JsonObject args) throws IOException {
        var blueprint=BlueprintIO.read(path(args,"blueprint"));
        var index=SpaceIndex.of(blueprint);
        String instance=str(args,"instance","");
        var binding=index.resolve(instance,str(args,"sourcePart",null),str(args,"partId",null));
        String id=binding.destinationPart();
        var part=blueprint.parts().stream().filter(p->p.id().equals(id)).findFirst().orElseThrow();
        var mount=Transform.IDENTITY;
        if(args.has("mount")) {
            var m=args.getAsJsonObject("mount");
            if(m.has("xAxis"))mount=Json.GSON.fromJson(m,Transform.class);
            else {
                var pin=index.anchor(id,str(m,"anchor",null));
                if(!m.has("at"))throw new IllegalArgumentException("MOUNT 需要 at 坐标");
                mount=Transform.placement(pin,pos(m.get("at")),str(m,"up",null),str(m,"forward",null),str(m,"mirror",null));
            }
        }
        var pose=mount.compose(binding.transform());
        if(args.has("local")==args.has("world"))throw new IllegalArgumentException("POSITION 请指定 local 或 world 其中一项");
        boolean forward=args.has("local");
        var source=point(args.get(forward?"local":"world"));
        if((args.has("point") && args.get("point").getAsBoolean()) ||
                java.util.Arrays.stream(source).anyMatch(n->n!=Math.rint(n))) {
            double[] local=forward?source:pose.inverse().point(source[0],source[1],source[2]);
            double[] partition=binding.transform().point(local[0],local[1],local[2]);
            double[] world=pose.point(local[0],local[1],local[2]);
            var result=obj("status","SPACE_OK","instance",instance,"partId",id,"sourcePart",binding.sourcePart(),
                    "candidateId",blueprint.candidateId(),"local",local,"partition",partition,"world",world,
                    "transform",binding.transform(),"mount",mount,"worldTransform",pose,"inverse",pose.inverse(),
                    "worldCell",Region.floor(world[0],world[1],world[2]),"part",part,"source",binding.source(),
                    "message",id+" "+java.util.Arrays.toString(local)+" → "+java.util.Arrays.toString(world));
            result.add("partIdentity",Json.GSON.toJsonTree(index.identity(id)));
            velocity(args,result,pose,forward);
            return result;
        }
        var local=args.has("local")?pos(args.get("local")):pose.local(pos(args.get("world")));
        var world=pose.at(local);
        var position=binding.transform().at(local);
        var result=obj("status","SPACE_OK","instance",instance,"partId",id,"sourcePart",binding.sourcePart(),
                "candidateId",blueprint.candidateId(),"local",local,"partition",position,"world",world,
                "transform",binding.transform(),"mount",mount,"worldTransform",pose,"inverse",pose.inverse(),
                "part",part,"source",binding.source(),"message",id+" "+local.key()+" → "+position.key()+" → "+world.key());
        result.add("partIdentity",Json.GSON.toJsonTree(index.identity(id)));
        velocity(args,result,pose,forward);
        for(var cell:blueprint.cells())if(cell.part().equals(id) && cell.pos().equals(position)) {
            result.add("cell",Json.GSON.toJsonTree(cell));
            break;
        }
        return result;
    }

    private static void velocity(JsonObject args,JsonObject result,Transform pose,boolean forward) {
        if(!args.has("velocity"))return;
        var v=point(args.get("velocity"));
        var converted=(forward?pose:pose.inverse()).velocity(v[0],v[1],v[2]);
        result.add("localVelocity",Json.GSON.toJsonTree(forward?v:converted));
        result.add("worldVelocity",Json.GSON.toJsonTree(forward?converted:v));
    }

    private static double[] point(JsonElement value) {
        if(value.isJsonObject()) {
            var p=value.getAsJsonObject();
            return new double[]{p.get("x").getAsDouble(),p.get("y").getAsDouble(),p.get("z").getAsDouble()};
        }
        if(value.isJsonPrimitive()) {
            var text=value.getAsString().trim().replace("[","").replace("]","").replace("(","").replace(")","");
            String[] xyz=text.split(",");
            if(xyz.length==3)return java.util.Arrays.stream(xyz).mapToDouble(Double::parseDouble).toArray();
        } else if(value.isJsonArray() && value.getAsJsonArray().size()==3) {
            var arr=value.getAsJsonArray();
            return new double[]{arr.get(0).getAsDouble(),arr.get(1).getAsDouble(),arr.get(2).getAsDouble()};
        }
        throw new IllegalArgumentException("POSITION 需要三维坐标");
    }
}

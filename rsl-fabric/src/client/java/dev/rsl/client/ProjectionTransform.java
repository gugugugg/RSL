package dev.rsl.client;

import dev.rsl.core.Blueprint;
import dev.rsl.core.Pos;
import dev.rsl.space.Transform;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

/** Maps block states using the same vanilla horizontal rotations as the profile exporter. */
final class ProjectionTransform {
    private ProjectionTransform() {}
    static BlockState state(BlockState s, Transform tr) {
        Pos up=tr.vector(Pos.dir("+Y"));
        if(up.equals(Pos.dir("+Y"))) {
            Pos x=tr.vector(Pos.dir("+X")), z=tr.vector(Pos.dir("+Z"));
            if(x.cross(up).dot(z)<0) s=s.mirror(Mirror.FRONT_BACK);
            s=s.rotate(switch(z.axis()) { case "+Z" -> Rotation.NONE; case "-X" -> Rotation.CLOCKWISE_90; case "-Z" -> Rotation.CLOCKWISE_180; case "+X" -> Rotation.COUNTERCLOCKWISE_90; default -> throw new IllegalArgumentException("无效朝向"); });
            return s;
        }
        var props=s.getBlock().getStateDefinition();
        Property<?> axis=props.getProperty("axis"),facing=props.getProperty("facing"),face=props.getProperty("face");
        if(s.getProperties().isEmpty()) return s;
        if(axis!=null && axis.getPossibleValues().size()==3) {
            Pos v=tr.vector(Pos.dir("+"+value(s,axis).toUpperCase(java.util.Locale.ROOT)));
            return set(s,axis,v.x()!=0?"x":v.y()!=0?"y":"z");
        }
        if(facing!=null && facing.getPossibleValues().size()==6) return set(s,facing,face(tr.vector(Pos.dir(value(s,facing)))));
        if(face!=null && facing!=null) {
            String oldFace=value(s,face); Pos oldFacing=Pos.dir(value(s,facing));
            Pos normal=switch(oldFace) { case "floor" -> Pos.dir("up"); case "ceiling" -> Pos.dir("down"); case "wall" -> oldFacing; default -> throw new IllegalArgumentException("未知附着面 "+oldFace); };
            Pos mapped=tr.vector(normal);
            if(mapped.y()==0) return set(set(s,face,"wall"),facing,face(mapped));
            Pos along=tr.vector(normal.y()==0?Pos.dir("up"):oldFacing);
            return set(set(s,face,mapped.y()>0?"floor":"ceiling"),facing,face(along));
        }
        throw new IllegalArgumentException("方块状态不支持该倾斜或翻转："+s);
    }
    private static String face(Pos p) { return switch(p.axis()) { case "+X"->"east";case "-X"->"west";case "+Y"->"up";case "-Y"->"down";case "+Z"->"south";case "-Z"->"north";default->throw new IllegalArgumentException(); }; }
    private static <T extends Comparable<T>> String value(BlockState state, Property<T> p) { return p.getName(state.getValue(p)); }
    private static <T extends Comparable<T>> BlockState set(BlockState state, Property<T> p,String v) { return state.setValue(p,p.getValue(v).orElseThrow(()->new IllegalArgumentException("无效状态 "+p.getName()+"="+v))); }
}

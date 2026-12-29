package dev.rsl.client;

import dev.rsl.core.Blueprint;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import net.minecraft.world.phys.AABB;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelSubmitContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

/** Submits the selected candidate's actual block models to the translucent render pass. */
final class ProjectionModels {
    private ProjectionModels() {}
    static void register() { LevelRenderEvents.COLLECT_SUBMITS.register(ProjectionModels::submit); }
    private static void submit(LevelSubmitContext context) {
        if (!RslClient.visible || RslClient.blueprint == null || RslClient.part == null) return;
        var camera=context.levelState().cameraRenderState.pos;
        if(camera==null) return;
        var stack=context.poseStack();
        var models=Minecraft.getInstance().getModelManager().getBlockStateModelSet();
        var modelCache=new HashMap<BlockState,List<BlockStateModelPart>>();
        var tintCache=new HashMap<BlockState,int[]>();
        for(Blueprint.Cell cell : RslClient.blueprint.cells()) {
            if(!RslClient.displayed(cell)) continue;
            var p=RslClient.worldPos(cell);
            var frustum=context.levelState().cameraRenderState.cullFrustum;
            if(frustum!=null && !frustum.isVisible(new AABB(p.x(),p.y(),p.z(),p.x()+1,p.y()+1,p.z()+1))) continue;
            BlockState state=RslClient.states.get(cell);
            if(state==null) continue;
            List<BlockStateModelPart> parts=modelCache.computeIfAbsent(state, key -> { var result=new ArrayList<BlockStateModelPart>(); models.get(key).collectParts(RandomSource.create(42),result); return result; });
            if(parts.isEmpty()) continue;
            int[] tints=tintCache.computeIfAbsent(state, key -> Minecraft.getInstance().getBlockColors().getTintSources(key).stream().mapToInt(t -> 0xff000000 | t.color(key)).toArray());
            stack.pushPose();
            stack.translate(p.x()-camera.x,p.y()-camera.y,p.z()-camera.z);
            context.submitNodeCollector().submitBlockModel(stack,RenderTypes.translucentMovingBlock(),parts,tints,0x00f000f0,0,0xa0ffffff);
            stack.popPose();
        }
    }
}





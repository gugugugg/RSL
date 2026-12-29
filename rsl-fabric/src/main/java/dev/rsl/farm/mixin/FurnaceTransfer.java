package dev.rsl.farm.mixin;

import dev.rsl.farm.TrialHistory;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(AbstractFurnaceBlockEntity.class)
abstract class FurnaceTransfer {
    @Inject(method="serverTick",at=@At("HEAD"))
    private static void rsl$before(ServerLevel level,BlockPos pos,BlockState block,
                                   AbstractFurnaceBlockEntity furnace,CallbackInfo callback) {
        TrialHistory.furnace(level,pos,furnace,true);
    }

    @Inject(method="serverTick",at=@At("RETURN"))
    private static void rsl$after(ServerLevel level,BlockPos pos,BlockState block,
                                  AbstractFurnaceBlockEntity furnace,CallbackInfo callback) {
        TrialHistory.furnace(level,pos,furnace,false);
    }
}

package dev.rsl.farm.mixin;

import dev.rsl.farm.TrialHistory;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.DispenserBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(DispenserBlock.class)
abstract class Dispensing {
    @Inject(method="dispenseFrom",at=@At("HEAD"))
    private void rsl$begin(ServerLevel level,BlockState state,BlockPos pos,CallbackInfo callback) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.dispense(level,state,pos,true);
    }
    @Inject(method="dispenseFrom",at=@At("RETURN"))
    private void rsl$end(ServerLevel level,BlockState state,BlockPos pos,CallbackInfo callback) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.dispense(level,state,pos,false);
    }
}

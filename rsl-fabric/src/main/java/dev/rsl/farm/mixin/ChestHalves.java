package dev.rsl.farm.mixin;

import dev.rsl.farm.JoinedContainer;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(CompoundContainer.class)
abstract class ChestHalves implements JoinedContainer {
    @Shadow @Final private Container container1;
    @Shadow @Final private Container container2;
    @Override public Container rsl$first() { return container1; }
    @Override public Container rsl$second() { return container2; }
}

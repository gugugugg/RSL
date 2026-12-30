package dev.rsl.farm;

import net.minecraft.world.Container;

/** Resolve a compound chest's logical slot to its physical half. */
public interface JoinedContainer {
    Container rsl$first();
    Container rsl$second();
}

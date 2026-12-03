package net.vulkanmod.interfaces;

import net.vulkanmod.render.vertex.TerrainRenderType;

public interface ExtendedRenderType {

    TerrainRenderType getTerrainRenderType();

    /** luka: model parts of this type can be drawn instanced (EntityInstancing). */
    default boolean luka$instanceable() { return false; }

    /** luka: draws the recorded parts with the instanced pipeline variant. */
    default void luka$drawInstanced(java.util.List<net.vulkanmod.render.luka.EntityInstancing.PartData> parts) { }
}

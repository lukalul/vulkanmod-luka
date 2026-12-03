package net.vulkanmod.mixin.render.luka;

import com.mojang.blaze3d.vertex.BufferBuilder;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.vulkanmod.render.luka.EntityInstancing;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.util.List;

/** luka: a builder remembers its render type and the model parts recorded into it as instances (EntityInstancing). */
@Mixin(BufferBuilder.class)
public class BufferBuilderInstM implements EntityInstancing.Target {
    @Unique private RenderType lukaType;
    @Unique private List<EntityInstancing.PartData> lukaParts;

    @Override public RenderType luka$type() { return this.lukaType; }

    @Override public void luka$setType(RenderType type) { this.lukaType = type; }

    @Override
    public List<EntityInstancing.PartData> luka$parts() {
        if (this.lukaParts == null) this.lukaParts = EntityInstancing.newPartList();
        return this.lukaParts;
    }
}

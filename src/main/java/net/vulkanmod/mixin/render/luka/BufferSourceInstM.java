package net.vulkanmod.mixin.render.luka;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.vulkanmod.render.luka.EntityInstancing;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** luka: tags builders with their render type and draws the recorded model-part instances with the batch. */
@Mixin(MultiBufferSource.BufferSource.class)
public class BufferSourceInstM {

    @Inject(method = "getBuffer", at = @At("RETURN"))
    private void luka$tag(RenderType renderType, CallbackInfoReturnable<VertexConsumer> cir) {
        if (cir.getReturnValue() instanceof EntityInstancing.Target t && t.luka$type() == null) t.luka$setType(renderType);
    }

    @Inject(method = "endBatch(Lnet/minecraft/client/renderer/rendertype/RenderType;Lcom/mojang/blaze3d/vertex/BufferBuilder;)V", at = @At("HEAD"))
    private void luka$flush(RenderType renderType, BufferBuilder builder, CallbackInfo ci) {
        EntityInstancing.flush(renderType, builder);
    }
}

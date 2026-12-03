package net.vulkanmod.mixin.render.luka;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.vulkanmod.render.luka.EntityInstancing;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/** luka: an item's quad list drawn as a GPU instance of its cached mesh when the batch allows it (EntityInstancing). */
@Mixin(ItemRenderer.class)
public class ItemRendererInstM {
    @Inject(method = "renderQuadList", at = @At("HEAD"), cancellable = true)
    private static void luka$instanced(PoseStack poseStack, VertexConsumer consumer, List<BakedQuad> quads, int[] tints, int light, int overlay, CallbackInfo ci) {
        if (EntityInstancing.ENABLED && EntityInstancing.recordItem(consumer, quads, tints, poseStack.last(), light, overlay)) ci.cancel();
    }
}

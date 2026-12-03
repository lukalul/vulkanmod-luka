package net.vulkanmod.mixin.render;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.ScissorState;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.vulkanmod.interfaces.ExtendedRenderType;
import net.vulkanmod.interfaces.shader.ExtendedRenderPipeline;
import net.vulkanmod.render.luka.EntityInstancing;
import net.vulkanmod.render.engine.VkCommandEncoder;
import net.vulkanmod.render.engine.VkRenderPass;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import org.joml.Matrix4fStack;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.function.Consumer;

@Mixin(RenderType.class)
public class RenderTypeM implements ExtendedRenderType {
    @Unique
    TerrainRenderType terrainRenderType;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void inj(String string, RenderSetup renderSetup, CallbackInfo ci) {
        terrainRenderType = switch (string) {
            case "solid" -> TerrainRenderType.SOLID;
            case "cutout" -> TerrainRenderType.CUTOUT;
            case "translucent" -> TerrainRenderType.TRANSLUCENT;
            case "tripwire" -> TerrainRenderType.TRIPWIRE;
            default -> null;
        };
    }

    @Override
    public TerrainRenderType getTerrainRenderType() {
        return terrainRenderType;
    }

    @Shadow @Final private RenderSetup state;
    @Shadow @Final protected String name;

    @Unique private int lukaInstanceable; // 0 unknown, 1 yes, 2 no, 3 item type (only while unsorted)

    @Override
    public boolean luka$instanceable() {
        int v = this.lukaInstanceable;
        if (v == 0) {
            var self = (RenderType) (Object) this;
            var pipeline = ((RenderSetupAccessor) (Object) this.state).pipeline();
            boolean item = EntityInstancing.isItemPipeline(pipeline);
            boolean ok = EntityInstancing.ENABLED && (!self.sortOnUpload() || item) && EntityInstancing.wantsVariant(pipeline);
            v = !ok ? 2 : item && self.sortOnUpload() ? 3 : 1;
            this.lukaInstanceable = v;
        }
        // 3: the held/dropped item type, which vanilla sorts: instanced only while luka switched that sort off
        return (v == 1 || v == 3 && EntityInstancing.unsortedItems)
                && ExtendedRenderPipeline.of(((RenderSetupAccessor) (Object) this.state).pipeline()).luka$getInstancedPipeline() != null;
    }

    @Override
    public void luka$drawInstanced(List<EntityInstancing.PartData> parts) {
        this.luka$draw(null, parts);
    }

    @Overwrite
    public void draw(MeshData meshData) {
        this.luka$draw(meshData, null);
    }

    /** The vanilla draw (meshData), or the instanced model parts (parts) with the same pass setup. */
    @Unique
    private void luka$draw(MeshData meshData, List<EntityInstancing.PartData> parts) {
        Matrix4fStack matrix4fStack = RenderSystem.getModelViewStack();
        final var renderSetupAccessor = (RenderSetupAccessor) (Object) this.state;
        Consumer<Matrix4fStack> consumer = renderSetupAccessor.layeringTransform().getModifier();
        if (consumer != null) {
            matrix4fStack.pushMatrix();
            consumer.accept(matrix4fStack);
        }

        GpuBufferSlice gpuBufferSlice = RenderSystem.getDynamicUniforms()
                                                    .writeTransform(RenderSystem.getModelViewMatrix(),
                                                                    new Vector4f(1.0F, 1.0F, 1.0F, 1.0F),
                                                                    new Vector3f(),
                                                                    renderSetupAccessor.textureTransform().getMatrix());

        Map<String, RenderSetup.TextureAndSampler> map = this.state.getTextures();

        // luka: no uploadImmediateVertexBuffer / uploadImmediateIndexBuffer here: the Drawer below copies the data
        // itself, so those copies were never used (every immediate batch was copied twice)

        RenderTarget renderTarget = renderSetupAccessor.outputTarget().getRenderTarget();
        GpuTextureView gpuTextureView = RenderSystem.outputColorTextureOverride != null ? RenderSystem.outputColorTextureOverride : renderTarget.getColorTextureView();
        GpuTextureView gpuTextureView2 = renderTarget.useDepth ? (RenderSystem.outputDepthTextureOverride != null ? RenderSystem.outputDepthTextureOverride : renderTarget.getDepthTextureView()) : null;

        try (RenderPass renderPass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(() -> "Immediate draw for " + this.name, gpuTextureView, OptionalInt.empty(), gpuTextureView2, OptionalDouble.empty())) {
            renderPass.setPipeline(renderSetupAccessor.pipeline());
            ScissorState scissorState = RenderSystem.getScissorStateForRenderTypeDraws();
            if (scissorState.enabled()) {
                renderPass.enableScissor(scissorState.x(), scissorState.y(), scissorState.width(), scissorState.height());
            }

            RenderSystem.bindDefaultUniforms(renderPass);
            renderPass.setUniform("DynamicTransforms", gpuBufferSlice);

            for(Map.Entry<String, RenderSetup.TextureAndSampler> entry : map.entrySet()) {
                renderPass.bindTexture(entry.getKey(), entry.getValue().textureView(), entry.getValue().sampler());
            }

            VRenderSystem.applyModelViewMatrix(RenderSystem.getModelViewMatrix());
            VRenderSystem.calculateMVP();

            VkCommandEncoder commandEncoder = (VkCommandEncoder) RenderSystem.getDevice().createCommandEncoder();

            if (parts == null) {
                commandEncoder.trySetup((VkRenderPass) renderPass);
                Renderer.getDrawer().draw(meshData.vertexBuffer(), meshData.indexBuffer(), meshData.drawState().mode(), meshData.drawState().format(), meshData.drawState().vertexCount());
            } else {
                boolean bound;
                EntityInstancing.drawing = true;
                try {
                    bound = commandEncoder.trySetup((VkRenderPass) renderPass);
                } finally {
                    EntityInstancing.drawing = false;
                }
                if (bound) {
                    int vertexSize = renderSetupAccessor.pipeline().getVertexFormat().getVertexSize();
                    for (EntityInstancing.PartData d : parts) {
                        if (d.count > 0) {
                            Renderer.getDrawer().drawInstanced(d.mesh(), d.meshVertices, d.instances(), d.count, vertexSize, EntityInstancing.INSTANCE_STRIDE);
                        }
                    }
                }
            }
        }

        if (meshData != null) {
            meshData.close();
        }

        if (consumer != null) {
            matrix4fStack.popMatrix();
        }

    }
}

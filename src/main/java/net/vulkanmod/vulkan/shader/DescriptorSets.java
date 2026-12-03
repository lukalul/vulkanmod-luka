package net.vulkanmod.vulkan.shader;

import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.memory.buffer.Buffer;
import net.vulkanmod.vulkan.memory.buffer.BufferSlice;
import net.vulkanmod.vulkan.memory.buffer.UniformBuffer;
import net.vulkanmod.vulkan.shader.descriptor.ImageDescriptor;
import net.vulkanmod.vulkan.shader.descriptor.UBO;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.Arrays;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK10.vkDestroyDescriptorPool;

public class DescriptorSets {
    private static final VkDevice DEVICE = Vulkan.getVkDevice();

    private final Pipeline pipeline;
    private int poolSize = 10;
    private long descriptorPool = VK_NULL_HANDLE;
    private long[] sets;
    private long currentSet;
    private int currentIdx = -1;

    private final long[] boundUBs;
    private final ImageDescriptor.State[] boundTextures;
    private final IntBuffer dynamicOffsets;

    // luka (2026-12-03): the descriptor writes are made once per pipeline in native memory and filled in place, instead of
    // new struct wrappers and arrays on every update (~0.7 GB of garbage per 40 s in a travel recording)
    private final VkWriteDescriptorSet.Buffer lukaWrites;
    private final VkDescriptorBufferInfo.Buffer lukaBufferInfos;
    private final VkDescriptorImageInfo.Buffer lukaImageInfos;
    private final LongBuffer lukaSet;

    DescriptorSets(Pipeline pipeline) {
        this.pipeline = pipeline;
        this.boundTextures = new ImageDescriptor.State[pipeline.imageDescriptors.size()];
        this.dynamicOffsets = MemoryUtil.memAllocInt(pipeline.buffers.size());
        this.boundUBs = new long[pipeline.buffers.size()];

        int nb = pipeline.buffers.size(), ni = pipeline.imageDescriptors.size();
        this.lukaWrites = VkWriteDescriptorSet.calloc(Math.max(1, nb + ni));
        this.lukaWrites.limit(nb + ni);
        this.lukaBufferInfos = VkDescriptorBufferInfo.calloc(Math.max(1, nb));
        this.lukaImageInfos = VkDescriptorImageInfo.calloc(Math.max(1, ni));
        this.lukaSet = MemoryUtil.memAllocLong(1);

        Arrays.setAll(boundTextures, i -> new ImageDescriptor.State(0, 0));

        try (MemoryStack stack = stackPush()) {
            this.createDescriptorPool(stack);
            this.createDescriptorSets(stack);
        }
    }

    public void bindSets(VkCommandBuffer commandBuffer, UniformBuffer uniformBuffer, int bindPoint) {
        try (MemoryStack stack = stackPush()) {

            this.updateUniforms(uniformBuffer);
            this.updateDescriptorSet(stack, uniformBuffer);

            this.lukaSet.put(0, currentSet);
            vkCmdBindDescriptorSets(commandBuffer, bindPoint, pipeline.pipelineLayout,
                                    0, this.lukaSet, dynamicOffsets);
        }
    }

    private void updateUniforms(UniformBuffer globalUB) {
        int i = 0;
        for (UBO ubo : pipeline.getBuffers()) {
            // Prevent NPE in case UBO has no bound buffer slice
            if (ubo.getBufferSlice().getBuffer() == null) {
                ubo.setUseGlobalBuffer(true);
                ubo.setUpdate(true);
            }

            boolean useOwnUB = !ubo.useGlobalBuffer();

            int offset;
            if (useOwnUB) {
                BufferSlice bufferSlice = ubo.getBufferSlice();
                offset = (int) bufferSlice.getOffset();
            }
            else {
                offset = (int) globalUB.getUsedBytes();
                int alignedSize = UniformBuffer.getAlignedSize(ubo.getSize());
                globalUB.checkCapacity(alignedSize);

                if (ubo.shouldUpdate()) {
                    ubo.update(globalUB.getPointer());
                }
                globalUB.updateOffset(alignedSize);

                BufferSlice bufferSlice = ubo.getBufferSlice();
                bufferSlice.set(globalUB, offset, alignedSize);
            }

            this.dynamicOffsets.put(i, offset);

            ++i;
        }
    }

    private boolean needsUpdate(UniformBuffer uniformBuffer) {
        if (currentIdx == -1)
            return true;

        for (int j = 0; j < pipeline.imageDescriptors.size(); ++j) {
            ImageDescriptor imageDescriptor = pipeline.imageDescriptors.get(j);
            VulkanImage image = imageDescriptor.getImage();

            if (image == null) {
                throw new NullPointerException(
                        "Pipeline %s: image descriptor %s (binding %d) has no image bound"
                                .formatted(pipeline.name, imageDescriptor.name, imageDescriptor.getBinding()));
            }

            long view = imageDescriptor.getImageView(image);
            long sampler = image.getSampler();

            if (imageDescriptor.isReadOnlyLayout)
                image.readOnlyLayout();

            if (!this.boundTextures[j].isCurrentState(view, sampler)) {
                return true;
            }
        }

        for (int j = 0; j < pipeline.buffers.size(); ++j) {
            UBO ubo = pipeline.buffers.get(j);
            Buffer uniformBufferI = ubo.getBufferSlice().getBuffer();


            if (uniformBufferI == null)
                uniformBufferI = uniformBuffer;

            if (this.boundUBs[j] != uniformBufferI.getId()) {
                return true;
            }
        }

        return false;
    }

    private void checkPoolSize(MemoryStack stack) {
        if (this.currentIdx >= this.poolSize) {
            this.poolSize *= 2;

            this.createDescriptorPool(stack);
            this.createDescriptorSets(stack);
            this.currentIdx = 0;
        }
    }

    private void updateDescriptorSet(MemoryStack stack, UniformBuffer uniformBuffer) {

        // Check if update is needed
        if (!needsUpdate(uniformBuffer))
            return;

        this.currentIdx++;

        // Check pool size
        checkPoolSize(stack);

        this.currentSet = this.sets[this.currentIdx];

        final long writes = this.lukaWrites.address();
        final long bufferInfos = this.lukaBufferInfos.address();
        final long imageInfos = this.lukaImageInfos.address();

        //TODO maybe ubo update is not needed everytime
        int i = 0;
        for (UBO ubo : pipeline.getBuffers()) {
            Buffer ub = ubo.getBufferSlice().getBuffer();
            boundUBs[i] = ub.getId();

            long bufferInfo = bufferInfos + (long) i * VkDescriptorBufferInfo.SIZEOF;
            VkDescriptorBufferInfo.nbuffer(bufferInfo, boundUBs[i]);
            VkDescriptorBufferInfo.noffset(bufferInfo, 0L);
            VkDescriptorBufferInfo.nrange(bufferInfo, ubo.getSize());

            long write = writes + (long) i * VkWriteDescriptorSet.SIZEOF;
            VkWriteDescriptorSet.nsType(write, VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET);
            VkWriteDescriptorSet.ndstBinding(write, ubo.getBinding());
            VkWriteDescriptorSet.ndstArrayElement(write, 0);
            VkWriteDescriptorSet.ndescriptorType(write, ubo.getType());
            VkWriteDescriptorSet.ndescriptorCount(write, 1);
            MemoryUtil.memPutAddress(write + VkWriteDescriptorSet.PBUFFERINFO, bufferInfo);
            VkWriteDescriptorSet.ndstSet(write, currentSet);

            ++i;
        }

        for (int j = 0; j < pipeline.imageDescriptors.size(); ++j) {
            ImageDescriptor imageDescriptor = pipeline.imageDescriptors.get(j);
            VulkanImage image = imageDescriptor.getImage();

            if (image == null) {
                throw new NullPointerException(
                        "Pipeline %s: image descriptor %s (binding %d) has no image bound"
                                .formatted(pipeline.name, imageDescriptor.name, imageDescriptor.getBinding()));
            }

            long view = imageDescriptor.getImageView(image);
            long sampler = image.getSampler();
            int layout = imageDescriptor.getLayout();

            if (imageDescriptor.isReadOnlyLayout)
                image.readOnlyLayout();

            long imageInfo = imageInfos + (long) j * VkDescriptorImageInfo.SIZEOF;
            VkDescriptorImageInfo.nimageLayout(imageInfo, layout);
            VkDescriptorImageInfo.nimageView(imageInfo, view);
            VkDescriptorImageInfo.nsampler(imageInfo, imageDescriptor.useSampler ? sampler : VK_NULL_HANDLE);

            long write = writes + (long) i * VkWriteDescriptorSet.SIZEOF;
            VkWriteDescriptorSet.nsType(write, VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET);
            VkWriteDescriptorSet.ndstBinding(write, imageDescriptor.getBinding());
            VkWriteDescriptorSet.ndstArrayElement(write, 0);
            VkWriteDescriptorSet.ndescriptorType(write, imageDescriptor.getType());
            VkWriteDescriptorSet.ndescriptorCount(write, 1);
            MemoryUtil.memPutAddress(write + VkWriteDescriptorSet.PIMAGEINFO, imageInfo);
            VkWriteDescriptorSet.ndstSet(write, currentSet);

            this.boundTextures[j].set(view, sampler);
            ++i;
        }

        if (i == 0)
            return;
        vkUpdateDescriptorSets(DEVICE, this.lukaWrites, null);
    }

    private void createDescriptorSets(MemoryStack stack) {
        LongBuffer layouts = MemoryUtil.memAllocLong(this.poolSize);

        for (int i = 0; i < this.poolSize; ++i) {
            layouts.put(i, pipeline.descriptorSetLayout);
        }

        VkDescriptorSetAllocateInfo allocInfo = VkDescriptorSetAllocateInfo.calloc(stack);
        allocInfo.sType$Default();
        allocInfo.descriptorPool(descriptorPool);
        allocInfo.pSetLayouts(layouts);

        // Not hotspot code, use heap array
        this.sets = new long[this.poolSize];

        int result = vkAllocateDescriptorSets(DEVICE, allocInfo, this.sets);
        if (result != VK_SUCCESS) {
            throw new RuntimeException("Failed to allocate descriptor sets. Result:" + result);
        }

        MemoryUtil.memFree(layouts);
    }

    private void createDescriptorPool(MemoryStack stack) {
        int size = pipeline.buffers.size() + pipeline.imageDescriptors.size();

        VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(size, stack);

        int i = 0;
        for (var buffer : pipeline.getBuffers()) {
            VkDescriptorPoolSize uniformBufferPoolSize = poolSizes.get(i);
            uniformBufferPoolSize.type(buffer.getType());
            uniformBufferPoolSize.descriptorCount(this.poolSize);

            ++i;
        }

        for (var imageDescriptor : pipeline.getImageDescriptors()) {
            VkDescriptorPoolSize textureSamplerPoolSize = poolSizes.get(i);
            textureSamplerPoolSize.type(imageDescriptor.getType());
            textureSamplerPoolSize.descriptorCount(this.poolSize);

            ++i;
        }

        VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack);
        poolInfo.sType(VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO);
        poolInfo.pPoolSizes(poolSizes);
        poolInfo.maxSets(this.poolSize);

        LongBuffer pDescriptorPool = stack.mallocLong(1);

        if (vkCreateDescriptorPool(DEVICE, poolInfo, null, pDescriptorPool) != VK_SUCCESS) {
            throw new RuntimeException("Failed to create descriptor pool");
        }

        if (this.descriptorPool != VK_NULL_HANDLE) {
            final long oldDescriptorPool = this.descriptorPool;
            MemoryManager.getInstance().addFrameOp(() -> {
                vkDestroyDescriptorPool(DEVICE, oldDescriptorPool, null);
            });
        }

        this.descriptorPool = pDescriptorPool.get(0);
    }

    public void resetIdx() {
        this.currentIdx = -1;
    }

    public void cleanUp() {
        vkResetDescriptorPool(DEVICE, descriptorPool, 0);
        vkDestroyDescriptorPool(DEVICE, descriptorPool, null);

        MemoryUtil.memFree(this.dynamicOffsets);
        this.lukaWrites.free();
        this.lukaBufferInfos.free();
        this.lukaImageInfos.free();
        MemoryUtil.memFree(this.lukaSet);
    }

}
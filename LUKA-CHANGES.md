# luka's changes to VulkanMod

This is a modified version of [VulkanMod](https://github.com/xCollateral/VulkanMod) by Collateral, licensed under the
GNU Lesser General Public License v3.0 (see `LICENSE`). It is distributed with the luka client for Minecraft 1.21.11.

Base: VulkanMod `d3db079` (0.6.8 for 1.21.11) with commits `0663824` and `796aef1` reverted (they are not in the
0.6.8 release on Modrinth and made the build slower). Version string: `0.6.8+1.21.11-luka.N`.

## Changes (2026-12-03)

- **Entity instancing** (`render/luka/EntityInstancing`, mixins `render/luka/BufferBuilderInstM` and `BufferSourceInstM`,
  changes in `ModelPartM`, `RenderTypeM`, `VkGpuDevice`, `GraphicsPipeline`, `Pipeline`, `VkCommandEncoder`, `Drawer`,
  `CubeModel`): each entity model part's cubes are built once as a mesh in the part's own space and drawn with one
  per-instance record (pose matrix, colour, overlay, light) through a variant of the entity pipelines with a second,
  per-instance vertex binding. Translucent, glint and outline drawing keep the original path. Turn off with
  `-Dvulkanmod.instancedEntities=false`.
- **Item instancing** (`EntityInstancing.recordItem`, mixin `render/luka/ItemRendererInstM` on
  `ItemRenderer.renderQuadList`, `RenderTypeM.luka$instanceable`): a held or dropped item's quad list (untinted, no light
  emission, no glint) is built once as a mesh and drawn with the same per-instance records. The see-through item pipeline
  (`item_entity_translucent_cull`, sorted by vanilla) gets an instanced variant too, but is drawn instanced only while
  `EntityInstancing.unsortedItems` is set (luka sets it while its "Fast held items" switch turns that sort off). Turn off
  with `-Dvulkanmod.instancedItems=false`. (0.6.8+1.21.11-luka.2)
- `RenderTypeM.draw`: no longer uploads the immediate vertex and index data a second time (the uploads were unused).
- FRAPI item layers (`ItemRenderStateLayerRenderStateM`, `ItemStackRenderStateMixin`, `AccessLayerRenderState`): the
  layer's mutable mesh is created only when a model writes into it, instead of once per layer per frame.
- `DrawBuffers.buildDrawBatchesIndirect`: copies only the used part of the indirect command buffer.
- `RenderSection.layerMask`: draw-batch builders skip sections with nothing in a terrain layer.
- `DescriptorSets.updateDescriptorSet`: descriptor writes kept in native memory and filled in place.

package net.vulkanmod.render.luka;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.vulkanmod.interfaces.ExtendedRenderType;
import net.vulkanmod.interfaces.ModelPartCubeMixed;
import net.vulkanmod.interfaces.shader.ExtendedRenderPipeline;
import net.vulkanmod.render.model.CubeModel;
import net.vulkanmod.render.vertex.format.I32_SNorm;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.util.ColorUtil;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * luka (2026-12-03): entity models drawn the way luka's 1.8.9 renderer (Astatine) draws them. Each model part's cubes
 * are built once as a small mesh in the part's own space; every frame only one 80-byte record per drawn part goes to
 * the GPU (pose matrix, colour, overlay, light) instead of 24 transformed vertices per cube built in Java. The vertex
 * shader of the entity pipelines gets a variant that places the mesh with the record (GPU instancing).
 *
 * Used for model parts drawn into a plain BufferBuilder whose render type uses vanilla's core/entity vertex shader
 * without blending (cutout/solid entity types: mobs, players, armour, armour stands). Everything else (translucent,
 * glint, outlines, sprite-wrapped consumers) is drawn as before. Off with -Dvulkanmod.instancedEntities=false.
 *
 * Items (2026-12-03): a held or dropped item's quad list (untinted, not glowing, no glint) is drawn the same way, its quads
 * built once as a mesh. Held items use the see-through item type, which vanilla sorts by distance every frame; they are
 * only drawn instanced while luka has that sort switched off ("Fast held items": luka sets {@link #unsortedItems}). In a
 * crowd of 48 mobs holding swords the held items' vertices were ~27 % of the render thread.
 */
public final class EntityInstancing {
    public static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("vulkanmod.instancedEntities"));
    /** Items drawn instanced too (off for A/B: -Dvulkanmod.instancedItems=false). */
    public static final boolean ITEMS = ENABLED && !"false".equalsIgnoreCase(System.getProperty("vulkanmod.instancedItems"));
    /** Runtime copy of ITEMS (a test can switch it between frames to compare pictures). */
    public static volatile boolean itemsOn = ITEMS;
    /** Items drawn instanced / items that came here and were drawn the old way (render thread; for tests). */
    public static long itemsInstanced, itemsOther;
    /** Why the last item was not drawn instanced (tests). */
    public static String itemsWhy = "";
    /** mat4 (64) + colour (4) + overlay (4) + light (4) + pad (4). */
    public static final int INSTANCE_STRIDE = 80;
    private static final int VERTEX_SIZE = 36; // NEW_ENTITY

    /**
     * Set by luka 1.21.11 (by reflection, RenderTweaks) while its "Fast held items" switch is on: held/dropped items
     * (item_entity_translucent_cull) are then not sorted, so they can be drawn instanced too. Off without luka.
     */
    public static volatile boolean unsortedItems;
    private static final String ITEM_PIPELINE = "pipeline/item_entity_translucent_cull";
    private static final String ITEM_SHADER = "core/rendertype_item_entity_translucent_cull";
    /** Item meshes by the first quad of their quad list (render thread). */
    private static final IdentityHashMap<BakedQuad, ItemMesh> ITEM_MESHES = new IdentityHashMap<>();

    /** Render thread: true while the instanced pipeline variant is being set up and bound. */
    public static boolean drawing;
    private static int epoch;

    private EntityInstancing() { }

    /** A builder that can hold instanced parts (BufferBuilder, see BufferBuilderInstM). */
    public interface Target {
        RenderType luka$type();
        void luka$setType(RenderType type);
        List<PartData> luka$parts();
    }

    /** Per ModelPart: the cached local mesh and this frame's instances. */
    public interface Part {
        PartData luka$partData();
    }

    public static final class PartData {
        final ByteBuffer mesh;
        public final int meshVertices;
        ByteBuffer inst = ByteBuffer.allocateDirect(INSTANCE_STRIDE * 16);
        long instAddr = MemoryUtil.memAddress(inst);
        public int count;
        Target owner;
        int ownerEpoch;

        PartData(List<ModelPart.Cube> cubes) {
            int quads = 0;
            for (ModelPart.Cube cube : cubes) quads += ((ModelPartCubeMixed) cube).getCubeModel().getPolygons().length;
            this.meshVertices = quads * 4;
            this.mesh = ByteBuffer.allocateDirect(Math.max(1, meshVertices) * VERTEX_SIZE);
            long p = MemoryUtil.memAddress(mesh);
            for (ModelPart.Cube cube : cubes) {
                for (CubeModel.Polygon polygon : ((ModelPartCubeMixed) cube).getCubeModel().getPolygons()) {
                    Vector3fc n = polygon.normal();
                    int packedNormal = I32_SNorm.packNormal(n.x(), n.y(), n.z());
                    for (CubeModel.Vertex v : polygon.vertices()) {
                        Vector3f pos = v.localPos();
                        MemoryUtil.memPutFloat(p, pos.x());
                        MemoryUtil.memPutFloat(p + 4, pos.y());
                        MemoryUtil.memPutFloat(p + 8, pos.z());
                        MemoryUtil.memPutInt(p + 12, -1);
                        MemoryUtil.memPutFloat(p + 16, v.u());
                        MemoryUtil.memPutFloat(p + 20, v.v());
                        MemoryUtil.memPutInt(p + 24, 0);
                        MemoryUtil.memPutInt(p + 28, 0);
                        MemoryUtil.memPutInt(p + 32, packedNormal);
                        p += VERTEX_SIZE;
                    }
                }
            }
        }

        /** An item's quads as a mesh (untinted, no light emission: vertex colour white, light from the instance). */
        PartData(BakedQuad[] quads) {
            this.meshVertices = quads.length * 4;
            this.mesh = ByteBuffer.allocateDirect(Math.max(1, meshVertices) * VERTEX_SIZE);
            long p = MemoryUtil.memAddress(mesh);
            for (BakedQuad q : quads) {
                Vector3fc n = q.direction().getUnitVec3f();
                int packedNormal = I32_SNorm.packNormal(n.x(), n.y(), n.z());
                for (int l = 0; l < 4; l++) {
                    Vector3fc pos = q.position(l);
                    long uv = q.packedUV(l);
                    MemoryUtil.memPutFloat(p, pos.x());
                    MemoryUtil.memPutFloat(p + 4, pos.y());
                    MemoryUtil.memPutFloat(p + 8, pos.z());
                    MemoryUtil.memPutInt(p + 12, -1);
                    MemoryUtil.memPutFloat(p + 16, UVPair.unpackU(uv));
                    MemoryUtil.memPutFloat(p + 20, UVPair.unpackV(uv));
                    MemoryUtil.memPutInt(p + 24, 0);
                    MemoryUtil.memPutInt(p + 28, 0);
                    MemoryUtil.memPutInt(p + 32, packedNormal);
                    p += VERTEX_SIZE;
                }
            }
        }

        public static PartData create(List<ModelPart.Cube> cubes) { return new PartData(cubes); }

        public ByteBuffer mesh() { return mesh; }
        public ByteBuffer instances() { return inst; }

        void add(PoseStack.Pose pose, int light, int overlay, int color) {
            if ((count + 1) * INSTANCE_STRIDE > inst.capacity()) {
                ByteBuffer bigger = ByteBuffer.allocateDirect(inst.capacity() * 2);
                MemoryUtil.memCopy(instAddr, MemoryUtil.memAddress(bigger), (long) count * INSTANCE_STRIDE);
                inst = bigger;
                instAddr = MemoryUtil.memAddress(bigger);
            }
            long p = instAddr + (long) count * INSTANCE_STRIDE;
            pose.pose().getToAddress(p);
            MemoryUtil.memPutInt(p + 64, ColorUtil.RGBA.fromArgb32(color));
            MemoryUtil.memPutInt(p + 68, overlay);
            MemoryUtil.memPutInt(p + 72, light);
            count++;
        }
    }

    /** Drawer.resetBuffers: a new frame (parts left in a builder that was never drawn are free again). */
    public static void newFrame() { epoch++; }

    /**
     * ModelPart.compile: records the part as an instance when the consumer is a builder of an instanceable render type.
     * False: draw it as before.
     */
    public static boolean record(VertexConsumer consumer, Part part, PoseStack.Pose pose, int light, int overlay, int color) {
        if (!(consumer instanceof Target t)) return false;
        RenderType type = t.luka$type();
        if (type == null || !((ExtendedRenderType) type).luka$instanceable()) return false;
        PartData d = part.luka$partData();
        if (d.meshVertices == 0) return true;
        return add(t, d, pose, light, overlay, color);
    }

    /**
     * One item's quad list, built once as a mesh; null data = not drawable instanced (glowing quads). Generated item
     * models give every quad a tint index (its layer), but with no tint colour for it (most items) the colour is white;
     * the tint indices used are kept so each draw can check its tint colours are all white.
     */
    static final class ItemMesh {
        final BakedQuad[] quads;
        final PartData data;
        final int[] tintIndices;

        ItemMesh(List<BakedQuad> list) {
            this.quads = list.toArray(new BakedQuad[0]);
            boolean plain = true;
            java.util.BitSet tints = new java.util.BitSet();
            for (BakedQuad q : quads) {
                if (q.lightEmission() != 0) { plain = false; break; }
                if (q.isTinted()) tints.set(Math.max(0, q.tintIndex()));
            }
            this.tintIndices = tints.stream().toArray();
            this.data = plain ? new PartData(quads) : null;
        }

        boolean matches(List<BakedQuad> list) {
            int n = quads.length;
            if (list.size() != n) return false;
            for (int i = 0; i < n; i++) if (list.get(i) != quads[i]) return false;
            return true;
        }

        /** True when every tinted quad gets white (no colour for its index, or -1), as ItemRenderer.getLayerColorSafe does. */
        boolean white(int[] tints) {
            if (tints == null) return true;
            for (int i : tintIndices) if (i < tints.length && tints[i] != -1) return false;
            return true;
        }
    }

    /**
     * ItemRenderer.renderQuadList: records the item's quads as one instance when the consumer is a builder of an
     * instanceable render type (no glint: a glint consumer is not a plain builder) and every quad is white. False: draw it
     * as before.
     */
    public static boolean recordItem(VertexConsumer consumer, List<BakedQuad> quads, int[] tints, PoseStack.Pose pose, int light, int overlay) {
        if (!itemsOn) { itemsOther++; itemsWhy = "switched off"; return false; }
        if (!(consumer instanceof Target t) || quads.isEmpty()) { itemsOther++; itemsWhy = "not a plain batch (glint, outline) or no quads"; return false; }
        RenderType type = t.luka$type();
        if (type == null || !((ExtendedRenderType) type).luka$instanceable()) { itemsOther++; itemsWhy = unsortedItems ? "render type not instanceable" : "items sorted (luka Fast held items off)"; return false; }
        BakedQuad first = quads.get(0);
        ItemMesh m = ITEM_MESHES.get(first);
        if (m == null || !m.matches(quads)) {
            if (ITEM_MESHES.size() >= 2048) ITEM_MESHES.clear(); // after resource reloads: old models' quads let go
            m = new ItemMesh(quads);
            ITEM_MESHES.put(first, m);
        }
        if (m.data == null || !m.white(tints)) { itemsOther++; itemsWhy = m.data == null ? "glowing" : "tinted"; return false; }
        boolean ok = add(t, m.data, pose, light, overlay, -1);
        if (ok) itemsInstanced++; else { itemsOther++; itemsWhy = "held by another batch"; }
        return ok;
    }

    private static boolean add(Target t, PartData d, PoseStack.Pose pose, int light, int overlay, int color) {
        if (d.owner != t) {
            if (d.owner != null && d.count > 0 && d.ownerEpoch == epoch) return false; // another open batch holds it
            d.owner = t;
            d.ownerEpoch = epoch;
            d.count = 0;
            t.luka$parts().add(d);
        }
        d.add(pose, light, overlay, color);
        return true;
    }

    /** BufferSource.endBatch(type, builder), before the builder's own vertices are drawn. */
    public static void flush(RenderType type, Object builder) {
        if (!(builder instanceof Target t)) return;
        List<PartData> parts = t.luka$parts();
        if (parts.isEmpty()) return;
        try {
            ((ExtendedRenderType) type).luka$drawInstanced(parts);
        } finally {
            for (PartData d : parts) { d.owner = null; d.count = 0; }
            parts.clear();
        }
    }

    /**
     * Pipelines that get an instanced variant: vanilla's entity vertex shader, NEW_ENTITY quads, no blending; and the
     * see-through item pipeline (used instanced only while it is not sorted, see {@link #unsortedItems}).
     */
    public static boolean wantsVariant(RenderPipeline p) {
        if (!ENABLED || p.getVertexFormat() != DefaultVertexFormat.NEW_ENTITY || p.getVertexFormatMode() != VertexFormat.Mode.QUADS) return false;
        if (isItemPipeline(p)) return true;
        return p.getVertexShader().getPath().equals("core/entity") && p.getBlendFunction().isEmpty();
    }

    /** The held/dropped item pipeline (sorted by vanilla; instanced only while luka switched that sort off). */
    public static boolean isItemPipeline(RenderPipeline p) {
        return p.getLocation().getPath().equals(ITEM_PIPELINE) && p.getVertexShader().getPath().equals(ITEM_SHADER);
    }

    /** The pipeline to bind: the instanced variant while drawing instances. */
    public static GraphicsPipeline pipelineFor(RenderPipeline p) {
        ExtendedRenderPipeline e = ExtendedRenderPipeline.of(p);
        if (drawing) {
            GraphicsPipeline g = e.luka$getInstancedPipeline();
            if (g != null) return g;
        }
        return e.getPipeline();
    }

    private static final String[] RENAMED = {"Position", "Color", "UV1", "UV2", "Normal"};
    private static final Pattern MAIN = Pattern.compile("void\\s+main\\s*\\(\\s*(void)?\\s*\\)\\s*\\{");

    /** The converted entity vertex shader with the per-instance inputs; null when it does not look as expected. */
    public static String transformVertexShader(String src) {
        for (String name : RENAMED) {
            Pattern p = Pattern.compile("(layout\\s*\\(\\s*location\\s*=\\s*\\d+\\s*\\)\\s*in\\s+\\w+\\s+)" + name + "(\\s*;)");
            Matcher m = p.matcher(src);
            if (!m.find()) return null;
            src = m.replaceFirst("$1" + name + "_l$2");
        }
        Matcher m = MAIN.matcher(src);
        if (!m.find()) return null;
        String decl = """
                layout(location = 8) in vec4 InstM0;
                layout(location = 9) in vec4 InstM1;
                layout(location = 10) in vec4 InstM2;
                layout(location = 11) in vec4 InstM3;
                layout(location = 12) in vec4 InstColor;
                layout(location = 13) in ivec2 InstUV1;
                layout(location = 14) in ivec2 InstUV2;

                """;
        String prologue = """

                    mat4 InstModel = mat4(InstM0, InstM1, InstM2, InstM3);
                    vec3 Position = (InstModel * vec4(Position_l, 1.0)).xyz;
                    vec3 Normal = normalize(transpose(inverse(mat3(InstModel))) * Normal_l);
                    vec4 Color = InstColor;
                    ivec2 UV1 = InstUV1;
                    ivec2 UV2 = InstUV2;
                """;
        return src.substring(0, m.start()) + decl + src.substring(m.start(), m.end()) + prologue + src.substring(m.end());
    }

    public static List<PartData> newPartList() { return new ArrayList<>(); }
}

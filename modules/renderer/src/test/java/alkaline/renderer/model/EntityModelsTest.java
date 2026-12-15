package alkaline.renderer.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class EntityModelsTest {
    @Test
    void everyModelBakesAndPosesWithFiniteMatrices() {
        EntityModels.Motion motion = new EntityModels.Motion();
        motion.limbSwing = 3.7f;
        motion.limbSwingAmount = 0.8f;
        motion.ageInTicks = 41.5f;
        motion.headYaw = 25f;
        motion.headPitch = -10f;
        motion.swingProgress = 0.4f;
        motion.onGround = false;
        float[] root = LivingTransforms.root(0f, 64f, 0f, 30f, 1f, new float[16]);
        for (EntityModels.Kind kind : EntityModels.Kind.values()) {
            CuboidModel model = EntityModels.model(kind);
            BakedModel baked = ModelMesher.bake(model);
            assertTrue(baked.indexCount() > 0, kind.name());
            ModelPose pose = new ModelPose(model);
            EntityModels.animate(kind, motion, pose);
            float[] matrices = new float[model.partCount() * PoseMath.FLOATS_PER_PART];
            PoseMath.resolve(pose, root, matrices);
            for (float value : matrices) {
                assertTrue(Float.isFinite(value), kind.name());
            }
        }
    }

    @Test
    void bipedModelsShareThePartOrderArmorCopies() {
        for (EntityModels.Kind kind : new EntityModels.Kind[]{EntityModels.Kind.PLAYER, EntityModels.Kind.PLAYER_SLIM,
                EntityModels.Kind.BIPED, EntityModels.Kind.ARMOR_OUTER, EntityModels.Kind.ARMOR_INNER,
                EntityModels.Kind.SKELETON, EntityModels.Kind.ENDERMAN}) {
            CuboidModel model = EntityModels.model(kind);
            assertEquals(EntityModels.HEAD, model.partIndex("head"), kind.name());
            assertEquals(EntityModels.BODY, model.partIndex("body"), kind.name());
            assertEquals(EntityModels.RIGHT_ARM, model.partIndex("right_arm"), kind.name());
            assertEquals(EntityModels.LEFT_ARM, model.partIndex("left_arm"), kind.name());
            assertEquals(EntityModels.RIGHT_LEG, model.partIndex("right_leg"), kind.name());
            assertEquals(EntityModels.LEFT_LEG, model.partIndex("left_leg"), kind.name());
            assertEquals(EntityModels.HAT, model.partIndex("hat"), kind.name());
        }
    }

    @Test
    void armorIndexVariantsExcludeHiddenPartsAndCutTrianglesBy64Percent() {
        long helmet = (1L << EntityModels.HEAD) | (1L << EntityModels.HAT);
        long chest = (1L << EntityModels.BODY) | (1L << EntityModels.RIGHT_ARM) | (1L << EntityModels.LEFT_ARM);
        long leggings = (1L << EntityModels.BODY) | (1L << EntityModels.RIGHT_LEG) | (1L << EntityModels.LEFT_LEG);
        long boots = (1L << EntityModels.RIGHT_LEG) | (1L << EntityModels.LEFT_LEG);

        BakedModel outer = ModelMesher.bake(EntityModels.model(EntityModels.Kind.ARMOR_OUTER), helmet, chest, boots);
        BakedModel inner = ModelMesher.bake(EntityModels.model(EntityModels.Kind.ARMOR_INNER), leggings);
        assertEquals(3, outer.variants().size());
        assertEquals(1, inner.variants().size());

        // Full biped has 7 boxes * 12 triangles = 84 triangles (252 indices) per armor piece = 336 tris across 4 pieces.
        assertEquals(84 * 3, outer.indexCount());
        int helmetTris = outer.variants().get(0).indexCount() / 3;
        int chestTris = outer.variants().get(1).indexCount() / 3;
        int bootsTris = outer.variants().get(2).indexCount() / 3;
        int leggingsTris = inner.variants().get(0).indexCount() / 3;
        assertEquals(24, helmetTris);
        assertEquals(36, chestTris);
        assertEquals(24, bootsTris);
        assertEquals(36, leggingsTris);
        assertEquals(120, helmetTris + chestTris + leggingsTris + bootsTris);

        // Verify every vertex referenced by every variant belongs strictly to a visible part in its mask.
        for (BakedModel baked : new BakedModel[]{outer, inner}) {
            java.nio.ByteBuffer data = baked.data();
            for (BakedModel.IndexVariant variant : baked.variants()) {
                for (int i = 0; i < variant.indexCount(); i++) {
                    int vertexIdx = data.getInt(variant.indexByteOffset() + i * Integer.BYTES);
                    int part = data.getInt(vertexIdx * BakedModel.VERTEX_BYTES + 24);
                    assertTrue((variant.visibleMask() & (1L << part)) != 0L,
                            "Variant emitted vertex for hidden part " + part);
                }
            }
        }
    }
}

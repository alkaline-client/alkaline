package alkaline.renderer.model;

import static org.junit.jupiter.api.Assertions.assertEquals;

import alkaline.renderer.math.Mat4;
import org.junit.jupiter.api.Test;

final class ModelOptimizationTest {
    @Test
    void resolvePartMatchesFullResolveForRootChildAndZeroAngles() {
        CuboidModel player = EntityModels.model(EntityModels.Kind.PLAYER);
        ModelPose pose = new ModelPose(player);
        pose.rotation(EntityModels.HEAD, 0.35f, -0.7f, 0.12f);
        pose.rotation(EntityModels.HAT, -0.15f, 0.2f, 0.05f);
        pose.rotation(EntityModels.RIGHT_ARM, -1.1f, 0.25f, 0.4f);
        pose.rotation(EntityModels.LEFT_LEG, 0f, 0f, 0f);

        float[] root = new float[16];
        Mat4.identity(root);
        Mat4.translate(root, 3.25f, -1.5f, 7.75f, root);
        Mat4.rotate(root, 0.65f, 0f, 1f, 0f, root);
        Mat4.scale(root, -0.9375f, -0.9375f, 0.9375f, root);

        float[] full = new float[player.partCount() * PoseMath.FLOATS_PER_PART];
        PoseMath.resolve(pose, root, full);

        float[] single = new float[16];
        for (int part : new int[]{EntityModels.HEAD, EntityModels.HAT, EntityModels.RIGHT_ARM, EntityModels.LEFT_LEG}) {
            PoseMath.resolvePart(pose, root, part, single);
            int base = part * PoseMath.FLOATS_PER_PART;
            for (int row = 0; row < 3; row++) {
                for (int col = 0; col < 4; col++) {
                    assertEquals(full[base + row * 4 + col], single[col * 4 + row], 1e-6f,
                            "mismatch at part " + part + " row " + row + " col " + col);
                }
            }
            assertEquals(0f, single[3], 1e-6f);
            assertEquals(0f, single[7], 1e-6f);
            assertEquals(0f, single[11], 1e-6f);
            assertEquals(1f, single[15], 1e-6f);
        }

        // Witch nose (part 1) parents to head (part 0) so chain multiplication is also covered.
        CuboidModel witch = EntityModels.model(EntityModels.Kind.WITCH);
        ModelPose witchPose = new ModelPose(witch);
        witchPose.rotation(0, -0.4f, 0.8f, 0.1f);
        witchPose.rotation(1, 0.25f, -0.1f, 0.05f);
        float[] witchFull = new float[witch.partCount() * PoseMath.FLOATS_PER_PART];
        PoseMath.resolve(witchPose, root, witchFull);
        PoseMath.resolvePart(witchPose, root, 1, single);
        int base = 1 * PoseMath.FLOATS_PER_PART;
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 4; col++) {
                assertEquals(witchFull[base + row * 4 + col], single[col * 4 + row], 1e-6f);
            }
        }
    }

    @Test
    void armorOuterSevenMaskCombinationsPreserveExactTriangleCounts() {
        CuboidModel outer = EntityModels.model(EntityModels.Kind.ARMOR_OUTER);
        long helmet = (1L << EntityModels.HEAD) | (1L << EntityModels.HAT);
        long chest = (1L << EntityModels.BODY) | (1L << EntityModels.RIGHT_ARM) | (1L << EntityModels.LEFT_ARM);
        long boots = (1L << EntityModels.RIGHT_LEG) | (1L << EntityModels.LEFT_LEG);

        BakedModel baked = ModelMesher.bake(outer,
                helmet, chest, boots,
                helmet | chest, helmet | boots, chest | boots,
                helmet | chest | boots);

        assertEquals(6, baked.variants().size());
        int helmetIndices = baked.variants().get(0).indexCount();
        int chestIndices = baked.variants().get(1).indexCount();
        int bootsIndices = baked.variants().get(2).indexCount();

        assertEquals(helmetIndices + chestIndices, baked.variants().get(3).indexCount());
        assertEquals(helmetIndices + bootsIndices, baked.variants().get(4).indexCount());
        assertEquals(chestIndices + bootsIndices, baked.variants().get(5).indexCount());
        assertEquals(helmetIndices + chestIndices + bootsIndices, baked.indexCount());
    }
}

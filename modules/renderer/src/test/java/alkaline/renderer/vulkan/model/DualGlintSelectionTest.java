package alkaline.renderer.vulkan.model;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import alkaline.renderer.vulkan.resource.PipelineSpec;
import java.util.List;
import org.junit.jupiter.api.Test;

final class DualGlintSelectionTest {
    @Test
    void detectsVanillaTwoLayerSourceSquaredGlints() {
        assertTrue(ModelRenderer.isDualSquared(GlintEffect.ITEM));
        assertTrue(ModelRenderer.isDualSquared(GlintEffect.ARMOR));
        assertFalse(ModelRenderer.isDualSquared(null));

        float[] white = {1f, 1f, 1f};
        GlintEffect singleLayer = GlintEffect.items(List.of(
                GlintEffect.Layer.item(null, PipelineSpec.Blend.SOURCE_SQUARED, 8f, -50f, 3000, 1f, white)));
        assertFalse(ModelRenderer.isDualSquared(singleLayer));

        GlintEffect additiveDual = GlintEffect.items(List.of(
                GlintEffect.Layer.item(null, PipelineSpec.Blend.ADDITIVE, 8f, -50f, 3000, 1f, white),
                GlintEffect.Layer.item(null, PipelineSpec.Blend.ADDITIVE, 8f, 10f, 4873, -1f, white)));
        assertFalse(ModelRenderer.isDualSquared(additiveDual));
    }
}

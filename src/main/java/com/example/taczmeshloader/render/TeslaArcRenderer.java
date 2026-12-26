package com.example.taczmeshloader.render;

import com.example.taczmeshloader.api.ITmlFxAnchorListener;
import com.example.taczmeshloader.api.TmlDynamicState;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * Native TML procedural GLSL distance-field Tesla arc renderer.
 * Renders 3 crossed soft-additive ribbons strictly inside the glass chamber
 * anchored at {@code tag_teslabulb_fx}.
 */
@OnlyIn(Dist.CLIENT)
public final class TeslaArcRenderer implements ITmlFxAnchorListener {

    private static final int FULL_LIGHT = 15728880;
    private static final float[] SEEDS = {0.15f, 0.52f, 0.87f};
    private static final float[] ANGLES_RAD = {0.0f, (float) (Math.PI / 3.0), (float) (2.0 * Math.PI / 3.0)};
    private static final float CHAMBER_LEN = 0.22f;
    private static final float HALF_WIDTH = 0.036f;

    @Override
    public void onFxAnchor(String boneName, PoseStack.Pose pose, MultiBufferSource bufferSource, int light, int overlay) {
        if (!"tag_teslabulb_fx".equals(boneName) || bufferSource == null) return;
        if (TmlShaders.getTeslaArcShader() == null) return;

        float boost = TmlDynamicState.getGlowBoost();
        float alpha = Math.min(1.0f, 0.55f * boost);
        int a = (int) (alpha * 255.0f);
        if (a <= 2) return;

        Matrix4f mat = pose.pose();
        Matrix3f nMat = pose.normal();
        VertexConsumer vc = bufferSource.getBuffer(MeshyRenderTypes.teslaArc());
        Vector3f nTmp = new Vector3f();

        for (int i = 0; i < ANGLES_RAD.length; i++) {
            float ang = ANGLES_RAD[i];
            float cos = (float) Math.cos(ang);
            float sin = (float) Math.sin(ang);
            float wx = cos * HALF_WIDTH;
            float wy = sin * HALF_WIDTH;
            // Ribbon normal perpendicular to width vector and Z chamber axis
            nTmp.set(-sin, cos, 0.0f);
            nMat.transform(nTmp).normalize();
            int r = (int) (SEEDS[i] * 255.0f);
            int color = (a << 24) | (r << 16) | (200 << 8) | 255;

            vc.addVertex(mat, -wx, -wy, 0.0f)
                    .setColor(color).setUv(0.0f, 0.0f)
                    .setOverlay(OverlayTexture.NO_OVERLAY).setLight(FULL_LIGHT)
                    .setNormal(nTmp.x, nTmp.y, nTmp.z);
            vc.addVertex(mat, wx, wy, 0.0f)
                    .setColor(color).setUv(0.0f, 1.0f)
                    .setOverlay(OverlayTexture.NO_OVERLAY).setLight(FULL_LIGHT)
                    .setNormal(nTmp.x, nTmp.y, nTmp.z);
            vc.addVertex(mat, wx, wy, CHAMBER_LEN)
                    .setColor(color).setUv(1.0f, 1.0f)
                    .setOverlay(OverlayTexture.NO_OVERLAY).setLight(FULL_LIGHT)
                    .setNormal(nTmp.x, nTmp.y, nTmp.z);
            vc.addVertex(mat, -wx, -wy, CHAMBER_LEN)
                    .setColor(color).setUv(1.0f, 0.0f)
                    .setOverlay(OverlayTexture.NO_OVERLAY).setLight(FULL_LIGHT)
                    .setNormal(nTmp.x, nTmp.y, nTmp.z);
        }
    }
}

package com.example.taczmeshloader.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.tacz.guns.client.model.BedrockAnimatedModel;
import com.tacz.guns.client.model.IFunctionalRenderer;
import com.tacz.guns.client.model.bedrock.BedrockPart;
import com.tacz.guns.compat.iris.IrisCompat;
import com.tacz.guns.util.RenderHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.player.PlayerRenderer;
import net.minecraft.client.resources.PlayerSkin;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.player.PlayerModelPart;
import net.minecraft.world.item.ItemDisplayContext;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * Per-gun opt-in 2-segment elbow-jointed first-person arm renderer.
 * Supports native 64x64 Steve (4px) and Alex (3px) skins plus outer sleeve layer
 * with exact per-face UV mapping (hand/fist bottom cap never samples shirt sleeve).
 * Falls back cleanly to TACZ's vanilla single-piece arm renderer when a gun lacks
 * jointed arm bones or when YSM / a custom renderer replaces PlayerRenderer.
 */
@OnlyIn(Dist.CLIENT)
public class JointedArmRenderer implements IFunctionalRenderer {

    private static final float INV_TEX = 1.0f / 64.0f;
    private static final float INV_PX = 1.0f / 16.0f;

    public enum Segment {
        UPPER,
        FOREARM
    }

    private final BedrockAnimatedModel bedrockGunModel;
    private final BedrockPart part;
    private final HumanoidArm arm;
    private final Segment segment;

    public JointedArmRenderer(BedrockAnimatedModel model, HumanoidArm arm, Segment segment) {
        this(model, null, arm, segment);
    }

    public JointedArmRenderer(BedrockAnimatedModel model, BedrockPart part, HumanoidArm arm, Segment segment) {
        this.bedrockGunModel = model;
        this.part = part;
        this.arm = arm;
        this.segment = segment;
    }

    public static boolean shouldUseJointedArms(LocalPlayer player) {
        if (player == null || player.isSpectator()) {
            return false;
        }
        try {
            EntityRenderer<?> renderer = Minecraft.getInstance().getEntityRenderDispatcher().getRenderer(player);
            return renderer != null && renderer.getClass() == PlayerRenderer.class;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void renderSegmentBox(PoseStack poseStack, VertexConsumer vc,
                                         float x0, float y0, float z0,
                                         float x1, float y1, float z1,
                                         int u, int v, int w, boolean isUpper,
                                         int light, int overlay) {
        PoseStack.Pose pose = poseStack.last();
        Matrix4f mat = pose.pose();
        Matrix3f nrm = pose.normal();

        float bx0 = x0 * INV_PX, by0 = y0 * INV_PX, bz0 = z0 * INV_PX;
        float bx1 = x1 * INV_PX, by1 = y1 * INV_PX, bz1 = z1 * INV_PX;

        int vSideTop = isUpper ? v + 4 : v + 10;
        int vSideBot = isUpper ? v + 10 : v + 16;

        // -Z (North / Front)
        emitQuad(vc, mat, nrm,
                bx1, by0, bz0, bx0, by0, bz0, bx0, by1, bz0, bx1, by1, bz0,
                u + 4, vSideTop, u + 4 + w, vSideBot,
                0.0f, 0.0f, -1.0f, light, overlay);
        // +Z (South / Back)
        emitQuad(vc, mat, nrm,
                bx0, by0, bz1, bx1, by0, bz1, bx1, by1, bz1, bx0, by1, bz1,
                u + 8 + w, vSideTop, u + 8 + 2 * w, vSideBot,
                0.0f, 0.0f, 1.0f, light, overlay);
        // +X (East / Inner)
        emitQuad(vc, mat, nrm,
                bx1, by0, bz1, bx1, by0, bz0, bx1, by1, bz0, bx1, by1, bz1,
                u, vSideTop, u + 4, vSideBot,
                1.0f, 0.0f, 0.0f, light, overlay);
        // -X (West / Outer)
        emitQuad(vc, mat, nrm,
                bx0, by0, bz0, bx0, by0, bz1, bx0, by1, bz1, bx0, by1, bz0,
                u + 4 + w, vSideTop, u + 8 + w, vSideBot,
                -1.0f, 0.0f, 0.0f, light, overlay);

        // Top cap (y = y0): shoulder top for UPPER, seamless elbow skin for FOREARM
        int topV0 = isUpper ? v : v + 10;
        int topV1 = isUpper ? v + 4 : v + 11;
        emitQuad(vc, mat, nrm,
                bx0, by0, bz0, bx1, by0, bz0, bx1, by0, bz1, bx0, by0, bz1,
                u + 4, topV0, u + 4 + w, topV1,
                0.0f, -1.0f, 0.0f, light, overlay);

        // Bottom cap (y = y1): seamless elbow skin for UPPER, exact hand/fist bottom for FOREARM
        int botU0 = isUpper ? u + 4 : u + 4 + w;
        int botU1 = isUpper ? u + 4 + w : u + 4 + 2 * w;
        int botV0 = isUpper ? v + 9 : v;
        int botV1 = isUpper ? v + 10 : v + 4;
        emitQuad(vc, mat, nrm,
                bx0, by1, bz1, bx1, by1, bz1, bx1, by1, bz0, bx0, by1, bz0,
                botU0, botV0, botU1, botV1,
                0.0f, 1.0f, 0.0f, light, overlay);
    }

    private static void emitQuad(VertexConsumer vc, Matrix4f mat, Matrix3f nrm,
                                 float ax, float ay, float az,
                                 float bx, float by, float bz,
                                 float cx, float cy, float cz,
                                 float dx, float dy, float dz,
                                 int u0Px, int v0Px, int u1Px, int v1Px,
                                 float nx, float ny, float nz,
                                 int light, int overlay) {
        Vector3f normal = nrm.transform(new Vector3f(nx, ny, nz));
        float u0 = u0Px * INV_TEX;
        float v0 = v0Px * INV_TEX;
        float u1 = u1Px * INV_TEX;
        float v1 = v1Px * INV_TEX;

        vc.addVertex(mat, ax, ay, az).setColor(255, 255, 255, 255).setUv(u0, v0).setOverlay(overlay).setLight(light).setNormal(normal.x, normal.y, normal.z);
        vc.addVertex(mat, bx, by, bz).setColor(255, 255, 255, 255).setUv(u1, v0).setOverlay(overlay).setLight(light).setNormal(normal.x, normal.y, normal.z);
        vc.addVertex(mat, cx, cy, cz).setColor(255, 255, 255, 255).setUv(u1, v1).setOverlay(overlay).setLight(light).setNormal(normal.x, normal.y, normal.z);
        vc.addVertex(mat, dx, dy, dz).setColor(255, 255, 255, 255).setUv(u0, v1).setOverlay(overlay).setLight(light).setNormal(normal.x, normal.y, normal.z);
    }

    @Override
    public void render(PoseStack poseStack, VertexConsumer vertexBuffer, ItemDisplayContext transformType,
                       int light, int overlay) {
        render(poseStack, vertexBuffer, transformType, light, overlay, RenderHelper.getBufferSource(transformType));
    }

    @Override
    public void render(PoseStack poseStack, VertexConsumer vertexBuffer, ItemDisplayContext transformType,
                       int light, int overlay, MultiBufferSource bufferSource) {
        if (!transformType.firstPerson() || !bedrockGunModel.getRenderHand()) {
            return;
        }
        LocalPlayer player = Minecraft.getInstance().player;
        if (!shouldUseJointedArms(player)) {
            return;
        }
        final Matrix3f normalMat = new Matrix3f(poseStack.last().normal());
        final Matrix4f poseMat = new Matrix4f(poseStack.last().pose());
        final HumanoidArm targetArm = this.arm;
        final Segment targetSeg = this.segment;

        bedrockGunModel.delegateRender((ps, vcIgnored, ctx, l, o) -> {
            LocalPlayer lp = Minecraft.getInstance().player;
            if (!shouldUseJointedArms(lp)) {
                return;
            }
            boolean isLeft = (targetArm == HumanoidArm.LEFT);
            boolean isUpper = (targetSeg == Segment.UPPER);
            boolean isSlim = lp.getSkin().model() == PlayerSkin.Model.SLIM;
            int widthPx = isSlim ? 3 : 4;
            float halfW = widthPx * 0.5f;
            float y0 = isUpper ? 0.0f : -0.2f;
            float y1 = isUpper ? 6.2f : 6.0f;

            int baseU = isLeft ? 32 : 40;
            int baseV = isLeft ? 48 : 16;
            int slvU = isLeft ? 48 : 40;
            int slvV = isLeft ? 48 : 32;

            ResourceLocation skinTex = lp.getSkin().texture();
            boolean showSleeve = lp.isModelPartShown(
                    isLeft ? PlayerModelPart.LEFT_SLEEVE : PlayerModelPart.RIGHT_SLEEVE
            );

            PoseStack armStack = new PoseStack();
            armStack.last().pose().set(poseMat);
            armStack.last().normal().set(normalMat);
            if (bedrockGunModel instanceof com.example.taczmeshloader.tacz.TaczPolyMeshGunModel polyGun && part != null && part.name != null) {
                float[] out6 = new float[6];
                if (polyGun.sampleAkimboArmOverlay(part.name, out6)) {
                    float sx = Math.abs(part.xScale) > 1.0e-5f ? part.xScale : 1.0f;
                    float sy = Math.abs(part.yScale) > 1.0e-5f ? part.yScale : 1.0f;
                    float sz = Math.abs(part.zScale) > 1.0e-5f ? part.zScale : 1.0f;
                    armStack.scale(1.0f / sx, 1.0f / sy, 1.0f / sz);
                    if (out6[0] != 0.0f || out6[1] != 0.0f || out6[2] != 0.0f) {
                        armStack.translate(out6[0], out6[1], out6[2]);
                    }
                    if (out6[5] != 0.0f) armStack.mulPose(com.mojang.math.Axis.ZP.rotationDegrees(out6[5]));
                    if (out6[4] != 0.0f) armStack.mulPose(com.mojang.math.Axis.YP.rotationDegrees(out6[4]));
                    if (out6[3] != 0.0f) armStack.mulPose(com.mojang.math.Axis.XP.rotationDegrees(out6[3]));
                    armStack.scale(sx, sy, sz);
                }
            }

            VertexConsumer vc = bufferSource.getBuffer(RenderType.entityTranslucent(skinTex));
            renderSegmentBox(armStack, vc, -halfW, y0, -2.0f, halfW, y1, 2.0f,
                    baseU, baseV, widthPx, isUpper, l, o);
            if (showSleeve) {
                float d = 0.25f;
                renderSegmentBox(armStack, vc, -halfW - d, y0 - d, -2.0f - d, halfW + d, y1 + d, 2.0f + d,
                        slvU, slvV, widthPx, isUpper, l, o);
            }
            if (!IrisCompat.endBatch(bufferSource)) {
                RenderHelper.endBatch(bufferSource);
            }
        });
    }
}

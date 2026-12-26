package com.example.taczmeshloader.api;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.MultiBufferSource;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;

/**
 * Callback interface for CODOL-style {@code tag_*_fx} anchor bones on {@code PolyMeshModel}.
 */
@OnlyIn(Dist.CLIENT)
@FunctionalInterface
public interface ITmlFxAnchorListener {
    void onFxAnchor(String boneName, PoseStack.Pose pose, MultiBufferSource bufferSource, int light, int overlay);
}

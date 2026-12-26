package com.example.taczmeshloader.api;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.MultiBufferSource;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Global registry for listeners that render custom 3D VFX at {@code tag_*_fx} bones.
 */
@OnlyIn(Dist.CLIENT)
public final class TmlFxAnchorRegistry {

    private static final List<ITmlFxAnchorListener> LISTENERS = new CopyOnWriteArrayList<>();

    private TmlFxAnchorRegistry() {}

    public static void register(ITmlFxAnchorListener listener) {
        if (listener != null && !LISTENERS.contains(listener)) {
            LISTENERS.add(listener);
        }
    }

    public static void unregister(ITmlFxAnchorListener listener) {
        LISTENERS.remove(listener);
    }

    public static boolean hasListeners() {
        return !LISTENERS.isEmpty();
    }

    public static void dispatch(String boneName, PoseStack.Pose pose, MultiBufferSource bufferSource, int light, int overlay) {
        for (ITmlFxAnchorListener listener : LISTENERS) {
            listener.onFxAnchor(boneName, pose, bufferSource, light, overlay);
        }
    }
}

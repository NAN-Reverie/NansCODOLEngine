package com.example.taczmeshloader.render;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.logging.LogUtils;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;
import net.neoforged.neoforge.client.event.RegisterShadersEvent;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.io.IOException;

/**
 * Custom core shaders owned by TacZMeshLoader:
 * - {@code tml_soft_additive}: grazing-angle Fresnel fade + soft additive glow
 * - {@code tml_tesla_arc}: procedural distance-field high-voltage electric arcs
 */
@OnlyIn(Dist.CLIENT)
public final class TmlShaders {

    private static final Logger LOGGER = LogUtils.getLogger();

    @Nullable
    private static ShaderInstance softAdditiveShader;

    @Nullable
    private static ShaderInstance teslaArcShader;

    @Nullable
    private static ShaderInstance vfxCascadeShader;

    @Nullable
    private static ShaderInstance nanLightShader;

    private TmlShaders() {}

    public static void onRegisterShaders(RegisterShadersEvent event) {
        try {
            event.registerShader(
                    new ShaderInstance(
                            event.getResourceProvider(),
                            ResourceLocation.fromNamespaceAndPath("nan_codol_engine", "tml_soft_additive"),
                            DefaultVertexFormat.NEW_ENTITY
                    ),
                    shader -> {
                        softAdditiveShader = shader;
                        LOGGER.info("[NCE] Registered tml_soft_additive shader.");
                    }
            );
        } catch (IOException e) {
            LOGGER.error("[NCE] Failed to register tml_soft_additive shader", e);
        }

        try {
            event.registerShader(
                    new ShaderInstance(
                            event.getResourceProvider(),
                            ResourceLocation.fromNamespaceAndPath("nan_codol_engine", "tml_tesla_arc"),
                            DefaultVertexFormat.NEW_ENTITY
                    ),
                    shader -> {
                        teslaArcShader = shader;
                        LOGGER.info("[NCE] Registered tml_tesla_arc shader.");
                    }
            );
        } catch (IOException e) {
            LOGGER.error("[NCE] Failed to register tml_tesla_arc shader", e);
        }

        try {
            event.registerShader(
                    new ShaderInstance(
                            event.getResourceProvider(),
                            ResourceLocation.fromNamespaceAndPath("nan_codol_engine", "nce_vfx_cascade"),
                            DefaultVertexFormat.NEW_ENTITY
                    ),
                    shader -> {
                        vfxCascadeShader = shader;
                        LOGGER.info("[NCE] Registered nce_vfx_cascade shader.");
                    }
            );
        } catch (IOException e) {
            LOGGER.error("[NCE] Failed to register nce_vfx_cascade shader", e);
        }

        try {
            event.registerShader(
                    new ShaderInstance(
                            event.getResourceProvider(),
                            ResourceLocation.fromNamespaceAndPath("nan_codol_engine", "nce_nan_light"),
                            DefaultVertexFormat.NEW_ENTITY
                    ),
                    shader -> {
                        nanLightShader = shader;
                        LOGGER.info("[NCE] Registered nce_nan_light shader.");
                    }
            );
        } catch (IOException e) {
            LOGGER.error("[NCE] Failed to register nce_nan_light shader", e);
        }
    }

    @Nullable
    public static ShaderInstance getSoftAdditiveShader() {
        return softAdditiveShader;
    }

    @Nullable
    public static ShaderInstance getTeslaArcShader() {
        return teslaArcShader;
    }

    @Nullable
    public static ShaderInstance getVfxCascadeShader() {
        return vfxCascadeShader;
    }

    @Nullable
    public static ShaderInstance getNanLightShader() {
        return nanLightShader;
    }
}

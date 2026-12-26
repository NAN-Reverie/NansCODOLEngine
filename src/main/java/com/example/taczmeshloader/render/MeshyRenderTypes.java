package com.example.taczmeshloader.render;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;

import java.util.function.Function;

import static net.minecraft.Util.memoize;

/**
 * MeshyLoader が使用する RenderType 定義。
 *
 * translucentGlass: キャノピー・ガラス状の半透明メッシュ用。
 *   - Zテスト: LEQUAL（前後関係を尊重）
 *   - depthMask: 呼び出し元で false に設定（Z書き込みなし）
 *   - アルファブレンド: SRC_ALPHA / ONE_MINUS_SRC_ALPHA
 *   - 両面描画（カリングなし）
 */
@OnlyIn(Dist.CLIENT)
public final class MeshyRenderTypes extends RenderType {

    private MeshyRenderTypes(String name, VertexFormat format, VertexFormat.Mode mode,
                              int bufferSize, boolean affectsCrumbling, boolean sortOnUpload,
                              Runnable setup, Runnable clear) {
        super(name, format, mode, bufferSize, affectsCrumbling, sortOnUpload, setup, clear);
    }

    private static final Function<ResourceLocation, RenderType> TRANSLUCENT_GLASS =
            memoize(texture -> create(
                    "meshy_translucent_glass",
                    DefaultVertexFormat.NEW_ENTITY,
                    VertexFormat.Mode.QUADS,
                    256, false, true,
                    CompositeState.builder()
                            .setShaderState(RENDERTYPE_ENTITY_TRANSLUCENT_SHADER)
                            .setTextureState(new RenderStateShard.TextureStateShard(texture, false, false))
                            .setTransparencyState(TRANSLUCENT_TRANSPARENCY)
                            .setCullState(NO_CULL)
                            .setLightmapState(LIGHTMAP)
                            .setOverlayState(OVERLAY)
                            .setDepthTestState(LEQUAL_DEPTH_TEST)
                            .setWriteMaskState(COLOR_WRITE)
                            .createCompositeState(false)
            ));

    public static RenderType translucentGlass(ResourceLocation texture) {
        return TRANSLUCENT_GLASS.apply(texture);
    }

    private static final Function<ResourceLocation, RenderType> ADDITIVE_GLOW =
            memoize(texture -> create(
                    "meshy_additive_glow",
                    DefaultVertexFormat.NEW_ENTITY,
                    VertexFormat.Mode.QUADS,
                    // sortOnUpload=false: Accelerated Rendering draws sortOnUpload types in its separate
                    // TRANSLUCENT stage (or falls back to the vanilla pipeline, which flushes BEFORE AR's
                    // deferred opaque meshes), so coincident glow shells got covered by the opaque body in hand.
                    // As a non-sorted type it is batched in AR's OPAQUE stage right after the cutout body.
                    256, false, false,
                    CompositeState.builder()
                            .setShaderState(RENDERTYPE_ENTITY_TRANSLUCENT_EMISSIVE_SHADER)
                            .setTextureState(new RenderStateShard.TextureStateShard(texture, false, false))
                            .setLayeringState(POLYGON_OFFSET_LAYERING)
                            .setTransparencyState(ADDITIVE_TRANSPARENCY)
                            .setCullState(NO_CULL)
                            .setLightmapState(LIGHTMAP)
                            .setOverlayState(OVERLAY)
                            .setDepthTestState(LEQUAL_DEPTH_TEST)
                            .setWriteMaskState(COLOR_WRITE)
                            .createCompositeState(false)
            ));

    public static RenderType additiveGlow(ResourceLocation texture) {
        return ADDITIVE_GLOW.apply(texture);
    }

    private static final RenderStateShard.TransparencyStateShard SOFT_ADDITIVE_TRANSPARENCY =
            new RenderStateShard.TransparencyStateShard(
                    "tml_soft_additive_transparency",
                    () -> {
                        RenderSystem.enableBlend();
                        RenderSystem.blendFuncSeparate(
                                GlStateManager.SourceFactor.SRC_ALPHA,
                                GlStateManager.DestFactor.ONE,
                                GlStateManager.SourceFactor.ONE,
                                GlStateManager.DestFactor.ONE
                        );
                    },
                    () -> {
                        RenderSystem.disableBlend();
                        RenderSystem.defaultBlendFunc();
                    }
            );

    private static final RenderStateShard.ShaderStateShard SOFT_ADDITIVE_SHADER =
            new RenderStateShard.ShaderStateShard(() -> {
                var s = TmlShaders.getSoftAdditiveShader();
                return s != null ? s : net.minecraft.client.renderer.GameRenderer.getRendertypeEntityTranslucentEmissiveShader();
            });

    private static final RenderStateShard.ShaderStateShard TESLA_ARC_SHADER =
            new RenderStateShard.ShaderStateShard(() -> {
                var s = TmlShaders.getTeslaArcShader();
                return s != null ? s : net.minecraft.client.renderer.GameRenderer.getRendertypeEntityTranslucentEmissiveShader();
            });

    private static final RenderStateShard.ShaderStateShard NCE_VFX_CASCADE_SHADER =
            new RenderStateShard.ShaderStateShard(() -> {
                var s = TmlShaders.getVfxCascadeShader();
                return s != null ? s : net.minecraft.client.renderer.GameRenderer.getRendertypeEntityTranslucentEmissiveShader();
            });

    private static final Function<ResourceLocation, RenderType> SOFT_FRESNEL_ADDITIVE =
            memoize(texture -> create(
                    "meshy_soft_fresnel_additive",
                    DefaultVertexFormat.NEW_ENTITY,
                    VertexFormat.Mode.QUADS,
                    256, false, false,
                    CompositeState.builder()
                            .setShaderState(SOFT_ADDITIVE_SHADER)
                            .setTextureState(new RenderStateShard.TextureStateShard(texture, false, false))
                            .setLayeringState(POLYGON_OFFSET_LAYERING)
                            .setTransparencyState(SOFT_ADDITIVE_TRANSPARENCY)
                            .setCullState(NO_CULL)
                            .setLightmapState(LIGHTMAP)
                            .setOverlayState(OVERLAY)
                            .setDepthTestState(LEQUAL_DEPTH_TEST)
                            .setWriteMaskState(COLOR_WRITE)
                            .createCompositeState(false)
            ));

    public static RenderType softFresnelAdditive(ResourceLocation texture) {
        return SOFT_FRESNEL_ADDITIVE.apply(texture);
    }

    private static final Function<ResourceLocation, RenderType> HOLO_SIGHT =
            memoize(texture -> create(
                    "meshy_holo_sight",
                    DefaultVertexFormat.NEW_ENTITY,
                    VertexFormat.Mode.QUADS,
                    256, false, false,
                    CompositeState.builder()
                            .setShaderState(RENDERTYPE_ENTITY_TRANSLUCENT_EMISSIVE_SHADER)
                            .setTextureState(new RenderStateShard.TextureStateShard(texture, true, false))
                            .setLayeringState(POLYGON_OFFSET_LAYERING)
                            .setTransparencyState(SOFT_ADDITIVE_TRANSPARENCY)
                            .setCullState(NO_CULL)
                            .setLightmapState(LIGHTMAP)
                            .setOverlayState(OVERLAY)
                            .setDepthTestState(LEQUAL_DEPTH_TEST)
                            .setWriteMaskState(COLOR_WRITE)
                            .createCompositeState(false)
            ));

    public static RenderType holoSight(ResourceLocation texture) {
        return HOLO_SIGHT.apply(texture);
    }

    private static final RenderType TESLA_ARC = create(
            "meshy_tesla_arc",
            DefaultVertexFormat.NEW_ENTITY,
            VertexFormat.Mode.QUADS,
            256, false, false,
            CompositeState.builder()
                    .setShaderState(TESLA_ARC_SHADER)
                    .setTransparencyState(SOFT_ADDITIVE_TRANSPARENCY)
                    .setCullState(NO_CULL)
                    .setLightmapState(LIGHTMAP)
                    .setOverlayState(OVERLAY)
                    .setDepthTestState(LEQUAL_DEPTH_TEST)
                    .setWriteMaskState(COLOR_WRITE)
                    .createCompositeState(false)
    );

    public static RenderType teslaArc() {
        return TESLA_ARC;
    }

    private static final Function<ResourceLocation, RenderType> NCE_VFX_CASCADE =
            memoize(texture -> create(
                    "nce_vfx_cascade",
                    DefaultVertexFormat.NEW_ENTITY,
                    VertexFormat.Mode.QUADS,
                    1024, false, false,
                    CompositeState.builder()
                            .setShaderState(NCE_VFX_CASCADE_SHADER)
                            .setTextureState(new RenderStateShard.TextureStateShard(texture, false, false))
                            .setTransparencyState(ADDITIVE_TRANSPARENCY)
                            .setCullState(NO_CULL)
                            .setLightmapState(NO_LIGHTMAP)
                            .setOverlayState(NO_OVERLAY)
                            .setDepthTestState(LEQUAL_DEPTH_TEST)
                            .setWriteMaskState(COLOR_WRITE)
                            .createCompositeState(false)
            ));

    public static RenderType nceVfxCascade(ResourceLocation texture) {
        return NCE_VFX_CASCADE.apply(texture);
    }
}

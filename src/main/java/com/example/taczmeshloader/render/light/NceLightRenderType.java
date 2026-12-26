package com.example.taczmeshloader.render.light;

import com.example.taczmeshloader.config.TmlClientConfig;
import com.example.taczmeshloader.render.TmlShaders;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.TextureUtil;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;
import net.neoforged.fml.loading.FMLPaths;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.opengl.EXTTextureFilterAnisotropic;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL30;
import org.slf4j.Logger;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Standalone, slimmed-down NAN PBR lighting RenderType built directly into NCE.
 * Automatically discovers companion _n.png / _s.png / _flow.png maps from both
 * ResourceManager and external TACZ gunpacks, and falls back to vanilla whenever
 * disabled, an Iris/Oculus shader pack is active, or another mod already replaced
 * the cutout RenderType.
 */
@OnlyIn(Dist.CLIENT)
public final class NceLightRenderType extends RenderType {

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final Map<ResourceLocation, RenderType> CACHE = new ConcurrentHashMap<>();
    private static final Map<ResourceLocation, CompanionPair> COMPANIONS = new ConcurrentHashMap<>();
    private static final Map<ResourceLocation, ExternalSource> EXTERNAL_INDEX = new ConcurrentHashMap<>();
    private static final Map<ResourceLocation, ResourceLocation> MIPMAPPED_ALBEDO = new ConcurrentHashMap<>();
    private static final Set<Integer> AF_APPLIED_TEX_IDS = ConcurrentHashMap.newKeySet();

    private static volatile boolean externalIndexBuilt = false;
    private static float maxAnisotropy = -1.0f;
    private static ResourceManager cacheOwner;

    private record CompanionPair(@Nullable ResourceLocation normal,
                                 @Nullable ResourceLocation spec,
                                 @Nullable ResourceLocation flow) {}

    private record ExternalSource(@Nullable Path dirFile,
                                  @Nullable Path zipFile,
                                  @Nullable String zipEntry) {}

    private static final class MipmappedCompanionTexture extends AbstractTexture {
        private final NativeImage pixels;

        MipmappedCompanionTexture(NativeImage pixels) {
            this.pixels = pixels;
            upload();
        }

        private int computeMaxLevel() {
            int maxDim = Math.max(pixels.getWidth(), pixels.getHeight());
            return Math.min(10, Math.max(4, (int) (Math.log(Math.max(1, maxDim)) / Math.log(2.0)) - 2));
        }

        private void applyFiltering(int maxLevel) {
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, maxLevel);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR_MIPMAP_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            if (GL.getCapabilities().GL_EXT_texture_filter_anisotropic) {
                float maxAf = GL11.glGetFloat(EXTTextureFilterAnisotropic.GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT);
                if (maxAf > 1.0f) {
                    GL11.glTexParameterf(GL11.GL_TEXTURE_2D,
                            EXTTextureFilterAnisotropic.GL_TEXTURE_MAX_ANISOTROPY_EXT,
                            Math.min(16.0f, maxAf));
                }
            }
        }

        private void upload() {
            int texId = this.getId();
            int prevBound = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            int maxLevel = computeMaxLevel();
            try {
                TextureUtil.prepareImage(NativeImage.InternalGlFormat.RGBA, texId, maxLevel, pixels.getWidth(), pixels.getHeight());
                GlStateManager._bindTexture(texId);
                pixels.upload(0, 0, 0, 0, 0, pixels.getWidth(), pixels.getHeight(), true, false, true, false);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, maxLevel);
                GL30.glGenerateMipmap(GL11.GL_TEXTURE_2D);
                applyFiltering(maxLevel);
                AF_APPLIED_TEX_IDS.add(texId);
            } catch (Throwable t) {
                LOGGER.warn("[NCE] Failed to upload mipmapped companion texture ({}x{}): {}",
                        pixels.getWidth(), pixels.getHeight(), t.toString());
            } finally {
                GlStateManager._bindTexture(prevBound);
            }
        }

        @Override
        public void setFilter(boolean blur, boolean mipmap) {
            int texId = this.getId();
            int prevBound = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            try {
                GlStateManager._bindTexture(texId);
                applyFiltering(computeMaxLevel());
            } catch (Throwable ignored) {
            } finally {
                GlStateManager._bindTexture(prevBound);
            }
        }

        @Override
        public void load(ResourceManager resourceManager) {}

        @Override
        public void close() {
            pixels.close();
            super.close();
        }
    }

    private NceLightRenderType(String name, VertexFormat format, VertexFormat.Mode mode,
                               int bufferSize, Runnable setup, Runnable clear) {
        super(name, format, mode, bufferSize, false, false, setup, clear);
    }

    /**
     * Resolves the effective cutout RenderType for a PolyMesh gun pass.
     * Leaves {@code baseType} untouched if another mod already replaced
     * {@code RenderType.entityCutoutNoCull(tex)}, if Iris/Oculus is active,
     * if NCE lighting is disabled, or if the shader failed to compile.
     */
    public static RenderType resolveCutout(@Nullable ResourceLocation tex, RenderType baseType) {
        if (tex == null || baseType == null) {
            return baseType;
        }
        // Coexistence check: if another mod redirected entityCutoutNoCull(tex), defer to it.
        if (baseType != RenderType.entityCutoutNoCull(tex)) {
            return baseType;
        }
        if (!TmlClientConfig.isNceLightEnabled()
                || TmlShaders.getNanLightShader() == null
                || isShaderPackActive()) {
            return baseType;
        }
        checkResourceManager();
        return CACHE.computeIfAbsent(tex, NceLightRenderType::build);
    }

    public static void clearCache() {
        CACHE.clear();
        COMPANIONS.clear();
        EXTERNAL_INDEX.clear();
        MIPMAPPED_ALBEDO.clear();
        AF_APPLIED_TEX_IDS.clear();
        externalIndexBuilt = false;
    }

    private static boolean isShaderPackActive() {
        try {
            return com.tacz.guns.compat.iris.IrisCompat.isUsingRenderPack();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void checkResourceManager() {
        ResourceManager rm = Minecraft.getInstance().getResourceManager();
        if (rm != cacheOwner) {
            cacheOwner = rm;
            clearCache();
        }
    }

    private static void ensureTrilinearMipmapAndAf(@Nullable ResourceLocation texLoc, float afLevel) {
        if (texLoc == null) {
            return;
        }
        try {
            AbstractTexture absTex = Minecraft.getInstance().getTextureManager().getTexture(texLoc);
            int texId = absTex != null ? absTex.getId() : 0;
            if (texId <= 0 || !AF_APPLIED_TEX_IDS.add(texId)) {
                return;
            }
            if (absTex instanceof MipmappedCompanionTexture) {
                return;
            }
            int prevBound = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            GlStateManager._bindTexture(texId);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 10);
            GL30.glGenerateMipmap(GL11.GL_TEXTURE_2D);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR_MIPMAP_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            if (maxAnisotropy < 0.0f) {
                if (GL.getCapabilities().GL_EXT_texture_filter_anisotropic) {
                    maxAnisotropy = GL11.glGetFloat(EXTTextureFilterAnisotropic.GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT);
                } else {
                    maxAnisotropy = 0.0f;
                }
            }
            if (maxAnisotropy > 1.0f) {
                GL11.glTexParameterf(GL11.GL_TEXTURE_2D,
                        EXTTextureFilterAnisotropic.GL_TEXTURE_MAX_ANISOTROPY_EXT,
                        Math.min(afLevel, maxAnisotropy));
            }
            GlStateManager._bindTexture(prevBound);
        } catch (Throwable ignored) {
        }
    }

    private static void ensureExternalIndex() {
        if (externalIndexBuilt) {
            return;
        }
        synchronized (EXTERNAL_INDEX) {
            if (externalIndexBuilt) {
                return;
            }
            try {
                Path gameDir = FMLPaths.GAMEDIR.get();
                scanGunPackRoot(gameDir.resolve("tacz"));
                scanGunPackRoot(gameDir.resolve("config").resolve("tacz").resolve("custom"));
            } catch (Throwable ignored) {
            }
            externalIndexBuilt = true;
        }
    }

    private static void scanGunPackRoot(Path root) {
        if (root == null || !Files.isDirectory(root)) {
            return;
        }
        try (Stream<Path> entries = Files.list(root)) {
            entries.forEach(entry -> {
                if (Files.isDirectory(entry)) {
                    scanFolderPack(entry);
                } else if (Files.isRegularFile(entry)
                        && entry.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip")) {
                    scanZipPack(entry);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static void scanFolderPack(Path packDir) {
        Path assetsDir = packDir.resolve("assets");
        if (!Files.isDirectory(assetsDir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(assetsDir, 10)) {
            walk.filter(Files::isRegularFile).forEach(file -> {
                String rel = assetsDir.relativize(file).toString().replace('\\', '/');
                indexCompanionPath(rel, file, null, null);
            });
        } catch (Throwable ignored) {
        }
    }

    private static void scanZipPack(Path zipPath) {
        try (ZipFile zf = new ZipFile(zipPath.toFile())) {
            var it = zf.entries();
            while (it.hasMoreElements()) {
                ZipEntry ze = it.nextElement();
                if (ze.isDirectory()) continue;
                String name = ze.getName().replace('\\', '/');
                if (!name.startsWith("assets/")) continue;
                indexCompanionPath(name.substring("assets/".length()), null, zipPath, ze.getName());
            }
        } catch (Throwable ignored) {
        }
    }

    private static void indexCompanionPath(String relFromAssets,
                                           @Nullable Path dirFile,
                                           @Nullable Path zipFile,
                                           @Nullable String zipEntry) {
        int slash = relFromAssets.indexOf('/');
        if (slash <= 0) return;
        String ns = relFromAssets.substring(0, slash);
        String path = relFromAssets.substring(slash + 1);
        if (!path.startsWith("textures/")) return;
        if (path.endsWith(".png")) {
            ResourceLocation loc = ResourceLocation.tryBuild(ns, path);
            if (loc != null) {
                EXTERNAL_INDEX.putIfAbsent(loc, new ExternalSource(dirFile, zipFile, zipEntry));
            }
        }
    }

    @Nullable
    private static ResourceLocation probeCompanion(ResourceLocation loc) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.getResourceManager().getResource(loc).isPresent()) {
            return loc;
        }
        TextureManager tm = mc.getTextureManager();
        if (tm.getTexture(loc, null) != null) {
            return loc;
        }
        ensureExternalIndex();
        ExternalSource src = EXTERNAL_INDEX.get(loc);
        if (src == null) {
            return null;
        }
        try {
            if (src.dirFile() != null) {
                try (InputStream in = Files.newInputStream(src.dirFile())) {
                    NativeImage img = NativeImage.read(in);
                    tm.register(loc, new MipmappedCompanionTexture(img));
                    return loc;
                }
            }
            if (src.zipFile() != null && src.zipEntry() != null) {
                try (ZipFile zf = new ZipFile(src.zipFile().toFile())) {
                    ZipEntry ze = zf.getEntry(src.zipEntry());
                    if (ze != null) {
                        try (InputStream in = zf.getInputStream(ze)) {
                            NativeImage img = NativeImage.read(in);
                            tm.register(loc, new MipmappedCompanionTexture(img));
                            return loc;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static CompanionPair resolveCompanions(ResourceLocation tex) {
        return COMPANIONS.computeIfAbsent(tex, t -> {
            String path = t.getPath();
            int dot = path.lastIndexOf('.');
            String base = dot >= 0 ? path.substring(0, dot) : path;
            String ext = dot >= 0 ? path.substring(dot) : ".png";
            ResourceLocation nLoc = ResourceLocation.tryBuild(t.getNamespace(), base + "_n" + ext);
            ResourceLocation sLoc = ResourceLocation.tryBuild(t.getNamespace(), base + "_s" + ext);
            ResourceLocation fLoc = ResourceLocation.tryBuild(t.getNamespace(), base + "_flow" + ext);
            return new CompanionPair(
                    nLoc != null ? probeCompanion(nLoc) : null,
                    sLoc != null ? probeCompanion(sLoc) : null,
                    fLoc != null ? probeCompanion(fLoc) : null
            );
        });
    }

    private static ResourceLocation resolveMipmappedAlbedo(ResourceLocation tex) {
        return MIPMAPPED_ALBEDO.computeIfAbsent(tex, t -> {
            ensureExternalIndex();
            ExternalSource src = EXTERNAL_INDEX.get(t);
            if (src == null) {
                return t;
            }
            ResourceLocation mipLoc = ResourceLocation.tryBuild(t.getNamespace(), t.getPath() + "_nce_mip");
            if (mipLoc == null) {
                return t;
            }
            TextureManager tm = Minecraft.getInstance().getTextureManager();
            if (tm.getTexture(mipLoc, null) != null) {
                return mipLoc;
            }
            try {
                if (src.dirFile() != null) {
                    try (InputStream in = Files.newInputStream(src.dirFile())) {
                        NativeImage img = NativeImage.read(in);
                        tm.register(mipLoc, new MipmappedCompanionTexture(img));
                        return mipLoc;
                    }
                }
                if (src.zipFile() != null && src.zipEntry() != null) {
                    try (ZipFile zf = new ZipFile(src.zipFile().toFile())) {
                        ZipEntry ze = zf.getEntry(src.zipEntry());
                        if (ze != null) {
                            try (InputStream in = zf.getInputStream(ze)) {
                                NativeImage img = NativeImage.read(in);
                                tm.register(mipLoc, new MipmappedCompanionTexture(img));
                                return mipLoc;
                            }
                        }
                    }
                }
            } catch (Throwable tErr) {
                LOGGER.warn("[NCE] Failed to load mipmapped albedo {}: {}", t, tErr.toString());
            }
            return t;
        });
    }

    private static RenderType build(ResourceLocation gunTex) {
        CompanionPair pair = resolveCompanions(gunTex);
        boolean hasN = pair.normal() != null;
        boolean hasS = pair.spec() != null;
        boolean hasFlow = pair.flow() != null;
        ResourceLocation effectiveAlbedo = resolveMipmappedAlbedo(gunTex);

        RenderStateShard.ShaderStateShard shaderShard = new RenderStateShard.ShaderStateShard(() -> {
            var s = TmlShaders.getNanLightShader();
            if (s != null) {
                Minecraft mc = Minecraft.getInstance();
                float time = (float) ((System.nanoTime() / 1_000_000L % 3_600_000L) / 1000.0);
                float yaw = 0.0f;
                float pitch = 0.0f;
                if (mc.gameRenderer != null && mc.gameRenderer.getMainCamera() != null && mc.gameRenderer.getMainCamera().isInitialized()) {
                    yaw = (float) Math.toRadians(mc.gameRenderer.getMainCamera().getYRot());
                    pitch = (float) Math.toRadians(mc.gameRenderer.getMainCamera().getXRot());
                } else if (mc.player != null) {
                    yaw = (float) Math.toRadians(mc.player.getYRot());
                    pitch = (float) Math.toRadians(mc.player.getXRot());
                }
                boolean useN = hasN && TmlClientConfig.isNceLightNormalEnabled();
                boolean useS = hasS && TmlClientConfig.isNceLightSpecEnabled();
                boolean useF = hasFlow && TmlClientConfig.isNceLightFlowEnabled();

                var uTime = s.safeGetUniform("uTime");
                if (uTime != null) uTime.set(time);
                var uYaw = s.safeGetUniform("uYaw");
                if (uYaw != null) uYaw.set(yaw);
                var uPitch = s.safeGetUniform("uPitch");
                if (uPitch != null) uPitch.set(pitch);
                var uN = s.safeGetUniform("uUseNormal");
                if (uN != null) uN.set(useN ? 1.0f : 0.0f);
                var uS = s.safeGetUniform("uUseSpec");
                if (uS != null) uS.set(useS ? 1.0f : 0.0f);
                var uF = s.safeGetUniform("uHasFlow");
                if (uF != null) uF.set(useF ? 1.0f : 0.0f);
                var uCube = s.safeGetUniform("uUseCube");
                if (uCube != null) uCube.set(TmlClientConfig.isNceLightCubeEnabled() ? 1.0f : 0.0f);

                NceSceneLightProbe.applyUniforms(s);
                return s;
            }
            return GameRenderer.getRendertypeEntityCutoutNoCullShader();
        });

        RenderStateShard.TexturingStateShard texturingShard = new RenderStateShard.TexturingStateShard(
                "nce_nan_light_tex_" + gunTex.getPath(),
                () -> {
                    RenderSystem.setShaderTexture(0, effectiveAlbedo);
                    RenderSystem.setShaderTexture(1, hasN ? pair.normal() : effectiveAlbedo);
                    RenderSystem.setShaderTexture(2, hasS ? pair.spec() : effectiveAlbedo);
                    RenderSystem.setShaderTexture(3, hasFlow ? pair.flow() : effectiveAlbedo);
                    ensureTrilinearMipmapAndAf(effectiveAlbedo, 16.0f);
                    if (hasN) ensureTrilinearMipmapAndAf(pair.normal(), 16.0f);
                    if (hasS) ensureTrilinearMipmapAndAf(pair.spec(), 16.0f);
                    if (hasFlow) ensureTrilinearMipmapAndAf(pair.flow(), 16.0f);
                    GlStateManager._activeTexture(GL13.GL_TEXTURE0);
                },
                () -> {}
        );

        CompositeState state = CompositeState.builder()
                .setShaderState(shaderShard)
                .setTextureState(new TextureStateShard(effectiveAlbedo, true, true))
                .setTexturingState(texturingShard)
                .setLightmapState(NO_LIGHTMAP)
                .setOverlayState(NO_OVERLAY)
                .setTransparencyState(NO_TRANSPARENCY)
                .setCullState(NO_CULL)
                .setDepthTestState(LEQUAL_DEPTH_TEST)
                .setWriteMaskState(COLOR_DEPTH_WRITE)
                .setLayeringState(NO_LAYERING)
                .createCompositeState(false);

        return create(
                "nan_codol_engine:nce_nan_light_" + gunTex.getNamespace() + "_" + gunTex.getPath(),
                DefaultVertexFormat.NEW_ENTITY,
                VertexFormat.Mode.QUADS,
                2048,
                false,
                false,
                state
        );
    }
}

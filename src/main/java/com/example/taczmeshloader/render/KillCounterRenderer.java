package com.example.taczmeshloader.render;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.tacz.guns.api.item.IGun;
import com.tacz.guns.client.model.bedrock.BedrockPart;
import com.tacz.guns.compat.iris.IrisCompat;
import com.tacz.guns.util.RenderHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;
import net.neoforged.fml.loading.FMLPaths;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import javax.annotation.Nullable;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Reusable full-bright, non-depth-writing holographic 4-digit Kill Counter renderer,
 * rendered post-mesh at the {@code killcounter_holo} bone pose so opaque arms and gun
 * geometry never overwrite it.
 *
 * <p>Textures are loaded dynamically from the active gunpack (never bundled in NCE):
 * <ol>
 *   <li>Per-gun override: {@code <ns>:textures/hud/<gunPath>_counter_frame.png} / {@code _counter_numbers.png}</li>
 *   <li>Gunpack default: {@code <ns>:textures/hud/ammocounter3d_frame.png} / {@code ammocounter_numbers.png}</li>
 *   <li>Built-in procedural wireframe &amp; 7-segment pixel fallback</li>
 * </ol>
 */
@OnlyIn(Dist.CLIENT)
public class KillCounterRenderer {

    public static final ThreadLocal<ItemStack> CURRENT_STACK = new ThreadLocal<>();
    public static final ThreadLocal<ItemDisplayContext> CURRENT_CONTEXT = new ThreadLocal<>();

    private static final float INV_PX = 1.0f / 16.0f;
    private static final String KILL_KEY = "codol_kill_count";

    private static final Map<ResourceLocation, RenderType> RENDER_TYPE_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, ResourceLocation> RESOLVED_FRAME_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, ResourceLocation> RESOLVED_NUMBERS_CACHE = new ConcurrentHashMap<>();
    private static final Map<ResourceLocation, ExternalSource> EXTERNAL_INDEX = new ConcurrentHashMap<>();
    private static volatile boolean externalIndexBuilt = false;
    private static ResourceManager cacheOwner;

    private static ResourceLocation whiteTexLoc;
    private static ResourceLocation fallbackFrameLoc;
    private static ResourceLocation fallbackNumbersLoc;
    private static RenderType beamRenderType;

    private record ExternalSource(@Nullable Path dirFile,
                                  @Nullable Path zipFile,
                                  @Nullable String zipEntry) {}

    private static final class HoloStateAccess extends RenderStateShard {
        private HoloStateAccess() {
            super("tml_killcounter_access", () -> {}, () -> {});
        }

        static RenderType createBeamRenderType(ResourceLocation tex) {
            return RenderType.create(
                    "tml_killcounter_beam",
                    DefaultVertexFormat.NEW_ENTITY,
                    VertexFormat.Mode.QUADS,
                    256,
                    false,
                    true,
                    RenderType.CompositeState.builder()
                            .setShaderState(RENDERTYPE_ENTITY_TRANSLUCENT_SHADER)
                            .setTextureState(new TextureStateShard(tex, false, false))
                            .setTransparencyState(ADDITIVE_TRANSPARENCY)
                            .setWriteMaskState(COLOR_WRITE)
                            .setCullState(NO_CULL)
                            .setLightmapState(LIGHTMAP)
                            .setOverlayState(OVERLAY)
                            .createCompositeState(false)
            );
        }

        static RenderType createTexturedHoloRenderType(String name, ResourceLocation tex) {
            return RenderType.create(
                    name,
                    DefaultVertexFormat.NEW_ENTITY,
                    VertexFormat.Mode.QUADS,
                    256,
                    false,
                    true,
                    RenderType.CompositeState.builder()
                            .setShaderState(RENDERTYPE_ENTITY_TRANSLUCENT_SHADER)
                            .setTextureState(new TextureStateShard(tex, false, false))
                            .setTransparencyState(TRANSLUCENT_TRANSPARENCY)
                            .setWriteMaskState(COLOR_WRITE)
                            .setCullState(NO_CULL)
                            .setLightmapState(LIGHTMAP)
                            .setOverlayState(OVERLAY)
                            .createCompositeState(false)
            );
        }
    }

    private final float lensOffsetX;
    private final float lensOffsetY;
    private final float lensOffsetZ;

    public KillCounterRenderer(@Nullable BedrockPart holoPart, @Nullable BedrockPart lensPart) {
        if (holoPart != null && lensPart != null) {
            this.lensOffsetX = lensPart.x - holoPart.x;
            this.lensOffsetY = lensPart.y - holoPart.y;
            this.lensOffsetZ = lensPart.z - holoPart.z;
        } else {
            this.lensOffsetX = -1.42f;
            this.lensOffsetY = 0.04f;
            this.lensOffsetZ = -0.05f;
        }
    }

    public static void clearCache() {
        RENDER_TYPE_CACHE.clear();
        RESOLVED_FRAME_CACHE.clear();
        RESOLVED_NUMBERS_CACHE.clear();
        EXTERNAL_INDEX.clear();
        externalIndexBuilt = false;
    }

    private static void checkResourceManager() {
        ResourceManager rm = Minecraft.getInstance().getResourceManager();
        if (rm != cacheOwner) {
            cacheOwner = rm;
            clearCache();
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
        try (Stream<Path> walk = Files.walk(assetsDir, 8)) {
            walk.filter(Files::isRegularFile).forEach(file -> {
                String rel = assetsDir.relativize(file).toString().replace('\\', '/');
                indexHudPath(rel, file, null, null);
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
                indexHudPath(name.substring("assets/".length()), null, zipPath, ze.getName());
            }
        } catch (Throwable ignored) {
        }
    }

    private static void indexHudPath(String relFromAssets,
                                     @Nullable Path dirFile,
                                     @Nullable Path zipFile,
                                     @Nullable String zipEntry) {
        int slash = relFromAssets.indexOf('/');
        if (slash <= 0) return;
        String ns = relFromAssets.substring(0, slash);
        String path = relFromAssets.substring(slash + 1);
        if (!path.startsWith("textures/hud/") || !path.endsWith(".png")) {
            return;
        }
        ResourceLocation loc = ResourceLocation.tryBuild(ns, path);
        if (loc != null) {
            EXTERNAL_INDEX.putIfAbsent(loc, new ExternalSource(dirFile, zipFile, zipEntry));
        }
    }

    @Nullable
    private static ResourceLocation probeTexture(ResourceLocation loc) {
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
                    tm.register(loc, new DynamicTexture(img));
                    return loc;
                }
            }
            if (src.zipFile() != null && src.zipEntry() != null) {
                try (ZipFile zf = new ZipFile(src.zipFile().toFile())) {
                    ZipEntry ze = zf.getEntry(src.zipEntry());
                    if (ze != null) {
                        try (InputStream in = zf.getInputStream(ze)) {
                            NativeImage img = NativeImage.read(in);
                            tm.register(loc, new DynamicTexture(img));
                            return loc;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static ResourceLocation getWhiteTex() {
        if (whiteTexLoc != null) {
            return whiteTexLoc;
        }
        NativeImage img = new NativeImage(NativeImage.Format.RGBA, 1, 1, false);
        img.setPixelRGBA(0, 0, 0xFFFFFFFF);
        DynamicTexture dyn = new DynamicTexture(img);
        dyn.upload();
        whiteTexLoc = Minecraft.getInstance().getTextureManager().register("tml_killcounter_white", dyn);
        return whiteTexLoc;
    }

    private static void fillRect(NativeImage img, int x0, int y0, int x1, int y1, int abgr) {
        int maxX = img.getWidth();
        int maxY = img.getHeight();
        for (int y = Math.max(0, y0); y < Math.min(maxY, y1); y++) {
            for (int x = Math.max(0, x0); x < Math.min(maxX, x1); x++) {
                img.setPixelRGBA(x, y, abgr);
            }
        }
    }

    /**
     * Procedural wireframe fallback frame matching the [0..0.93, 0..0.58] UV region (256x128).
     */
    private static ResourceLocation getFallbackFrameTex() {
        if (fallbackFrameLoc != null) {
            return fallbackFrameLoc;
        }
        NativeImage img = new NativeImage(NativeImage.Format.RGBA, 256, 128, true);
        int bg = 0x24305020;     // faint translucent mint-green backdrop (ABGR)
        int border = 0xD8D2FFE8; // crisp mint-white wireframe
        int accent = 0xFFE8FFF2; // bright corner brackets

        fillRect(img, 4, 4, 234, 70, bg);
        fillRect(img, 4, 4, 234, 7, border);
        fillRect(img, 4, 67, 234, 70, border);
        fillRect(img, 4, 4, 7, 70, border);
        fillRect(img, 231, 4, 234, 70, border);

        // Corner brackets
        fillRect(img, 2, 2, 24, 5, accent);
        fillRect(img, 2, 2, 5, 20, accent);
        fillRect(img, 214, 2, 236, 5, accent);
        fillRect(img, 233, 2, 236, 20, accent);
        fillRect(img, 2, 69, 24, 72, accent);
        fillRect(img, 2, 54, 5, 72, accent);
        fillRect(img, 214, 69, 236, 72, accent);
        fillRect(img, 233, 54, 236, 72, accent);

        DynamicTexture dyn = new DynamicTexture(img);
        dyn.upload();
        fallbackFrameLoc = Minecraft.getInstance().getTextureManager().register("nce_killcounter_fallback_frame", dyn);
        return fallbackFrameLoc;
    }

    /**
     * Procedural 7-segment fallback atlas (256x128, 8x2 grid: 1-8 on row 0, 9-0 on row 1).
     */
    private static ResourceLocation getFallbackNumbersTex() {
        if (fallbackNumbersLoc != null) {
            return fallbackNumbersLoc;
        }
        // Segment bitmask: A=1(top), B=2(tr), C=4(br), D=8(bot), E=16(bl), F=32(tl), G=64(mid)
        int[] segsForDigit = {
                1 | 2 | 4 | 8 | 16 | 32,       // 0
                2 | 4,                         // 1
                1 | 2 | 64 | 16 | 8,           // 2
                1 | 2 | 64 | 4 | 8,            // 3
                32 | 64 | 2 | 4,               // 4
                1 | 32 | 64 | 4 | 8,           // 5
                1 | 32 | 64 | 16 | 4 | 8,      // 6
                1 | 2 | 4,                     // 7
                1 | 2 | 4 | 8 | 16 | 32 | 64,  // 8
                1 | 2 | 4 | 8 | 32 | 64        // 9
        };
        NativeImage img = new NativeImage(NativeImage.Format.RGBA, 256, 128, true);
        int col = 0xFFF2FFF8; // crisp white-mint (ABGR)
        for (int idx = 0; idx < 10; idx++) {
            int digit = (idx == 9) ? 0 : (idx + 1);
            int mask = segsForDigit[digit];
            int ox = (idx % 8) * 32;
            int oy = (idx / 8) * 64;
            if ((mask & 1) != 0) fillRect(img, ox + 7, oy + 6, ox + 25, oy + 12, col);   // A
            if ((mask & 2) != 0) fillRect(img, ox + 22, oy + 8, ox + 28, oy + 31, col);  // B
            if ((mask & 4) != 0) fillRect(img, ox + 22, oy + 33, ox + 28, oy + 56, col); // C
            if ((mask & 8) != 0) fillRect(img, ox + 7, oy + 52, ox + 25, oy + 58, col);  // D
            if ((mask & 16) != 0) fillRect(img, ox + 4, oy + 33, ox + 10, oy + 56, col); // E
            if ((mask & 32) != 0) fillRect(img, ox + 4, oy + 8, ox + 10, oy + 31, col);  // F
            if ((mask & 64) != 0) fillRect(img, ox + 7, oy + 29, ox + 25, oy + 35, col); // G
        }
        DynamicTexture dyn = new DynamicTexture(img);
        dyn.upload();
        fallbackNumbersLoc = Minecraft.getInstance().getTextureManager().register("nce_killcounter_fallback_numbers", dyn);
        return fallbackNumbersLoc;
    }

    private static ItemStack activeStack() {
        ItemStack stack = CURRENT_STACK.get();
        if (stack == null || stack.isEmpty()) {
            LocalPlayer p = Minecraft.getInstance().player;
            if (p != null) {
                stack = p.getMainHandItem();
            }
        }
        return stack == null ? ItemStack.EMPTY : stack;
    }

    @Nullable
    private static ResourceLocation activeGunId(ItemStack stack) {
        if (stack.isEmpty()) {
            return null;
        }
        IGun iGun = IGun.getIGunOrNull(stack);
        if (iGun == null) {
            return null;
        }
        return iGun.getGunId(stack);
    }

    private static ResourceLocation resolveCounterTexture(@Nullable ResourceLocation gunId, boolean isFrame) {
        checkResourceManager();
        String key = (gunId == null) ? "__default__" : gunId.toString();
        Map<String, ResourceLocation> cache = isFrame ? RESOLVED_FRAME_CACHE : RESOLVED_NUMBERS_CACHE;
        return cache.computeIfAbsent(key, k -> {
            if (gunId != null) {
                String ns = gunId.getNamespace();
                String path = gunId.getPath();
                ResourceLocation gunOverride = ResourceLocation.tryBuild(
                        ns, "textures/hud/" + path + (isFrame ? "_counter_frame.png" : "_counter_numbers.png"));
                if (gunOverride != null) {
                    ResourceLocation found = probeTexture(gunOverride);
                    if (found != null) return found;
                }
                ResourceLocation packDefault = ResourceLocation.tryBuild(
                        ns, isFrame ? "textures/hud/ammocounter3d_frame.png" : "textures/hud/ammocounter_numbers.png");
                if (packDefault != null) {
                    ResourceLocation found = probeTexture(packDefault);
                    if (found != null) return found;
                }
            }
            return isFrame ? getFallbackFrameTex() : getFallbackNumbersTex();
        });
    }

    private static RenderType getBeamRenderType() {
        if (beamRenderType == null) {
            beamRenderType = HoloStateAccess.createBeamRenderType(getWhiteTex());
        }
        return beamRenderType;
    }

    private static RenderType getTexturedRenderType(String prefix, ResourceLocation tex) {
        return RENDER_TYPE_CACHE.computeIfAbsent(tex,
                t -> HoloStateAccess.createTexturedHoloRenderType(prefix + "_" + t.getNamespace() + "_" + t.getPath(), t));
    }

    private static int readKillCount(ItemStack stack) {
        if (stack.isEmpty()) {
            return 0;
        }
        CustomData cd = stack.get(DataComponents.CUSTOM_DATA);
        if (cd == null) {
            return 0;
        }
        CompoundTag tag = cd.getUnsafe();
        return Math.max(0, Math.min(9999, tag.getInt(KILL_KEY)));
    }

    private static void emitQuad3D(VertexConsumer vc, Matrix4f mat, Matrix3f nrm,
                                   float x0, float y0, float z0, int r0, int g0, int b0, int a0,
                                   float x1, float y1, float z1, int r1, int g1, int b1, int a1,
                                   float x2, float y2, float z2, int r2, int g2, int b2, int a2,
                                   float x3, float y3, float z3, int r3, int g3, int b3, int a3) {
        Vector3f normal = nrm.transform(new Vector3f(0.0f, 0.0f, 1.0f));
        vc.addVertex(mat, x0 * INV_PX, y0 * INV_PX, z0 * INV_PX).setColor(r0, g0, b0, a0).setUv(0.5f, 0.5f).setOverlay(OverlayTexture.NO_OVERLAY).setLight(LightTexture.FULL_BRIGHT).setNormal(normal.x, normal.y, normal.z);
        vc.addVertex(mat, x1 * INV_PX, y1 * INV_PX, z1 * INV_PX).setColor(r1, g1, b1, a1).setUv(0.5f, 0.5f).setOverlay(OverlayTexture.NO_OVERLAY).setLight(LightTexture.FULL_BRIGHT).setNormal(normal.x, normal.y, normal.z);
        vc.addVertex(mat, x2 * INV_PX, y2 * INV_PX, z2 * INV_PX).setColor(r2, g2, b2, a2).setUv(0.5f, 0.5f).setOverlay(OverlayTexture.NO_OVERLAY).setLight(LightTexture.FULL_BRIGHT).setNormal(normal.x, normal.y, normal.z);
        vc.addVertex(mat, x3 * INV_PX, y3 * INV_PX, z3 * INV_PX).setColor(r3, g3, b3, a3).setUv(0.5f, 0.5f).setOverlay(OverlayTexture.NO_OVERLAY).setLight(LightTexture.FULL_BRIGHT).setNormal(normal.x, normal.y, normal.z);
    }

    private static void emitTexturedQuad(VertexConsumer vc, Matrix4f mat, Matrix3f nrm,
                                         float xL, float yT, float xR, float yB, float z,
                                         float u0, float v0, float u1, float v1,
                                         int r, int g, int b, int a) {
        Vector3f normal = nrm.transform(new Vector3f(0.0f, 0.0f, 1.0f));
        vc.addVertex(mat, xL * INV_PX, yT * INV_PX, z * INV_PX).setColor(r, g, b, a).setUv(u0, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(LightTexture.FULL_BRIGHT).setNormal(normal.x, normal.y, normal.z);
        vc.addVertex(mat, xL * INV_PX, yB * INV_PX, z * INV_PX).setColor(r, g, b, a).setUv(u0, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(LightTexture.FULL_BRIGHT).setNormal(normal.x, normal.y, normal.z);
        vc.addVertex(mat, xR * INV_PX, yB * INV_PX, z * INV_PX).setColor(r, g, b, a).setUv(u1, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(LightTexture.FULL_BRIGHT).setNormal(normal.x, normal.y, normal.z);
        vc.addVertex(mat, xR * INV_PX, yT * INV_PX, z * INV_PX).setColor(r, g, b, a).setUv(u1, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(LightTexture.FULL_BRIGHT).setNormal(normal.x, normal.y, normal.z);
    }

    private static void flush(MultiBufferSource bufferSource) {
        if (!IrisCompat.endBatch(bufferSource)) {
            RenderHelper.endBatch(bufferSource);
        }
    }

    public void renderAtPose(PoseStack.Pose pose, MultiBufferSource bufferSource, int light, int overlay) {
        ItemDisplayContext ctx = CURRENT_CONTEXT.get();
        if (ctx == null || (!ctx.firstPerson() && ctx != ItemDisplayContext.FIXED)) {
            return;
        }
        final ItemStack stack = activeStack();
        final ResourceLocation gunId = activeGunId(stack);
        final Matrix4f poseMat = pose.pose();
        final Matrix3f normalMat = pose.normal();
        final int kills = readKillCount(stack);
        final float lx = this.lensOffsetX;
        final float ly = this.lensOffsetY;
        final float lz = this.lensOffsetZ;

        long now = System.currentTimeMillis();
        float pulse = 0.88f + 0.12f * (float) Math.sin((now % 6283L) * 0.004);

        // Screen bounds in TACZ local Bedrock px (+X=left, -X=right, -Y=up, +Y=down)
        final float sx = 0.72f;
        final float sy = 0.29f;
        final float xL = sx;
        final float xR = -sx;
        final float yT = -sy;
        final float yB = sy;

        // 1) 6 rapid progressive "laser-printing" filaments shooting from killcounter_lens to frame right edge (xR)
        VertexConsumer beamVc = bufferSource.getBuffer(getBeamRenderType());
        final long[] periods = {135L, 165L, 195L, 230L, 150L, 210L};
        final float halfW = 0.0085f;
        final float yMin = yT + 0.03f;
        final float yMax = yB - 0.05f;
        final int subSegs = 3;
        for (int k = 0; k < periods.length; k++) {
            long period = periods[k];
            long tShift = now + k * 53L;
            long cycleIdx = tShift / period;
            float u = (tShift % period) / (float) period;

            float sHead = Math.min(1.0f, u / 0.42f);
            float sTail = Math.max(0.0f, (u - 0.38f) / 0.62f);
            if (sHead - sTail < 0.02f) continue;

            long h = (cycleIdx * 1103515245L + k * 37L + 12345L) & 0x7FFFFFFFL;
            h = ((h >> 16) ^ (h * 0x45d9f3bL)) & 0x7FFFFFFFL;
            float frac = (h % 1000L) / 999.0f;
            float ty = yMin + (yMax - yMin) * frac;

            for (int seg = 0; seg < subSegs; seg++) {
                float f0 = seg / (float) subSegs;
                float f1 = (seg + 1) / (float) subSegs;
                float s0 = sTail + (sHead - sTail) * f0;
                float s1 = sTail + (sHead - sTail) * f1;

                float distFade0 = (float) Math.pow(Math.max(0.0f, 1.0f - s0), 1.65);
                float distFade1 = (float) Math.pow(Math.max(0.0f, 1.0f - s1), 1.65);
                float tip0 = (seg == 0) ? 0.35f : 1.0f;
                float tip1 = (seg == subSegs - 1) ? 0.55f : 1.0f;
                int a0 = Math.round(175 * distFade0 * tip0 * pulse);
                int a1 = Math.round(175 * distFade1 * tip1 * pulse);
                if (a0 <= 0 && a1 <= 0) continue;

                float px0 = lx + (xR - lx) * s0;
                float py0 = ly + (ty - ly) * s0;
                float pz0 = lz * (1.0f - s0);
                float px1 = lx + (xR - lx) * s1;
                float py1 = ly + (ty - ly) * s1;
                float pz1 = lz * (1.0f - s1);

                int r0 = Math.round(70 + 135 * distFade0);
                int g0 = Math.round(245 + 10 * distFade0);
                int b0 = Math.round(195 + 45 * distFade0);
                int r1 = Math.round(70 + 135 * distFade1);
                int g1 = Math.round(245 + 10 * distFade1);
                int b1 = Math.round(195 + 45 * distFade1);

                emitQuad3D(beamVc, poseMat, normalMat,
                        px0, py0 - halfW, pz0, r0, g0, b0, a0,
                        px0, py0 + halfW, pz0, r0, g0, b0, a0,
                        px1, py1 + halfW, pz1, r1, g1, b1, a1,
                        px1, py1 - halfW, pz1, r1, g1, b1, a1);
                emitQuad3D(beamVc, poseMat, normalMat,
                        px0, py0, pz0 - halfW, r0, g0, b0, a0,
                        px0, py0, pz0 + halfW, r0, g0, b0, a0,
                        px1, py1, pz1 + halfW, r1, g1, b1, a1,
                        px1, py1, pz1 - halfW, r1, g1, b1, a1);
            }
        }

        float fl = 0.036f;
        emitQuad3D(beamVc, poseMat, normalMat,
                lx, ly - fl, lz, 185, 255, 238, Math.round(125 * pulse),
                lx - fl, ly, lz, 185, 255, 238, Math.round(125 * pulse),
                lx, ly + fl, lz, 185, 255, 238, Math.round(125 * pulse),
                lx + fl, ly, lz, 185, 255, 238, Math.round(125 * pulse));
        flush(bufferSource);

        // 2) Holographic frame (gunpack texture or procedural fallback, 256x128, active u=[0..0.93], v=[0..0.58])
        ResourceLocation frameTex = resolveCounterTexture(gunId, true);
        VertexConsumer frameVc = bufferSource.getBuffer(getTexturedRenderType("tml_killcounter_frame", frameTex));
        emitTexturedQuad(frameVc, poseMat, normalMat,
                xL, yT, xR, yB, 0.0f,
                0.0f, 0.0f, 0.93f, 0.58f,
                225, 255, 245, 235);
        flush(bufferSource);

        // 3) 4-digit counter (gunpack texture or procedural 7-segment fallback, 256x128, 8x2 grid: 1-8 row 0, 9-0 row 1)
        ResourceLocation numTex = resolveCounterTexture(gunId, false);
        VertexConsumer numVc = bufferSource.getBuffer(getTexturedRenderType("tml_killcounter_numbers", numTex));
        String digits = String.format("%04d", kills);
        float step = 0.285f;
        float startX = 1.5f * step;
        float dw = 0.23f;
        float dh = 0.36f;
        for (int i = 0; i < 4; i++) {
            int d = digits.charAt(i) - '0';
            int idx = (d == 0) ? 9 : (d - 1);
            int col = idx % 8;
            int row = idx / 8;
            float u0 = col * 0.125f;
            float u1 = u0 + 0.125f;
            float v0 = row * 0.5f;
            float v1 = v0 + 0.5f;
            float cx = startX - i * step;
            emitTexturedQuad(numVc, poseMat, normalMat,
                    cx + dw * 0.5f, -dh * 0.5f, cx - dw * 0.5f, dh * 0.5f, 0.015f,
                    u0, v0, u1, v1,
                    245, 255, 250, 255);
        }
        flush(bufferSource);
    }
}

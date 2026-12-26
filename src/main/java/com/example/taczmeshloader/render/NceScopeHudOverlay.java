package com.example.taczmeshloader.render;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.tacz.guns.api.DefaultAssets;
import com.tacz.guns.api.TimelessAPI;
import com.tacz.guns.api.client.gameplay.IClientPlayerGunOperator;
import com.tacz.guns.api.item.IGun;
import com.tacz.guns.api.item.attachment.AttachmentType;
import com.tacz.guns.api.item.gun.FireMode;
import com.tacz.guns.client.input.ZoomKey;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.Mth;
import net.minecraft.world.item.ItemStack;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.ViewportEvent;

import javax.annotation.Nullable;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Generic, gunpack-driven fullscreen 2D scope HUD overlay for weapons that supply
 * {@code <ns>:textures/gun/scope/<gunId>.png} (active in SEMI fire mode when no
 * external scope attachment is equipped). Supports variable zoom (4.0x / 8.0x / 12.5x).
 *
 * <p>Automatically defers when an external addon mod providing its own 2D scope
 * overlay is installed, avoiding double zoom or duplicate HUD rendering.</p>
 */
@OnlyIn(Dist.CLIENT)
public final class NceScopeHudOverlay {

    private static final boolean EXTERNAL_OVERLAY_ACTIVE = ModList.get().isLoaded("nansdream");

    private static final double[] ZOOM_LEVELS = {4.0, 8.0, 12.5};
    private static final String[] ZOOM_LABELS = {"4.0X", "8.0X", "12.5X"};
    private static final int EXT_SCOPE_INDEX = 3;

    private static final Map<ResourceLocation, Optional<ResourceLocation>> SCOPE_CACHE = new ConcurrentHashMap<>();
    private static final Map<ResourceLocation, Boolean> DUAL_MODE_CACHE = new ConcurrentHashMap<>();
    private static final Map<ResourceLocation, ExternalSource> EXTERNAL_INDEX = new ConcurrentHashMap<>();
    private static volatile boolean externalIndexBuilt = false;
    private static ResourceManager cacheOwner;

    private static int zoomIndex = 0;
    private static int extStepIndex = 0;
    private static float smoothZoomFovMul = 0.25f;

    private record ExternalSource(@Nullable Path dirFile,
                                  @Nullable Path zipFile,
                                  @Nullable String zipEntry) {}

    private NceScopeHudOverlay() {}

    public static void clearCache() {
        SCOPE_CACHE.clear();
        DUAL_MODE_CACHE.clear();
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
                indexScopePath(rel, file, null, null);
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
                indexScopePath(name.substring("assets/".length()), null, zipPath, ze.getName());
            }
        } catch (Throwable ignored) {
        }
    }

    private static void indexScopePath(String relFromAssets,
                                       @Nullable Path dirFile,
                                       @Nullable Path zipFile,
                                       @Nullable String zipEntry) {
        int slash = relFromAssets.indexOf('/');
        if (slash <= 0) return;
        String ns = relFromAssets.substring(0, slash);
        String path = relFromAssets.substring(slash + 1);
        if (!path.startsWith("textures/gun/scope/") || !path.endsWith(".png")) {
            return;
        }
        ResourceLocation loc = ResourceLocation.tryBuild(ns, path);
        if (loc != null) {
            EXTERNAL_INDEX.putIfAbsent(loc, new ExternalSource(dirFile, zipFile, zipEntry));
        }
    }

    @Nullable
    private static ResourceLocation resolveScopeTexture(@Nullable ResourceLocation gunId) {
        if (gunId == null) {
            return null;
        }
        checkResourceManager();
        return SCOPE_CACHE.computeIfAbsent(gunId, id -> {
            ResourceLocation loc = ResourceLocation.tryBuild(
                    id.getNamespace(), "textures/gun/scope/" + id.getPath() + ".png");
            if (loc == null) {
                return Optional.empty();
            }
            Minecraft mc = Minecraft.getInstance();
            if (mc.getResourceManager().getResource(loc).isPresent()) {
                return Optional.of(loc);
            }
            TextureManager tm = mc.getTextureManager();
            if (tm.getTexture(loc, null) != null) {
                return Optional.of(loc);
            }
            ensureExternalIndex();
            ExternalSource src = EXTERNAL_INDEX.get(loc);
            if (src == null) {
                return Optional.empty();
            }
            try {
                if (src.dirFile() != null) {
                    try (InputStream in = Files.newInputStream(src.dirFile())) {
                        NativeImage img = NativeImage.read(in);
                        tm.register(loc, new DynamicTexture(img));
                        return Optional.of(loc);
                    }
                }
                if (src.zipFile() != null && src.zipEntry() != null) {
                    try (ZipFile zf = new ZipFile(src.zipFile().toFile())) {
                        ZipEntry ze = zf.getEntry(src.zipEntry());
                        if (ze != null) {
                            try (InputStream in = zf.getInputStream(ze)) {
                                NativeImage img = NativeImage.read(in);
                                tm.register(loc, new DynamicTexture(img));
                                return Optional.of(loc);
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            return Optional.empty();
        }).orElse(null);
    }

    private static boolean hasExternalScope(IGun iGun, ItemStack stack) {
        ResourceLocation scopeId = iGun.getAttachmentId(stack, AttachmentType.SCOPE);
        return scopeId != null && !DefaultAssets.isEmptyAttachmentId(scopeId);
    }

    private static int getExternalScopeZoomCount(IGun iGun, ItemStack stack) {
        ResourceLocation scopeId = iGun.getAttachmentId(stack, AttachmentType.SCOPE);
        if (scopeId == null || DefaultAssets.isEmptyAttachmentId(scopeId)) {
            return 1;
        }
        return TimelessAPI.getClientAttachmentIndex(scopeId)
                .map(idx -> {
                    float[] z = idx.getZoom();
                    return (z != null && z.length > 0) ? z.length : 1;
                })
                .orElse(1);
    }

    private static boolean isDualModeWeapon(@Nullable ResourceLocation gunId) {
        if (gunId == null) {
            return false;
        }
        return DUAL_MODE_CACHE.computeIfAbsent(gunId, id ->
                TimelessAPI.getCommonGunIndex(id)
                        .map(idx -> {
                            var modes = idx.getGunData().getFireModeSet();
                            return modes.contains(FireMode.AUTO) && modes.contains(FireMode.SEMI);
                        })
                        .orElse(false));
    }

    private static float getEligibleAimProgress(float partialTick) {
        if (EXTERNAL_OVERLAY_ACTIVE) {
            return 0.0f;
        }
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        if (player == null || !mc.options.getCameraType().isFirstPerson() || mc.screen != null) {
            return 0.0f;
        }
        ItemStack stack = player.getMainHandItem();
        if (!(stack.getItem() instanceof IGun iGun)) {
            return 0.0f;
        }
        ResourceLocation gunId = iGun.getGunId(stack);
        if (iGun.getFireMode(stack) != FireMode.SEMI) {
            return 0.0f;
        }
        if (hasExternalScope(iGun, stack) && !isDualModeWeapon(gunId)) {
            return 0.0f;
        }
        if (resolveScopeTexture(gunId) == null) {
            return 0.0f;
        }
        return IClientPlayerGunOperator.fromLocalPlayer(player).getClientAimingProgress(partialTick);
    }

    private static boolean isExternalScopeStepActive(ItemStack stack) {
        if (zoomIndex != EXT_SCOPE_INDEX || !(stack.getItem() instanceof IGun iGun)) {
            return false;
        }
        return hasExternalScope(iGun, stack) && isDualModeWeapon(iGun.getGunId(stack));
    }

    private static float getBuiltinScopeAimProgress(float partialTick) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null && isExternalScopeStepActive(mc.player.getMainHandItem())) {
            return 0.0f;
        }
        return getEligibleAimProgress(partialTick);
    }

    public static boolean shouldHideFirstPersonGun() {
        if (EXTERNAL_OVERLAY_ACTIVE) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        return getBuiltinScopeAimProgress(mc.getTimer().getGameTimeDeltaPartialTick(true)) >= 0.78f;
    }

    public static void onClientTick(ClientTickEvent.Post event) {
        if (EXTERNAL_OVERLAY_ACTIVE) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.screen != null) {
            return;
        }
        ItemStack stack = mc.player.getMainHandItem();
        boolean allowExt = (stack.getItem() instanceof IGun iGun)
                && hasExternalScope(iGun, stack)
                && isDualModeWeapon(iGun.getGunId(stack));
        if (!allowExt && zoomIndex >= ZOOM_LEVELS.length) {
            zoomIndex = 0;
            extStepIndex = 0;
        }
        float aim = getEligibleAimProgress(1.0f);
        if (aim >= 0.5f) {
            while (ZoomKey.ZOOM_KEY.consumeClick()) {
                if (zoomIndex < ZOOM_LEVELS.length) {
                    if (zoomIndex + 1 < ZOOM_LEVELS.length) {
                        zoomIndex++;
                        mc.player.playSound(SoundEvents.UI_BUTTON_CLICK.value(), 0.35f, 1.35f);
                    } else if (allowExt) {
                        zoomIndex = EXT_SCOPE_INDEX;
                        extStepIndex = 0;
                        mc.player.playSound(SoundEvents.UI_BUTTON_CLICK.value(), 0.35f, 1.0f);
                    } else {
                        zoomIndex = 0;
                        mc.player.playSound(SoundEvents.UI_BUTTON_CLICK.value(), 0.35f, 1.35f);
                    }
                } else {
                    int extCount = (stack.getItem() instanceof IGun g) ? getExternalScopeZoomCount(g, stack) : 1;
                    if (extStepIndex + 1 < extCount) {
                        extStepIndex++;
                    } else {
                        zoomIndex = 0;
                        extStepIndex = 0;
                        mc.player.playSound(SoundEvents.UI_BUTTON_CLICK.value(), 0.35f, 1.35f);
                    }
                }
            }
        }
        float targetMul = (float) (1.0 / ZOOM_LEVELS[Math.min(zoomIndex, ZOOM_LEVELS.length - 1)]);
        smoothZoomFovMul = Mth.lerp(0.35f, smoothZoomFovMul, targetMul);
    }

    public static void onComputeFov(ViewportEvent.ComputeFov event) {
        if (EXTERNAL_OVERLAY_ACTIVE) {
            return;
        }
        float aim = getBuiltinScopeAimProgress((float) event.getPartialTick());
        if (aim > 0.01f) {
            double mul = Mth.lerp(aim, 1.0, smoothZoomFovMul);
            event.setFOV(event.getFOV() * mul);
        }
    }

    public static void onRenderGuiPost(RenderGuiEvent.Post event) {
        if (EXTERNAL_OVERLAY_ACTIVE) {
            return;
        }
        float aim = getBuiltinScopeAimProgress(event.getPartialTick().getGameTimeDeltaPartialTick(true));
        if (aim < 0.72f) {
            return;
        }
        float alpha = Mth.clamp((aim - 0.72f) / 0.16f, 0.0f, 1.0f);
        if (alpha <= 0.01f) {
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        ItemStack stack = mc.player != null ? mc.player.getMainHandItem() : ItemStack.EMPTY;
        if (!(stack.getItem() instanceof IGun iGun)) {
            return;
        }
        ResourceLocation scopeTex = resolveScopeTexture(iGun.getGunId(stack));
        if (scopeTex == null) {
            return;
        }

        var g = event.getGuiGraphics();
        int w = g.guiWidth();
        int h = g.guiHeight();

        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.disableDepthTest();
        RenderSystem.disableCull();

        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, alpha);
        g.blit(scopeTex, 0, 0, w, h, 0.0f, 0.0f, 1920, 1080, 1920, 1080);
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);

        int textCol = ((int) (alpha * 255.0f) << 24) | 0xE0F4FF;
        g.drawString(mc.font, ZOOM_LABELS[zoomIndex], (int) (w * 0.74f), (int) (h * 0.80f), textCol, false);

        RenderSystem.enableCull();
        RenderSystem.enableDepthTest();
        RenderSystem.disableBlend();
    }
}

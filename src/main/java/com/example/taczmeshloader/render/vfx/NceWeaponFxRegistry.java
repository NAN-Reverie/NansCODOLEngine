/*
 * Data-driven weapon FX preset registry for [NCE] Nan's CODOL Engine (GPL-3.0).
 * Inspired by TML-Fork-1.21.1's FxPresetRegistry (credit to VellEagle and TML-Fork authors).
 */
package com.example.taczmeshloader.render.vfx;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.logging.LogUtils;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.Unit;
import net.minecraft.util.profiling.ProfilerFiller;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent;
import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.stream.Stream;

/**
 * Loads {@code assets/<ns>/nce/weapon_fx/<gun>.json} from active resource packs
 * (including TACZ's {@code tacz_resources}) and falls back to scanning
 * {@code <gameDir>/tacz/<pack>/assets/<ns>/nce/weapon_fx/*.json} directly.
 */
@OnlyIn(Dist.CLIENT)
public final class NceWeaponFxRegistry {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String PREFIX = "nce/weapon_fx/";
    private static final String SUFFIX = ".json";

    private static final Map<ResourceLocation, WeaponFxProfile> PROFILES = new ConcurrentHashMap<>();

    private NceWeaponFxRegistry() {}

    public enum EmitterKind { BEAM, PARTICLES, HALO, RIBBON, LUMENFX }

    public record EmitterDef(
            EmitterKind kind,
            String bone,
            String toBone,
            ResourceLocation texture,
            float width,
            int segments,
            float jitter,
            float speed,
            float flicker,
            float uvScroll,
            boolean crossed,
            float rate,
            float lifetime,
            float sizeStart,
            float sizeEnd,
            float spread,
            float gravity,
            int maxParticles,
            int subUvCols,
            int subUvRows,
            float pulseSpeed,
            float pulseAmp,
            float[] colorStart,
            float[] colorEnd,
            @Nullable ResourceLocation lumenEffect,
            float lumenScale,
            boolean lumenFirstPerson,
            boolean localSpace,
            float[] offset,
            float spinSpeed,
            int trailLength
    ) {}

    public record WeaponFxProfile(
            ResourceLocation weaponId,
            float glowBoost,
            List<EmitterDef> emitters,
            Set<String> requiredBones
    ) {}

    public static void onRegisterClientReloadListeners(RegisterClientReloadListenersEvent event) {
        event.registerReloadListener(new PreparableReloadListener() {
            @Override
            public CompletableFuture<Void> reload(PreparationBarrier barrier, ResourceManager rm,
                                                  ProfilerFiller prepProfiler, ProfilerFiller reloadProfiler,
                                                  Executor prepExecutor, Executor applyExecutor) {
                return barrier.wait(Unit.INSTANCE).thenRunAsync(() -> reloadFromManager(rm), applyExecutor);
            }

            @Override
            public String getName() {
                return "nan_codol_engine_weapon_fx";
            }
        });
    }

    public static void reloadFromManager(@Nullable ResourceManager rm) {
        LumenFxBridge.clearAll();
        PROFILES.clear();
        int loaded = 0;

        if (rm != null) {
            try {
                Map<ResourceLocation, Resource> found = rm.listResources("nce/weapon_fx",
                        rl -> rl.getPath().endsWith(SUFFIX));
                for (Map.Entry<ResourceLocation, Resource> entry : found.entrySet()) {
                    ResourceLocation id = toWeaponId(entry.getKey());
                    if (id == null) continue;
                    try (var reader = new InputStreamReader(entry.getValue().open(), StandardCharsets.UTF_8)) {
                        WeaponFxProfile profile = parseProfile(id, reader);
                        if (profile != null) {
                            PROFILES.put(id, profile);
                            loaded++;
                        }
                    } catch (Exception e) {
                        LOGGER.warn("[NCE-VFX] Failed parsing {} ({}): {}", id, entry.getKey(), e.toString());
                    }
                }
            } catch (Exception e) {
                LOGGER.warn("[NCE-VFX] ResourceManager scan failed: {}", e.toString());
            }
        }

        // Fallback: scan <gameDir>/tacz/*/assets/*/nce/weapon_fx/*.json directly
        loaded += scanTaczFolderFallback();

        LOGGER.info("[NCE-VFX] Loaded {} weapon FX profile(s).", loaded);
    }

    private static int scanTaczFolderFallback() {
        int count = 0;
        Path taczDir = FMLPaths.GAMEDIR.get().resolve("tacz");
        if (!Files.isDirectory(taczDir)) return 0;
        try (Stream<Path> packs = Files.list(taczDir)) {
            for (Path pack : packs.toList()) {
                Path assetsDir = pack.resolve("assets");
                if (!Files.isDirectory(assetsDir)) continue;
                try (Stream<Path> namespaces = Files.list(assetsDir)) {
                    for (Path nsDir : namespaces.toList()) {
                        String ns = nsDir.getFileName().toString();
                        Path fxDir = nsDir.resolve("nce").resolve("weapon_fx");
                        if (!Files.isDirectory(fxDir)) continue;
                        try (Stream<Path> files = Files.list(fxDir)) {
                            for (Path file : files.toList()) {
                                String name = file.getFileName().toString();
                                if (!name.endsWith(SUFFIX)) continue;
                                String weaponPath = name.substring(0, name.length() - SUFFIX.length());
                                ResourceLocation id = ResourceLocation.fromNamespaceAndPath(ns, weaponPath);
                                if (PROFILES.containsKey(id)) continue;
                                try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                                    WeaponFxProfile profile = parseProfile(id, reader);
                                    if (profile != null) {
                                        PROFILES.put(id, profile);
                                        count++;
                                    }
                                } catch (Exception e) {
                                    LOGGER.warn("[NCE-VFX] Failed parsing fallback {}: {}", file, e.toString());
                                }
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.warn("[NCE-VFX] Fallback tacz scan failed: {}", e.toString());
        }
        return count;
    }

    @Nullable
    public static WeaponFxProfile getForTexture(@Nullable ResourceLocation gunTexture) {
        if (gunTexture == null || PROFILES.isEmpty()) return null;
        String path = gunTexture.getPath();
        int slash = path.lastIndexOf('/');
        String base = slash >= 0 ? path.substring(slash + 1) : path;
        if (base.endsWith(".png")) {
            base = base.substring(0, base.length() - 4);
        }
        if (base.isEmpty()) return null;
        ResourceLocation id = ResourceLocation.fromNamespaceAndPath(gunTexture.getNamespace(), base);
        return PROFILES.get(id);
    }

    @Nullable
    private static ResourceLocation toWeaponId(ResourceLocation fileLoc) {
        String path = fileLoc.getPath();
        if (!path.startsWith(PREFIX) || !path.endsWith(SUFFIX)) return null;
        String name = path.substring(PREFIX.length(), path.length() - SUFFIX.length());
        return name.isEmpty() ? null : ResourceLocation.fromNamespaceAndPath(fileLoc.getNamespace(), name);
    }

    @Nullable
    private static WeaponFxProfile parseProfile(ResourceLocation id, Reader reader) {
        JsonElement rootEl = JsonParser.parseReader(reader);
        if (rootEl == null || !rootEl.isJsonObject()) return null;
        JsonObject root = rootEl.getAsJsonObject();
        float glowBoost = optFloat(root, "glowBoost", 1.55f);
        JsonArray arr = root.has("emitters") && root.get("emitters").isJsonArray()
                ? root.getAsJsonArray("emitters")
                : null;
        if (arr == null || arr.isEmpty()) return null;

        List<EmitterDef> emitters = new ArrayList<>();
        Set<String> bones = new LinkedHashSet<>();

        for (JsonElement el : arr) {
            if (!el.isJsonObject()) continue;
            JsonObject obj = el.getAsJsonObject();
            String typeStr = optString(obj, "type", "").toLowerCase();
            EmitterKind kind = switch (typeStr) {
                case "beam", "arc" -> EmitterKind.BEAM;
                case "particles", "particle", "sparks" -> EmitterKind.PARTICLES;
                case "halo", "glow" -> EmitterKind.HALO;
                case "ribbon", "trail" -> EmitterKind.RIBBON;
                case "lumenfx", "lumen" -> EmitterKind.LUMENFX;
                default -> null;
            };
            if (kind == null) continue;

            if (kind == EmitterKind.LUMENFX) {
                String bone = optString(obj, "bone", "");
                ResourceLocation effectId = ResourceLocation.tryParse(optString(obj, "effect", ""));
                if (bone.isEmpty() || effectId == null) continue;
                bones.add(bone);
                float[] color = optColor(obj, "color", new float[]{1.0f, 1.0f, 1.0f, 1.0f});
                emitters.add(new EmitterDef(
                        EmitterKind.LUMENFX,
                        bone,
                        "",
                        null,
                        0.0f, 2, 0.0f, 0.0f, 0.0f, 0.0f, false,
                        1.0f, 1.0f, 0.0f, 0.0f, 0.0f, 0.0f,
                        1, 1, 1, 0.0f, 0.0f,
                        color, color,
                        effectId,
                        optFloat(obj, "scale", 0.15f),
                        optBool(obj, "firstPerson", true),
                        false,
                        new float[]{0.0f, 0.0f, 0.0f},
                        0.0f,
                        12
                ));
                continue;
            }

            String texStr = optString(obj, "texture", "");
            ResourceLocation tex = ResourceLocation.tryParse(texStr);
            if (tex == null) continue;

            String bone = kind == EmitterKind.BEAM
                    ? optString(obj, "fromBone", optString(obj, "bone", ""))
                    : optString(obj, "bone", "");
            if (bone.isEmpty()) continue;

            String toBone = kind == EmitterKind.BEAM ? optString(obj, "toBone", "") : "";
            if (kind == EmitterKind.BEAM && toBone.isEmpty()) continue;

            bones.add(bone);
            if (!toBone.isEmpty()) bones.add(toBone);

            float[] color = optColor(obj, "color", new float[]{1.0f, 1.0f, 1.0f, 1.0f});
            float[] colorStart = optColor(obj, "colorStart", color);
            float[] colorEnd = optColor(obj, "colorEnd", new float[]{colorStart[0], colorStart[1], colorStart[2], 0.0f});

            float sizeStart = obj.has("sizeStart") ? optFloat(obj, "sizeStart", 0.022f) : optFloat(obj, "size", 0.022f);
            float sizeEnd = obj.has("sizeEnd") ? optFloat(obj, "sizeEnd", 0.004f) : (sizeStart * 0.25f);
            float lifetime = Math.max(0.05f, obj.has("lifetime") ? optFloat(obj, "lifetime", 0.45f) : optFloat(obj, "life", 0.45f));
            float rate = obj.has("rate")
                    ? Math.max(0.1f, optFloat(obj, "rate", 12.0f))
                    : (obj.has("count")
                        ? Math.max(0.1f, optFloat(obj, "count", 4.0f) / Math.max(0.1f, lifetime))
                        : 12.0f);
            int maxParticles = obj.has("maxParticles")
                    ? Math.max(1, Math.min(64, optInt(obj, "maxParticles", 32)))
                    : (obj.has("count")
                        ? Math.max(8, Math.min(64, optInt(obj, "count", 4) * 4))
                        : 32);

            emitters.add(new EmitterDef(
                    kind,
                    bone,
                    toBone,
                    tex,
                    optFloat(obj, "width", 0.018f),
                    Math.max(2, Math.min(24, optInt(obj, "segments", 8))),
                    optFloat(obj, "jitter", 0.014f),
                    optFloat(obj, "speed", 14.0f),
                    optFloat(obj, "flicker", 0.25f),
                    optFloat(obj, "uvScroll", 3.0f),
                    optBool(obj, "crossed", true),
                    rate,
                    lifetime,
                    sizeStart,
                    sizeEnd,
                    optFloat(obj, "spread", 0.14f),
                    optFloat(obj, "gravity", -0.08f),
                    maxParticles,
                    Math.max(1, optInt(obj, "subUvCols", 1)),
                    Math.max(1, optInt(obj, "subUvRows", 1)),
                    optFloat(obj, "pulseSpeed", 6.0f),
                    optFloat(obj, "pulseAmp", 0.22f),
                    colorStart,
                    colorEnd,
                    null,
                    0.0f,
                    true,
                    optBool(obj, "localSpace", true),
                    optVec3(obj, "offset", new float[]{0.0f, 0.0f, 0.0f}),
                    optFloat(obj, "spinSpeed", 0.0f),
                    Math.max(2, Math.min(32, optInt(obj, "trailLength", 12)))
            ));
        }

        if (emitters.isEmpty()) return null;
        return new WeaponFxProfile(id, glowBoost, Collections.unmodifiableList(emitters), Collections.unmodifiableSet(bones));
    }

    private static String optString(JsonObject obj, String key, String def) {
        return (obj.has(key) && obj.get(key).isJsonPrimitive()) ? obj.get(key).getAsString() : def;
    }

    private static float optFloat(JsonObject obj, String key, float def) {
        return (obj.has(key) && obj.get(key).isJsonPrimitive()) ? obj.get(key).getAsFloat() : def;
    }

    private static int optInt(JsonObject obj, String key, int def) {
        return (obj.has(key) && obj.get(key).isJsonPrimitive()) ? obj.get(key).getAsInt() : def;
    }

    private static boolean optBool(JsonObject obj, String key, boolean def) {
        return (obj.has(key) && obj.get(key).isJsonPrimitive()) ? obj.get(key).getAsBoolean() : def;
    }

    private static float[] optVec3(JsonObject obj, String key, float[] def) {
        if (!obj.has(key) || !obj.get(key).isJsonArray()) return def;
        JsonArray a = obj.getAsJsonArray(key);
        if (a.size() < 3) return def;
        return new float[]{a.get(0).getAsFloat(), a.get(1).getAsFloat(), a.get(2).getAsFloat()};
    }

    private static float[] optColor(JsonObject obj, String key, float[] def) {
        if (!obj.has(key) || !obj.get(key).isJsonArray()) return def;
        JsonArray a = obj.getAsJsonArray(key);
        if (a.size() < 3) return def;
        float r = a.get(0).getAsFloat();
        float g = a.get(1).getAsFloat();
        float b = a.get(2).getAsFloat();
        float al = a.size() >= 4 ? a.get(3).getAsFloat() : 1.0f;
        return new float[]{r, g, b, al};
    }
}

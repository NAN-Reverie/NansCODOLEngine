/*
 * Optional reflection bridge from [NCE] Nan's CODOL Engine (GPL-3.0) to LumenFX 0.4.8+ (MIT).
 * Keeps zero hard compile/runtime dependency on LumenFX.
 */
package com.example.taczmeshloader.render.vfx;

import com.mojang.logging.LogUtils;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Manages live LumenFX {@code EffectHandle}s anchored to animated NCE weapon bones.
 * Safe no-op if LumenFX is not installed.
 */
@OnlyIn(Dist.CLIENT)
public final class LumenFxBridge {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final long STALE_TIMEOUT_NANOS = 120_000_000L; // 120 ms
    private static final AtomicLong SEED_SEQ = new AtomicLong(1L);

    private static volatile boolean initialized = false;
    private static volatile boolean available = false;

    private static Method mHasEffect;
    private static Method mSpawn;
    private static Constructor<?> cPose6;
    private static Method mSetPose;
    private static Method mSetFirstPerson;
    private static Method mSetColor;
    private static Method mTrackRenderSamples;
    private static Method mIsAlive;
    private static Method mClose;

    private static ClientLevel lastLevel = null;

    private static final class ActiveHandle {
        final Object handle;
        final ResourceLocation effectId;
        volatile long lastSeenNanos;
        boolean firstPersonSet;

        ActiveHandle(Object handle, ResourceLocation effectId, long nowNanos) {
            this.handle = handle;
            this.effectId = effectId;
            this.lastSeenNanos = nowNanos;
        }
    }

    private static final Map<String, ActiveHandle> HANDLES = new ConcurrentHashMap<>();

    private LumenFxBridge() {}

    public static boolean isAvailable() {
        ensureInit();
        return available;
    }

    private static void ensureInit() {
        if (initialized) return;
        synchronized (LumenFxBridge.class) {
            if (initialized) return;
            try {
                Class<?> vfxClass = Class.forName("com.kltyton.lumenfx.api.client.VfxEffects");
                Class<?> handleClass = Class.forName("com.kltyton.lumenfx.api.client.EffectHandle");
                Class<?> poseClass = Class.forName("com.kltyton.lumenfx.api.client.EffectHandle$Pose");

                mHasEffect = vfxClass.getMethod("hasEffect", ResourceLocation.class);
                mSpawn = vfxClass.getMethod("spawn", ClientLevel.class, ResourceLocation.class, Vec3.class, long.class);
                cPose6 = poseClass.getConstructor(Vec3.class, float.class, float.class, float.class, float.class, float.class);
                mSetPose = handleClass.getMethod("setPose", poseClass);
                mSetFirstPerson = handleClass.getMethod("setFirstPerson", boolean.class);
                mSetColor = handleClass.getMethod("setColor", float.class, float.class, float.class, float.class);
                try {
                    mTrackRenderSamples = handleClass.getMethod("trackRenderSamples");
                } catch (NoSuchMethodException ignored) {
                    mTrackRenderSamples = null;
                }
                mIsAlive = handleClass.getMethod("isAlive");
                mClose = handleClass.getMethod("close");
                available = true;
                LOGGER.info("[NCE-LumenFX] Bridge initialized (LumenFX API detected).");
            } catch (Throwable t) {
                available = false;
                LOGGER.info("[NCE-LumenFX] LumenFX API not available; falling back to native NCE FX only.");
            } finally {
                initialized = true;
            }
        }
    }

    public static void updateAnchor(String key, @Nullable ResourceLocation effectId,
                                    Vector3f viewPos, Quaternionf viewRot,
                                    float scale, boolean firstPerson, float[] color) {
        if (effectId == null || !isAvailable()) return;
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.gameRenderer == null) {
            clearAll();
            return;
        }
        if (level != lastLevel) {
            clearAll();
            lastLevel = level;
        }

        Camera cam = mc.gameRenderer.getMainCamera();
        if (cam == null) return;
        Quaternionf camRot = cam.rotation();
        Vec3 camPos = cam.getPosition();

        // ItemInHandRenderer view space: +X = right, +Y = up, -Z = forward.
        // Minecraft Camera vectors: getLeftVector() = -right, getUpVector() = +up, getLookVector() = +forward.
        // Compensate for hand FOV vs world FOV projection mismatch when rendering first-person FX.
        float fovRatio = 1.0f;
        if (firstPerson) {
            float handM11 = com.mojang.blaze3d.systems.RenderSystem.getProjectionMatrix().m11();
            double worldFovDeg = Math.max(30.0, Math.min(120.0, mc.options.fov().get()));
            float worldM11 = (float) (1.0 / Math.tan(Math.toRadians(worldFovDeg * 0.5)));
            if (handM11 > 0.1f && worldM11 > 0.1f) {
                fovRatio = handM11 / worldM11;
            }
        }
        float vx = viewPos.x * fovRatio;
        float vy = viewPos.y * fovRatio;
        float vz = viewPos.z;
        float effectiveScale = scale * fovRatio;

        if (!Float.isFinite(viewPos.x) || !Float.isFinite(viewPos.y) || !Float.isFinite(viewPos.z)) {
            return;
        }
        Vector3f left = cam.getLeftVector();
        Vector3f up = cam.getUpVector();
        Vector3f look = cam.getLookVector();
        double wx = camPos.x - left.x * vx + up.x * vy - look.x * vz;
        double wy = camPos.y - left.y * vx + up.y * vy - look.y * vz;
        double wz = camPos.z - left.z * vx + up.z * vy - look.z * vz;
        if (!Double.isFinite(wx) || !Double.isFinite(wy) || !Double.isFinite(wz)) {
            return;
        }
        Vec3 worldPos = new Vec3(wx, wy, wz);
        Quaternionf worldRot = new Quaternionf(camRot).rotateY((float) Math.PI).mul(viewRot).normalize();

        long nowNanos = System.nanoTime();
        ActiveHandle active = HANDLES.get(key);
        boolean needSpawn = (active == null) || !effectId.equals(active.effectId);
        if (!needSpawn) {
            try {
                needSpawn = !Boolean.TRUE.equals(mIsAlive.invoke(active.handle));
            } catch (Throwable ignored) {
                needSpawn = true;
            }
        }

        if (needSpawn) {
            if (active != null) {
                closeQuietly(active.handle);
                HANDLES.remove(key);
            }
            try {
                boolean exists = Boolean.TRUE.equals(mHasEffect.invoke(null, effectId));
                if (!exists) return;
                long seed = SEED_SEQ.getAndIncrement();
                Object spawned = mSpawn.invoke(null, level, effectId, worldPos, seed);
                if (spawned == null) return;
                active = new ActiveHandle(spawned, effectId, nowNanos);
                mSetFirstPerson.invoke(spawned, firstPerson);
                if (mTrackRenderSamples != null) {
                    try {
                        mTrackRenderSamples.invoke(spawned);
                    } catch (Throwable ignored) {}
                }
                active.firstPersonSet = true;
                HANDLES.put(key, active);
            } catch (Throwable t) {
                Throwable cause = (t instanceof java.lang.reflect.InvocationTargetException ite && ite.getCause() != null)
                        ? ite.getCause() : t;
                LOGGER.warn("[NCE-LumenFX] Failed spawning {}: {}", effectId, cause.toString());
                return;
            }
        }

        try {
            active.lastSeenNanos = nowNanos;
            if (!active.firstPersonSet) {
                mSetFirstPerson.invoke(active.handle, firstPerson);
                active.firstPersonSet = true;
            }
            Object pose = cPose6.newInstance(worldPos, worldRot.x, worldRot.y, worldRot.z, worldRot.w, effectiveScale);
            mSetPose.invoke(active.handle, pose);
            if (color != null && color.length >= 4) {
                mSetColor.invoke(active.handle, color[0], color[1], color[2], color[3]);
            }
        } catch (Throwable t) {
            closeQuietly(active.handle);
            HANDLES.remove(key);
        }
    }

    public static void onClientTick(ClientTickEvent.Post event) {
        if (HANDLES.isEmpty()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.level != lastLevel) {
            clearAll();
            return;
        }
        sweepStale(System.nanoTime());
    }

    public static void sweepStale(long nowNanos) {
        if (HANDLES.isEmpty()) return;
        Iterator<Map.Entry<String, ActiveHandle>> it = HANDLES.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, ActiveHandle> e = it.next();
            if (nowNanos - e.getValue().lastSeenNanos > STALE_TIMEOUT_NANOS) {
                closeQuietly(e.getValue().handle);
                it.remove();
            }
        }
    }

    public static void clearAll() {
        if (HANDLES.isEmpty()) return;
        Iterator<Map.Entry<String, ActiveHandle>> it = HANDLES.entrySet().iterator();
        while (it.hasNext()) {
            closeQuietly(it.next().getValue().handle);
            it.remove();
        }
    }

    private static void closeQuietly(@Nullable Object handle) {
        if (handle == null || mClose == null) return;
        try {
            mClose.invoke(handle);
        } catch (Throwable ignored) {}
    }
}

package com.example.taczmeshloader.api;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;

/**
 * Runtime weapon-state driver for CODOL PolyMesh effects (Upgrade 2):
 * lets external mods (e.g. addon mods) drive additive glow intensity, UV scroll speed,
 * and low-ammo / overheat tinting smoothly without UV phase jumps.
 */
@OnlyIn(Dist.CLIENT)
public final class TmlDynamicState {

    private static volatile float glowBoost = 1.0f;
    private static volatile float scrollSpeedMult = 1.0f;
    private static volatile float tintR = 1.0f;
    private static volatile float tintG = 1.0f;
    private static volatile float tintB = 1.0f;

    private static double accumulatedScrollTime = 0.0;
    private static long lastScrollNanos = System.nanoTime();

    public static volatile long lastAkimboLeftFireMs = 0L;
    public static volatile long lastAkimboRightFireMs = 0L;
    public static volatile long lastAkimboLeftReloadStartMs = 0L;
    public static volatile long akimboLeftReloadDurationMs = 0L;
    public static volatile long lastAkimboRightReloadStartMs = 0L;
    public static volatile long akimboRightReloadDurationMs = 0L;

    public static volatile long lastTransformInStartMs = 0L;
    public static volatile long transformInDurationMs = 0L;

    // Live arm-sync overlay published by PolyMeshModel for akimbo_left_root / akimbo_right_root
    private static final float[] LEFT_ARM_OVERLAY = new float[6];
    private static final float[] RIGHT_ARM_OVERLAY = new float[6];
    private static volatile long leftArmOverlayUpdateMs = 0L;
    private static volatile long rightArmOverlayUpdateMs = 0L;

    public static void triggerTransformIn(long durationMs) {
        if (durationMs <= 0L) {
            lastTransformInStartMs = 0L;
            transformInDurationMs = 0L;
        } else {
            long now = System.currentTimeMillis();
            // Debounce so server confirmation packet never restarts a client-pretriggered transform
            if (lastTransformInStartMs > 0L && now - lastTransformInStartMs < 300L) {
                return;
            }
            lastTransformInStartMs = now;
            transformInDurationMs = durationMs;
        }
    }

    public static void setAkimboArmOverlay(boolean isLeft, float dx, float dy, float dz, float rx, float ry, float rz) {
        float[] dst = isLeft ? LEFT_ARM_OVERLAY : RIGHT_ARM_OVERLAY;
        dst[0] = dx;
        dst[1] = dy;
        dst[2] = dz;
        dst[3] = rx;
        dst[4] = ry;
        dst[5] = rz;
        long now = System.currentTimeMillis();
        if (isLeft) {
            leftArmOverlayUpdateMs = now;
        } else {
            rightArmOverlayUpdateMs = now;
        }
    }

    public static void clearAkimboArmOverlay(boolean isLeft) {
        if (isLeft) {
            leftArmOverlayUpdateMs = 0L;
        } else {
            rightArmOverlayUpdateMs = 0L;
        }
    }

    public static float[] getFreshAkimboArmOverlay(boolean isLeft) {
        long ts = isLeft ? leftArmOverlayUpdateMs : rightArmOverlayUpdateMs;
        if (ts <= 0L || System.currentTimeMillis() - ts > 50L) {
            return null;
        }
        float[] src = isLeft ? LEFT_ARM_OVERLAY : RIGHT_ARM_OVERLAY;
        return new float[]{src[0], src[1], src[2], src[3], src[4], src[5]};
    }

    public static void triggerAkimboFire(boolean isLeft) {
        long now = System.currentTimeMillis();
        if (isLeft) {
            lastAkimboLeftFireMs = now;
        } else {
            lastAkimboRightFireMs = now;
        }
    }

    public static void triggerAkimboReload(boolean isLeft, long durationMs) {
        long now = System.currentTimeMillis();
        if (isLeft) {
            if (durationMs <= 0L) {
                lastAkimboLeftReloadStartMs = 0L;
                akimboLeftReloadDurationMs = 0L;
            } else {
                lastAkimboLeftReloadStartMs = now;
                akimboLeftReloadDurationMs = durationMs;
            }
        } else {
            if (durationMs <= 0L) {
                lastAkimboRightReloadStartMs = 0L;
                akimboRightReloadDurationMs = 0L;
            } else {
                lastAkimboRightReloadStartMs = now;
                akimboRightReloadDurationMs = durationMs;
            }
        }
    }

    private TmlDynamicState() {}

    public static synchronized void update(float boost, float speedMult, float r, float g, float b) {
        long now = System.nanoTime();
        double dt = Math.min(0.1, Math.max(0.0, (now - lastScrollNanos) * 1.0e-9));
        lastScrollNanos = now;
        accumulatedScrollTime += dt * Math.max(0.0, scrollSpeedMult);
        glowBoost = Math.max(0.1f, Math.min(2.5f, boost));
        scrollSpeedMult = Math.max(0.0f, Math.min(8.0f, speedMult));
        tintR = Math.max(0.0f, Math.min(1.0f, r));
        tintG = Math.max(0.0f, Math.min(1.0f, g));
        tintB = Math.max(0.0f, Math.min(1.0f, b));
    }

    public static synchronized void reset() {
        update(1.0f, 1.0f, 1.0f, 1.0f, 1.0f);
    }

    public static synchronized float getScrollTime() {
        long now = System.nanoTime();
        double dt = Math.min(0.1, Math.max(0.0, (now - lastScrollNanos) * 1.0e-9));
        lastScrollNanos = now;
        accumulatedScrollTime += dt * Math.max(0.0, scrollSpeedMult);
        return (float) accumulatedScrollTime;
    }

    public static float getGlowBoost() { return glowBoost; }
    public static float getTintR() { return tintR; }
    public static float getTintG() { return tintG; }
    public static float getTintB() { return tintB; }
}

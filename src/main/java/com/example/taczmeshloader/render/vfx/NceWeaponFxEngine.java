/*
 * Generic UE-style bone-anchored weapon VFX engine for [NCE] Nan's CODOL Engine (GPL-3.0).
 * Uses SocketPoseProvider ported from TML-Fork-1.21.1 (credit to VellEagle and TML-Fork authors).
 */
package com.example.taczmeshloader.render.vfx;

import com.example.taczmeshloader.animation.SocketPoseProvider;
import com.example.taczmeshloader.core.PolyMeshModel;
import com.example.taczmeshloader.render.MeshyRenderTypes;
import com.example.taczmeshloader.render.TmlShaders;
import com.example.taczmeshloader.render.vfx.NceWeaponFxRegistry.EmitterDef;
import com.example.taczmeshloader.render.vfx.NceWeaponFxRegistry.WeaponFxProfile;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.WeakHashMap;

/**
 * Renders data-driven beams (arcs), camera-facing billboard particles, and pulsing halos
 * anchored to real animated bones captured via {@link SocketPoseProvider}.
 */
@OnlyIn(Dist.CLIENT)
public final class NceWeaponFxEngine {

    private static final int FULL_LIGHT = 15728880;
    private static final Map<PolyMeshModel, ModelFxState> STATES = new WeakHashMap<>();

    private NceWeaponFxEngine() {}

    private static final class Particle {
        float x, y, z;
        float vx, vy, vz;
        float age, lifetime;
        float sizeStart, sizeEnd;
        float angle, spin;
        float[] c0, c1;
        int seed;
    }

    private static final class TrailPoint {
        final float x, y, z;
        final float timeSec;

        TrailPoint(float x, float y, float z, float timeSec) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.timeSec = timeSec;
        }
    }

    private static final class EmitterState {
        float accum;
        final List<Particle> particles = new ArrayList<>();
        final List<TrailPoint> trail = new ArrayList<>();
    }

    private static final class ModelFxState {
        long lastNanos = System.nanoTime();
        ResourceLocation profileId = null;
        final List<EmitterState> emitterStates = new ArrayList<>();
        final Random rng = new Random();
    }

    public static void renderForModel(PolyMeshModel model, @Nullable ResourceLocation gunTexture,
                                      PoseStack ps, MultiBufferSource bufferSource, int light, int overlay) {
        renderForModel(model, gunTexture, ps, bufferSource, light, overlay, true);
    }

    public static void renderForModel(PolyMeshModel model, @Nullable ResourceLocation gunTexture,
                                      PoseStack ps, MultiBufferSource bufferSource, int light, int overlay,
                                      boolean isFirstPerson) {
        if (model == null || gunTexture == null || bufferSource == null) return;
        WeaponFxProfile profile = NceWeaponFxRegistry.getForTexture(gunTexture);
        if (profile == null) return;

        // Capture all required bone poses in a single hierarchy traversal
        model.captureSocketPoses(ps, profile.requiredBones());
        SocketPoseProvider provider = model.getSocketPoseProvider();

        ShaderInstance shader = TmlShaders.getVfxCascadeShader();
        if (shader != null) {
            var uGlow = shader.getUniform("FxGlowBoost");
            if (uGlow != null) {
                uGlow.set(profile.glowBoost());
            }
        }

        long nowNanos = System.nanoTime();
        float timeSec = (float) ((nowNanos % 1_000_000_000_000L) * 1.0e-9);

        ModelFxState state;
        synchronized (STATES) {
            state = STATES.computeIfAbsent(model, k -> new ModelFxState());
        }
        if (!profile.weaponId().equals(state.profileId) || state.emitterStates.size() != profile.emitters().size()) {
            state.profileId = profile.weaponId();
            state.emitterStates.clear();
            for (int i = 0; i < profile.emitters().size(); i++) {
                state.emitterStates.add(new EmitterState());
            }
            state.lastNanos = nowNanos;
        }
        float dt = (float) ((nowNanos - state.lastNanos) * 1.0e-9);
        if (dt < 0.0f) dt = 0.0f;
        if (dt > 0.05f) dt = 0.05f;
        state.lastNanos = nowNanos;

        // Note: captured poses are already in the same view/model space as `ps`.
        Matrix4f identity = new Matrix4f();
        Matrix4f mA = new Matrix4f();
        Matrix4f mB = new Matrix4f();
        Vector3f pA = new Vector3f();
        Vector3f pB = new Vector3f();
        Quaternionf qA = new Quaternionf();
        String modelKey = String.valueOf(System.identityHashCode(model));

        List<EmitterDef> emitters = profile.emitters();
        Vector3f tmpPos = new Vector3f();
        for (int i = 0; i < emitters.size(); i++) {
            EmitterDef def = emitters.get(i);
            EmitterState es = state.emitterStates.get(i);
            if (!provider.copyCapturedPose(def.bone(), mA)) continue;
            float[] off = def.offset();
            boolean hasOffset = off != null && (off[0] != 0.0f || off[1] != 0.0f || off[2] != 0.0f);
            if (hasOffset) {
                mA.transformPosition(off[0], off[1], off[2], pA);
            } else {
                mA.getTranslation(pA);
            }

            switch (def.kind()) {
                case BEAM -> {
                    if (!provider.copyCapturedPose(def.toBone(), mB)) continue;
                    mB.getTranslation(pB);
                    renderBeam(bufferSource, identity, pA, pB, def, timeSec, i * 13.7f);
                }
                case HALO -> renderHalo(bufferSource, identity, pA, def, timeSec, i * 7.3f);
                case PARTICLES -> updateAndRenderParticles(bufferSource, identity, mA, pA, off, hasOffset, tmpPos, def, es, state.rng, dt);
                case RIBBON -> updateAndRenderRibbon(bufferSource, identity, pA, def, es, timeSec);
                case LUMENFX -> {
                    if (def.lumenFirstPerson() && !isFirstPerson) continue;
                    mA.getUnnormalizedRotation(qA).normalize();
                    LumenFxBridge.updateAnchor(modelKey + ":" + i, def.lumenEffect(),
                            pA, qA, def.lumenScale(), def.lumenFirstPerson(), def.colorStart());
                }
            }
        }
        LumenFxBridge.sweepStale(nowNanos);
    }

    private static void renderBeam(MultiBufferSource bufferSource, Matrix4f mat,
                                   Vector3f p0, Vector3f p1, EmitterDef def,
                                   float timeSec, float seedOffset) {
        Vector3f delta = new Vector3f(p1).sub(p0);
        float totalLen = delta.length();
        if (totalLen < 1.0e-4f) return;

        Vector3f dir = new Vector3f(delta).mul(1.0f / totalLen);
        Vector3f viewDir = new Vector3f(p0).add(p1).mul(-0.5f);
        if (viewDir.lengthSquared() < 1.0e-6f) viewDir.set(0.0f, 0.0f, 1.0f);
        else viewDir.normalize();

        Vector3f sideA = new Vector3f(dir).cross(viewDir);
        if (sideA.lengthSquared() < 1.0e-6f) sideA.set(0.0f, 1.0f, 0.0f);
        else sideA.normalize();
        Vector3f sideB = new Vector3f(dir).cross(sideA).normalize();

        float flicker = 1.0f;
        if (def.flicker() > 0.5f) {
            float gate = (float) Math.sin(timeSec * def.speed() * 0.7f + seedOffset * 2.1f);
            float pulse = (float) Math.sin(timeSec * def.speed() * 2.3f + seedOffset * 3.7f);
            if (gate < -0.25f) {
                return;
            }
            float env = clamp01((gate + 0.25f) / 1.25f);
            flicker = (0.35f + 0.65f * env) * (0.70f + 0.30f * pulse);
        } else {
            flicker = 1.0f - def.flicker() * 0.5f
                    + def.flicker() * 0.5f * (float) Math.sin(timeSec * def.speed() * 1.9f + seedOffset);
        }
        float a = clamp01(def.colorStart()[3] * flicker);
        if (a <= 0.01f) return;
        int cr = toByte(def.colorStart()[0]);
        int cg = toByte(def.colorStart()[1]);
        int cb = toByte(def.colorStart()[2]);
        int ca = toByte(a);
        int color = (ca << 24) | (cr << 16) | (cg << 8) | cb;

        int segs = def.segments();
        float halfW = def.width() * 0.5f;
        float uvOff = (timeSec * def.uvScroll() + seedOffset) % 100.0f;

        VertexConsumer vc = bufferSource.getBuffer(MeshyRenderTypes.nceVfxCascade(def.texture()));
        Vector3f[] pts = new Vector3f[segs + 1];
        for (int s = 0; s <= segs; s++) {
            float t = (float) s / (float) segs;
            Vector3f pt = new Vector3f(p0).lerp(p1, t);
            if (s > 0 && s < segs) {
                float env = (float) Math.sin(t * Math.PI);
                float phase = t * 17.3f + timeSec * def.speed() + seedOffset;
                float jA = (hashSin(phase) - 0.5f) * 2.0f * def.jitter() * env;
                float jB = (hashSin(phase * 1.37f + 4.1f) - 0.5f) * 2.0f * def.jitter() * env;
                pt.fma(jA, sideA).fma(jB, sideB);
            }
            pts[s] = pt;
        }

        drawRibbon(vc, mat, pts, sideA, halfW, uvOff, color);
        if (def.crossed()) {
            drawRibbon(vc, mat, pts, sideB, halfW * 0.85f, uvOff + 0.37f, color);
        }
    }

    private static void drawRibbon(VertexConsumer vc, Matrix4f mat, Vector3f[] pts,
                                   Vector3f side, float halfW, float uvOff, int color) {
        int segs = pts.length - 1;
        for (int s = 0; s < segs; s++) {
            Vector3f a = pts[s];
            Vector3f b = pts[s + 1];
            float u0 = uvOff + (float) s / (float) segs;
            float u1 = uvOff + (float) (s + 1) / (float) segs;
            float sx = side.x * halfW;
            float sy = side.y * halfW;
            float sz = side.z * halfW;

            vc.addVertex(mat, a.x - sx, a.y - sy, a.z - sz)
                    .setColor(color).setUv(u0, 0.0f)
                    .setOverlay(OverlayTexture.NO_OVERLAY).setLight(FULL_LIGHT)
                    .setNormal(0.0f, 1.0f, 0.0f);
            vc.addVertex(mat, a.x + sx, a.y + sy, a.z + sz)
                    .setColor(color).setUv(u0, 1.0f)
                    .setOverlay(OverlayTexture.NO_OVERLAY).setLight(FULL_LIGHT)
                    .setNormal(0.0f, 1.0f, 0.0f);
            vc.addVertex(mat, b.x + sx, b.y + sy, b.z + sz)
                    .setColor(color).setUv(u1, 1.0f)
                    .setOverlay(OverlayTexture.NO_OVERLAY).setLight(FULL_LIGHT)
                    .setNormal(0.0f, 1.0f, 0.0f);
            vc.addVertex(mat, b.x - sx, b.y - sy, b.z - sz)
                    .setColor(color).setUv(u1, 0.0f)
                    .setOverlay(OverlayTexture.NO_OVERLAY).setLight(FULL_LIGHT)
                    .setNormal(0.0f, 1.0f, 0.0f);
        }
    }

    private static void renderHalo(MultiBufferSource bufferSource, Matrix4f mat,
                                   Vector3f center, EmitterDef def,
                                   float timeSec, float seedOffset) {
        float pulse = 1.0f + def.pulseAmp() * (float) Math.sin(timeSec * def.pulseSpeed() + seedOffset);
        float half = def.sizeStart() * 0.5f * pulse;
        int cr = toByte(def.colorStart()[0]);
        int cg = toByte(def.colorStart()[1]);
        int cb = toByte(def.colorStart()[2]);
        int ca = toByte(clamp01(def.colorStart()[3] * (0.85f + 0.15f * pulse)));
        if (ca <= 2) return;
        int color = (ca << 24) | (cr << 16) | (cg << 8) | cb;

        VertexConsumer vc = bufferSource.getBuffer(MeshyRenderTypes.nceVfxCascade(def.texture()));
        float rollRad = def.spinSpeed() != 0.0f ? (timeSec * def.spinSpeed() + seedOffset) : 0.0f;
        drawBillboard(vc, mat, center.x, center.y, center.z, half, 0.0f, 0.0f, 1.0f, 1.0f, color, rollRad);
    }

    private static void updateAndRenderParticles(MultiBufferSource bufferSource, Matrix4f mat,
                                                 Matrix4f boneMat, Vector3f origin, float[] off, boolean hasOffset,
                                                 Vector3f tmpPos, EmitterDef def,
                                                 EmitterState es, Random rng, float dt) {
        boolean local = def.localSpace();
        es.accum += def.rate() * dt;
        int toSpawn = (int) es.accum;
        if (toSpawn > 0) {
            es.accum -= toSpawn;
            for (int k = 0; k < toSpawn && es.particles.size() < def.maxParticles(); k++) {
                Particle p = new Particle();
                float spread = def.spread();
                if (local) {
                    p.x = (hasOffset ? off[0] : 0.0f) + (rng.nextFloat() - 0.5f) * 0.015f;
                    p.y = (hasOffset ? off[1] : 0.0f) + (rng.nextFloat() - 0.5f) * 0.015f;
                    p.z = (hasOffset ? off[2] : 0.0f) + (rng.nextFloat() - 0.5f) * 0.015f;
                } else {
                    p.x = origin.x + (rng.nextFloat() - 0.5f) * 0.015f;
                    p.y = origin.y + (rng.nextFloat() - 0.5f) * 0.015f;
                    p.z = origin.z + (rng.nextFloat() - 0.5f) * 0.015f;
                }
                p.vx = (rng.nextFloat() - 0.5f) * 2.0f * spread;
                p.vy = (rng.nextFloat() - 0.3f) * 2.0f * spread;
                p.vz = (rng.nextFloat() - 0.5f) * 2.0f * spread;
                p.age = 0.0f;
                p.lifetime = def.lifetime() * (0.7f + rng.nextFloat() * 0.6f);
                p.sizeStart = def.sizeStart();
                p.sizeEnd = def.sizeEnd();
                p.angle = rng.nextFloat() * (float) (Math.PI * 2.0);
                p.spin = def.spinSpeed() * (0.5f + rng.nextFloat());
                p.c0 = def.colorStart();
                p.c1 = def.colorEnd();
                p.seed = rng.nextInt(1024);
                es.particles.add(p);
            }
        }

        if (es.particles.isEmpty()) return;
        VertexConsumer vc = bufferSource.getBuffer(MeshyRenderTypes.nceVfxCascade(def.texture()));
        int cols = def.subUvCols();
        int rows = def.subUvRows();
        int totalFrames = cols * rows;

        Iterator<Particle> it = es.particles.iterator();
        while (it.hasNext()) {
            Particle p = it.next();
            p.age += dt;
            if (p.age >= p.lifetime) {
                it.remove();
                continue;
            }
            p.vy += def.gravity() * dt;
            p.x += p.vx * dt;
            p.y += p.vy * dt;
            p.z += p.vz * dt;
            p.angle += p.spin * dt;

            float px = p.x, py = p.y, pz = p.z;
            if (local) {
                boneMat.transformPosition(px, py, pz, tmpPos);
                px = tmpPos.x;
                py = tmpPos.y;
                pz = tmpPos.z;
            }

            float t = clamp01(p.age / p.lifetime);
            float half = (p.sizeStart + (p.sizeEnd - p.sizeStart) * t) * 0.5f;
            float r = p.c0[0] + (p.c1[0] - p.c0[0]) * t;
            float g = p.c0[1] + (p.c1[1] - p.c0[1]) * t;
            float b = p.c0[2] + (p.c1[2] - p.c0[2]) * t;
            float a = p.c0[3] + (p.c1[3] - p.c0[3]) * t;
            int color = (toByte(a) << 24) | (toByte(r) << 16) | (toByte(g) << 8) | toByte(b);

            float u0 = 0.0f, v0 = 0.0f, u1 = 1.0f, v1 = 1.0f;
            if (totalFrames > 1) {
                int frame = Math.min(totalFrames - 1, (int) (t * totalFrames));
                int cx = frame % cols;
                int cy = frame / cols;
                u0 = (float) cx / cols;
                u1 = (float) (cx + 1) / cols;
                v0 = (float) cy / rows;
                v1 = (float) (cy + 1) / rows;
            }

            drawBillboard(vc, mat, px, py, pz, half, u0, v0, u1, v1, color, p.angle);
        }
    }

    private static void updateAndRenderRibbon(MultiBufferSource bufferSource, Matrix4f mat,
                                              Vector3f currentPos, EmitterDef def,
                                              EmitterState es, float timeSec) {
        List<TrailPoint> trail = es.trail;
        // Handle clock wraparound safely
        if (!trail.isEmpty() && timeSec < trail.get(trail.size() - 1).timeSec) {
            trail.clear();
        }
        float life = Math.max(0.05f, def.lifetime());
        Iterator<TrailPoint> it = trail.iterator();
        while (it.hasNext()) {
            if (timeSec - it.next().timeSec > life) {
                it.remove();
            }
        }
        boolean shouldAdd = trail.isEmpty();
        if (!shouldAdd) {
            TrailPoint last = trail.get(trail.size() - 1);
            float dx = currentPos.x - last.x;
            float dy = currentPos.y - last.y;
            float dz = currentPos.z - last.z;
            shouldAdd = (dx * dx + dy * dy + dz * dz) > (0.002f * 0.002f);
        }
        if (shouldAdd) {
            trail.add(new TrailPoint(currentPos.x, currentPos.y, currentPos.z, timeSec));
            int maxLen = Math.max(2, def.trailLength());
            while (trail.size() > maxLen) {
                trail.remove(0);
            }
        }
        if (trail.size() < 2) return;

        VertexConsumer vc = bufferSource.getBuffer(MeshyRenderTypes.nceVfxCascade(def.texture()));
        int count = trail.size();
        float halfW = def.width() * 0.5f;
        float[] c0 = def.colorStart();
        float[] c1 = def.colorEnd();
        float uvScroll = timeSec * def.uvScroll();

        Vector3f[] sx = new Vector3f[count];
        float[] widths = new float[count];
        int[] colors = new int[count];
        for (int i = 0; i < count; i++) {
            TrailPoint pt = trail.get(i);
            float t = (float) i / (float) (count - 1); // 0 = oldest, 1 = newest
            float ageT = clamp01((timeSec - pt.timeSec) / life);
            float fade = 1.0f - ageT;
            widths[i] = halfW * t * fade;
            float r = c1[0] + (c0[0] - c1[0]) * t;
            float g = c1[1] + (c0[1] - c1[1]) * t;
            float b = c1[2] + (c0[2] - c1[2]) * t;
            float a = (c1[3] + (c0[3] - c1[3]) * t) * fade;
            colors[i] = (toByte(a) << 24) | (toByte(r) << 16) | (toByte(g) << 8) | toByte(b);

            TrailPoint prev = trail.get(Math.max(0, i - 1));
            TrailPoint next = trail.get(Math.min(count - 1, i + 1));
            Vector3f dir = new Vector3f(next.x - prev.x, next.y - prev.y, next.z - prev.z);
            if (dir.lengthSquared() < 1.0e-8f) dir.set(0.0f, 0.0f, -1.0f);
            else dir.normalize();
            Vector3f viewDir = new Vector3f(-pt.x, -pt.y, -pt.z);
            if (viewDir.lengthSquared() < 1.0e-8f) viewDir.set(0.0f, 0.0f, 1.0f);
            else viewDir.normalize();
            Vector3f side = dir.cross(viewDir);
            if (side.lengthSquared() < 1.0e-8f) side.set(1.0f, 0.0f, 0.0f);
            else side.normalize();
            sx[i] = side;
        }

        for (int i = 0; i < count - 1; i++) {
            TrailPoint a = trail.get(i);
            TrailPoint b = trail.get(i + 1);
            Vector3f sa = sx[i];
            Vector3f sb = sx[i + 1];
            float wa = widths[i];
            float wb = widths[i + 1];
            int ca = colors[i];
            int cb = colors[i + 1];
            float u0 = uvScroll + (float) i / (float) (count - 1);
            float u1 = uvScroll + (float) (i + 1) / (float) (count - 1);

            vc.addVertex(mat, a.x - sa.x * wa, a.y - sa.y * wa, a.z - sa.z * wa)
                    .setColor(ca).setUv(u0, 0.0f)
                    .setOverlay(OverlayTexture.NO_OVERLAY).setLight(FULL_LIGHT)
                    .setNormal(0.0f, 1.0f, 0.0f);
            vc.addVertex(mat, a.x + sa.x * wa, a.y + sa.y * wa, a.z + sa.z * wa)
                    .setColor(ca).setUv(u0, 1.0f)
                    .setOverlay(OverlayTexture.NO_OVERLAY).setLight(FULL_LIGHT)
                    .setNormal(0.0f, 1.0f, 0.0f);
            vc.addVertex(mat, b.x + sb.x * wb, b.y + sb.y * wb, b.z + sb.z * wb)
                    .setColor(cb).setUv(u1, 1.0f)
                    .setOverlay(OverlayTexture.NO_OVERLAY).setLight(FULL_LIGHT)
                    .setNormal(0.0f, 1.0f, 0.0f);
            vc.addVertex(mat, b.x - sb.x * wb, b.y - sb.y * wb, b.z - sb.z * wb)
                    .setColor(cb).setUv(u1, 0.0f)
                    .setOverlay(OverlayTexture.NO_OVERLAY).setLight(FULL_LIGHT)
                    .setNormal(0.0f, 1.0f, 0.0f);
        }
    }

    private static void drawBillboard(VertexConsumer vc, Matrix4f mat,
                                      float cx, float cy, float cz, float half,
                                      float u0, float v0, float u1, float v1, int color, float rollRad) {
        // View-space camera-facing billboard basis
        float vx = -cx, vy = -cy, vz = -cz;
        float vLen2 = vx * vx + vy * vy + vz * vz;
        if (vLen2 < 1.0e-8f) {
            vx = 0.0f; vy = 0.0f; vz = 1.0f;
        } else {
            float inv = 1.0f / (float) Math.sqrt(vLen2);
            vx *= inv; vy *= inv; vz *= inv;
        }
        // right = normalize(cross((0, 1, 0), viewDir)) = (vz, 0, -vx)
        float rx = vz, ry = 0.0f, rz = -vx;
        float rLen2 = rx * rx + rz * rz;
        if (rLen2 < 1.0e-6f) {
            rx = 1.0f; ry = 0.0f; rz = 0.0f;
        } else {
            float inv = 1.0f / (float) Math.sqrt(rLen2);
            rx *= inv; rz *= inv;
        }
        // up = cross(viewDir, right)
        float ux = vy * rz - vz * ry;
        float uy = vz * rx - vx * rz;
        float uz = vx * ry - vy * rx;

        if (rollRad != 0.0f) {
            float c = (float) Math.cos(rollRad);
            float s = (float) Math.sin(rollRad);
            float nrx = rx * c + ux * s;
            float nry = ry * c + uy * s;
            float nrz = rz * c + uz * s;
            float nux = -rx * s + ux * c;
            float nuy = -ry * s + uy * c;
            float nuz = -rz * s + uz * c;
            rx = nrx; ry = nry; rz = nrz;
            ux = nux; uy = nuy; uz = nuz;
        }

        float hxR = rx * half, hyR = ry * half, hzR = rz * half;
        float hxU = ux * half, hyU = uy * half, hzU = uz * half;

        vc.addVertex(mat, cx - hxR - hxU, cy - hyR - hyU, cz - hzR - hzU)
                .setColor(color).setUv(u0, v1)
                .setOverlay(OverlayTexture.NO_OVERLAY).setLight(FULL_LIGHT)
                .setNormal(vx, vy, vz);
        vc.addVertex(mat, cx + hxR - hxU, cy + hyR - hyU, cz + hzR - hzU)
                .setColor(color).setUv(u1, v1)
                .setOverlay(OverlayTexture.NO_OVERLAY).setLight(FULL_LIGHT)
                .setNormal(vx, vy, vz);
        vc.addVertex(mat, cx + hxR + hxU, cy + hyR + hyU, cz + hzR + hzU)
                .setColor(color).setUv(u1, v0)
                .setOverlay(OverlayTexture.NO_OVERLAY).setLight(FULL_LIGHT)
                .setNormal(vx, vy, vz);
        vc.addVertex(mat, cx - hxR + hxU, cy - hyR + hyU, cz - hzR + hzU)
                .setColor(color).setUv(u0, v0)
                .setOverlay(OverlayTexture.NO_OVERLAY).setLight(FULL_LIGHT)
                .setNormal(vx, vy, vz);
    }

    private static float hashSin(float x) {
        float s = (float) Math.sin(x * 12.9898f) * 43758.5453f;
        return s - (float) Math.floor(s);
    }

    private static float clamp01(float v) {
        return v < 0.0f ? 0.0f : Math.min(v, 1.0f);
    }

    private static int toByte(float v) {
        int i = (int) (clamp01(v) * 255.0f);
        return Math.max(0, Math.min(255, i));
    }
}

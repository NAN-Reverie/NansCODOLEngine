package com.example.taczmeshloader.render.light;

import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;
import org.joml.Vector3f;

import java.util.Locale;

/**
 * Lightweight scene light probe for NCE's built-in slim NAN lighting engine:
 * - Scans up to 6 clustered nearby emissive block lights (13x8x13 box, 1-point midpoint occlusion);
 * - Tracks live sky zenith/horizon colors and ground bounce reflectance.
 */
@OnlyIn(Dist.CLIENT)
public final class NceSceneLightProbe {

    public static final int MAX_LIGHTS = 6;
    private static final int MAX_CANDIDATES = 16;
    private static final float CLUSTER_MIN_DIST_SQ = 2.56f; // 1.6^2 blocks

    // [wx, wy, wz, invRadiusSq]
    private static final float[][] LIGHT_WORLD_POS = new float[MAX_LIGHTS][4];
    // [vx, vy, vz, invRadiusSq]
    private static final float[][] LIGHT_VIEW_POS = new float[MAX_LIGHTS][4];
    // [r, g, b, intensity]
    private static final float[][] LIGHT_COL = new float[MAX_LIGHTS][4];

    private static final float[] SKY_ZENITH = new float[]{0.32f, 0.50f, 0.78f};
    private static final float[] SKY_HORIZON = new float[]{0.82f, 0.88f, 0.96f};
    // [r, g, b, specReflectance]
    private static final float[] GROUND_COL = new float[]{0.08f, 0.08f, 0.08f, 0.04f};

    // Dynamic 6-direction Ambient Cube / LightGrid probe (0=+X, 1=-X, 2=+Y, 3=-Y, 4=+Z, 5=-Z)
    private static final int[][] CARDINAL_DIRS = {
            {1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}
    };
    private static final String[] PROBE_UNIFORMS = {
            "uProbePosX", "uProbeNegX", "uProbePosY", "uProbeNegY", "uProbePosZ", "uProbeNegZ"
    };
    private static final float[][] PROBE_WORLD = {
            {0.55f, 0.58f, 0.62f},
            {0.55f, 0.58f, 0.62f},
            {0.72f, 0.76f, 0.82f},
            {0.38f, 0.38f, 0.40f},
            {0.55f, 0.58f, 0.62f},
            {0.55f, 0.58f, 0.62f}
    };
    private static final float[][] PROBE_VIEW = {
            {0.58f, 0.62f, 0.68f},
            {0.55f, 0.59f, 0.65f},
            {0.76f, 0.82f, 0.92f},
            {0.42f, 0.42f, 0.44f},
            {0.60f, 0.62f, 0.66f},
            {0.56f, 0.60f, 0.66f}
    };

    private static int scanTickCounter = 0;
    private static long lastFrameUpdateNs = 0L;

    private NceSceneLightProbe() {}

    public static void updateIfNeeded() {
        long nowNs = System.nanoTime();
        if (nowNs - lastFrameUpdateNs < 2_000_000L) {
            return;
        }
        lastFrameUpdateNs = nowNs;

        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.player == null || mc.gameRenderer == null || mc.gameRenderer.getMainCamera() == null) {
            return;
        }

        Camera cam = mc.gameRenderer.getMainCamera();
        Vec3 camPos = cam.getPosition();

        if ((scanTickCounter++ & 1) == 0) {
            scanNearbyLights(level, camPos);
            updateEnvironmentColors(level, camPos);
            updateDirectionalProbe(level, camPos);
        }

        Vector3f look = cam.getLookVector();
        Vector3f up = cam.getUpVector();
        Vector3f right = new Vector3f(look).cross(up).normalize();

        projectWorldDir(right.x, right.y, right.z, PROBE_VIEW[0]);
        projectWorldDir(-right.x, -right.y, -right.z, PROBE_VIEW[1]);
        projectWorldDir(up.x, up.y, up.z, PROBE_VIEW[2]);
        projectWorldDir(-up.x, -up.y, -up.z, PROBE_VIEW[3]);
        projectWorldDir(-look.x, -look.y, -look.z, PROBE_VIEW[4]);
        projectWorldDir(look.x, look.y, look.z, PROBE_VIEW[5]);

        for (int i = 0; i < MAX_LIGHTS; i++) {
            if (LIGHT_COL[i][3] <= 0.001f) {
                LIGHT_VIEW_POS[i][0] = 0.0f;
                LIGHT_VIEW_POS[i][1] = 0.0f;
                LIGHT_VIEW_POS[i][2] = 0.0f;
                LIGHT_VIEW_POS[i][3] = 0.04f;
                continue;
            }
            float dx = LIGHT_WORLD_POS[i][0] - (float) camPos.x;
            float dy = LIGHT_WORLD_POS[i][1] - (float) camPos.y;
            float dz = LIGHT_WORLD_POS[i][2] - (float) camPos.z;
            LIGHT_VIEW_POS[i][0] = dx * right.x + dy * right.y + dz * right.z;
            LIGHT_VIEW_POS[i][1] = dx * up.x + dy * up.y + dz * up.z;
            LIGHT_VIEW_POS[i][2] = -(dx * look.x + dy * look.y + dz * look.z);
            LIGHT_VIEW_POS[i][3] = LIGHT_WORLD_POS[i][3];
        }
    }

    public static void applyUniforms(ShaderInstance shader) {
        if (shader == null) {
            return;
        }
        try {
            updateIfNeeded();
            for (int li = 0; li < MAX_LIGHTS; li++) {
                float[] lp = LIGHT_VIEW_POS[li];
                float[] lc = LIGHT_COL[li];
                var uLp = shader.safeGetUniform("uLightPos" + li);
                if (uLp != null) uLp.set(lp[0], lp[1], lp[2], lp[3]);
                var uLc = shader.safeGetUniform("uLightCol" + li);
                if (uLc != null) uLc.set(lc[0], lc[1], lc[2], lc[3]);
            }
            var uSz = shader.safeGetUniform("uSkyZenith");
            if (uSz != null) uSz.set(SKY_ZENITH[0], SKY_ZENITH[1], SKY_ZENITH[2]);
            var uSh = shader.safeGetUniform("uSkyHorizon");
            if (uSh != null) uSh.set(SKY_HORIZON[0], SKY_HORIZON[1], SKY_HORIZON[2]);
            var uGc = shader.safeGetUniform("uGroundColor");
            if (uGc != null) uGc.set(GROUND_COL[0], GROUND_COL[1], GROUND_COL[2], GROUND_COL[3]);
            for (int pi = 0; pi < 6; pi++) {
                var uP = shader.safeGetUniform(PROBE_UNIFORMS[pi]);
                if (uP != null) {
                    float[] pv = PROBE_VIEW[pi];
                    uP.set(pv[0], pv[1], pv[2]);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void scanNearbyLights(Level level, Vec3 camPos) {
        float[] candScore = new float[MAX_CANDIDATES];
        float[][] candPos = new float[MAX_CANDIDATES][4];
        float[][] candCol = new float[MAX_CANDIDATES][4];
        int[][] candBlock = new int[MAX_CANDIDATES][3];
        for (int i = 0; i < MAX_CANDIDATES; i++) {
            candScore[i] = -1.0f;
        }

        int cx = (int) Math.floor(camPos.x);
        int cy = (int) Math.floor(camPos.y);
        int cz = (int) Math.floor(camPos.z);
        BlockPos.MutableBlockPos mPos = new BlockPos.MutableBlockPos();

        for (int dy = -3; dy <= 4; dy++) {
            int y = cy + dy;
            if (y < level.getMinBuildHeight() || y >= level.getMaxBuildHeight()) continue;
            for (int dx = -6; dx <= 6; dx++) {
                int x = cx + dx;
                for (int dz = -6; dz <= 6; dz++) {
                    int z = cz + dz;
                    mPos.set(x, y, z);
                    int emit = level.getLightEmission(mPos);
                    if (emit < 4) continue;

                    float fx = x + 0.5f;
                    float fy = y + 0.5f;
                    float fz = z + 0.5f;
                    float vx = fx - (float) camPos.x;
                    float vy = fy - (float) camPos.y;
                    float vz = fz - (float) camPos.z;
                    float distSq = vx * vx + vy * vy + vz * vz;

                    float radius = 2.4f + (emit / 15.0f) * 3.4f;
                    float radiusSq = radius * radius;
                    if (distSq >= radiusSq) continue;

                    float score = (emit / 15.0f) / (distSq + 0.65f);
                    if (score <= candScore[MAX_CANDIDATES - 1]) continue;

                    BlockState bs = level.getBlockState(mPos);
                    float[] rgb = classifyLightColor(bs);
                    float intensity = Math.min(1.20f, (emit / 15.0f) * 0.92f);
                    float invRadiusSq = 1.0f / radiusSq;

                    int slot = MAX_CANDIDATES - 1;
                    while (slot > 0 && score > candScore[slot - 1]) {
                        candScore[slot] = candScore[slot - 1];
                        System.arraycopy(candPos[slot - 1], 0, candPos[slot], 0, 4);
                        System.arraycopy(candCol[slot - 1], 0, candCol[slot], 0, 4);
                        System.arraycopy(candBlock[slot - 1], 0, candBlock[slot], 0, 3);
                        slot--;
                    }
                    candScore[slot] = score;
                    candPos[slot][0] = fx;
                    candPos[slot][1] = fy;
                    candPos[slot][2] = fz;
                    candPos[slot][3] = invRadiusSq;
                    candCol[slot][0] = rgb[0];
                    candCol[slot][1] = rgb[1];
                    candCol[slot][2] = rgb[2];
                    candCol[slot][3] = intensity;
                    candBlock[slot][0] = x;
                    candBlock[slot][1] = y;
                    candBlock[slot][2] = z;
                }
            }
        }

        int selected = 0;
        for (int i = 0; i < MAX_CANDIDATES && selected < MAX_LIGHTS; i++) {
            if (candScore[i] <= 0.0f) break;

            float fx = candPos[i][0];
            float fy = candPos[i][1];
            float fz = candPos[i][2];

            boolean tooClose = false;
            for (int j = 0; j < selected; j++) {
                float sx = fx - LIGHT_WORLD_POS[j][0];
                float sy = fy - LIGHT_WORLD_POS[j][1];
                float sz = fz - LIGHT_WORLD_POS[j][2];
                if (sx * sx + sy * sy + sz * sz < CLUSTER_MIN_DIST_SQ) {
                    tooClose = true;
                    break;
                }
            }
            if (tooClose) continue;

            float intensity = candCol[i][3];
            int mx = (int) Math.floor((camPos.x + fx) * 0.5);
            int my = (int) Math.floor((camPos.y + fy) * 0.5);
            int mz = (int) Math.floor((camPos.z + fz) * 0.5);
            if (!(mx == cx && my == cy && mz == cz)
                    && !(mx == candBlock[i][0] && my == candBlock[i][1] && mz == candBlock[i][2])) {
                mPos.set(mx, my, mz);
                if (level.getBlockState(mPos).isSolidRender(level, mPos)) {
                    intensity *= 0.25f;
                }
            }

            System.arraycopy(candPos[i], 0, LIGHT_WORLD_POS[selected], 0, 4);
            LIGHT_COL[selected][0] = candCol[i][0];
            LIGHT_COL[selected][1] = candCol[i][1];
            LIGHT_COL[selected][2] = candCol[i][2];
            LIGHT_COL[selected][3] = intensity;
            selected++;
        }

        for (int i = selected; i < MAX_LIGHTS; i++) {
            LIGHT_WORLD_POS[i][3] = 0.04f;
            LIGHT_COL[i][3] = 0.0f;
        }
    }

    private static float[] classifyLightColor(BlockState state) {
        String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath().toLowerCase(Locale.ROOT);
        if (id.contains("soul")) {
            return new float[]{0.32f, 0.86f, 1.00f};
        }
        if (id.contains("lava") || id.contains("magma") || id.contains("fire") || id.contains("campfire")) {
            return new float[]{1.00f, 0.44f, 0.14f};
        }
        if (id.contains("torch") || id.contains("lantern") || id.contains("jack_o_lantern") || id.contains("candle")) {
            return new float[]{1.00f, 0.66f, 0.28f};
        }
        if (id.contains("glowstone") || id.contains("shroomlight")) {
            return new float[]{1.00f, 0.78f, 0.42f};
        }
        if (id.contains("sea_lantern") || id.contains("beacon") || id.contains("conduit") || id.contains("end_rod")) {
            return new float[]{0.72f, 0.94f, 1.00f};
        }
        if (id.contains("redstone")) {
            return new float[]{1.00f, 0.20f, 0.14f};
        }
        if (id.contains("amethyst") || id.contains("respawn_anchor") || id.contains("crying_obsidian")) {
            return new float[]{0.76f, 0.42f, 1.00f};
        }
        return new float[]{1.00f, 0.90f, 0.75f};
    }

    private static float[] classifyGroundMaterial(BlockState bs) {
        String id = BuiltInRegistries.BLOCK.getKey(bs.getBlock()).getPath().toLowerCase(Locale.ROOT);
        if (id.contains("water") || id.contains("ice") || id.contains("glass")
                || id.contains("iron_block") || id.contains("gold_block") || id.contains("copper")
                || id.contains("diamond_block") || id.contains("emerald_block") || id.contains("netherite")
                || id.contains("quartz") || id.contains("amethyst") || id.contains("prismarine")) {
            return new float[]{0.24f, 0.50f, 0.65f};
        }
        if (id.contains("snow") || id.contains("polished") || id.contains("smooth")
                || id.contains("concrete") || id.contains("terracotta") || id.contains("calcite")) {
            return new float[]{0.16f, 0.28f, 0.18f};
        }
        return new float[]{0.14f, 0.16f, 0.03f};
    }

    private static void updateEnvironmentColors(ClientLevel level, Vec3 camPos) {
        float tzR, tzG, tzB;
        float thR, thG, thB;
        if (level.dimension() == Level.NETHER) {
            tzR = 0.24f; tzG = 0.07f; tzB = 0.04f;
            thR = 0.52f; thG = 0.16f; thB = 0.08f;
        } else if (level.dimension() == Level.END) {
            tzR = 0.10f; tzG = 0.06f; tzB = 0.16f;
            thR = 0.22f; thG = 0.14f; thB = 0.32f;
        } else {
            Vec3 sky = level.getSkyColor(camPos, 1.0f);
            tzR = (float) sky.x;
            tzG = (float) sky.y;
            tzB = (float) sky.z;

            BlockPos bp = BlockPos.containing(camPos);
            int fogInt = level.getBiome(bp).value().getFogColor();
            float fogR = ((fogInt >> 16) & 0xFF) / 255.0f;
            float fogG = ((fogInt >> 8) & 0xFF) / 255.0f;
            float fogB = (fogInt & 0xFF) / 255.0f;

            float sunSy = (float) Math.cos(level.getSunAngle(1.0f));
            float sunset = Math.max(0.0f, 1.0f - Math.abs(sunSy) * 3.5f);
            float nightScale = Math.max(0.18f, Math.min(1.0f, sunSy + 0.55f));
            thR = Math.min(1.0f, fogR * nightScale + sunset * 0.42f);
            thG = Math.min(1.0f, fogG * nightScale + sunset * 0.18f);
            thB = Math.min(1.0f, fogB * nightScale + sunset * 0.05f);
        }

        SKY_ZENITH[0] = SKY_ZENITH[0] * 0.85f + tzR * 0.15f;
        SKY_ZENITH[1] = SKY_ZENITH[1] * 0.85f + tzG * 0.15f;
        SKY_ZENITH[2] = SKY_ZENITH[2] * 0.85f + tzB * 0.15f;

        SKY_HORIZON[0] = SKY_HORIZON[0] * 0.85f + thR * 0.15f;
        SKY_HORIZON[1] = SKY_HORIZON[1] * 0.85f + thG * 0.15f;
        SKY_HORIZON[2] = SKY_HORIZON[2] * 0.85f + thB * 0.15f;

        float gR = 0.06f, gG = 0.06f, gB = 0.06f, gSpec = 0.04f;
        BlockPos.MutableBlockPos gp = new BlockPos.MutableBlockPos(
                (int) Math.floor(camPos.x), (int) Math.floor(camPos.y) - 1, (int) Math.floor(camPos.z));
        for (int i = 0; i < 4; i++) {
            BlockState bs = level.getBlockState(gp);
            if (!bs.isAir()) {
                float[] mat = classifyGroundMaterial(bs);
                float bounceScale = mat[0];
                float chromaKeep = mat[1];
                gSpec = mat[2];

                int col = bs.getMapColor(level, gp).col;
                if (col != 0) {
                    float sr = ((col >> 16) & 0xFF) / 255.0f;
                    float sg = ((col >> 8) & 0xFF) / 255.0f;
                    float sb = (col & 0xFF) / 255.0f;
                    float lr = sr * sr;
                    float lg = sg * sg;
                    float lb = sb * sb;
                    float luma = lr * 0.299f + lg * 0.587f + lb * 0.114f;
                    lr = luma + (lr - luma) * chromaKeep;
                    lg = luma + (lg - luma) * chromaKeep;
                    lb = luma + (lb - luma) * chromaKeep;
                    float brightness = Math.max(0.18f, level.getMaxLocalRawBrightness(gp.above()) / 15.0f);
                    float scale = bounceScale * brightness;
                    gR = Math.max(0.02f, Math.min(0.22f, lr * scale));
                    gG = Math.max(0.02f, Math.min(0.22f, lg * scale));
                    gB = Math.max(0.02f, Math.min(0.22f, lb * scale));
                }
                break;
            }
            gp.move(0, -1, 0);
        }

        GROUND_COL[0] = GROUND_COL[0] * 0.85f + gR * 0.15f;
        GROUND_COL[1] = GROUND_COL[1] * 0.85f + gG * 0.15f;
        GROUND_COL[2] = GROUND_COL[2] * 0.85f + gB * 0.15f;
        GROUND_COL[3] = GROUND_COL[3] * 0.85f + gSpec * 0.15f;
    }

    private static void updateDirectionalProbe(ClientLevel level, Vec3 camPos) {
        float dayFactor;
        if (level.dimension() == Level.NETHER || level.dimension() == Level.END) {
            dayFactor = 0.55f;
        } else {
            float sunSy = (float) Math.cos(level.getSunAngle(1.0f));
            dayFactor = Math.max(0.28f, Math.min(1.0f, sunSy + 0.62f));
        }

        int bx = (int) Math.floor(camPos.x);
        int by = (int) Math.floor(camPos.y);
        int bz = (int) Math.floor(camPos.z);
        int[] steps = {1, 2, 3, 5};
        BlockPos.MutableBlockPos probePos = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos airPos = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos hitPos = new BlockPos.MutableBlockPos();

        for (int d = 0; d < 6; d++) {
            int dx = CARDINAL_DIRS[d][0];
            int dy = CARDINAL_DIRS[d][1];
            int dz = CARDINAL_DIRS[d][2];
            airPos.set(bx, by, bz);
            BlockState hitState = null;

            for (int dist : steps) {
                int x = bx + dx * dist;
                int y = by + dy * dist;
                int z = bz + dz * dist;
                if (y < level.getMinBuildHeight() || y >= level.getMaxBuildHeight()) {
                    break;
                }
                probePos.set(x, y, z);
                BlockState bs = level.getBlockState(probePos);
                if (bs.isSolidRender(level, probePos)) {
                    hitState = bs;
                    hitPos.set(x, y, z);
                    break;
                }
                airPos.set(x, y, z);
            }

            float skyL = level.getBrightness(LightLayer.SKY, airPos) / 15.0f;
            float blkL = level.getBrightness(LightLayer.BLOCK, airPos) / 15.0f;
            float br = blkL * 0.95f;
            float bg = blkL * 0.78f;
            float bb = blkL * 0.55f;

            float tr, tg, tb;
            if (hitState == null) {
                if (d == 2) {
                    float w = 0.14f + 0.88f * skyL * dayFactor;
                    tr = SKY_ZENITH[0] * w + br * 0.45f;
                    tg = SKY_ZENITH[1] * w + bg * 0.45f;
                    tb = SKY_ZENITH[2] * w + bb * 0.45f;
                } else if (d == 3) {
                    float bounce = Math.max(skyL * dayFactor, blkL);
                    tr = GROUND_COL[0] * 2.2f + 0.18f * bounce + br * 0.35f;
                    tg = GROUND_COL[1] * 2.2f + 0.18f * bounce + bg * 0.35f;
                    tb = GROUND_COL[2] * 2.2f + 0.18f * bounce + bb * 0.35f;
                } else {
                    float w = 0.14f + 0.82f * skyL * dayFactor;
                    tr = SKY_HORIZON[0] * w + br * 0.55f;
                    tg = SKY_HORIZON[1] * w + bg * 0.55f;
                    tb = SKY_HORIZON[2] * w + bb * 0.55f;
                }
            } else {
                int col = hitState.getMapColor(level, hitPos).col;
                float sr = 0.62f, sg = 0.62f, sb = 0.64f;
                if (col != 0) {
                    sr = ((col >> 16) & 0xFF) / 255.0f;
                    sg = ((col >> 8) & 0xFF) / 255.0f;
                    sb = (col & 0xFF) / 255.0f;
                    float luma = sr * 0.299f + sg * 0.587f + sb * 0.114f;
                    sr = luma + (sr - luma) * 0.40f;
                    sg = luma + (sg - luma) * 0.40f;
                    sb = luma + (sb - luma) * 0.40f;
                }
                int emit = level.getLightEmission(hitPos);
                if (emit >= 4) {
                    float[] lc = classifyLightColor(hitState);
                    float blend = Math.min(0.85f, 0.35f + (emit / 15.0f) * 0.50f);
                    tr = sr * (1.0f - blend) + lc[0] * 1.15f * blend;
                    tg = sg * (1.0f - blend) + lc[1] * 1.15f * blend;
                    tb = sb * (1.0f - blend) + lc[2] * 1.15f * blend;
                } else {
                    float vis = Math.max(0.12f, Math.max(skyL * dayFactor * 0.95f, blkL * 1.10f));
                    tr = sr * vis + br * 0.38f;
                    tg = sg * vis + bg * 0.38f;
                    tb = sb * vis + bb * 0.38f;
                }
            }

            tr = Math.max(0.06f, Math.min(1.35f, tr));
            tg = Math.max(0.06f, Math.min(1.35f, tg));
            tb = Math.max(0.06f, Math.min(1.35f, tb));

            PROBE_WORLD[d][0] = PROBE_WORLD[d][0] * 0.82f + tr * 0.18f;
            PROBE_WORLD[d][1] = PROBE_WORLD[d][1] * 0.82f + tg * 0.18f;
            PROBE_WORLD[d][2] = PROBE_WORLD[d][2] * 0.82f + tb * 0.18f;
        }
    }

    private static void projectWorldDir(float wx, float wy, float wz, float[] out) {
        float ax = wx * wx;
        float ay = wy * wy;
        float az = wz * wz;
        float[] px = wx >= 0.0f ? PROBE_WORLD[0] : PROBE_WORLD[1];
        float[] py = wy >= 0.0f ? PROBE_WORLD[2] : PROBE_WORLD[3];
        float[] pz = wz >= 0.0f ? PROBE_WORLD[4] : PROBE_WORLD[5];
        out[0] = px[0] * ax + py[0] * ay + pz[0] * az;
        out[1] = px[1] * ax + py[1] * ay + pz[1] * az;
        out[2] = px[2] * ax + py[2] * ay + pz[2] * az;
    }
}

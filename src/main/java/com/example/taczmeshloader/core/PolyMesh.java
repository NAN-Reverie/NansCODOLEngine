package com.example.taczmeshloader.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.*;
import net.minecraft.client.renderer.texture.OverlayTexture;
import org.joml.Matrix3f;
import org.joml.Matrix4f;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * poly_mesh の 1 描画ユニット（ライトレベル・キャッシュ対応 VBO 版）。
 *
 * <h3>シェーダー切り替え時の影反転バグ修正</h3>
 * Oculus がシェーダーパックを ON/OFF すると、シャドウパスの有無や
 * 法線変換行列の期待値が変わるため、古いライトレベルで焼き込んだ
 * VBO がそのまま残ると影の表示が反転する。
 *
 * 修正: {@link #invalidateVboCache()} を用意し、シェーダー状態が変わった
 * フレームで全 VBO キャッシュを破棄する。呼び出しは {@link PolyMeshModel}
 * 経由で行われ、{@link com.example.taczmeshloader.render.ShaderStateTracker}
 * がフレーム開始時に差分を検知して通知する。
 */
public class PolyMesh {

    // =========================================================
    // ▼ 描画設定トグル ▼
    // =========================================================
    private static final boolean FLIP_MODEL_X    = false;
    private static final boolean FLIP_MODEL_Y    = true;
    private static final boolean FLIP_UV_V       = true;
    private static final boolean FORCE_FLAT_SHADING = true;
    private static final boolean INVERT_FLAT_NORMAL = false;
    // =========================================================

    // ---- ライトレベルごとのVBOキャッシュ（最大8個） ----
    private final Map<Integer, VertexBuffer> vboCache = new LinkedHashMap<Integer, VertexBuffer>(8, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Integer, VertexBuffer> eldest) {
            if (size() > 8) {
                if (eldest.getValue() != null) eldest.getValue().close();
                // 破棄したことを PolyMeshModel に知らせる（知らせないと、PolyMeshModel は
                // このライト値を「アップロード済み」と思い込んだまま VBO 描画を選び、
                // drawVBO() が空振りしてメッシュが消える）
                if (evictionListener != null) evictionListener.accept(eldest.getKey());
                return true;
            }
            return false;
        }
    };

    /** LRU により VBO が破棄されたときに、そのライト値を受け取るリスナー（PolyMeshModel が登録） */
    private java.util.function.IntConsumer evictionListener = null;

    public void setEvictionListener(java.util.function.IntConsumer listener) {
        this.evictionListener = listener;
    }

    // ---- フォールバック用ベイク済み配列 ----
    private final float[] bakedX, bakedY, bakedZ;
    private final float[] bakedNX, bakedNY, bakedNZ;
    private final float[] bakedU, bakedV;
    private final int vertexCount;

    // ---- CODOL 特效扩展属性 (render_mode / scroll_uv / uv_rect / pulse / halo / overlay_layer / fresnel_fade / base_alpha) ----
    private final boolean additiveMode;
    private final boolean fresnelFade;
    private final float baseAlpha;
    private final float scrollU, scrollV;
    private final boolean hasUvRect;
    private final float rectU0, rectV0, rectDU, rectDV;
    private final float pulseSpeed, pulseMinAlpha, pulseMaxAlpha;
    private final float haloExpand, haloAlpha;
    private final boolean hasOverlayLayer;
    private final float ovScrollU, ovScrollV, ovAlpha;
    private final boolean ovHasRect;
    private final float ovRectU0, ovRectV0, ovRectDU, ovRectDV;
    private static final long START_NANOS = System.nanoTime();

    public boolean isAdditiveMode() { return additiveMode; }
    public boolean isFresnelFade() { return fresnelFade; }
    public float getBaseAlpha() { return baseAlpha; }
    public boolean hasOverlayLayer() { return hasOverlayLayer; }

    public PolyMesh(JsonObject meshObj, float texWidth, float texHeight, float[] absPivot) {
        float pivotX = absPivot[0], pivotY = absPivot[1], pivotZ = absPivot[2];

        boolean normalizedUvs = meshObj.has("normalized_uvs") && meshObj.get("normalized_uvs").getAsBoolean();
        float[][] positions = parse2DArray(meshObj.getAsJsonArray("positions"), 3);
        float[][] normals   = parse2DArray(meshObj.getAsJsonArray("normals"), 3);
        float[][] uvs       = parse2DArray(meshObj.getAsJsonArray("uvs"), 2);
        int[][][] polys     = parse3DArray(meshObj.getAsJsonArray("polys"));

        int totalVerts = 0;
        for (int[][] poly : polys) {
            if (poly.length >= 3) totalVerts += (poly.length == 3) ? 4 : poly.length;
        }
        this.vertexCount = totalVerts;
        this.bakedX  = new float[totalVerts]; this.bakedY  = new float[totalVerts]; this.bakedZ  = new float[totalVerts];
        this.bakedNX = new float[totalVerts]; this.bakedNY = new float[totalVerts]; this.bakedNZ = new float[totalVerts];
        this.bakedU  = new float[totalVerts]; this.bakedV  = new float[totalVerts];

        this.additiveMode = meshObj.has("render_mode") && "additive".equalsIgnoreCase(meshObj.get("render_mode").getAsString());
        this.fresnelFade = meshObj.has("fresnel_fade") && meshObj.get("fresnel_fade").getAsBoolean();
        if (meshObj.has("base_alpha")) {
            float ba = meshObj.get("base_alpha").getAsFloat();
            this.baseAlpha = Math.max(0.02f, Math.min(1.0f, ba));
        } else {
            this.baseAlpha = 1.0f;
        }
        if (meshObj.has("scroll_uv")) {
            JsonArray su = meshObj.getAsJsonArray("scroll_uv");
            this.scrollU = su.size() > 0 ? su.get(0).getAsFloat() : 0.0f;
            this.scrollV = su.size() > 1 ? su.get(1).getAsFloat() : 0.0f;
        } else {
            this.scrollU = 0.0f;
            this.scrollV = 0.0f;
        }
        if (meshObj.has("uv_rect")) {
            JsonArray ur = meshObj.getAsJsonArray("uv_rect");
            if (ur.size() >= 4 && ur.get(2).getAsFloat() > 1e-6f && ur.get(3).getAsFloat() > 1e-6f) {
                this.hasUvRect = true;
                this.rectU0 = ur.get(0).getAsFloat();
                float v0Raw = ur.get(1).getAsFloat();
                this.rectDU = ur.get(2).getAsFloat();
                this.rectDV = ur.get(3).getAsFloat();
                this.rectV0 = FLIP_UV_V ? (1.0f - (v0Raw + this.rectDV)) : v0Raw;
            } else {
                this.hasUvRect = false;
                this.rectU0 = 0; this.rectV0 = 0; this.rectDU = 1; this.rectDV = 1;
            }
        } else {
            this.hasUvRect = false;
            this.rectU0 = 0; this.rectV0 = 0; this.rectDU = 1; this.rectDV = 1;
        }
        if (meshObj.has("pulse")) {
            JsonArray pu = meshObj.getAsJsonArray("pulse");
            this.pulseSpeed = pu.size() > 0 ? pu.get(0).getAsFloat() : 0.0f;
            this.pulseMinAlpha = pu.size() > 1 ? pu.get(1).getAsFloat() : 0.4f;
            this.pulseMaxAlpha = pu.size() > 2 ? pu.get(2).getAsFloat() : 1.0f;
        } else {
            this.pulseSpeed = 0.0f;
            this.pulseMinAlpha = 1.0f;
            this.pulseMaxAlpha = 1.0f;
        }
        if (meshObj.has("halo")) {
            JsonArray ha = meshObj.getAsJsonArray("halo");
            this.haloExpand = ha.size() > 0 ? ha.get(0).getAsFloat() : 0.0f;
            this.haloAlpha = ha.size() > 1 ? ha.get(1).getAsFloat() : 0.0f;
        } else {
            this.haloExpand = 0.0f;
            this.haloAlpha = 0.0f;
        }
        if (meshObj.has("overlay_layer") && meshObj.get("overlay_layer").isJsonObject()) {
            JsonObject ov = meshObj.getAsJsonObject("overlay_layer");
            this.hasOverlayLayer = true;
            if (ov.has("scroll_uv")) {
                JsonArray osu = ov.getAsJsonArray("scroll_uv");
                this.ovScrollU = osu.size() > 0 ? osu.get(0).getAsFloat() : 0.0f;
                this.ovScrollV = osu.size() > 1 ? osu.get(1).getAsFloat() : 0.0f;
            } else {
                this.ovScrollU = 0.0f;
                this.ovScrollV = 0.0f;
            }
            this.ovAlpha = ov.has("alpha") ? ov.get("alpha").getAsFloat() : 0.72f;
            if (ov.has("uv_rect")) {
                JsonArray our = ov.getAsJsonArray("uv_rect");
                if (our.size() >= 4 && our.get(2).getAsFloat() > 1e-6f && our.get(3).getAsFloat() > 1e-6f) {
                    this.ovHasRect = true;
                    this.ovRectU0 = our.get(0).getAsFloat();
                    float ovV0Raw = our.get(1).getAsFloat();
                    this.ovRectDU = our.get(2).getAsFloat();
                    this.ovRectDV = our.get(3).getAsFloat();
                    this.ovRectV0 = FLIP_UV_V ? (1.0f - (ovV0Raw + this.ovRectDV)) : ovV0Raw;
                } else {
                    this.ovHasRect = false;
                    this.ovRectU0 = 0; this.ovRectV0 = 0; this.ovRectDU = 1; this.ovRectDV = 1;
                }
            } else {
                this.ovHasRect = false;
                this.ovRectU0 = 0; this.ovRectV0 = 0; this.ovRectDU = 1; this.ovRectDV = 1;
            }
        } else {
            this.hasOverlayLayer = false;
            this.ovScrollU = 0.0f; this.ovScrollV = 0.0f; this.ovAlpha = 0.0f;
            this.ovHasRect = false;
            this.ovRectU0 = 0; this.ovRectV0 = 0; this.ovRectDU = 1; this.ovRectDV = 1;
        }

        // 【面の向きの自動判定】頂点の並び順から計算した面の向き（外積）が、外向きか内向きかは、
        // モデル（書き出し方）によって逆になることがある。TML は「外積は内向き」という前提で
        // 描いている（描画時に反転して外向きにする）ため、外積が外向きのモデル（LR のモデルなど）では
        // 明るい面と暗い面が逆になっていた。そこで、メッシュの中心から見て各面が外を向いているかを
        // 多数決で判定し、外積が外向きのメッシュは向きを反転して前提にそろえる。
        boolean flipFlat = false;
        if (FORCE_FLAT_SHADING) {
            double cx = 0, cy = 0, cz = 0;
            int cnt = 0;
            for (int[][] poly : polys) {
                if (poly.length < 3) continue;
                for (int[] vi : poly) {
                    float[] pp = positions[vi[0]];
                    cx += pp[0]; cy += pp[1]; cz += pp[2]; cnt++;
                }
            }
            if (cnt > 0) {
                cx /= cnt; cy /= cnt; cz /= cnt;
                int outward = 0, inward = 0;
                for (int[][] poly : polys) {
                    if (poly.length < 3) continue;
                    float[] a = positions[poly[0][0]], b = positions[poly[1][0]], c = positions[poly[2][0]];
                    float ux = b[0]-a[0], uy = b[1]-a[1], uz = b[2]-a[2];
                    float vx = c[0]-a[0], vy = c[1]-a[1], vz = c[2]-a[2];
                    double nx = INVERT_FLAT_NORMAL ? vy*uz-vz*uy : uy*vz-uz*vy;
                    double ny = INVERT_FLAT_NORMAL ? vz*ux-vx*uz : uz*vx-ux*vz;
                    double nz = INVERT_FLAT_NORMAL ? vx*uy-vy*ux : ux*vy-uy*vx;
                    double fx = 0, fy = 0, fz = 0;
                    for (int[] vi : poly) {
                        float[] pp = positions[vi[0]];
                        fx += pp[0]; fy += pp[1]; fz += pp[2];
                    }
                    fx /= poly.length; fy /= poly.length; fz /= poly.length;
                    double d = nx * (fx - cx) + ny * (fy - cy) + nz * (fz - cz);
                    if (d > 0) outward++;
                    else if (d < 0) inward++;
                }
                // はっきり外向きが多いときだけ反転する（形が複雑で判定があいまいなメッシュは、従来通りにする）
                flipFlat = outward > inward * 1.5;
            }
        }

        int vIdx = 0;
        for (int[][] poly : polys) {
            if (poly.length < 3) continue;
            float faceNx = 0, faceNy = 0, faceNz = 0;
            if (FORCE_FLAT_SHADING) {
                float[] v0 = positions[poly[0][0]], v1 = positions[poly[1][0]], v2 = positions[poly[2][0]];
                float ux = v1[0]-v0[0], uy = v1[1]-v0[1], uz = v1[2]-v0[2];
                float vx = v2[0]-v0[0], vy = v2[1]-v0[1], vz = v2[2]-v0[2];
                faceNx = INVERT_FLAT_NORMAL ? vy*uz-vz*uy : uy*vz-uz*vy;
                faceNy = INVERT_FLAT_NORMAL ? vz*ux-vx*uz : uz*vx-ux*vz;
                faceNz = INVERT_FLAT_NORMAL ? vx*uy-vy*ux : ux*vy-uy*vx;
                float len = (float)Math.sqrt(faceNx*faceNx + faceNy*faceNy + faceNz*faceNz);
                if (len > 1e-6f) { faceNx/=len; faceNy/=len; faceNz/=len; }
                if (flipFlat) { faceNx = -faceNx; faceNy = -faceNy; faceNz = -faceNz; }
            }
            int drawCount = (poly.length == 3) ? 4 : poly.length;
            for (int i = 0; i < drawCount; i++) {
                int srcIdx = (poly.length == 3 && i == 3) ? 2 : i;
                int[] vi = poly[srcIdx];
                float[] pos = positions[vi[0]]; float[] uv = uvs[vi[2]];
                bakedX[vIdx] = (FLIP_MODEL_X ? -(pos[0]-pivotX) : (pos[0]-pivotX)) / 16.0f;
                bakedY[vIdx] = (FLIP_MODEL_Y ? -(pos[1]-pivotY) : (pos[1]-pivotY)) / 16.0f;
                bakedZ[vIdx] = (pos[2]-pivotZ) / 16.0f;
                if (FORCE_FLAT_SHADING) {
                    float fnx = FLIP_MODEL_X ? -faceNx : faceNx;
                    float fny = FLIP_MODEL_Y ? -faceNy : faceNy;
                    float fnz = faceNz;
                    if (normals.length > 0 && vi[1] >= 0 && vi[1] < normals.length) {
                        float[] n = normals[vi[1]];
                        float snx = FLIP_MODEL_X ? -n[0] : n[0];
                        float sny = FLIP_MODEL_Y ? -n[1] : n[1];
                        float snz = n[2];
                        float len2 = snx * snx + sny * sny + snz * snz;
                        if (len2 > 1.0e-8f) {
                            float inv = (float) (1.0 / Math.sqrt(len2));
                            snx *= inv; sny *= inv; snz *= inv;
                            if (snx * fnx + sny * fny + snz * fnz < 0.0f) {
                                snx = -snx; sny = -sny; snz = -snz;
                            }
                            bakedNX[vIdx] = snx; bakedNY[vIdx] = sny; bakedNZ[vIdx] = snz;
                        } else {
                            bakedNX[vIdx] = fnx; bakedNY[vIdx] = fny; bakedNZ[vIdx] = fnz;
                        }
                    } else {
                        bakedNX[vIdx] = fnx; bakedNY[vIdx] = fny; bakedNZ[vIdx] = fnz;
                    }
                } else {
                    float[] n = normals[vi[1]];
                    bakedNX[vIdx] = FLIP_MODEL_X ? -n[0] : n[0]; bakedNY[vIdx] = FLIP_MODEL_Y ? -n[1] : n[1]; bakedNZ[vIdx] = n[2];
                }
                bakedU[vIdx] = normalizedUvs ? uv[0] : (uv[0]/texWidth);
                float v = normalizedUvs ? uv[1] : (uv[1]/texHeight);
                bakedV[vIdx] = FLIP_UV_V ? 1.0f - v : v;
                vIdx++;
            }
        }
    }

    // =========================================================================
    // VBO 管理
    // =========================================================================

    public void ensureUploaded(int packedLight) {
        if (vertexCount == 0 || vboCache.containsKey(packedLight)) return;

        VertexBuffer vertexBuffer = new VertexBuffer(VertexBuffer.Usage.STATIC);

        BufferBuilder builder = Tesselator.getInstance().begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.NEW_ENTITY);

        for (int i = 0; i < vertexCount; i++) {
            builder.addVertex(bakedX[i], bakedY[i], bakedZ[i])
                    .setColor(1f, 1f, 1f, 1f)
                    .setUv(bakedU[i], bakedV[i])
                    .setOverlay(OverlayTexture.NO_OVERLAY)
                    .setLight(packedLight) // 要求されたライトレベルを焼き付ける
                    .setNormal(-bakedNX[i], -bakedNY[i], -bakedNZ[i]); // 通常描画と同じく反転して外向きにする
        }

        vertexBuffer.bind();
        vertexBuffer.upload(builder.buildOrThrow());
        VertexBuffer.unbind();

        vboCache.put(packedLight, vertexBuffer);
    }

    public void drawVBO(Matrix4f posePose, int packedLight) {
        VertexBuffer vbo = vboCache.get(packedLight);
        if (vbo == null) return;
        com.example.taczmeshloader.render.RenderStats.vboDraws[com.example.taczmeshloader.render.RenderStats.pass()]++;

        // MC 1.21.1: drawWithShader の第1引数は ModelView行列（ビュー変換込み）が必要。
        // poseStack.last().pose() はモデル変換のみのため、
        // RenderSystem.getModelViewMatrix()（カメラビュー行列）と合成してから渡す。
        Matrix4f modelView = new Matrix4f(RenderSystem.getModelViewMatrix()).mul(posePose);

        vbo.bind();
        vbo.drawWithShader(modelView, RenderSystem.getProjectionMatrix(), RenderSystem.getShader());
        VertexBuffer.unbind();
    }

    public boolean isVboReady(int packedLight) { return vboCache.containsKey(packedLight); }
    public int getVertexCount() { return vertexCount; }

    /**
     * シェーダー状態変化時に VBO キャッシュを全破棄する。
     *
     * Oculus がシェーダーパックを切り替えると、シャドウパスの有無や
     * 法線行列の扱いが変わる。古い VBO には以前の状態で焼き込んだ
     * ライト値・法線が残っているため、そのまま使うと影が反転する。
     * キャッシュを破棄して次フレームで再アップロードさせることで解決する。
     */
    public void invalidateVboCache() {
        for (VertexBuffer vbo : vboCache.values()) {
            if (vbo != null) vbo.close();
        }
        vboCache.clear();        com.example.taczmeshloader.compat.ar.ARCompat.invalidate(arHandle);
    }

    public void close() {
        for (VertexBuffer vbo : vboCache.values()) {
            if (vbo != null) { vbo.close(); }
        }
        vboCache.clear();        com.example.taczmeshloader.compat.ar.ARCompat.invalidate(arHandle);
        arHandle = null;
    }

    // =========================================================================
    // フォールバック: VertexConsumer パス
    // =========================================================================

    // =========================================================================
    // 【AR 対応】Accelerated Rendering 経由の描画（Forge 1.20.1 版からの移植）
    // =========================================================================

    /** AR 用の描画ハンドル（AR が入っていて、実際に使われたときに初めて作る） */
    private Object arHandle = null;

    /**
     * 描画先が AR に加速されたバッファなら、このメッシュを AR 経由で描く。
     * AR はメッシュの形を GPU 側に保存しておき、毎フレームは位置・明るさだけを渡すため、
     * 通常描画の流れのまま VBO に近い軽さになる。
     *
     * @return AR で描けたら true。false のときは呼び出し側が通常描画（compileConsumer）で描く
     */
    public boolean renderAccelerated(PoseStack.Pose pose, VertexConsumer consumer,
                                     int lightmap, int overlay,
                                     float red, float green, float blue, float alpha) {
        if (vertexCount == 0) return false;
        // TacZ が AR を一時停止している間（スコープのステンシル処理など）は使わない
        if (!com.tacz.guns.compat.ar.ARCompat.shouldAccelerate()) return false;
        if (!com.example.taczmeshloader.compat.ar.ARCompat.isAccelerated(consumer)) return false;
        if (arHandle == null) {
            arHandle = com.example.taczmeshloader.compat.ar.ARCompat.createRenderer(this);
            if (arHandle == null) return false;
        }
        final int color = ((int) (alpha * 255.0f) << 24) | ((int) (red * 255.0f) << 16)
                | ((int) (green * 255.0f) << 8) | (int) (blue * 255.0f);
        boolean drawn = com.example.taczmeshloader.compat.ar.ARCompat.render(
                arHandle, consumer, pose.pose(), pose.normal(), lightmap, overlay, color);
        if (drawn) com.example.taczmeshloader.render.RenderStats.arMeshDraws[com.example.taczmeshloader.render.RenderStats.pass()]++;
        return drawn;
    }

    /**
     * 【AR 用】AR に保存してもらうメッシュの形を書き込む（ローカル座標のまま・1 回だけ呼ばれる）。
     *
     * <p>ここだけは高速版（1 回の呼び出しで全データを渡す方式）を使わず、1 項目ずつ渡す
     * 昔ながらの方式で書く。AR のメッシュ収集処理は、高速版の方式で書かれると最後の
     * 「まとめ」処理で空の頂点が 1 つ余分に追加されてしまい、頂点の数がずれるため。</p>
     */
    public void compileForAcceleratedMesh(VertexConsumer consumer, int overlay) {
        for (int i = 0; i < vertexCount; i++) {
            consumer.addVertex(bakedX[i], bakedY[i], bakedZ[i])
                    .setColor(1.0f, 1.0f, 1.0f, 1.0f)
                    .setUv(bakedU[i], bakedV[i])
                    .setOverlay(overlay)
                    .setLight(0)
                    .setNormal(-bakedNX[i], -bakedNY[i], -bakedNZ[i]);
        }
    }

    private float[] lodPackedCache = null;
    private int lodVertexCount = -1;
    private static boolean renderLowPolyLod = false;

    public static void setRenderLowPolyLod(boolean lod) {
        renderLowPolyLod = lod;
    }

    private void ensureLodBuilt() {
        if (lodVertexCount >= 0) return;
        final float[] p = packed();
        final int quadCount = vertexCount / 4;
        if (quadCount <= 64) {
            lodPackedCache = p;
            lodVertexCount = vertexCount;
            return;
        }

        // Compute mesh AABB and per-quad normalized average normal
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, minZ = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
        for (int i = 0; i < vertexCount; i++) {
            int o = i * STRIDE;
            float x = p[o], y = p[o + 1], z = p[o + 2];
            if (x < minX) minX = x; if (x > maxX) maxX = x;
            if (y < minY) minY = y; if (y > maxY) maxY = y;
            if (z < minZ) minZ = z; if (z > maxZ) maxZ = z;
        }
        float dxBox = maxX - minX, dyBox = maxY - minY, dzBox = maxZ - minZ;
        float diag = (float) Math.sqrt(dxBox * dxBox + dyBox * dyBox + dzBox * dzBox);
        if (diag < 1.0e-5f) {
            lodPackedCache = p;
            lodVertexCount = vertexCount;
            return;
        }

        final float[] qnx = new float[quadCount];
        final float[] qny = new float[quadCount];
        final float[] qnz = new float[quadCount];
        for (int q = 0; q < quadCount; q++) {
            int o0 = (q * 4) * STRIDE;
            int o1 = o0 + STRIDE;
            int o2 = o1 + STRIDE;
            int o3 = o2 + STRIDE;
            float nx = p[o0 + 5] + p[o1 + 5] + p[o2 + 5] + p[o3 + 5];
            float ny = p[o0 + 6] + p[o1 + 6] + p[o2 + 6] + p[o3 + 6];
            float nz = p[o0 + 7] + p[o1 + 7] + p[o2 + 7] + p[o3 + 7];
            float nLen = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (nLen >= 1.0e-5f) {
                float inv = 1.0f / nLen;
                qnx[q] = nx * inv;
                qny[q] = ny * inv;
                qnz[q] = nz * inv;
            }
            // If nLen < 1e-5f, leave (0,0,0) so it is treated as double-sided and never skipped
        }

        // 14 exterior orthographic views: 6 cardinal axes (128x128) + 8 octant diagonals (96x96)
        final float s = (float) (1.0 / Math.sqrt(3.0));
        final float[][] views = {
            { 1f,  0f,  0f, 128f}, {-1f,  0f,  0f, 128f},
            { 0f,  1f,  0f, 128f}, { 0f, -1f,  0f, 128f},
            { 0f,  0f,  1f, 128f}, { 0f,  0f, -1f, 128f},
            {  s,   s,   s,  96f}, {  s,   s,  -s,  96f},
            {  s,  -s,   s,  96f}, {  s,  -s,  -s,  96f},
            { -s,   s,   s,  96f}, { -s,   s,  -s,  96f},
            { -s,  -s,   s,  96f}, { -s,  -s,  -s,  96f}
        };

        final float[] zBuf = new float[128 * 128];
        final boolean[] visible = new boolean[quadCount];
        final float[] vu = new float[vertexCount];
        final float[] vv = new float[vertexCount];
        final float[] vd = new float[vertexCount];
        final float eps = Math.max(0.004f, diag * 0.008f);

        for (float[] view : views) {
            float dx = view[0], dy = view[1], dz = view[2];
            int res = (int) view[3];

            // Orthonormal basis (U, V, D)
            float hx = (Math.abs(dy) < 0.9f) ? 0f : 1f;
            float hy = (Math.abs(dy) < 0.9f) ? 1f : 0f;
            float hz = 0f;
            float ux = hy * dz - hz * dy;
            float uy = hz * dx - hx * dz;
            float uz = hx * dy - hy * dx;
            float uLen = (float) Math.sqrt(ux * ux + uy * uy + uz * uz);
            if (uLen < 1.0e-6f) continue;
            ux /= uLen; uy /= uLen; uz /= uLen;

            float vx = dy * uz - dz * uy;
            float vy = dz * ux - dx * uz;
            float vz = dx * uy - dy * ux;

            float minU = Float.MAX_VALUE, maxU = -Float.MAX_VALUE;
            float minV = Float.MAX_VALUE, maxV = -Float.MAX_VALUE;
            for (int i = 0; i < vertexCount; i++) {
                int o = i * STRIDE;
                float x = p[o], y = p[o + 1], z = p[o + 2];
                float pu = x * ux + y * uy + z * uz;
                float pv = x * vx + y * vy + z * vz;
                float pd = x * dx + y * dy + z * dz;
                vu[i] = pu;
                vv[i] = pv;
                vd[i] = pd;
                if (pu < minU) minU = pu; if (pu > maxU) maxU = pu;
                if (pv < minV) minV = pv; if (pv > maxV) maxV = pv;
            }

            float scaleU = (res - 3) / Math.max(maxU - minU, 1.0e-4f);
            float scaleV = (res - 3) / Math.max(maxV - minV, 1.0e-4f);
            for (int i = 0; i < vertexCount; i++) {
                vu[i] = 1.0f + (vu[i] - minU) * scaleU;
                vv[i] = 1.0f + (vv[i] - minV) * scaleV;
            }

            int bufLen = res * res;
            java.util.Arrays.fill(zBuf, 0, bufLen, -Float.MAX_VALUE);

            // Pass 1: Depth prepass
            for (int q = 0; q < quadCount; q++) {
                float nd = qnx[q] * dx + qny[q] * dy + qnz[q] * dz;
                if (nd < -0.15f) continue;
                int v0 = q * 4;
                rasterizeTriDepth(zBuf, res, vu, vv, vd, v0, v0 + 1, v0 + 2);
                rasterizeTriDepth(zBuf, res, vu, vv, vd, v0, v0 + 2, v0 + 3);
            }

            // Pass 2: Outer-shell visibility test
            for (int q = 0; q < quadCount; q++) {
                if (visible[q]) continue;
                float nd = qnx[q] * dx + qny[q] * dy + qnz[q] * dz;
                if (nd < -0.15f) continue;
                int v0 = q * 4;
                if (isTriVisible(zBuf, res, vu, vv, vd, v0, v0 + 1, v0 + 2, eps)
                        || isTriVisible(zBuf, res, vu, vv, vd, v0, v0 + 2, v0 + 3, eps)) {
                    visible[q] = true;
                }
            }
        }

        int selCount = 0;
        for (int q = 0; q < quadCount; q++) {
            if (visible[q]) selCount++;
        }
        if (selCount == 0 || selCount >= quadCount) {
            lodPackedCache = p;
            lodVertexCount = vertexCount;
            return;
        }

        int quadStride = 4 * STRIDE;
        float[] lod = new float[selCount * quadStride];
        int outIdx = 0;
        for (int q = 0; q < quadCount; q++) {
            if (visible[q]) {
                System.arraycopy(p, q * quadStride, lod, outIdx * quadStride, quadStride);
                outIdx++;
            }
        }
        lodPackedCache = lod;
        lodVertexCount = selCount * 4;
    }

    private static void stampDepth(float[] zBuf, int res, float u, float v, float z) {
        int ix = Math.max(0, Math.min(res - 1, Math.round(u)));
        int iy = Math.max(0, Math.min(res - 1, Math.round(v)));
        int idx = iy * res + ix;
        if (z > zBuf[idx]) {
            zBuf[idx] = z;
        }
    }

    private static boolean testDepth(float[] zBuf, int res, float u, float v, float z, float eps) {
        int ix = Math.max(0, Math.min(res - 1, Math.round(u)));
        int iy = Math.max(0, Math.min(res - 1, Math.round(v)));
        return z >= zBuf[iy * res + ix] - eps;
    }

    private static void rasterizeTriDepth(float[] zBuf, int res,
                                          float[] vu, float[] vv, float[] vd,
                                          int i0, int i1, int i2) {
        float x0 = vu[i0], y0 = vv[i0], z0 = vd[i0];
        float x1 = vu[i1], y1 = vv[i1], z1 = vd[i1];
        float x2 = vu[i2], y2 = vv[i2], z2 = vd[i2];

        stampDepth(zBuf, res, x0, y0, z0);
        stampDepth(zBuf, res, x1, y1, z1);
        stampDepth(zBuf, res, x2, y2, z2);
        stampDepth(zBuf, res, (x0 + x1 + x2) / 3.0f, (y0 + y1 + y2) / 3.0f, (z0 + z1 + z2) / 3.0f);

        float area = (x1 - x0) * (y2 - y0) - (x2 - x0) * (y1 - y0);
        if (Math.abs(area) < 1.0e-4f) return;
        float invArea = 1.0f / area;

        int minIx = Math.max(0, (int) Math.floor(Math.min(x0, Math.min(x1, x2))));
        int maxIx = Math.min(res - 1, (int) Math.ceil(Math.max(x0, Math.max(x1, x2))));
        int minIy = Math.max(0, (int) Math.floor(Math.min(y0, Math.min(y1, y2))));
        int maxIy = Math.min(res - 1, (int) Math.ceil(Math.max(y0, Math.max(y1, y2))));

        for (int iy = minIy; iy <= maxIy; iy++) {
            float py = iy + 0.5f;
            int rowOff = iy * res;
            for (int ix = minIx; ix <= maxIx; ix++) {
                float px = ix + 0.5f;
                float w0 = ((x1 - px) * (y2 - py) - (x2 - px) * (y1 - py)) * invArea;
                float w1 = ((x2 - px) * (y0 - py) - (x0 - px) * (y2 - py)) * invArea;
                float w2 = 1.0f - w0 - w1;
                if (w0 >= -0.02f && w1 >= -0.02f && w2 >= -0.02f) {
                    float z = w0 * z0 + w1 * z1 + w2 * z2;
                    int idx = rowOff + ix;
                    if (z > zBuf[idx]) {
                        zBuf[idx] = z;
                    }
                }
            }
        }
    }

    private static boolean isTriVisible(float[] zBuf, int res,
                                        float[] vu, float[] vv, float[] vd,
                                        int i0, int i1, int i2, float eps) {
        float x0 = vu[i0], y0 = vv[i0], z0 = vd[i0];
        float x1 = vu[i1], y1 = vv[i1], z1 = vd[i1];
        float x2 = vu[i2], y2 = vv[i2], z2 = vd[i2];

        if (testDepth(zBuf, res, x0, y0, z0, eps)) return true;
        if (testDepth(zBuf, res, x1, y1, z1, eps)) return true;
        if (testDepth(zBuf, res, x2, y2, z2, eps)) return true;
        if (testDepth(zBuf, res, (x0 + x1 + x2) / 3.0f, (y0 + y1 + y2) / 3.0f, (z0 + z1 + z2) / 3.0f, eps)) return true;

        float area = (x1 - x0) * (y2 - y0) - (x2 - x0) * (y1 - y0);
        if (Math.abs(area) < 1.0e-4f) return false;
        float invArea = 1.0f / area;

        int minIx = Math.max(0, (int) Math.floor(Math.min(x0, Math.min(x1, x2))));
        int maxIx = Math.min(res - 1, (int) Math.ceil(Math.max(x0, Math.max(x1, x2))));
        int minIy = Math.max(0, (int) Math.floor(Math.min(y0, Math.min(y1, y2))));
        int maxIy = Math.min(res - 1, (int) Math.ceil(Math.max(y0, Math.max(y1, y2))));

        for (int iy = minIy; iy <= maxIy; iy++) {
            float py = iy + 0.5f;
            int rowOff = iy * res;
            for (int ix = minIx; ix <= maxIx; ix++) {
                float px = ix + 0.5f;
                float w0 = ((x1 - px) * (y2 - py) - (x2 - px) * (y1 - py)) * invArea;
                float w1 = ((x2 - px) * (y0 - py) - (x0 - px) * (y2 - py)) * invArea;
                float w2 = 1.0f - w0 - w1;
                if (w0 >= -0.02f && w1 >= -0.02f && w2 >= -0.02f) {
                    float z = w0 * z0 + w1 * z1 + w2 * z2;
                    if (z >= zBuf[rowOff + ix] - eps) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public void compileConsumer(PoseStack.Pose pose, VertexConsumer consumer,
                                int lightmap, int overlay,
                                float red, float green, float blue, float alpha) {
        compileConsumer(pose, consumer, lightmap, overlay, red, green, blue, alpha, renderLowPolyLod);
    }

    public void compileConsumer(PoseStack.Pose pose, VertexConsumer consumer,
                                int lightmap, int overlay,
                                float red, float green, float blue, float alpha, boolean useLod) {
        if (vertexCount == 0) return;
        loadMatrices(pose);
        final float[] p;
        final int vCount;
        if (useLod) {
            ensureLodBuilt();
            p = lodPackedCache;
            vCount = lodVertexCount;
        } else {
            p = packed();
            vCount = vertexCount;
        }
        com.example.taczmeshloader.render.RenderStats.cpuVertices[com.example.taczmeshloader.render.RenderStats.pass()] += vCount;
        float effRed = red;
        float effGreen = green;
        float effBlue = blue;
        float effAlpha = alpha;
        if (additiveMode) {
            effRed = Math.min(1.0f, red * com.example.taczmeshloader.api.TmlDynamicState.getTintR());
            effGreen = Math.min(1.0f, green * com.example.taczmeshloader.api.TmlDynamicState.getTintG());
            effBlue = Math.min(1.0f, blue * com.example.taczmeshloader.api.TmlDynamicState.getTintB());
            effAlpha = Math.min(1.0f, alpha * this.baseAlpha * com.example.taczmeshloader.api.TmlDynamicState.getGlowBoost());
        }
        if (pulseSpeed > 0.0f) {
            double sec = (System.nanoTime() - START_NANOS) * 1.0e-9;
            float wave = (float) (0.5 + 0.5 * Math.sin(sec * pulseSpeed * Math.PI * 2.0));
            effAlpha *= (pulseMinAlpha + (pulseMaxAlpha - pulseMinAlpha) * wave);
        }
        final int color = ((int) (effAlpha * 255.0f) << 24) | ((int) (effRed * 255.0f) << 16)
                | ((int) (effGreen * 255.0f) << 8) | (int) (effBlue * 255.0f);
        float sec = additiveMode
                ? com.example.taczmeshloader.api.TmlDynamicState.getScrollTime()
                : (float) ((System.nanoTime() - START_NANOS) * 1.0e-9);
        float duOff = sec * scrollU;
        float dvOff = sec * scrollV;
        if (scrollU != 0.0f || scrollV != 0.0f) {
            for (int i = 0; i < vCount; i++) {
                emitFastScrolled(consumer, p, i, lightmap, overlay, color, duOff, dvOff, hasUvRect, rectU0, rectV0, rectDU, rectDV);
            }
        } else {
            for (int i = 0; i < vCount; i++) {
                emitFast(consumer, p, i, lightmap, overlay, color);
            }
        }
        if (!useLod && additiveMode && haloExpand > 1.0e-5f && haloAlpha > 1.0e-4f) {
            float hA = Math.min(1.0f, effAlpha * haloAlpha);
            int hCol = ((int) (hA * 255.0f) << 24) | ((int) (effRed * 255.0f) << 16)
                    | ((int) (effGreen * 255.0f) << 8) | (int) (effBlue * 255.0f);
            float expBlock = haloExpand / 16.0f;
            for (int i = 0; i < vCount; i++) {
                emitFastHalo(consumer, p, i, lightmap, overlay, hCol, expBlock, duOff, dvOff);
            }
        }
    }

    public void compileOverlayConsumer(PoseStack.Pose pose, VertexConsumer consumer,
                                       int lightmap, int overlay) {
        compileOverlayConsumer(pose, consumer, lightmap, overlay, renderLowPolyLod);
    }

    public void compileOverlayConsumer(PoseStack.Pose pose, VertexConsumer consumer,
                                       int lightmap, int overlay, boolean useLod) {
        if (!hasOverlayLayer || vertexCount == 0) return;
        loadMatrices(pose);
        final float[] p;
        final int vCount;
        if (useLod) {
            ensureLodBuilt();
            p = lodPackedCache;
            vCount = lodVertexCount;
        } else {
            p = packed();
            vCount = vertexCount;
        }
        float sec = com.example.taczmeshloader.api.TmlDynamicState.getScrollTime();
        float duOff = sec * ovScrollU;
        float dvOff = sec * ovScrollV;
        int col = ((int) (Math.min(1.0f, ovAlpha) * 255.0f) << 24) | 0x00FFFFFF;
        for (int i = 0; i < vCount; i++) {
            emitFastScrolled(consumer, p, i, lightmap, overlay, col, duOff, dvOff,
                    ovHasRect, ovRectU0, ovRectV0, ovRectDU, ovRectDV);
        }
    }

    private void emitFastHalo(VertexConsumer c, float[] p, int i, int light, int overlay, int color,
                              float expandBlock, float duOff, float dvOff) {
        final float[] t = mat;
        final int o = i * STRIDE;
        final float nx = p[o + 5], ny = p[o + 6], nz = p[o + 7];
        final float x = p[o] + nx * expandBlock, y = p[o + 1] + ny * expandBlock, z = p[o + 2] + nz * expandBlock;
        float tnx = t[12] * nx + t[15] * ny + t[18] * nz;
        float tny = t[13] * nx + t[16] * ny + t[19] * nz;
        float tnz = t[14] * nx + t[17] * ny + t[20] * nz;
        float len2 = tnx * tnx + tny * tny + tnz * tnz;
        if (len2 > 1.0e-12f && Math.abs(len2 - 1.0f) > 1.0e-5f) {
            float inv = (float) (1.0 / Math.sqrt(len2));
            tnx *= inv; tny *= inv; tnz *= inv;
        }
        float u = p[o + 3], v = p[o + 4];
        if (scrollU != 0.0f || scrollV != 0.0f) {
            if (hasUvRect) {
                u = rectU0 + ((u - rectU0 + duOff * rectDU) % rectDU + rectDU) % rectDU;
                v = rectV0 + ((v - rectV0 + dvOff * rectDV) % rectDV + rectDV) % rectDV;
            } else {
                u += duOff;
                v += dvOff;
            }
        }
        c.addVertex(t[0] * x + t[3] * y + t[6] * z + t[9],
                    t[1] * x + t[4] * y + t[7] * z + t[10],
                    t[2] * x + t[5] * y + t[8] * z + t[11],
                    color, u, v, overlay, light, tnx, tny, tnz);
    }

    private void emitFastScrolled(VertexConsumer c, float[] p, int i, int light, int overlay, int color,
                                  float duOff, float dvOff, boolean useRect, float rU0, float rV0, float rDU, float rDV) {
        final float[] t = mat;
        final int o = i * STRIDE;
        final float x = p[o], y = p[o + 1], z = p[o + 2];
        final float nx = p[o + 5], ny = p[o + 6], nz = p[o + 7];
        float tnx = t[12] * nx + t[15] * ny + t[18] * nz;
        float tny = t[13] * nx + t[16] * ny + t[19] * nz;
        float tnz = t[14] * nx + t[17] * ny + t[20] * nz;
        float len2 = tnx * tnx + tny * tny + tnz * tnz;
        if (len2 > 1.0e-12f && Math.abs(len2 - 1.0f) > 1.0e-5f) {
            float inv = (float) (1.0 / Math.sqrt(len2));
            tnx *= inv; tny *= inv; tnz *= inv;
        }
        float u = p[o + 3];
        float v = p[o + 4];
        if (useRect) {
            float relU = ((u - rU0 + duOff * rDU) % rDU + rDU) % rDU;
            float relV = ((v - rV0 + dvOff * rDV) % rDV + rDV) % rDV;
            u = rU0 + relU;
            v = rV0 + relV;
        } else {
            u += duOff;
            v += dvOff;
        }
        c.addVertex(t[0] * x + t[3] * y + t[6] * z + t[9],
                    t[1] * x + t[4] * y + t[7] * z + t[10],
                    t[2] * x + t[5] * y + t[8] * z + t[11],
                    color, u, v, overlay, light, tnx, tny, tnz);
    }

    /**
     * 両面描画用。各面を「元の順番」と「逆順」の 2 回書き込む。
     *
     * <p>TacZ のスコープ処理用パーツ（ocular / ocular_ring / division）を、TacZ が
     * キューブの描画に使う RenderType（entityCutout = 裏面カリングあり）にそのまま
     * 書き込むために使う。PolyMesh は Y 反転の都合で面の向きが逆になっているため、
     * 片面だけだとカリングで消えてしまう。両向きを書いておけば、どちらか一方が
     * 必ず表向きになり、カリングなしで描いたのと同じ見た目になる。</p>
     */
    public void compileConsumerDoubleSided(PoseStack.Pose pose, VertexConsumer consumer,
                                           int lightmap, int overlay,
                                           float red, float green, float blue, float alpha) {
        if (vertexCount == 0) return;
        loadMatrices(pose);
        final float[] p = packed();
        com.example.taczmeshloader.render.RenderStats.cpuVertices[com.example.taczmeshloader.render.RenderStats.pass()] += vertexCount;
        final int color = ((int) (alpha * 255.0f) << 24) | ((int) (red * 255.0f) << 16)
                | ((int) (green * 255.0f) << 8) | (int) (blue * 255.0f);
        for (int q = 0; q + 3 < vertexCount; q += 4) {
            for (int k = 0; k < 4; k++) emitFast(consumer, p, q + k, lightmap, overlay, color);
            for (int k = 3; k >= 0; k--) emitFast(consumer, p, q + k, lightmap, overlay, color);
        }
    }

    // =========================================================================
    // 【高速化】通常描画（VertexConsumer）パス用の補助処理
    // =========================================================================

    /** 頂点 1 つ分の数値の数: 位置 3 + UV 2 + 法線 3 */
    private static final int STRIDE = 8;

    /**
     * 位置・UV・法線を 1 本の配列に並べ直したもの（メモリ上で連続するので読み出しが速い）。
     * 法線は通常描画で使う向き（反転済み）で入れてある。初回の描画時に 1 回だけ作る。
     */
    private float[] packed = null;

    private float[] packed() {
        float[] p = packed;
        if (p == null) {
            p = new float[vertexCount * STRIDE];
            for (int i = 0, o = 0; i < vertexCount; i++, o += STRIDE) {
                p[o]     = bakedX[i];   p[o + 1] = bakedY[i];   p[o + 2] = bakedZ[i];
                p[o + 3] = bakedU[i];   p[o + 4] = bakedV[i];
                p[o + 5] = -bakedNX[i]; p[o + 6] = -bakedNY[i]; p[o + 7] = -bakedNZ[i];
            }
            packed = p;
        }
        return p;
    }

    /** 現在の描画位置の行列（位置用 12 個 + 法線用 9 個）。描画スレッド専用なので使い回す。 */
    private final float[] mat = new float[21];

    private void loadMatrices(PoseStack.Pose pose) {
        final Matrix4f m = pose.pose();
        final Matrix3f n = pose.normal();
        final float[] t = mat;
        t[0]  = m.m00(); t[1]  = m.m01(); t[2]  = m.m02();
        t[3]  = m.m10(); t[4]  = m.m11(); t[5]  = m.m12();
        t[6]  = m.m20(); t[7]  = m.m21(); t[8]  = m.m22();
        t[9]  = m.m30(); t[10] = m.m31(); t[11] = m.m32();
        t[12] = n.m00(); t[13] = n.m01(); t[14] = n.m02();
        t[15] = n.m10(); t[16] = n.m11(); t[17] = n.m12();
        t[18] = n.m20(); t[19] = n.m21(); t[20] = n.m22();
    }

    /**
     * 頂点 1 つを書き込む。位置と法線の変換を自前で計算し、全データを 1 回の呼び出しで渡す。
     * （バニラの BufferBuilder はこの呼び出し方に専用の高速処理を持っている。
     *  Iris/Oculus 使用中も通常の描画と同じく、シェーダー用の追加データが自動で付け足される）
     */
    private void emitFast(VertexConsumer c, float[] p, int i, int light, int overlay, int color) {
        final float[] t = mat;
        final int o = i * STRIDE;
        final float x = p[o], y = p[o + 1], z = p[o + 2];
        final float nx = p[o + 5], ny = p[o + 6], nz = p[o + 7];
        float tnx = t[12] * nx + t[15] * ny + t[18] * nz;
        float tny = t[13] * nx + t[16] * ny + t[19] * nz;
        float tnz = t[14] * nx + t[17] * ny + t[20] * nz;
        // 1.21.1 のバニラ（setNormal）と同じく、拡大縮小で長さが変わった法線は長さ 1 に戻す
        float len2 = tnx * tnx + tny * tny + tnz * tnz;
        if (len2 > 1.0e-12f && Math.abs(len2 - 1.0f) > 1.0e-5f) {
            float inv = (float) (1.0 / Math.sqrt(len2));
            tnx *= inv; tny *= inv; tnz *= inv;
        }
        c.addVertex(t[0] * x + t[3] * y + t[6] * z + t[9],
                    t[1] * x + t[4] * y + t[7] * z + t[10],
                    t[2] * x + t[5] * y + t[8] * z + t[11],
                    color, p[o + 3], p[o + 4], overlay, light, tnx, tny, tnz);
    }

    public void compile(PoseStack.Pose pose, VertexConsumer consumer,
                        int lightmap, int overlay, float red, float green, float blue, float alpha) {
        compileConsumer(pose, consumer, lightmap, overlay, red, green, blue, alpha);
    }

    /**
     * 頂点を行列で変換した位置（ピクセル単位 = ブロック単位 × 16）で、範囲 bounds を広げる（TSO 互換で使用）。
     *
     * @param bounds {minX, minY, minZ, maxX, maxY, maxZ}
     */
    public void expandBounds(Matrix4f matrix, float[] bounds) {
        org.joml.Vector3f p = new org.joml.Vector3f();
        for (int i = 0; i < vertexCount; i++) {
            matrix.transformPosition(bakedX[i], bakedY[i], bakedZ[i], p);
            float x = p.x * 16.0f, y = p.y * 16.0f, z = p.z * 16.0f;
            if (x < bounds[0]) bounds[0] = x;
            if (y < bounds[1]) bounds[1] = y;
            if (z < bounds[2]) bounds[2] = z;
            if (x > bounds[3]) bounds[3] = x;
            if (y > bounds[4]) bounds[4] = y;
            if (z > bounds[5]) bounds[5] = z;
        }
    }

    // =========================================================================
    // パースユーティリティ
    // =========================================================================

    private float[][] parse2DArray(JsonArray array, int dim) {
        if (array == null) return new float[0][0];
        float[][] result = new float[array.size()][dim];
        for (int i = 0; i < array.size(); i++) {
            JsonArray sub = array.get(i).getAsJsonArray();
            for (int j = 0; j < Math.min(dim, sub.size()); j++) result[i][j] = sub.get(j).getAsFloat();
        }
        return result;
    }

    private int[][][] parse3DArray(JsonArray array) {
        if (array == null) return new int[0][0][0];
        int[][][] result = new int[array.size()][][];
        for (int i = 0; i < array.size(); i++) {
            JsonArray face = array.get(i).getAsJsonArray();
            result[i] = new int[face.size()][3];
            for (int j = 0; j < face.size(); j++) {
                JsonArray vd = face.get(j).getAsJsonArray();
                result[i][j][0] = vd.get(0).getAsInt();
                result[i][j][1] = vd.get(1).getAsInt();
                result[i][j][2] = vd.get(2).getAsInt();
            }
        }
        return result;
    }
}

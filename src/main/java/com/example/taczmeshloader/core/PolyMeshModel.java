package com.example.taczmeshloader.core;

import com.example.taczmeshloader.api.IPolyMeshBone;
import com.mojang.blaze3d.vertex.*;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.Util;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;

import java.util.*;
import java.util.function.Function;

@OnlyIn(Dist.CLIENT)
public class PolyMeshModel {
    private final IPolyMeshBone root;
    private final Map<String, List<PolyMesh>> meshMap = new HashMap<>();
    private final Set<String> translucentBones = new HashSet<>();
    private final boolean hasTranslucent;
    private final Set<String> additiveBones = new HashSet<>();
    private final boolean hasAdditive;
    private final Set<String> softAdditiveBones = new HashSet<>();
    private final boolean hasSoftAdditive;
    private final Set<String> holoSightBones = new HashSet<>();
    private final boolean hasHoloSight;
    private final Set<String> overlayBones = new HashSet<>();
    private final boolean hasOverlay;
    private final Set<String> fxAnchorBones = new HashSet<>();
    private final Set<String> fxAncestorBones = new HashSet<>();
    private final Set<String> meshAncestorBones = new HashSet<>();
    private final Map<String, float[][]> akimboReloadL = new HashMap<>();
    private final Map<String, float[][]> akimboReloadR = new HashMap<>();
    private final Map<String, float[][]> transformInTracks = new HashMap<>();

    /**
     * 「このライト値については既に meshMap の全ボーンをアップロード済み」を
     * 記録する集合。allVboReady() をボーンツリーの走査無しで O(1) 判定できる
     * ようにするためのもの（詳細は allVboReady/ensureAllUploaded のコメント参照）。
     */
    private final Set<Integer> fullyUploadedLights = new HashSet<>();
    /** poly_mesh を持ち illuminated 扱いになるボーン名セット（祖先伝播考慮済み） */
    private final Set<String> illuminatedBones = new HashSet<>();
    /** 描画から除外するサブツリーのルートボーン名（additional_magazine 対応用） */
    private String excludeSubtreeRoot = null;
    /** excludeSubtreeRoot 配下のボーン名セット（毎回計算しないようキャッシュ） */
    private final Set<String> excludedBones = new HashSet<>();

    /**
     * TacZ のスコープ処理で「TacZ 側の描画タイミングで描く」必要があるボーンのグループ。
     * 各グループは hidden フラグが true の間、通常描画パス（VBO / VertexConsumer 両方）から
     * 除外され、{@link #renderSubtreeForStencil} からのみ描画される。
     *   - ocularBones     : ocular / ocular_sight / ocular_scope（とその配下）
     *   - ocularRingBones : ocular_ring（とその配下）
     *   - divisionBones   : division / division_2 ...（とその配下）。TacZ はキューブの division を
     *                       読み込み時に非表示にし、スコープ処理の中でしか描かないため、
     *                       このグループは常に通常描画パスから除外する。
     */
    private final Set<String> ocularBones = new HashSet<>();
    private final Set<String> ocularRingBones = new HashSet<>();
    private final Set<String> divisionBones = new HashSet<>();
    /**
     * ocular 系・division 系の「ボーン本体」の名前（配下は含まない）。
     * renderSubtreeForStencil で、描画対象の配下に別の ocular / division が
     * ぶら下がっている場合にそれを描かないようにするために使う。
     */
    private final Set<String> specialRootBones = new HashSet<>();
    private boolean ocularBonesHidden = false;
    private boolean ocularRingBonesHidden = false;

    private static final Function<ResourceLocation, RenderType> TRANSLUCENT_CULL =
            Util.memoize(RenderType::entityTranslucentCull);

    public PolyMeshModel(IPolyMeshBone root, JsonObject rawJson) {
        this.root = root;
        parsePolyMeshes(rawJson);
        parseAkimboReloadTrack(rawJson, "nce_akimbo_reload_l", akimboReloadL);
        parseAkimboReloadTrack(rawJson, "nce_akimbo_reload_r", akimboReloadR);
        parseAkimboReloadTrack(rawJson, "nce_transform_in", transformInTracks);
        for (String name : meshMap.keySet()) {
            String lowerName = name.toLowerCase(Locale.ROOT);
            if (lowerName.contains("ironsight_glow")) {
                holoSightBones.add(name);
                continue;
            }
            if (lowerName.contains("translucent")) translucentBones.add(name);
            boolean isAdd = name.toLowerCase().contains("additive");
            boolean isSoftAdd = false;
            for (PolyMesh pm : meshMap.get(name)) {
                if (pm.isAdditiveMode()) isAdd = true;
                if (pm.isFresnelFade()) isSoftAdd = true;
            }
            if (isSoftAdd) {
                softAdditiveBones.add(name);
            } else if (isAdd) {
                additiveBones.add(name);
            }
            for (PolyMesh pm : meshMap.get(name)) {
                if (pm.hasOverlayLayer()) { overlayBones.add(name); break; }
            }
        }
        this.hasTranslucent = !translucentBones.isEmpty();
        this.hasAdditive = !additiveBones.isEmpty();
        this.hasSoftAdditive = !softAdditiveBones.isEmpty();
        this.hasHoloSight = !holoSightBones.isEmpty();
        this.hasOverlay = !overlayBones.isEmpty();
        buildMeshAncestors(this.root, new ArrayDeque<>());
        buildIlluminatedBones(this.root, false);
        buildFxAncestors(this.root, new ArrayDeque<>());
    }

    public boolean hasTranslucentMeshes() { return hasTranslucent; }

    public boolean hasAdditiveMeshes() { return hasAdditive || hasSoftAdditive || hasHoloSight; }

    public boolean hasOverlayMeshes() { return hasOverlay; }

    /**
     * メッシュ（poly_mesh）が 1 つでも読み込まれていれば true。
     * TacZ のモデルファイルは geo_models/ に置かれるため、メッシュを含まない普通のキューブモデルでも
     * ファイル自体は必ず存在する。「ファイルがある」ではなく「メッシュがある」を判定するために使う。
     */
    public boolean hasAnyMesh() { return !meshMap.isEmpty(); }

    private boolean buildMeshAncestors(IPolyMeshBone bone, Deque<String> path) {
        String name = bone.getName();
        path.addLast(name);
        boolean has = meshMap.containsKey(name);
        for (IPolyMeshBone child : bone.getChildren()) if (buildMeshAncestors(child, path)) has = true;
        if (has) meshAncestorBones.addAll(path);
        path.removeLast();
        return has;
    }

    private boolean buildFxAncestors(IPolyMeshBone bone, Deque<String> path) {
        String name = bone.getName();
        path.addLast(name);
        boolean isFx = name != null && name.toLowerCase(Locale.ROOT).endsWith("_fx");
        if (isFx) fxAnchorBones.add(name);
        boolean has = isFx;
        for (IPolyMeshBone child : bone.getChildren()) if (buildFxAncestors(child, path)) has = true;
        if (has) fxAncestorBones.addAll(path);
        path.removeLast();
        return has;
    }

    /** illuminated フラグを祖先から子へ伝播させ、poly_mesh を持つボーンを illuminatedBones に登録する */
    private void buildIlluminatedBones(IPolyMeshBone bone, boolean parentIlluminated) {
        boolean illuminated = parentIlluminated || bone.isIlluminated();
        if (illuminated && meshMap.containsKey(bone.getName())) {
            illuminatedBones.add(bone.getName());
        }
        for (IPolyMeshBone child : bone.getChildren()) {
            buildIlluminatedBones(child, illuminated);
        }
    }

    private void parsePolyMeshes(JsonObject rawJson) {
        JsonArray geometries = rawJson.has("minecraft:geometry") ? rawJson.getAsJsonArray("minecraft:geometry") : null;
        if (geometries == null || geometries.isEmpty()) return;
        JsonObject geo = geometries.get(0).getAsJsonObject();
        float texW = geo.getAsJsonObject("description").get("texture_width").getAsFloat();
        float texH = geo.getAsJsonObject("description").get("texture_height").getAsFloat();
        JsonArray bones = geo.getAsJsonArray("bones");
        if (bones == null) return;
        for (JsonElement boneElem : bones) {
            JsonObject boneObj = boneElem.getAsJsonObject();
            if (!boneObj.has("poly_mesh") || !boneObj.has("name")) continue;
            String name = boneObj.get("name").getAsString();
            float pX=0, pY=0, pZ=0;
            if (boneObj.has("pivot")) {
                JsonArray p = boneObj.getAsJsonArray("pivot");
                pX=p.get(0).getAsFloat(); pY=p.get(1).getAsFloat(); pZ=p.get(2).getAsFloat();
            }
            PolyMesh mesh = new PolyMesh(boneObj.getAsJsonObject("poly_mesh"), texW, texH, new float[]{pX,pY,pZ});
            if (mesh.getVertexCount() > 0) {
                // あるメッシュでライト値の VBO が LRU 破棄されたら、そのライト値は
                // 「全メッシュがアップロード済み」ではなくなるので、記録から外す。
                // 次にそのライト値で描画するときは VertexConsumer 経路で描画しつつ
                // 再アップロードされる（ensureAllUploaded）。
                mesh.setEvictionListener(evictedLight -> fullyUploadedLights.remove(evictedLight));
                meshMap.computeIfAbsent(name, k -> new ArrayList<>()).add(mesh);
            }
        }
    }

    // =========================================================================
    // 描画エントリポイント (overlay を受け取るよう修正)
    // =========================================================================

    public void renderWithTranslucentSplit(PoseStack ps, MultiBufferSource buf,
                                           ResourceLocation tex, int light, int overlay, boolean useVBO) {
        renderCutoutOnly(ps, buf, tex, light, overlay, useVBO);
        if (hasTranslucent) renderTranslucentOnly(ps, buf, tex, light, overlay, useVBO);
    }

    private boolean useLowPolyLod = false;
    private ResourceLocation lastRenderedTexture = null;
    private final com.example.taczmeshloader.animation.SocketPoseProvider socketPoseProvider =
            new com.example.taczmeshloader.animation.SocketPoseProvider();

    public com.example.taczmeshloader.animation.SocketPoseProvider getSocketPoseProvider() {
        return socketPoseProvider;
    }

    public void setUseLowPolyLod(boolean lod) {
        this.useLowPolyLod = lod;
    }

    public void renderCutoutOnly(PoseStack ps, MultiBufferSource buf,
                                 ResourceLocation tex, int light, int overlay, boolean useVBO) {
        if (tex != null) this.lastRenderedTexture = tex;
        // 設定でメッシュの影を切っている場合、シェーダーの影の描画では何もしない
        if (com.example.taczmeshloader.config.TmlClientConfig.skipMeshInThisShadowPass()) return;
        if (useVBO && (FORCE_CONSUMER_PATH || shaderPackForbidsVbo())) useVBO = false;
        if (useVBO && allVboReady(light)) {
            renderVBO(ps, tex, light, false);
        } else {
            if (useVBO) ensureAllUploaded(light);
            RenderType baseCutout = RenderType.entityCutoutNoCull(tex);
            RenderType activeCutout = com.example.taczmeshloader.render.light.NceLightRenderType.resolveCutout(tex, baseCutout);
            VertexConsumer vc = buf.getBuffer(activeCutout);
            arAllowedThisPass = false;
            PolyMesh.setRenderLowPolyLod(this.useLowPolyLod);
            try {
                renderBonesConsumer(root, ps, vc, light, overlay, 1f,1f,1f,1f, false);
            } finally {
                PolyMesh.setRenderLowPolyLod(false);
                arAllowedThisPass = false;
            }
        }
    }

    public void dispatchFxAnchors(PoseStack ps, MultiBufferSource buf, int light, int overlay) {
        dispatchFxAnchors(ps, buf, light, overlay, true);
    }

    public void dispatchFxAnchors(PoseStack ps, MultiBufferSource buf, int light, int overlay, boolean firstPerson) {
        if (!fxAnchorBones.isEmpty() && com.example.taczmeshloader.api.TmlFxAnchorRegistry.hasListeners()) {
            dispatchFxRecursive(root, ps, buf, light, overlay);
        }
        com.example.taczmeshloader.render.vfx.NceWeaponFxEngine.renderForModel(
                this, this.lastRenderedTexture, ps, buf, light, overlay, firstPerson);
    }

    public void captureSocketPoses(PoseStack ps, java.util.Set<String> boneNames) {
        if (boneNames == null || boneNames.isEmpty()) return;
        socketPoseProvider.registerCaptureBones("nce_weapon_fx", boneNames);
        socketPoseProvider.beginFrame();
        captureSocketPosesRecursive(root, ps, boneNames);
    }

    private void captureSocketPosesRecursive(IPolyMeshBone bone, PoseStack ps, java.util.Set<String> targets) {
        if (!bone.isVisible() || isScaleHidden(bone)) return;
        ps.pushPose();
        bone.applyTransform(ps);
        String name = bone.getName();
        if (targets.contains(name)) {
            socketPoseProvider.captureBone(name, ps.last().pose());
        }
        for (IPolyMeshBone child : bone.getChildren()) {
            captureSocketPosesRecursive(child, ps, targets);
        }
        ps.popPose();
    }

    public boolean withBonePose(String boneName, PoseStack ps, java.util.function.Consumer<PoseStack.Pose> action) {
        if (boneName == null || action == null) return false;
        return withBonePoseRecursive(root, boneName, ps, action);
    }

    private boolean withBonePoseRecursive(IPolyMeshBone bone, String targetName, PoseStack ps,
                                          java.util.function.Consumer<PoseStack.Pose> action) {
        if (!bone.isVisible() || isScaleHidden(bone)) return false;
        ps.pushPose();
        bone.applyTransform(ps);
        boolean found = false;
        if (targetName.equals(bone.getName())) {
            action.accept(ps.last());
            found = true;
        } else {
            for (IPolyMeshBone child : bone.getChildren()) {
                if (withBonePoseRecursive(child, targetName, ps, action)) {
                    found = true;
                    break;
                }
            }
        }
        ps.popPose();
        return found;
    }

    private static boolean isScaleHidden(IPolyMeshBone bone) {
        return Math.abs(bone.getScaleX()) < 1.0e-4f
                || Math.abs(bone.getScaleY()) < 1.0e-4f
                || Math.abs(bone.getScaleZ()) < 1.0e-4f;
    }

    private void dispatchFxRecursive(IPolyMeshBone bone, PoseStack ps, MultiBufferSource buf, int light, int overlay) {
        if (!bone.isVisible() || isScaleHidden(bone)) return;
        String name = bone.getName();
        if (!fxAncestorBones.contains(name)) return;
        ps.pushPose();
        bone.applyTransform(ps);
        if (fxAnchorBones.contains(name)) {
            com.example.taczmeshloader.api.TmlFxAnchorRegistry.dispatch(name, ps.last(), buf, light, overlay);
        }
        for (IPolyMeshBone child : bone.getChildren()) {
            dispatchFxRecursive(child, ps, buf, light, overlay);
        }
        ps.popPose();
    }

    public void renderTranslucentOnly(PoseStack ps, MultiBufferSource buf,
                                      ResourceLocation tex, int light, int overlay, boolean useVBO) {
        if (!hasTranslucent) return;
        if (com.example.taczmeshloader.config.TmlClientConfig.skipMeshInThisShadowPass()) return;
        if (useVBO && (FORCE_CONSUMER_PATH || shaderPackForbidsVbo())) useVBO = false;
        if (useVBO && allVboReady(light)) {
            renderVBO(ps, tex, light, true);
        } else {
            if (useVBO) ensureAllUploaded(light);
            VertexConsumer vc = buf.getBuffer(TRANSLUCENT_CULL.apply(tex));
            PolyMesh.setRenderLowPolyLod(this.useLowPolyLod);
            try {
                renderBonesConsumer(root, ps, vc, light, overlay, 1f,1f,1f,1f, true);
            } finally {
                PolyMesh.setRenderLowPolyLod(false);
            }
        }
    }

    public void renderAdditiveOnly(PoseStack ps, MultiBufferSource buf,
                                   ResourceLocation tex, int light, int overlay, boolean useVBO) {
        if (!hasAdditive && !hasSoftAdditive && !hasHoloSight) return;
        if (com.example.taczmeshloader.config.TmlClientConfig.skipMeshInThisShadowPass()) return;
        PolyMesh.setRenderLowPolyLod(this.useLowPolyLod);
        try {
            if (hasAdditive) {
                VertexConsumer vc = buf.getBuffer(com.example.taczmeshloader.render.MeshyRenderTypes.additiveGlow(tex));
                renderBonesAdditiveConsumer(root, ps, vc, 15728880, overlay, additiveBones);
            }
            if (hasSoftAdditive) {
                VertexConsumer svc = buf.getBuffer(com.example.taczmeshloader.render.MeshyRenderTypes.softFresnelAdditive(tex));
                renderBonesAdditiveConsumer(root, ps, svc, 15728880, overlay, softAdditiveBones);
            }
            if (hasHoloSight) {
                VertexConsumer hvc = buf.getBuffer(com.example.taczmeshloader.render.MeshyRenderTypes.holoSight(tex));
                renderBonesAdditiveConsumer(root, ps, hvc, 15728880, overlay, holoSightBones);
            }
        } finally {
            PolyMesh.setRenderLowPolyLod(false);
        }
    }

    public void renderOverlayOnly(PoseStack ps, MultiBufferSource buf,
                                  ResourceLocation tex, int light, int overlay) {
        if (!hasOverlay) return;
        if (com.example.taczmeshloader.config.TmlClientConfig.skipMeshInThisShadowPass()) return;
        VertexConsumer vc = buf.getBuffer(com.example.taczmeshloader.render.MeshyRenderTypes.additiveGlow(tex));
        PolyMesh.setRenderLowPolyLod(this.useLowPolyLod);
        try {
            renderBonesOverlayConsumer(root, ps, vc, 15728880, overlay);
        } finally {
            PolyMesh.setRenderLowPolyLod(false);
        }
    }

    private void renderBonesOverlayConsumer(IPolyMeshBone bone, PoseStack ps, VertexConsumer buf,
                                            int fullLight, int overlay) {
        if (!bone.isVisible() || isScaleHidden(bone)) return;
        if (!meshAncestorBones.contains(bone.getName())) return;
        if (!excludedBones.isEmpty() && excludedBones.contains(bone.getName())) return;
        if (ocularBonesHidden && ocularBones.contains(bone.getName())) return;
        if (ocularRingBonesHidden && ocularRingBones.contains(bone.getName())) return;
        if (divisionBones.contains(bone.getName())) return;

        ps.pushPose();
        bone.applyTransform(ps);

        if (overlayBones.contains(bone.getName())) {
            List<PolyMesh> meshes = meshMap.get(bone.getName());
            if (meshes != null) {
                for (PolyMesh mesh : meshes) {
                    if (mesh.hasOverlayLayer()) {
                        mesh.compileOverlayConsumer(ps.last(), buf, fullLight, overlay);
                    }
                }
            }
        }
        for (IPolyMeshBone child : bone.getChildren()) {
            renderBonesOverlayConsumer(child, ps, buf, fullLight, overlay);
        }

        ps.popPose();
    }

    private void renderBonesAdditiveConsumer(IPolyMeshBone bone, PoseStack ps, VertexConsumer buf,
                                             int fullLight, int overlay, Set<String> targetBones) {
        if (!bone.isVisible() || isScaleHidden(bone)) return;
        if (!meshAncestorBones.contains(bone.getName())) return;
        if (!excludedBones.isEmpty() && excludedBones.contains(bone.getName())) return;
        if (ocularBonesHidden && ocularBones.contains(bone.getName())) return;
        if (ocularRingBonesHidden && ocularRingBones.contains(bone.getName())) return;
        if (divisionBones.contains(bone.getName())) return;

        ps.pushPose();
        bone.applyTransform(ps);

        if (targetBones.contains(bone.getName())) {
            List<PolyMesh> meshes = meshMap.get(bone.getName());
            if (meshes != null) {
                for (PolyMesh mesh : meshes) {
                    mesh.compileConsumer(ps.last(), buf, fullLight, overlay, 1f, 1f, 1f, 1f);
                }
            }
        }
        for (IPolyMeshBone child : bone.getChildren()) {
            renderBonesAdditiveConsumer(child, ps, buf, fullLight, overlay, targetBones);
        }

        ps.popPose();
    }

    /**
     * 【テスト版】true にすると、シェーダーの有無に関係なく VBO を一切使わず、
     * 常に通常描画（高速版の VertexConsumer）で描く。
     * 通常描画だけで十分軽いかを測るためのスイッチ。false に戻すと元の動作
     * （シェーダー無し = VBO、シェーダー有り = 通常描画）に戻る。
     */
    private static final boolean FORCE_CONSUMER_PATH = true;

    /**
     * 【シェーダー白飛び修正】シェーダーパック使用中は VBO 直接描画を使わない。
     *
     * <p>VBO 直接描画は、バニラ形式（NEW_ENTITY）の頂点だけを GPU に送る。
     * しかし Iris/Oculus のシェーダーパックは、通常の描画経路では Iris が自動で
     * 付け足す追加データ（接線 at_tangent・mc_midTexCoord・mc_Entity など）を前提にしている。
     * VBO にはそれが無いため、Complementary / Photon のように接線を使うパックでは
     * 光の計算が壊れ、一人称の銃が日光の方向を向いたときに真っ白に飛んでいた
     * （接線を使わない BSL では症状が出ない）。
     * さらに VBO 側の法線は通常経路と向きが逆になっていた。</p>
     *
     * <p>シェーダーパック使用中は、TacZ のキューブ部分と全く同じ通常の描画経路
     * （VertexConsumer）で描くことで、Iris が必要なデータを自動で付け足し、
     * キューブ銃と同じ見た目になる。シェーダー未使用時は従来通り VBO で高速に描く。</p>
     */
    private static boolean shaderPackForbidsVbo() {
        try {
            return com.tacz.guns.compat.iris.IrisCompat.isUsingRenderPack();
        } catch (Throwable t) {
            return false;
        }
    }

    // =========================================================================
    // VBO 管理
    // =========================================================================

    /**
     * 現在のボーンツリーを辿り、実際に描画され得る（isVisible()==true かつ
     * meshAncestorBones/excludedBones の条件を満たす）poly_mesh ボーン名を
     * 収集する。renderBonesVBO() の枝刈り条件と完全に一致させること。
     *
     * 【最適化の狙い】装着していない弾倉バリエーションなど、モデルによっては
     * 「同時に描画されることのない」代替パーツが多数のボーンに分割されている
     * ことがある。これらは isVisible()==false のため実際には描画されないが、
     * 元のコードは allVboReady() / ensureAllUploaded() で meshMap の
     * 全ボーンを無条件にチェック・アップロードしていたため、ライトレベルが
     * 変わるたびに「現在表示されていないボーン」まで含めて毎回フルアップロード
     * が走っていた。ボーン数が多い（＝装着バリエーションが豊富な）モデルほど
     * この無駄なコストが大きくなる。本来描画されるボーンだけに限定することで、
     * 見た目やボーンの独立した表示切り替えには一切影響を与えずに、この無駄を
     * 削減する。
     */
    /**
     * 現在のライト値について、meshMap の全ボーンが VBO アップロード済みかどうか。
     *
     * 「あるライト値について、一度でも ensureAllUploaded() が完走したことが
     * あるか」を {@link #fullyUploadedLights} で記録するだけにしている。
     * ensureAllUploaded() は常に meshMap の全ボーン（表示/非表示問わず）を
     * 対象にするため、一度完走すれば、以後そのライト値についてはどのボーンが
     * 表示されようと（表示が切り替わろうと）再チェックが不要になる。これにより
     * allVboReady() はボーンツリーを一切走査しない、単純な O(1) の集合参照
     * だけで済む。
     */
    private boolean allVboReady(int light) {
        if (meshMap.isEmpty()) return false;
        return fullyUploadedLights.contains(light);
    }

    private void ensureAllUploaded(int light) {
        for (Map.Entry<String, List<PolyMesh>> entry : meshMap.entrySet()) {
            int bakeLight = illuminatedBones.contains(entry.getKey()) ? 15728880 : light;
            for (PolyMesh m : entry.getValue()) m.ensureUploaded(bakeLight);
        }
        fullyUploadedLights.add(light);
    }


    /**
     * 全 PolyMesh の VBO キャッシュを破棄する。
     *
     * Oculus シェーダー切り替え時など、レンダリング状態が大きく変わった際に
     * {@link com.example.taczmeshloader.render.ShaderStateTracker} から呼ばれる。
     * 次フレームで VBO が再生成されるため、影の反転が解消される。
     */
    public void invalidateVboCache() {
        for (List<PolyMesh> meshes : meshMap.values()) {
            for (PolyMesh m : meshes) m.invalidateVboCache();
        }
        fullyUploadedLights.clear();
    }

    // =========================================================================
    // VBO 描画パス
    // =========================================================================

    private void renderVBO(PoseStack ps, ResourceLocation tex, int light, boolean translucentPass) {
        RenderType renderType = translucentPass
                ? TRANSLUCENT_CULL.apply(tex)
                : RenderType.entityCutoutNoCull(tex);

        renderType.setupRenderState();
        renderBonesVBO(root, ps, light, translucentPass);
        renderType.clearRenderState();
    }

    private void renderBonesVBO(IPolyMeshBone bone, PoseStack ps, int light, boolean translucentPass) {
        if (!bone.isVisible() || isScaleHidden(bone)) return;
        if (!meshAncestorBones.contains(bone.getName())) return;
        if (!excludedBones.isEmpty() && excludedBones.contains(bone.getName())) return;
        if (ocularBonesHidden && ocularBones.contains(bone.getName())) return;
        if (ocularRingBonesHidden && ocularRingBones.contains(bone.getName())) return;
        if (divisionBones.contains(bone.getName())) return;

        ps.pushPose();
        bone.applyTransform(ps);
        applyAkimboOverlays(bone.getName(), ps);

        boolean isTranslucent = translucentBones.contains(bone.getName());
        if (!additiveBones.contains(bone.getName()) && !softAdditiveBones.contains(bone.getName()) && !holoSightBones.contains(bone.getName()) && isTranslucent == translucentPass) {
            List<PolyMesh> meshes = meshMap.get(bone.getName());
            if (meshes != null) {
                int actualLight = (bone.isIlluminated() || illuminatedBones.contains(bone.getName())) ? 15728880 : light;
                for (PolyMesh mesh : meshes) {
                    mesh.drawVBO(ps.last().pose(), actualLight);
                }
            }
        }

        for (IPolyMeshBone child : bone.getChildren()) {
            renderBonesVBO(child, ps, light, translucentPass);
        }

        ps.popPose();
    }

    // =========================================================================
    // VertexConsumer フォールバックパス
    // =========================================================================

    /**
     * 【AR 対応】true の間だけ、renderBonesConsumer が AR 経由の描画を試す。
     * 不透明部分の通常描画（renderCutoutOnly）の間だけ true にする。
     * ステンシル用・弾倉アニメーション用・半透明部分の描画では AR を使わない
     * （描画が後回しになると、ステンシルの状態や半透明の重なり順が崩れるため）。描画スレッド専用。
     */
    private boolean arAllowedThisPass = false;

    private void renderBonesConsumer(IPolyMeshBone bone, PoseStack ps, VertexConsumer buf,
                                     int light, int overlay, float r, float g, float b, float a,
                                     boolean translucentPass) {
        if (!bone.isVisible() || isScaleHidden(bone)) return;
        if (!meshAncestorBones.contains(bone.getName())) return;
        if (!excludedBones.isEmpty() && excludedBones.contains(bone.getName())) return;
        if (ocularBonesHidden && ocularBones.contains(bone.getName())) return;
        if (ocularRingBonesHidden && ocularRingBones.contains(bone.getName())) return;
        if (divisionBones.contains(bone.getName())) return;

        ps.pushPose();
        bone.applyTransform(ps);
        applyAkimboOverlays(bone.getName(), ps);

        boolean isTranslucent = translucentBones.contains(bone.getName());
        if (!additiveBones.contains(bone.getName()) && !softAdditiveBones.contains(bone.getName()) && !holoSightBones.contains(bone.getName()) && isTranslucent == translucentPass) {
            List<PolyMesh> meshes = meshMap.get(bone.getName());
            if (meshes != null) {
                int actualLight = (bone.isIlluminated() || illuminatedBones.contains(bone.getName())) ? 15728880 : light;
                for (PolyMesh mesh : meshes) {
                    // 【AR 対応】AR で描けたらそれで終わり。描けなければ従来の通常描画
                    if (arAllowedThisPass
                            && mesh.renderAccelerated(ps.last(), buf, actualLight, overlay, r, g, b, a)) {
                        continue;
                    }
                    mesh.compileConsumer(ps.last(), buf, actualLight, overlay, r, g, b, a);
                }
            }
        }
        for (IPolyMeshBone child : bone.getChildren()) {
            renderBonesConsumer(child, ps, buf, light, overlay, r, g, b, a, translucentPass);
        }

        ps.popPose();
    }

    private static void parseAkimboReloadTrack(JsonObject rawJson, String key, Map<String, float[][]> out) {
        if (rawJson == null || !rawJson.has(key) || !rawJson.get(key).isJsonObject()) return;
        JsonObject obj = rawJson.getAsJsonObject(key);
        for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
            if (!entry.getValue().isJsonArray()) continue;
            JsonArray arr = entry.getValue().getAsJsonArray();
            if (arr.isEmpty()) continue;
            float[][] samples = new float[arr.size()][7];
            for (int i = 0; i < arr.size(); i++) {
                JsonArray row = arr.get(i).getAsJsonArray();
                for (int j = 0; j < 7 && j < row.size(); j++) {
                    samples[i][j] = row.get(j).getAsFloat();
                }
            }
            out.put(entry.getKey(), samples);
        }
    }

    private static void interpolateSampledTrack(float[][] samples, float p, float[] out6) {
        if (samples.length == 1 || p <= samples[0][0]) {
            float[] s = samples[0];
            System.arraycopy(s, 1, out6, 0, 6);
        } else if (p >= samples[samples.length - 1][0]) {
            float[] s = samples[samples.length - 1];
            System.arraycopy(s, 1, out6, 0, 6);
        } else {
            int idx = 0;
            for (int i = 0; i < samples.length - 1; i++) {
                if (p >= samples[i][0] && p <= samples[i + 1][0]) {
                    idx = i;
                    break;
                }
            }
            float[] a = samples[idx];
            float[] b = samples[idx + 1];
            float span = Math.max(1.0e-5f, b[0] - a[0]);
            float t = Math.max(0.0f, Math.min(1.0f, (p - a[0]) / span));
            for (int i = 0; i < 6; i++) {
                out6[i] = a[i + 1] + (b[i + 1] - a[i + 1]) * t;
            }
        }
    }

    public boolean sampleAkimboArmOverlay(String boneName, float[] out6) {
        if (boneName == null || out6 == null || out6.length < 6) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (boneName.startsWith("lefthand_")) {
            long start = com.example.taczmeshloader.api.TmlDynamicState.lastAkimboLeftReloadStartMs;
            long dur = com.example.taczmeshloader.api.TmlDynamicState.akimboLeftReloadDurationMs;
            if (start > 0L && dur > 0L) {
                long rdt = now - start;
                if (rdt >= 0L && rdt < dur) {
                    float[][] tr = akimboReloadL.get(boneName);
                    if (tr != null && tr.length > 0) {
                        interpolateSampledTrack(tr, rdt / (float) dur, out6);
                        return true;
                    }
                }
            }
        } else if (boneName.startsWith("righthand_")) {
            long start = com.example.taczmeshloader.api.TmlDynamicState.lastAkimboRightReloadStartMs;
            long dur = com.example.taczmeshloader.api.TmlDynamicState.akimboRightReloadDurationMs;
            if (start > 0L && dur > 0L) {
                long rdt = now - start;
                if (rdt >= 0L && rdt < dur) {
                    float[][] tr = akimboReloadR.get(boneName);
                    if (tr != null && tr.length > 0) {
                        interpolateSampledTrack(tr, rdt / (float) dur, out6);
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static void applySampledTrack(float[][] samples, float p, PoseStack ps, float[] accum) {
        if (samples == null || samples.length == 0) return;
        float[] v = new float[6];
        interpolateSampledTrack(samples, p, v);
        float dx = v[0], dy = v[1], dz = v[2], rx = v[3], ry = v[4], rz = v[5];
        if (dx != 0.0f || dy != 0.0f || dz != 0.0f) {
            ps.translate(dx, dy, dz);
        }
        if (rz != 0.0f) ps.mulPose(com.mojang.math.Axis.ZP.rotationDegrees(rz));
        if (ry != 0.0f) ps.mulPose(com.mojang.math.Axis.YP.rotationDegrees(ry));
        if (rx != 0.0f) ps.mulPose(com.mojang.math.Axis.XP.rotationDegrees(rx));
        if (accum != null) {
            accum[0] += dx;
            accum[1] += dy;
            accum[2] += dz;
            accum[3] += rx;
            accum[4] += ry;
            accum[5] += rz;
        }
    }

    private void applyAkimboOverlays(String boneName, PoseStack ps) {
        long now = System.currentTimeMillis();
        boolean isLeftRoot = "akimbo_left_root".equals(boneName) || "j_gun_le".equals(boneName);
        boolean isRightRoot = "akimbo_right_root".equals(boneName) || "j_gun_ri".equals(boneName);
        float[] accum = (isLeftRoot || isRightRoot) ? new float[6] : null;
        boolean anyApplied = false;

        // Smooth morph transform-in overlay (PKP <-> Akimbo)
        long txStart = com.example.taczmeshloader.api.TmlDynamicState.lastTransformInStartMs;
        long txDur = com.example.taczmeshloader.api.TmlDynamicState.transformInDurationMs;
        if (txStart > 0L && txDur > 0L) {
            long tdt = now - txStart;
            if (tdt >= 0L && tdt < txDur) {
                float[][] trTx = transformInTracks.get(boneName);
                if (trTx != null) {
                    applySampledTrack(trTx, tdt / (float) txDur, ps, accum);
                    anyApplied = true;
                }
            }
        }

        // Native per-bone independent reload overlay (left gun)
        long leftReloadStart = com.example.taczmeshloader.api.TmlDynamicState.lastAkimboLeftReloadStartMs;
        long leftReloadDur = com.example.taczmeshloader.api.TmlDynamicState.akimboLeftReloadDurationMs;
        if (leftReloadStart > 0L && leftReloadDur > 0L) {
            long rdt = now - leftReloadStart;
            if (rdt >= 0L && rdt < leftReloadDur) {
                float[][] trL = akimboReloadL.get(boneName);
                if (trL != null) {
                    applySampledTrack(trL, rdt / (float) leftReloadDur, ps, accum);
                    anyApplied = true;
                } else if (akimboReloadL.isEmpty() && isLeftRoot) {
                    applyFallbackAkimboReloadDip(rdt / (float) leftReloadDur, true, ps, accum);
                    anyApplied = true;
                }
            }
        }

        // Native per-bone independent reload overlay (right gun)
        long rightReloadStart = com.example.taczmeshloader.api.TmlDynamicState.lastAkimboRightReloadStartMs;
        long rightReloadDur = com.example.taczmeshloader.api.TmlDynamicState.akimboRightReloadDurationMs;
        if (rightReloadStart > 0L && rightReloadDur > 0L) {
            long rdt = now - rightReloadStart;
            if (rdt >= 0L && rdt < rightReloadDur) {
                float[][] trR = akimboReloadR.get(boneName);
                if (trR != null) {
                    applySampledTrack(trR, rdt / (float) rightReloadDur, ps, accum);
                    anyApplied = true;
                } else if (akimboReloadR.isEmpty() && isRightRoot) {
                    applyFallbackAkimboReloadDip(rdt / (float) rightReloadDur, false, ps, accum);
                    anyApplied = true;
                }
            }
        }

        // Independent side fire recoil (snappy 150ms for rapid-click dumping)
        if (isLeftRoot || isRightRoot) {
            long fireMs = isLeftRoot
                    ? com.example.taczmeshloader.api.TmlDynamicState.lastAkimboLeftFireMs
                    : com.example.taczmeshloader.api.TmlDynamicState.lastAkimboRightFireMs;
            if (fireMs > 0L) {
                long dt = now - fireMs;
                if (dt >= 0L && dt < 150L) {
                    float t = dt / 150.0f;
                    float kick = (float) (Math.sin(Math.min(1.0f, t * 4.5f) * (Math.PI * 0.5)) * Math.pow(1.0f - t, 1.8));
                    float dz = 0.14f * kick;
                    float rx = 16.0f * kick;
                    ps.translate(0.0f, 0.0f, dz);
                    ps.mulPose(com.mojang.math.Axis.XP.rotationDegrees(rx));
                    accum[2] += dz;
                    accum[3] += rx;
                    anyApplied = true;
                }
            }
            if (anyApplied) {
                com.example.taczmeshloader.api.TmlDynamicState.setAkimboArmOverlay(
                        isLeftRoot, accum[0], accum[1], accum[2], accum[3], accum[4], accum[5]);
            } else {
                com.example.taczmeshloader.api.TmlDynamicState.clearAkimboArmOverlay(isLeftRoot);
            }
        }
    }

    private static void applyFallbackAkimboReloadDip(float p, boolean isLeft, PoseStack ps, float[] accum) {
        float dip;
        if (p < 0.22f) {
            dip = p / 0.22f;
        } else if (p < 0.78f) {
            dip = 1.0f;
        } else {
            float t = (p - 0.78f) / 0.22f;
            dip = 1.0f - t * t;
        }
        float sideSign = isLeft ? -1.0f : 1.0f;
        float dy = -0.24f * dip;
        float dz = 0.08f * dip;
        float rx = -32.0f * dip;
        float rz = 28.0f * dip * sideSign;
        ps.translate(0.0f, dy, dz);
        ps.mulPose(com.mojang.math.Axis.XP.rotationDegrees(rx));
        ps.mulPose(com.mojang.math.Axis.ZP.rotationDegrees(rz));
        if (accum != null) {
            accum[1] += dy;
            accum[2] += dz;
            accum[3] += rx;
            accum[5] += rz;
        }
    }

    /** 指定ボーン配下を通常描画から除外する（additional_magazine アニメーション中に使用） */
    public void setExcludeSubtree(String rootBoneName) {
        if (rootBoneName.equals(excludeSubtreeRoot)) return;
        excludeSubtreeRoot = rootBoneName;
        excludedBones.clear();
        IPolyMeshBone bone = findBone(this.root, rootBoneName);
        if (bone != null) collectSubtreeBones(bone, excludedBones);
    }

    public void addExcludeSubtree(String rootBoneName) {
        IPolyMeshBone bone = findBone(this.root, rootBoneName);
        if (bone != null) {
            collectSubtreeBones(bone, excludedBones);
            excludeSubtreeRoot = null;
        }
    }

    public void clearExcludeSubtree() {
        excludeSubtreeRoot = null;
        excludedBones.clear();
    }

    private void collectSubtreeBones(IPolyMeshBone bone, Set<String> result) {
        result.add(bone.getName());
        for (IPolyMeshBone child : bone.getChildren()) collectSubtreeBones(child, result);
    }

    public void renderSubtree(String rootBoneName, PoseStack ps, MultiBufferSource buf,
                              ResourceLocation tex, int light, int overlay, boolean useVBO) {
        IPolyMeshBone targetBone = findBone(this.root, rootBoneName);
        if (targetBone == null) return;
        VertexConsumer vc = buf.getBuffer(RenderType.entityCutoutNoCull(tex));
        renderBonesConsumer(targetBone, ps, vc, light, overlay, 1f, 1f, 1f, 1f, false);
    }

    /**
     * additional_magazine の FunctionalRenderer から直接呼ぶ版。
     * TacZ が用意した VertexConsumer にそのまま書き込むため
     * MultiBufferSource / endBatch / turnOnLightLayer は一切不要。
     *
     * @param vertexConsumer TacZ の IFunctionalRenderer が渡す VertexConsumer
     */
    public void renderSubtreeDirect(String rootBoneName, PoseStack ps,
                                    VertexConsumer vertexConsumer, int light, int overlay) {
        IPolyMeshBone targetBone = findBone(this.root, rootBoneName);
        if (targetBone == null) return;
        renderBonesConsumer(targetBone, ps, vertexConsumer, light, overlay, 1f, 1f, 1f, 1f, false);
    }

    public void renderBonesStencilOnly(String rootBoneName, PoseStack ps, MultiBufferSource buf,
                                       ResourceLocation tex, int light, int overlay) {
        IPolyMeshBone bone = findBone(this.root, rootBoneName);
        if (bone == null) return;
        VertexConsumer vc = buf.getBuffer(RenderType.entityCutoutNoCull(tex));
        renderBonesConsumer(bone, ps, vc, light, overlay, 0f, 0f, 0f, 0f, false);
    }

    // =========================================================================
    // ステンシル専用ボーン（TacZ ocular 系）対応
    // =========================================================================

    /** ocular 系ボーン（とその配下）を登録する。モデル読み込み時に 1 回だけ呼ぶ想定。 */
    public void setOcularSubtrees(Collection<String> rootBoneNames) {
        collectSubtrees(rootBoneNames, ocularBones);
        specialRootBones.addAll(rootBoneNames);
    }

    /**
     * division 系ボーン（とその配下）を登録する。モデル読み込み時に 1 回だけ呼ぶ想定。
     * 登録したボーンは常に通常描画パスから除外される。
     */
    public void setDivisionSubtrees(Collection<String> rootBoneNames) {
        collectSubtrees(rootBoneNames, divisionBones);
        specialRootBones.addAll(rootBoneNames);
    }

    /** ocular_ring ボーン（とその配下）を登録する。モデル読み込み時に 1 回だけ呼ぶ想定。 */
    public void setOcularRingSubtrees(Collection<String> rootBoneNames) {
        collectSubtrees(rootBoneNames, ocularRingBones);
    }

    private void collectSubtrees(Collection<String> rootBoneNames, Set<String> result) {
        result.clear();
        for (String name : rootBoneNames) {
            IPolyMeshBone bone = findBone(this.root, name);
            if (bone != null) collectSubtreeBones(bone, result);
        }
    }

    /** true にすると、ocular 系ボーンを通常描画パスから除外する */
    public void setOcularBonesHidden(boolean hidden) {
        this.ocularBonesHidden = hidden;
    }

    /** true にすると、ocular_ring ボーンを通常描画パスから除外する */
    public void setOcularRingBonesHidden(boolean hidden) {
        this.ocularRingBonesHidden = hidden;
    }

    /**
     * TacZ の renderTempPart() から呼ばれ、指定ボーン配下のメッシュを
     * 渡された VertexConsumer に書き込む。
     *
     * <p>キューブと同じ扱いにするため、isVisible()、excludedBones、各 hidden フラグ、
     * translucent 分割はすべて無視する。面は両面で書き込む（TacZ の RenderType は
     * 裏面カリングありのため。{@link PolyMesh#compileConsumerDoubleSided} 参照）。GL のステンシル／カラーマスク／デプスマスク状態は
     * TacZ 側が設定済みのものをそのまま使う（ここでは一切触らない）。</p>
     *
     * <p>poseStack には対象ボーンの「親まで」の変換が適用済みである前提。
     * 対象ボーン自身の変換はここで適用する（BedrockPart.render() と同じ）。</p>
     *
     * <p>描画対象の配下に別の ocular / division ボーンがある場合、それは描かない
     * （キューブの場合も、それらは TacZ によって非表示にされているため描かれない）。</p>
     */
    public void renderSubtreeForStencil(String rootBoneName, PoseStack ps,
                                        VertexConsumer vc, int light, int overlay) {
        IPolyMeshBone bone = findBone(this.root, rootBoneName);
        if (bone == null) return;
        renderBonesForStencil(bone, ps, vc, light, overlay, true);
    }

    private void renderBonesForStencil(IPolyMeshBone bone, PoseStack ps, VertexConsumer vc,
                                       int light, int overlay, boolean isTop) {
        if (!meshAncestorBones.contains(bone.getName())) return;
        if (!isTop && specialRootBones.contains(bone.getName())) return;

        ps.pushPose();
        bone.applyTransform(ps);

        List<PolyMesh> meshes = meshMap.get(bone.getName());
        if (meshes != null) {
            int actualLight = (bone.isIlluminated() || illuminatedBones.contains(bone.getName())) ? 15728880 : light;
            for (PolyMesh mesh : meshes) mesh.compileConsumerDoubleSided(ps.last(), vc, actualLight, overlay, 1f, 1f, 1f, 1f);
        }
        for (IPolyMeshBone child : bone.getChildren()) {
            renderBonesForStencil(child, ps, vc, light, overlay, false);
        }

        ps.popPose();
    }

    // =========================================================================
    // TaCZ: Scope Overhaul（TSO）互換
    // =========================================================================

    /**
     * 指定ボーン配下のメッシュが占める範囲を、そのボーンのローカル座標（ピクセル単位）で返す。
     * TacZ のキューブ（BedrockCubeBox の min/max）と同じ座標系・単位。
     *
     * <p>対象は {@link #renderSubtreeForStencil} と同じ（配下にある別の ocular / division は含めない）。</p>
     *
     * @return {minX, minY, minZ, maxX, maxY, maxZ}。メッシュが無ければ null
     */
    public float[] computeSubtreeBoundsInBoneSpace(String rootBoneName) {
        IPolyMeshBone bone = findBone(this.root, rootBoneName);
        if (bone == null) return null;
        float[] bounds = {Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE,
                -Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE};
        collectBounds(bone, new PoseStack(), bounds, true);
        return bounds[0] > bounds[3] ? null : bounds;
    }

    private void collectBounds(IPolyMeshBone bone, PoseStack ps, float[] bounds, boolean isTop) {
        if (!meshAncestorBones.contains(bone.getName())) return;
        if (!isTop && specialRootBones.contains(bone.getName())) return;

        ps.pushPose();
        // 対象ボーン自身の変換は含めない（ボーンのローカル座標で範囲を求めるため）
        if (!isTop) bone.applyTransform(ps);

        List<PolyMesh> meshes = meshMap.get(bone.getName());
        if (meshes != null) {
            for (PolyMesh mesh : meshes) mesh.expandBounds(ps.last().pose(), bounds);
        }
        for (IPolyMeshBone child : bone.getChildren()) {
            collectBounds(child, ps, bounds, false);
        }

        ps.popPose();
    }

    /**
     * TSO の遅延描画用。指定ボーン配下のメッシュを、渡された VertexConsumer に両面で書き込む。
     *
     * <p>{@link #renderSubtreeForStencil} と違い、poseStack には対象ボーン自身の変換まで
     * 適用済みである前提（BedrockPart がキューブを描くときと同じ状態）。</p>
     */
    public void renderSubtreeInBoneSpace(String rootBoneName, PoseStack ps, VertexConsumer vc,
                                         int light, int overlay, float r, float g, float b, float a) {
        IPolyMeshBone bone = findBone(this.root, rootBoneName);
        if (bone == null) return;
        renderBonesInBoneSpace(bone, ps, vc, light, overlay, r, g, b, a, true);
    }

    private void renderBonesInBoneSpace(IPolyMeshBone bone, PoseStack ps, VertexConsumer vc,
                                        int light, int overlay, float r, float g, float b, float a,
                                        boolean isTop) {
        if (!meshAncestorBones.contains(bone.getName())) return;
        if (!isTop && specialRootBones.contains(bone.getName())) return;

        ps.pushPose();
        if (!isTop) bone.applyTransform(ps);

        List<PolyMesh> meshes = meshMap.get(bone.getName());
        if (meshes != null) {
            int actualLight = (bone.isIlluminated() || illuminatedBones.contains(bone.getName())) ? 15728880 : light;
            for (PolyMesh mesh : meshes) mesh.compileConsumerDoubleSided(ps.last(), vc, actualLight, overlay, r, g, b, a);
        }
        for (IPolyMeshBone child : bone.getChildren()) {
            renderBonesInBoneSpace(child, ps, vc, light, overlay, r, g, b, a, false);
        }

        ps.popPose();
    }

    /** ボーン名でツリーを検索する */
    private IPolyMeshBone findBone(IPolyMeshBone bone, String name) {
        if (name.equals(bone.getName())) return bone;
        for (IPolyMeshBone child : bone.getChildren()) {
            IPolyMeshBone found = findBone(child, name);
            if (found != null) return found;
        }
        return null;
    }

    public boolean hasMeshInSubtree(String boneName) {
        IPolyMeshBone bone = findBone(this.root, boneName);
        if (bone == null) return false;
        return hasMeshInSubtreeInternal(bone);
    }

    private boolean hasMeshInSubtreeInternal(IPolyMeshBone bone) {
        if (meshMap.containsKey(bone.getName())) return true;
        for (IPolyMeshBone child : bone.getChildren()) {
            if (hasMeshInSubtreeInternal(child)) return true;
        }
        return false;
    }

    public void close() {
        for (List<PolyMesh> meshes : meshMap.values()) {
            for (PolyMesh m : meshes) m.close();
        }
    }
}
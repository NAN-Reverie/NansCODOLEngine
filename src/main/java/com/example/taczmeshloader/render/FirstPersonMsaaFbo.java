package com.example.taczmeshloader.render;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.tacz.guns.client.renderer.scope.ScopeThermalRenderer;
import com.tacz.guns.compat.iris.IrisCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.world.item.ItemDisplayContext;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;

/**
 * First-person dedicated adaptive supersampled (up to 2x SSAA) + MSAA offscreen FBO
 * for both surface shading/specular and geometric silhouette anti-aliasing on NCE/CODOL
 * PolyMesh guns (disabled automatically when Iris shaderpacks or scopes are active).
 */
@OnlyIn(Dist.CLIENT)
public final class FirstPersonMsaaFbo {

    private static int msaaFbo = 0;
    private static int msaaColorRbo = 0;
    private static int msaaDepthStencilRbo = 0;
    private static int resolveFbo = 0;
    private static int resolveColorTex = 0;
    private static int resolveDepthStencilRbo = 0;
    private static int winWidth = 0;
    private static int winHeight = 0;
    private static int fboWidth = 0;
    private static int fboHeight = 0;
    private static int fboSamples = 0;
    private static boolean disabledByError = false;

    private static boolean active = false;
    private static int prevDrawFbo = 0;
    private static int prevReadFbo = 0;
    private static final int[] PREV_VIEWPORT = new int[4];

    private FirstPersonMsaaFbo() {}

    public static boolean begin(ItemDisplayContext transformType, boolean hasScope, MultiBufferSource bufferSource) {
        if (disabledByError || active) {
            return false;
        }
        if (transformType == null || !transformType.firstPerson() || hasScope) {
            return false;
        }
        if (ScreenRenderTracker.isRenderingScreen() || IrisCompat.isUsingRenderPack()) {
            return false;
        }
        if (bufferSource instanceof ScopeThermalRenderer.ThermalBuffers) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getWindow() == null) {
            return false;
        }
        int w = mc.getWindow().getWidth();
        int h = mc.getWindow().getHeight();
        if (w <= 0 || h <= 0) {
            return false;
        }
        try {
            if (!ensureAllocated(w, h)) {
                return false;
            }
            if (bufferSource instanceof MultiBufferSource.BufferSource bs) {
                bs.endBatch();
            }
            prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
            prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
            GL11.glGetIntegerv(GL11.GL_VIEWPORT, PREV_VIEWPORT);

            if (fboSamples >= 2) {
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, msaaFbo);
                GL11.glEnable(GL13.GL_MULTISAMPLE);
            } else {
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, resolveFbo);
            }
            GL11.glViewport(0, 0, fboWidth, fboHeight);
            GL11.glColorMask(true, true, true, true);
            GL11.glDepthMask(true);
            GL11.glStencilMask(0xFF);
            GL11.glClearColor(0.0f, 0.0f, 0.0f, 0.0f);
            GL11.glClearDepth(1.0);
            GL11.glClearStencil(0);
            GL11.glClear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT | GL11.GL_STENCIL_BUFFER_BIT);
            active = true;
            return true;
        } catch (Throwable t) {
            disabledByError = true;
            active = false;
            return false;
        }
    }

    public static void endAndComposite(MultiBufferSource bufferSource) {
        if (!active) {
            return;
        }
        active = false;
        try {
            if (bufferSource instanceof MultiBufferSource.BufferSource bs) {
                bs.endBatch();
            }
            int w = fboWidth;
            int h = fboHeight;

            if (fboSamples >= 2) {
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, msaaFbo);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, resolveFbo);
                GL30.glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);
            }

            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            GL11.glViewport(PREV_VIEWPORT[0], PREV_VIEWPORT[1], PREV_VIEWPORT[2], PREV_VIEWPORT[3]);
            GL11.glDisable(GL13.GL_MULTISAMPLE);

            compositeFullscreenQuad();
        } catch (Throwable t) {
            disabledByError = true;
            try {
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
                GL11.glViewport(PREV_VIEWPORT[0], PREV_VIEWPORT[1], PREV_VIEWPORT[2], PREV_VIEWPORT[3]);
            } catch (Throwable ignored) {}
        }
    }

    private static void compositeFullscreenQuad() {
        ShaderInstance shader = GameRenderer.getPositionTexShader();
        if (shader == null || resolveColorTex == 0) {
            return;
        }
        Matrix4f savedProj = new Matrix4f(RenderSystem.getProjectionMatrix());
        var savedSorting = RenderSystem.getVertexSorting();
        var savedMv = RenderSystem.getModelViewStack();
        savedMv.pushMatrix();
        savedMv.identity();
        RenderSystem.applyModelViewMatrix();
        RenderSystem.setProjectionMatrix(new Matrix4f().identity(), com.mojang.blaze3d.vertex.VertexSorting.ORTHOGRAPHIC_Z);

        RenderSystem.disableDepthTest();
        RenderSystem.depthMask(false);
        RenderSystem.disableCull();
        RenderSystem.enableBlend();
        // Premultiplied alpha composite from supersampled/multisampled offscreen target
        RenderSystem.blendFuncSeparate(
                GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA
        );
        RenderSystem.setShader(GameRenderer::getPositionTexShader);
        RenderSystem.setShaderTexture(0, resolveColorTex);
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);

        BufferBuilder bb = Tesselator.getInstance().begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX);
        bb.addVertex(-1.0f, -1.0f, 0.0f).setUv(0.0f, 0.0f);
        bb.addVertex( 1.0f, -1.0f, 0.0f).setUv(1.0f, 0.0f);
        bb.addVertex( 1.0f,  1.0f, 0.0f).setUv(1.0f, 1.0f);
        bb.addVertex(-1.0f,  1.0f, 0.0f).setUv(0.0f, 1.0f);
        BufferUploader.drawWithShader(bb.buildOrThrow());

        RenderSystem.defaultBlendFunc();
        RenderSystem.disableBlend();
        RenderSystem.enableCull();
        RenderSystem.depthMask(true);
        RenderSystem.enableDepthTest();
        RenderSystem.setProjectionMatrix(savedProj, savedSorting);
        savedMv.popMatrix();
        RenderSystem.applyModelViewMatrix();
    }

    private static boolean ensureAllocated(int winW, int winH) {
        if ((msaaFbo != 0 || resolveFbo != 0) && winWidth == winW && winHeight == winH) {
            return true;
        }
        destroy();
        int maxRbo = GL11.glGetInteger(GL30.GL_MAX_RENDERBUFFER_SIZE);
        int maxTex = GL11.glGetInteger(GL11.GL_MAX_TEXTURE_SIZE);
        int maxDim = Math.min(4096, Math.min(maxRbo, maxTex));
        float scale = Math.min(2.0f, Math.min((float) maxDim / winW, (float) maxDim / winH));
        if (scale < 1.0f) {
            scale = 1.0f;
        }
        int ssW = Math.max(winW, Math.round(winW * scale));
        int ssH = Math.max(winH, Math.round(winH * scale));

        int maxSamples = GL11.glGetInteger(GL30.GL_MAX_SAMPLES);
        int samples = (scale >= 1.5f) ? Math.min(2, maxSamples) : Math.min(4, maxSamples);
        if (scale <= 1.01f && samples < 2) {
            return false;
        }

        int prevDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevRbo = GL11.glGetInteger(GL30.GL_RENDERBUFFER_BINDING);
        int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);

        int msaaStatus = GL30.GL_FRAMEBUFFER_COMPLETE;
        if (samples >= 2) {
            msaaFbo = GL30.glGenFramebuffers();
            msaaColorRbo = GL30.glGenRenderbuffers();
            msaaDepthStencilRbo = GL30.glGenRenderbuffers();

            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, msaaFbo);
            GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, msaaColorRbo);
            GL30.glRenderbufferStorageMultisample(GL30.GL_RENDERBUFFER, samples, GL11.GL_RGBA8, ssW, ssH);
            GL30.glFramebufferRenderbuffer(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL30.GL_RENDERBUFFER, msaaColorRbo);

            GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, msaaDepthStencilRbo);
            GL30.glRenderbufferStorageMultisample(GL30.GL_RENDERBUFFER, samples, GL30.GL_DEPTH24_STENCIL8, ssW, ssH);
            GL30.glFramebufferRenderbuffer(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_DEPTH_STENCIL_ATTACHMENT, GL30.GL_RENDERBUFFER, msaaDepthStencilRbo);

            msaaStatus = GL30.glCheckFramebufferStatus(GL30.GL_DRAW_FRAMEBUFFER);
        }

        resolveFbo = GL30.glGenFramebuffers();
        resolveColorTex = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, resolveColorTex);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, ssW, ssH, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);

        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, resolveFbo);
        GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, resolveColorTex, 0);
        if (samples < 2) {
            resolveDepthStencilRbo = GL30.glGenRenderbuffers();
            GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, resolveDepthStencilRbo);
            GL30.glRenderbufferStorage(GL30.GL_RENDERBUFFER, GL30.GL_DEPTH24_STENCIL8, ssW, ssH);
            GL30.glFramebufferRenderbuffer(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_DEPTH_STENCIL_ATTACHMENT, GL30.GL_RENDERBUFFER, resolveDepthStencilRbo);
        }
        int resolveStatus = GL30.glCheckFramebufferStatus(GL30.GL_DRAW_FRAMEBUFFER);

        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
        GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, prevRbo);
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDraw);

        if (msaaStatus != GL30.GL_FRAMEBUFFER_COMPLETE || resolveStatus != GL30.GL_FRAMEBUFFER_COMPLETE) {
            destroy();
            disabledByError = true;
            return false;
        }
        winWidth = winW;
        winHeight = winH;
        fboWidth = ssW;
        fboHeight = ssH;
        fboSamples = samples;
        return true;
    }

    private static void destroy() {
        if (msaaFbo != 0) { GL30.glDeleteFramebuffers(msaaFbo); msaaFbo = 0; }
        if (msaaColorRbo != 0) { GL30.glDeleteRenderbuffers(msaaColorRbo); msaaColorRbo = 0; }
        if (msaaDepthStencilRbo != 0) { GL30.glDeleteRenderbuffers(msaaDepthStencilRbo); msaaDepthStencilRbo = 0; }
        if (resolveFbo != 0) { GL30.glDeleteFramebuffers(resolveFbo); resolveFbo = 0; }
        if (resolveColorTex != 0) { GL11.glDeleteTextures(resolveColorTex); resolveColorTex = 0; }
        if (resolveDepthStencilRbo != 0) { GL30.glDeleteRenderbuffers(resolveDepthStencilRbo); resolveDepthStencilRbo = 0; }
        winWidth = 0;
        winHeight = 0;
        fboWidth = 0;
        fboHeight = 0;
        fboSamples = 0;
    }
}

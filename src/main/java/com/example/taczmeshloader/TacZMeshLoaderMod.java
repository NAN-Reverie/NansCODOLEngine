package com.example.taczmeshloader;

import com.example.taczmeshloader.render.MeshyBatchFlushHandler;
import com.example.taczmeshloader.render.NceScopeHudOverlay;
import com.example.taczmeshloader.render.ShaderStateTracker;
import com.example.taczmeshloader.render.TmlShaders;
import com.example.taczmeshloader.render.light.NceLightCommand;
import com.example.taczmeshloader.render.vfx.LumenFxBridge;
import com.example.taczmeshloader.render.vfx.NceWeaponFxRegistry;
import com.example.taczmeshloader.tacz.NceKillCounterHandler;
import com.example.taczmeshloader.tacz.TaczMeshyIntegration;
import com.mojang.logging.LogUtils;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLLoader;
import net.neoforged.neoforge.common.NeoForge;
import org.slf4j.Logger;

@Mod(TacZMeshLoaderMod.MOD_ID)
public class TacZMeshLoaderMod {

    public static final String MOD_ID = "nan_codol_engine";
    private static final Logger LOGGER = LogUtils.getLogger();

    public TacZMeshLoaderMod(IEventBus modEventBus, ModContainer container) {
        LOGGER.info("[NCE] Initialized.");
        NeoForge.EVENT_BUS.addListener(NceKillCounterHandler::onLivingDeath);

        if (FMLLoader.getDist() == Dist.CLIENT) {
            modEventBus.addListener(TaczMeshyIntegration::onClientSetup);
            modEventBus.addListener(TmlShaders::onRegisterShaders);
            modEventBus.addListener(NceWeaponFxRegistry::onRegisterClientReloadListeners);
            LOGGER.info("[NCE] Registered TacZ client setup & shader listeners.");

            // フレームレベルの translucent バッチフラッシュハンドラを登録
            NeoForge.EVENT_BUS.register(MeshyBatchFlushHandler.class);
            LOGGER.info("[NCE] Registered batch flush handler.");

            // Iris シェーダー切り替え時に VBO キャッシュを無効化するトラッカーを登録
            NeoForge.EVENT_BUS.register(ShaderStateTracker.class);
            NeoForge.EVENT_BUS.addListener(LumenFxBridge::onClientTick);
            NeoForge.EVENT_BUS.addListener(NceLightCommand::onRegisterClientCommands);
            NeoForge.EVENT_BUS.addListener(NceScopeHudOverlay::onClientTick);
            NeoForge.EVENT_BUS.addListener(NceScopeHudOverlay::onComputeFov);
            NeoForge.EVENT_BUS.addListener(NceScopeHudOverlay::onRenderGuiPost);
            LOGGER.info("[NCE] Registered shader state tracker, LumenFX tick hook, 2D scope overlay & /ncenginelight command.");
        }
    }
}

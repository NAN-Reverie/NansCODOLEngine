package com.example.taczmeshloader.render.light;

import com.example.taczmeshloader.config.TmlClientConfig;
import com.example.taczmeshloader.render.KillCounterRenderer;
import com.example.taczmeshloader.render.NceScopeHudOverlay;
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;

/**
 * Runtime client command for previewing NCE's built-in slim NAN lighting engine:
 * /ncenginelight [status|on|off|normal on|off|spec on|off|flow on|off|cube on|off|reload]
 */
@OnlyIn(Dist.CLIENT)
public final class NceLightCommand {

    private NceLightCommand() {}

    public static void onRegisterClientCommands(RegisterClientCommandsEvent event) {
        CommandDispatcher<CommandSourceStack> d = event.getDispatcher();
        d.register(Commands.literal("ncenginelight")
                .executes(ctx -> sendStatus(ctx.getSource()))
                .then(Commands.literal("status")
                        .executes(ctx -> sendStatus(ctx.getSource())))
                .then(Commands.literal("on")
                        .executes(ctx -> {
                            TmlClientConfig.setNceLightEnabled(true);
                            return sendStatus(ctx.getSource());
                        }))
                .then(Commands.literal("off")
                        .executes(ctx -> {
                            TmlClientConfig.setNceLightEnabled(false);
                            return sendStatus(ctx.getSource());
                        }))
                .then(Commands.literal("normal")
                        .then(Commands.literal("on").executes(ctx -> {
                            TmlClientConfig.setNceLightNormalEnabled(true);
                            return sendStatus(ctx.getSource());
                        }))
                        .then(Commands.literal("off").executes(ctx -> {
                            TmlClientConfig.setNceLightNormalEnabled(false);
                            return sendStatus(ctx.getSource());
                        })))
                .then(Commands.literal("spec")
                        .then(Commands.literal("on").executes(ctx -> {
                            TmlClientConfig.setNceLightSpecEnabled(true);
                            return sendStatus(ctx.getSource());
                        }))
                        .then(Commands.literal("off").executes(ctx -> {
                            TmlClientConfig.setNceLightSpecEnabled(false);
                            return sendStatus(ctx.getSource());
                        })))
                .then(Commands.literal("flow")
                        .then(Commands.literal("on").executes(ctx -> {
                            TmlClientConfig.setNceLightFlowEnabled(true);
                            return sendStatus(ctx.getSource());
                        }))
                        .then(Commands.literal("off").executes(ctx -> {
                            TmlClientConfig.setNceLightFlowEnabled(false);
                            return sendStatus(ctx.getSource());
                        })))
                .then(Commands.literal("cube")
                        .then(Commands.literal("on").executes(ctx -> {
                            TmlClientConfig.setNceLightCubeEnabled(true);
                            return sendStatus(ctx.getSource());
                        }))
                        .then(Commands.literal("off").executes(ctx -> {
                            TmlClientConfig.setNceLightCubeEnabled(false);
                            return sendStatus(ctx.getSource());
                        })))
                .then(Commands.literal("reload")
                        .executes(ctx -> {
                            NceLightRenderType.clearCache();
                            KillCounterRenderer.clearCache();
                            NceScopeHudOverlay.clearCache();
                            ctx.getSource().sendSuccess(() -> Component.literal("§a[NCE] 已清除光照、击杀计数器与 2D 镜面贴图缓存并将在下帧重新探测。"), false);
                            return 1;
                        }))
        );
    }

    private static int sendStatus(CommandSourceStack source) {
        source.sendSuccess(() -> Component.literal("§6[NCE] " + TmlClientConfig.formatNceLightStatus()), false);
        return 1;
    }
}

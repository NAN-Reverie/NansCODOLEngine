package com.example.taczmeshloader.tacz;

import com.tacz.guns.api.item.IGun;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;

/**
 * Generic per-gun kill counter tracker storing kills in {@code DataComponents.CUSTOM_DATA}
 * under {@code codol_kill_count} for any TaCZ weapon rendered with {@code killcounter_holo}.
 *
 * <p>Automatically defers when {@code nansdream} is loaded to avoid double-counting.</p>
 */
public final class NceKillCounterHandler {

    public static final String KILL_COUNT_KEY = "codol_kill_count";
    private static final int MAX_KILLS = 9999;
    private static final boolean EXTERNAL_TRACKER_ACTIVE = ModList.get().isLoaded("nansdream");

    private NceKillCounterHandler() {
    }

    public static void onLivingDeath(LivingDeathEvent event) {
        if (EXTERNAL_TRACKER_ACTIVE) {
            return;
        }
        LivingEntity victim = event.getEntity();
        if (victim.level().isClientSide()) {
            return;
        }
        ServerPlayer killer = null;
        Entity direct = event.getSource().getEntity();
        if (direct instanceof ServerPlayer sp) {
            killer = sp;
        } else if (victim.getKillCredit() instanceof ServerPlayer sp) {
            killer = sp;
        }
        if (killer == null) {
            return;
        }
        ItemStack gunStack = killer.getMainHandItem();
        if (gunStack.isEmpty() || !(gunStack.getItem() instanceof IGun)) {
            gunStack = killer.getOffhandItem();
            if (gunStack.isEmpty() || !(gunStack.getItem() instanceof IGun)) {
                return;
            }
        }
        IGun iGun = (IGun) gunStack.getItem();
        if (iGun.getGunId(gunStack) == null) {
            return;
        }
        CustomData.update(DataComponents.CUSTOM_DATA, gunStack, tag -> {
            int next = Math.min(MAX_KILLS, Math.max(0, tag.getInt(KILL_COUNT_KEY)) + 1);
            tag.putInt(KILL_COUNT_KEY, next);
        });
    }
}

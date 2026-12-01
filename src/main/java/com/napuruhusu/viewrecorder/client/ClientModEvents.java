package com.napuruhusu.viewrecorder.client;

import com.napuruhusu.viewrecorder.ViewRecorderMod;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/** MODバスのクライアントイベント。 */
@Mod.EventBusSubscriber(modid = ViewRecorderMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
public final class ClientModEvents {
    @SubscribeEvent
    public static void onRegisterKeys(RegisterKeyMappingsEvent event) {
        event.register(ModKeyMappings.TOGGLE_RECORD);
        event.register(ModKeyMappings.OPEN_SETTINGS);
    }

    private ClientModEvents() {
    }
}

package com.napuruhusu.viewrecorder;

import com.mojang.logging.LogUtils;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.IExtensionPoint;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraftforge.network.NetworkConstants;
import org.slf4j.Logger;

/**
 * View Recorder - プレイヤー視点を録画するクライアント専用mod。
 * このクラスにはクライアント専用クラスへの参照を書かない（専用サーバーでも安全にロードできるように）。
 */
@Mod(ViewRecorderMod.MOD_ID)
public class ViewRecorderMod {
    public static final String MOD_ID = "viewrecorder";
    public static final Logger LOGGER = LogUtils.getLogger();

    public ViewRecorderMod() {
        if (FMLEnvironment.dist == Dist.CLIENT) {
            ModLoadingContext.get().registerConfig(ModConfig.Type.CLIENT, RecorderConfig.SPEC);
            com.napuruhusu.viewrecorder.client.ClientInit.init();
        }

        // サーバー側にこのmodが無くても接続できる（クライアント専用mod）
        ModLoadingContext.get().registerExtensionPoint(
                IExtensionPoint.DisplayTest.class,
                () -> new IExtensionPoint.DisplayTest(() -> NetworkConstants.IGNORESERVERONLY, (remote, isServer) -> true));
    }
}

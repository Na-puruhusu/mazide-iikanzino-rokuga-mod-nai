package com.napuruhusu.viewrecorder.client;

import net.minecraftforge.client.ConfigScreenHandler;
import net.minecraftforge.fml.ModLoadingContext;

/** クライアント専用の初期化。専用サーバーでは呼ばれない（クラスも読み込まれない）。 */
public final class ClientInit {
    public static void init() {
        // Modsメニューの「設定」ボタンから設定画面を開けるようにする
        ModLoadingContext.get().registerExtensionPoint(
                ConfigScreenHandler.ConfigScreenFactory.class,
                () -> new ConfigScreenHandler.ConfigScreenFactory((minecraft, parent) -> new SettingsScreen(parent)));
    }

    private ClientInit() {
    }
}

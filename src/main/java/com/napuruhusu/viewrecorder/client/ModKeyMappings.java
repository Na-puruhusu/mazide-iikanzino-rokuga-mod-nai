package com.napuruhusu.viewrecorder.client;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraftforge.client.settings.KeyConflictContext;
import org.lwjgl.glfw.GLFW;

public final class ModKeyMappings {
    /** 録画の開始/停止（初期キー: F9）。 */
    public static final KeyMapping TOGGLE_RECORD = new KeyMapping(
            "key.viewrecorder.toggle",
            KeyConflictContext.UNIVERSAL,
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_F9,
            "key.categories.viewrecorder");

    private ModKeyMappings() {
    }
}

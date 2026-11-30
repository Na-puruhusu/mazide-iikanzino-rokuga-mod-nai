package com.napuruhusu.viewrecorder.client;

import net.minecraft.resources.ResourceLocation;

/**
 * 録画中に再生された音1つ分の記録。録画終了後にこの記録から音声をミックスする。
 *
 * @param timeNanos   録画開始からの経過時間(ns)
 * @param path        音声ファイル(.ogg)の場所
 * @param volume      最終音量 (0-1、マスター/カテゴリ音量込み)
 * @param pitch       ピッチ(再生速度倍率)
 * @param positional  位置による減衰・定位を行うか
 * @param x           音源のX座標
 * @param y           音源のY座標
 * @param z           音源のZ座標
 * @param maxDistance 音が聞こえなくなる距離
 * @param listener    再生時点のプレイヤー視点
 */
public record SoundRecord(
        long timeNanos,
        ResourceLocation path,
        float volume,
        float pitch,
        boolean positional,
        double x,
        double y,
        double z,
        float maxDistance,
        ListenerState listener) {
}

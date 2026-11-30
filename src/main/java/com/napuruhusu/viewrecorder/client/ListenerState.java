package com.napuruhusu.viewrecorder.client;

/** 音の定位計算に使う、プレイヤー視点(カメラ)の位置と向き。 */
public record ListenerState(double x, double y, double z, float yawDegrees) {
}

package com.napuruhusu.viewrecorder.client;

import org.lwjgl.openal.ALC10;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * マイクラの {@code Library} が持つ「出力デバイス」と「OpenALコンテキスト」(どちらもlong型のポインタ)を読み書きする。
 *
 * <p>開発環境と実行環境でフィールド名が違う(難読化)ため、名前ではなく「long型の非staticフィールド」を
 * 宣言順に探し、{@code Library.init} 直後に現在のコンテキストと一致するかで取り違えがないか検証する。
 * 検証に通らなければ例外を投げ、呼び出し側は何も変更せずバニラのまま動かす。
 */
final class LibraryAccess {
    private final Object library;
    private final Field deviceField;
    private final Field contextField;

    private LibraryAccess(Object library, Field deviceField, Field contextField) {
        this.library = library;
        this.deviceField = deviceField;
        this.contextField = contextField;
    }

    static LibraryAccess of(Object library) throws ReflectiveOperationException {
        List<Field> longs = new ArrayList<>();
        for (Field field : library.getClass().getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) && field.getType() == long.class) {
                field.setAccessible(true);
                longs.add(field);
            }
        }
        if (longs.size() != 2) {
            throw new IllegalStateException("unexpected Library layout: " + longs.size() + " long fields");
        }
        long current = ALC10.alcGetCurrentContext();
        Field first = longs.get(0);
        Field second = longs.get(1);
        // 想定: 1つ目=デバイス, 2つ目=コンテキスト（init直後は、コンテキストが現在のコンテキストになっている）
        if (current != 0L && second.getLong(library) == current && first.getLong(library) != 0L) {
            return new LibraryAccess(library, first, second);
        }
        if (current != 0L && first.getLong(library) == current && second.getLong(library) != 0L) {
            return new LibraryAccess(library, second, first);
        }
        throw new IllegalStateException("could not identify the device/context fields of Library");
    }

    long device() throws IllegalAccessException {
        return deviceField.getLong(library);
    }

    long context() throws IllegalAccessException {
        return contextField.getLong(library);
    }

    void set(long device, long context) throws IllegalAccessException {
        deviceField.setLong(library, device);
        contextField.setLong(library, context);
    }
}

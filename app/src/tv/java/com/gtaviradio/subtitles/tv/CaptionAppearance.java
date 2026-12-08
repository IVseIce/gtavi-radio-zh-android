package com.gtaviradio.subtitles.tv;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.Gravity;

final class CaptionAppearance {
    enum Position {
        BOTTOM("底部", 0.872f, 0.95f),
        ABOVE("原版字幕上方", 0.468f, 0.748f),
        TOP("顶部", 0.08f, 0.36f);

        final String label;
        final float start;
        final float end;

        Position(String label, float start, float end) {
            this.label = label;
            this.start = start;
            this.end = end;
        }

        boolean atTop() {
            return this == TOP;
        }

        int gravity() {
            return (atTop() ? Gravity.TOP : Gravity.BOTTOM) | Gravity.CENTER_HORIZONTAL;
        }

    }

    enum Size {
        SMALL("小", 27), MEDIUM("普通", 32), LARGE("大", 40);

        final String label;
        final int fontPixels;

        Size(String label, int fontPixels) {
            this.label = label;
            this.fontPixels = fontPixels;
        }
    }

    final Position position;
    final Size size;

    private CaptionAppearance(Position position, Size size) {
        this.position = position;
        this.size = size;
    }

    static CaptionAppearance read(Context context) {
        SharedPreferences prefs = preferences(context);
        return new CaptionAppearance(
                Position.values()[prefs.getInt("position", Position.BOTTOM.ordinal())],
                Size.values()[prefs.getInt("size", Size.MEDIUM.ordinal())]);
    }

    static void changePosition(Context context) {
        int next = (read(context).position.ordinal() + 1) % Position.values().length;
        preferences(context).edit().putInt("position", next).apply();
    }

    static void changeSize(Context context) {
        int next = (read(context).size.ordinal() + 1) % Size.values().length;
        preferences(context).edit().putInt("size", next).apply();
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("caption_appearance", Context.MODE_PRIVATE);
    }
}

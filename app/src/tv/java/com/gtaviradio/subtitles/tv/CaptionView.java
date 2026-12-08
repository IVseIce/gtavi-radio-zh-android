package com.gtaviradio.subtitles.tv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.View;

final class CaptionView extends View {
    private static final int PRIMARY_COLOR = 0xfffafafa;
    private static final int SOURCE_COLOR = 0xffe5e5e5;
    private static final int OUTLINE_COLOR = 0xff141418;
    private final TextPaint primaryPaint = createPaint();
    private final TextPaint sourcePaint = createPaint();
    private StaticLayout primary;
    private StaticLayout source;
    private TvCaption cue;
    private CaptionAppearance appearance;
    private float scale;

    CaptionView(Context context) {
        super(context);
    }

    void setCaption(TvCaption cue, CaptionAppearance appearance, float scale) {
        this.cue = cue;
        this.appearance = appearance;
        this.scale = scale;
        layoutText(getWidth(), getHeight());
        invalidate();
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        layoutText(width, height);
    }

    private void layoutText(int width, int height) {
        if (cue == null || width < 1 || height < 1) {
            return;
        }
        int padding = Math.max(2, Math.round(3 * scale));
        int textWidth = Math.max(1, width - 2 * padding);
        float size = appearance.size.fontPixels * scale;
        primary = textLayout(cue.text, primaryPaint, textWidth, size, 2);
        source = sourceLayout(textWidth, size);
        while (textHeight() > height - 2 * padding && size > 12 * scale) {
            size -= scale;
            primary = textLayout(cue.text, primaryPaint, textWidth, size, 2);
            source = sourceLayout(textWidth, size);
        }
    }

    private StaticLayout sourceLayout(int width, float primarySize) {
        return cue.source.isEmpty() ? null
                : textLayout(cue.source, sourcePaint, width, primarySize * 0.80f, 1);
    }

    private static StaticLayout textLayout(String text, TextPaint paint, int width, float size, int lines) {
        paint.setTextSize(size);
        return StaticLayout.Builder.obtain(text, 0, text.length(), paint, width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                .setIncludePad(false)
                .setMaxLines(lines)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build();
    }

    private float textHeight() {
        return primary.getHeight() + (source == null ? 0 : lineGap() + source.getHeight());
    }

    private float lineGap() {
        return Math.max(2, Math.round(3 * scale));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (primary == null) {
            return;
        }
        float padding = Math.max(2, Math.round(3 * scale));
        float y = appearance.position.atTop() ? padding
                : Math.max(padding, getHeight() - padding - textHeight());
        canvas.save();
        canvas.translate(padding, y);
        drawLine(canvas, primary, primaryPaint, PRIMARY_COLOR);
        if (source != null) {
            canvas.translate(0, primary.getHeight() + lineGap());
            drawLine(canvas, source, sourcePaint, SOURCE_COLOR);
        }
        canvas.restore();
    }

    private void drawLine(Canvas canvas, StaticLayout layout, TextPaint paint, int color) {
        paint.setStrokeWidth(Math.max(1.5f, 2.5f * scale));
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(OUTLINE_COLOR);
        layout.draw(canvas);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color);
        layout.draw(canvas);
    }

    private static TextPaint createPaint() {
        TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        paint.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        return paint;
    }
}

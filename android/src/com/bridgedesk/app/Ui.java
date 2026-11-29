package com.bridgedesk.app;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.res.Resources;
import android.graphics.LinearGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.view.View;
import android.widget.TextView;

/**
 * Aria's look: a deep-space background, frosted "glass" cards with hairline neon edges, and a
 * cyan → violet accent gradient. Everything in the app pulls its colors and shapes from here.
 */
public final class Ui {
    private Ui() {}

    // palette
    public static final int BG0 = 0xFF04060D, BG1 = 0xFF0A1024, BG2 = 0xFF140B2E;
    public static final int GLASS = 0xCC10172B, GLASS_HI = 0xE6182240, EDGE = 0x5538BDF8, EDGE_SOFT = 0x332A3A66;
    public static final int CYAN = 0xFF22D3EE, VIOLET = 0xFFA78BFA, PINK = 0xFFF472B6;
    public static final int TEXT = 0xFFEAF2FF, MUTED = 0xFF93A4C8, DIM = 0xFF5F6F92;
    public static final int AMBER = 0xFFFBBF24, GREEN = 0xFF34D399, RED = 0xFFF87171;

    public static int dp(float v) { return Math.round(v * Resources.getSystem().getDisplayMetrics().density); }

    /** Full-screen background: deep navy into violet. */
    public static Drawable space() {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{BG0, BG1, BG2});
        return g;
    }

    private static Drawable ripple(Drawable content) {
        return new RippleDrawable(ColorStateList.valueOf(0x4422D3EE), content, null);
    }

    /** Frosted glass card with a faint neon edge. */
    public static GradientDrawable glass(float radiusDp) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{GLASS_HI, GLASS});
        g.setCornerRadius(dp(radiusDp));
        g.setStroke(dp(1), EDGE_SOFT);
        return g;
    }
    public static Drawable card() { return glass(18); }

    /** Brighter-edged glass, for things that want attention (focused input, live status). */
    public static Drawable neon(float radiusDp) {
        GradientDrawable g = glass(radiusDp);
        g.setStroke(dp(1), EDGE);
        return g;
    }

    /** Primary action: the cyan → violet gradient pill. */
    public static Drawable primary() {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{0xFF06B6D4, 0xFF8B5CF6});
        g.setCornerRadius(dp(22));
        return ripple(g);
    }
    /** Secondary action / unselected tab: a quiet glass pill. */
    public static Drawable chip() {
        GradientDrawable g = new GradientDrawable();
        g.setColor(0x99172038);
        g.setCornerRadius(dp(22));
        g.setStroke(dp(1), EDGE_SOFT);
        return ripple(g);
    }
    /** Warning / approval card: amber glass. */
    public static Drawable amber() {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xE62A1E0A, 0xCC1A1408});
        g.setCornerRadius(dp(18));
        g.setStroke(dp(1), 0x66FBBF24);
        return g;
    }
    /** Chat bubbles: the user's in the accent gradient, Aria's in glass; one tucked corner each. */
    public static Drawable bubble(boolean user) {
        GradientDrawable g = user
                ? new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{0xFF0891B2, 0xFF7C3AED})
                : new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{GLASS_HI, GLASS});
        float r = dp(18), s = dp(5);
        g.setCornerRadii(user ? new float[]{r, r, r, r, s, s, r, r} : new float[]{r, r, r, r, r, r, s, s});
        if (!user) g.setStroke(dp(1), EDGE_SOFT);
        return g;
    }
    /** A glowing status dot. */
    public static Drawable dot(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        g.setStroke(dp(3), (color & 0x00FFFFFF) | 0x33000000);
        return g;
    }

    /** Paint a TextView's glyphs with the accent gradient (for the ARIA wordmark and titles). */
    public static void gradientText(final TextView t) {
        t.addOnLayoutChangeListener((v, l, top, r, b, ol, ot, or, ob) -> {
            float w = t.getPaint().measureText(t.getText().toString());
            t.getPaint().setShader(new LinearGradient(0, 0, Math.max(1, w), 0,
                    new int[]{CYAN, VIOLET, PINK}, null, Shader.TileMode.CLAMP));
            t.invalidate();
        });
    }

    public static Typeface light() { return Typeface.create("sans-serif-light", Typeface.NORMAL); }
    public static Typeface medium() { return Typeface.create("sans-serif-medium", Typeface.NORMAL); }
    public static Typeface mono() { return Typeface.create("monospace", Typeface.NORMAL); }

    /** Slow "breathing" pulse — for the live/listening indicators. */
    public static void pulse(View v) {
        ObjectAnimator a = ObjectAnimator.ofFloat(v, "alpha", 1f, 0.35f);
        a.setDuration(1100);
        a.setRepeatCount(ValueAnimator.INFINITE);
        a.setRepeatMode(ValueAnimator.REVERSE);
        a.start();
    }

    /** Fade + rise in, for cards and chat lines as they appear. */
    public static void enter(View v) {
        v.setAlpha(0f);
        v.setTranslationY(dp(10));
        v.animate().alpha(1f).translationY(0).setDuration(260).start();
    }
}

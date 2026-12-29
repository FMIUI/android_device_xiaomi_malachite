/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.malachite.color;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.ShapeDrawable;
import android.graphics.drawable.shapes.OvalShape;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.Locale;

/**
 * HyperOS-style Display > Advanced settings screen:
 * Colour gamut (P3 / sRGB), RGB (R/G/B), HSV (Hue/Saturation/Value),
 * Contrast, Gamma, and Discard changes.
 */
public class ColorSettingsActivity extends Activity {
    private static final int COLOR_BG = 0xFF000000;
    private static final int COLOR_CARD = 0xFF141416;
    private static final int COLOR_TRACK_BG = 0xFF333338;
    private static final int COLOR_ACCENT = 0xFF4C8DFF;
    private static final int COLOR_TEXT_PRIMARY = 0xFFFFFFFF;
    private static final int COLOR_TEXT_SECONDARY = 0xFF9E9EA8;
    private static final int COLOR_TEXT_MUTED = 0xFF6E6E78;

    private DisplayFeatureClient mClient;
    private ColorPrefs mPrefs;

    private View mP3Card;
    private View mSrgbCard;
    private ImageView mP3Check;
    private ImageView mSrgbCheck;
    private TextView mP3Title;
    private TextView mP3Summary;
    private TextView mSrgbTitle;
    private TextView mSrgbSummary;
    private TextView mHalWarning;
    private Button mDiscardButton;

    private SliderRow mRowR;
    private SliderRow mRowG;
    private SliderRow mRowB;
    private SliderRow mRowHue;
    private SliderRow mRowSat;
    private SliderRow mRowVal;
    private SliderRow mRowContrast;
    private SliderRow mRowGamma;

    private boolean mUpdatingUi;

    // All accesses run on the UI thread. Keep the final sample of a drag
    // per frame rather than issuing a synchronous Binder call per sample.
    private int mPendingCookie = -1;
    private int mPendingValue;
    private final Choreographer.FrameCallback mSliderFrame = time -> flushSlider();

    private void queueSlider(int cookie, int value) {
        if (mPendingCookie != -1 && mPendingCookie != cookie) flushSlider();
        if (mPendingCookie == -1) {
            Choreographer.getInstance().postFrameCallback(mSliderFrame);
        }
        mPendingCookie = cookie;
        mPendingValue = value;
    }

    private void cancelSlider() {
        if (mPendingCookie == -1) return;
        Choreographer.getInstance().removeFrameCallback(mSliderFrame);
        mPendingCookie = -1;
    }

    private void flushSlider() {
        if (mPendingCookie == -1) return;
        int cookie = mPendingCookie;
        int value = mPendingValue;
        cancelSlider();
        mPrefs.set(cookie, value);
        applyToHal(cookie, value);
        updateDiscardButtonState();
    }

    @Override
    protected void onPause() {
        flushSlider();
        super.onPause();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mClient = new DisplayFeatureClient(this);
        mPrefs = new ColorPrefs(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COLOR_BG);
        root.setFitsSystemWindows(true);

        root.addView(buildTopBar());

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int padH = dp(16);
        content.setPadding(padH, dp(8), padH, dp(24));

        // Preview banner
        ColorPreviewView preview = new ColorPreviewView(this);
        LinearLayout.LayoutParams previewLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(170));
        previewLp.bottomMargin = dp(12);
        content.addView(preview, previewLp);

        // Optional HAL warning
        mHalWarning = new TextView(this);
        mHalWarning.setText(R.string.hal_unavailable);
        mHalWarning.setTextColor(0xFFFFB74D);
        mHalWarning.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        mHalWarning.setPadding(dp(8), dp(4), dp(8), dp(8));
        mHalWarning.setVisibility(mClient.isAvailable() ? View.GONE : View.VISIBLE);
        content.addView(mHalWarning);

        // Colour gamut section
        content.addView(buildSectionLabel(R.string.category_colour_gamut));
        mP3Card = buildGamutCard(
                R.string.gamut_p3_title, R.string.gamut_p3_summary,
                DisplayFeatureClient.GAMUT_P3, true);
        mSrgbCard = buildGamutCard(
                R.string.gamut_srgb_title, R.string.gamut_srgb_summary,
                DisplayFeatureClient.GAMUT_SRGB, false);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.bottomMargin = dp(10);
        content.addView(mP3Card, cardLp);
        LinearLayout.LayoutParams cardLp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp2.bottomMargin = dp(16);
        content.addView(mSrgbCard, cardLp2);

        // RGB colour space card
        content.addView(buildSectionLabel(R.string.category_rgb));
        LinearLayout rgbCard = buildCardContainer();
        mRowR = addSlider(rgbCard, R.string.label_r, DisplayFeatureClient.COOKIE_R,
                DisplayFeatureClient.RGB_MIN, DisplayFeatureClient.RGB_MAX, 0xFFFF6B6B, false, false);
        mRowG = addSlider(rgbCard, R.string.label_g, DisplayFeatureClient.COOKIE_G,
                DisplayFeatureClient.RGB_MIN, DisplayFeatureClient.RGB_MAX, 0xFF69EB7C, false, false);
        mRowB = addSlider(rgbCard, R.string.label_b, DisplayFeatureClient.COOKIE_B,
                DisplayFeatureClient.RGB_MIN, DisplayFeatureClient.RGB_MAX, 0xFF7B8CFF, false, false);
        content.addView(rgbCard, makeSectionCardLp());

        // HSV colour space card
        content.addView(buildSectionLabel(R.string.category_hsv));
        LinearLayout hsvCard = buildCardContainer();
        mRowHue = addSlider(hsvCard, R.string.label_hue, DisplayFeatureClient.COOKIE_HUE,
                DisplayFeatureClient.HUE_MIN, DisplayFeatureClient.HUE_MAX, COLOR_ACCENT, true, false);
        mRowSat = addSlider(hsvCard, R.string.label_saturation, DisplayFeatureClient.COOKIE_SATURATION,
                DisplayFeatureClient.SAT_MIN, DisplayFeatureClient.SAT_MAX, COLOR_ACCENT, false, false);
        mRowVal = addSlider(hsvCard, R.string.label_value, DisplayFeatureClient.COOKIE_VALUE,
                DisplayFeatureClient.VAL_MIN, DisplayFeatureClient.VAL_MAX, COLOR_ACCENT, false, false);
        content.addView(hsvCard, makeSectionCardLp());

        // Other card
        content.addView(buildSectionLabel(R.string.category_other));
        LinearLayout otherCard = buildCardContainer();
        mRowContrast = addSlider(otherCard, R.string.label_contrast, DisplayFeatureClient.COOKIE_CONTRAST,
                DisplayFeatureClient.CONTRAST_MIN, DisplayFeatureClient.CONTRAST_MAX, COLOR_ACCENT, false, false);
        mRowGamma = addSlider(otherCard, R.string.label_gamma, DisplayFeatureClient.COOKIE_GAMMA,
                DisplayFeatureClient.GAMMA_MIN, DisplayFeatureClient.GAMMA_MAX, COLOR_ACCENT, false, true);
        content.addView(otherCard, makeSectionCardLp());

        scroll.addView(content);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(scroll, scrollLp);

        // Bottom Discard changes bar
        LinearLayout footer = new LinearLayout(this);
        footer.setPadding(dp(16), dp(8), dp(16), dp(16));
        footer.setBackgroundColor(COLOR_BG);

        mDiscardButton = new Button(this);
        mDiscardButton.setAllCaps(false);
        mDiscardButton.setText(R.string.discard_changes);
        mDiscardButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        mDiscardButton.setTypeface(Typeface.DEFAULT_BOLD);
        mDiscardButton.setGravity(Gravity.CENTER);
        mDiscardButton.setBackground(roundRect(COLOR_CARD, dp(16)));
        mDiscardButton.setOnClickListener(v -> onDiscardChanges());
        footer.addView(mDiscardButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(54)));
        root.addView(footer);

        setContentView(root);
        syncUiFromPrefs();
    }

    private View buildTopBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(8), dp(16), dp(8));
        bar.setMinimumHeight(dp(56));

        ImageButton back = new ImageButton(this);
        back.setImageResource(android.R.drawable.ic_menu_revert);
        back.setColorFilter(COLOR_TEXT_PRIMARY);
        back.setBackgroundColor(Color.TRANSPARENT);
        back.setContentDescription("Back");
        back.setOnClickListener(v -> finish());
        bar.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));

        TextView title = new TextView(this);
        title.setText(R.string.advanced_settings_title);
        title.setTextColor(COLOR_TEXT_PRIMARY);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.rightMargin = dp(48);
        bar.addView(title, titleLp);

        return bar;
    }

    private TextView buildSectionLabel(int textRes) {
        TextView tv = new TextView(this);
        tv.setText(textRes);
        tv.setTextColor(COLOR_TEXT_SECONDARY);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setPadding(dp(12), dp(4), dp(12), dp(8));
        return tv;
    }

    private LinearLayout buildCardContainer() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundRect(COLOR_CARD, dp(18)));
        card.setPadding(dp(18), dp(14), dp(18), dp(14));
        return card;
    }

    private LinearLayout.LayoutParams makeSectionCardLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(16);
        return lp;
    }

    private View buildGamutCard(int titleRes, int summaryRes, int gamutValue, boolean isP3) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(roundRect(COLOR_CARD, dp(16)));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        card.setClickable(true);
        card.setFocusable(true);

        ImageView check = new ImageView(this);
        check.setImageResource(android.R.drawable.checkbox_on_background);
        check.setColorFilter(COLOR_ACCENT);
        LinearLayout.LayoutParams checkLp = new LinearLayout.LayoutParams(dp(22), dp(22));
        checkLp.rightMargin = dp(14);
        card.addView(check, checkLp);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText(titleRes);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        TextView summary = new TextView(this);
        summary.setText(summaryRes);
        summary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        texts.addView(title);
        texts.addView(summary);
        card.addView(texts, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (isP3) {
            mP3Check = check;
            mP3Title = title;
            mP3Summary = summary;
        } else {
            mSrgbCheck = check;
            mSrgbTitle = title;
            mSrgbSummary = summary;
        }

        card.setOnClickListener(v -> {
            flushSlider();
            mPrefs.set(DisplayFeatureClient.COOKIE_GAMUT, gamutValue);
            applyToHal(DisplayFeatureClient.COOKIE_GAMUT, gamutValue);
            syncUiFromPrefs();
        });
        return card;
    }

    private SliderRow addSlider(LinearLayout parent, int labelRes, int cookie,
            int min, int max, int color, boolean isRainbow, boolean isGamma) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(0, dp(8), 0, dp(10));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        TextView label = new TextView(this);
        label.setText(labelRes);
        label.setTextColor(COLOR_TEXT_PRIMARY);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        header.addView(label, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView valueView = new TextView(this);
        valueView.setTextColor(COLOR_TEXT_SECONDARY);
        valueView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        header.addView(valueView);
        row.addView(header);

        SeekBar seek = new SeekBar(this);
        seek.setMax(max - min);
        seek.setSplitTrack(false);
        seek.setPadding(dp(2), dp(10), dp(2), dp(6));

        if (isRainbow) {
            seek.setProgressDrawable(makeRainbowTrack(dp(26)));
            seek.setThumb(makeRingThumb(dp(22)));
            seek.setThumbOffset(dp(11));
        } else {
            seek.setProgressDrawable(makeFilledTrack(color, dp(26)));
            ShapeDrawable empty = new ShapeDrawable(new OvalShape());
            empty.setIntrinsicWidth(1);
            empty.setIntrinsicHeight(1);
            empty.getPaint().setColor(Color.TRANSPARENT);
            seek.setThumb(empty);
            seek.setThumbOffset(0);
        }

        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int val = min + progress;
                valueView.setText(formatValue(val, isGamma));
                if (fromUser && !mUpdatingUi) {
                    queueSlider(cookie, val);
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) { flushSlider(); }
        });

        LinearLayout.LayoutParams seekLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        seekLp.topMargin = dp(6);
        row.addView(seek, seekLp);
        parent.addView(row);

        return new SliderRow(cookie, min, isGamma, seek, valueView);
    }

    private void applyToHal(int cookie, int value) {
        boolean ok = mClient.setExpert(cookie, value);
        mHalWarning.setVisibility(ok ? View.GONE : View.VISIBLE);
    }

    private void onDiscardChanges() {
        cancelSlider();
        mPrefs.resetAll();
        boolean ok = mClient.restoreDefaults();
        mHalWarning.setVisibility(ok ? View.GONE : View.VISIBLE);
        syncUiFromPrefs();
    }

    private void syncUiFromPrefs() {
        mUpdatingUi = true;
        try {
            int gamut = mPrefs.get(DisplayFeatureClient.COOKIE_GAMUT);
            boolean p3Selected = (gamut != DisplayFeatureClient.GAMUT_SRGB);

            mP3Check.setVisibility(p3Selected ? View.VISIBLE : View.INVISIBLE);
            mP3Title.setTextColor(p3Selected ? COLOR_ACCENT : COLOR_TEXT_PRIMARY);
            mP3Summary.setTextColor(p3Selected ? COLOR_ACCENT : COLOR_TEXT_SECONDARY);

            mSrgbCheck.setVisibility(p3Selected ? View.INVISIBLE : View.VISIBLE);
            mSrgbTitle.setTextColor(p3Selected ? COLOR_TEXT_PRIMARY : COLOR_ACCENT);
            mSrgbSummary.setTextColor(p3Selected ? COLOR_TEXT_SECONDARY : COLOR_ACCENT);

            SliderRow[] rows = {
                    mRowR, mRowG, mRowB, mRowHue, mRowSat, mRowVal, mRowContrast, mRowGamma
            };
            for (SliderRow r : rows) {
                int v = mPrefs.get(r.cookie);
                r.seek.setProgress(v - r.min);
                r.valueView.setText(formatValue(v, r.isGamma));
            }
            updateDiscardButtonState();
        } finally {
            mUpdatingUi = false;
        }
    }

    private void updateDiscardButtonState() {
        boolean canDiscard = !mPrefs.areAllDefaults();
        mDiscardButton.setEnabled(canDiscard);
        mDiscardButton.setTextColor(canDiscard ? COLOR_ACCENT : 0xFF28559E);
    }

    private static String formatValue(int val, boolean isGamma) {
        if (isGamma) {
            return String.format(Locale.US, "%.2f", val / 100.0f);
        }
        return String.valueOf(val);
    }

    private Drawable makeFilledTrack(int fillColor, int heightPx) {
        GradientDrawable bg = roundRect(COLOR_TRACK_BG, heightPx / 2f);
        bg.setSize(-1, heightPx);
        GradientDrawable fgShape = roundRect(fillColor, heightPx / 2f);
        fgShape.setSize(-1, heightPx);
        ClipDrawable fg = new ClipDrawable(fgShape, Gravity.START, ClipDrawable.HORIZONTAL);
        LayerDrawable ld = new LayerDrawable(new Drawable[]{bg, fg});
        ld.setId(0, android.R.id.background);
        ld.setId(1, android.R.id.progress);
        ld.setLayerHeight(0, heightPx);
        ld.setLayerHeight(1, heightPx);
        ld.setLayerGravity(0, Gravity.CENTER_VERTICAL);
        ld.setLayerGravity(1, Gravity.CENTER_VERTICAL);
        return ld;
    }

    private Drawable makeRainbowTrack(int heightPx) {
        int[] rainbow = {
                0xFF26E0F5, 0xFF2F55F5, 0xFF8C2DF0, 0xFFE52222,
                0xFFF59E1B, 0xFFE9E22E, 0xFF2EE88D,
        };
        GradientDrawable gd = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, rainbow);
        gd.setCornerRadius(heightPx / 2f);
        LayerDrawable ld = new LayerDrawable(new Drawable[]{gd});
        ld.setLayerHeight(0, heightPx);
        ld.setLayerGravity(0, Gravity.CENTER_VERTICAL);
        return ld;
    }

    private Drawable makeRingThumb(int sizePx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(0xFFC82820);
        gd.setStroke(dp(5), Color.WHITE);
        gd.setSize(sizePx, sizePx);
        return gd;
    }

    private GradientDrawable roundRect(int color, float radiusPx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(radiusPx);
        return gd;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private static final class SliderRow {
        final int cookie;
        final int min;
        final boolean isGamma;
        final SeekBar seek;
        final TextView valueView;

        SliderRow(int cookie, int min, boolean isGamma, SeekBar seek, TextView valueView) {
            this.cookie = cookie;
            this.min = min;
            this.isGamma = isGamma;
            this.seek = seek;
            this.valueView = valueView;
        }
    }
}

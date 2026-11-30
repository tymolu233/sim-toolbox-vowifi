package com.simtool.manager;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;
import java.util.function.IntConsumer;

/**
 * Apple iOS / SIMHub style programmatic UI builders.
 */
public final class UiHelper {

    private UiHelper() {}

    public static int dp(Context ctx, float dp) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, dp, ctx.getResources().getDisplayMetrics()));
    }

    public static GradientDrawable roundedRect(int fillColor, float radiusDp, int strokeColor, Context ctx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(dp(ctx, radiusDp));
        if (strokeColor != 0) {
            d.setStroke(Math.max(1, dp(ctx, 0.5f)), strokeColor);
        }
        return d;
    }

    public static TextView createSectionHeader(Context ctx, String title) {
        TextView tv = new TextView(ctx);
        tv.setText(title);
        tv.setTextColor(ctx.getColor(R.color.text_section));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(ctx, 14);
        lp.topMargin = dp(ctx, 14);
        lp.bottomMargin = dp(ctx, 6);
        tv.setLayoutParams(lp);
        return tv;
    }

    public static LinearLayout createCard(Context ctx) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundedRect(ctx.getColor(R.color.bg_card), 14, ctx.getColor(R.color.divider), ctx));
        int pad = dp(ctx, 14);
        card.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(ctx, 10);
        card.setLayoutParams(lp);
        return card;
    }

    public static LinearLayout createGroupedListCard(Context ctx) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundedRect(ctx.getColor(R.color.bg_card), 14, ctx.getColor(R.color.divider), ctx));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(ctx, 10);
        card.setLayoutParams(lp);
        return card;
    }

    public static TextView createCardTitle(Context ctx, String title) {
        TextView tv = new TextView(ctx);
        tv.setText(title);
        tv.setTextColor(ctx.getColor(R.color.text_primary));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        tv.setTypeface(null, Typeface.BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(ctx, 8);
        tv.setLayoutParams(lp);
        return tv;
    }

    public static TextView createSectionSubtitle(Context ctx, String title) {
        TextView tv = new TextView(ctx);
        tv.setText(title);
        tv.setTextColor(ctx.getColor(R.color.accent_blue));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTypeface(null, Typeface.BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(ctx, 10);
        lp.bottomMargin = dp(ctx, 4);
        tv.setLayoutParams(lp);
        return tv;
    }

    public static View createDivider(Context ctx) {
        View v = new View(ctx);
        v.setBackgroundColor(ctx.getColor(R.color.divider));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(ctx, 0.5f)));
        lp.topMargin = dp(ctx, 6);
        lp.bottomMargin = dp(ctx, 6);
        v.setLayoutParams(lp);
        return v;
    }

    public static View createInsetDivider(Context ctx) {
        View v = new View(ctx);
        v.setBackgroundColor(ctx.getColor(R.color.divider));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(ctx, 0.5f)));
        lp.leftMargin = dp(ctx, 14);
        v.setLayoutParams(lp);
        return v;
    }

    public static LinearLayout createKvRow(Context ctx, String key, String value, int valueColorRes) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(ctx, 36));
        row.setPadding(0, dp(ctx, 5), 0, dp(ctx, 5));
        row.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView tvKey = new TextView(ctx);
        tvKey.setText(key);
        tvKey.setTextColor(ctx.getColor(R.color.text_primary));
        tvKey.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tvKey.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));

        TextView tvVal = new TextView(ctx);
        tvVal.setText(value);
        tvVal.setTextColor(ctx.getColor(valueColorRes != 0 ? valueColorRes : R.color.text_secondary));
        tvVal.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tvVal.setGravity(Gravity.END);
        tvVal.setTextIsSelectable(true);
        tvVal.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.35f));

        row.addView(tvKey);
        row.addView(tvVal);
        return row;
    }

    public static LinearLayout createSettingsRow(Context ctx, String iconGlyph, int iconBgColorRes,
                                                 String title, String detail, View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(ctx, 48));
        row.setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 10));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(onClick);

        if (iconGlyph != null && !iconGlyph.isEmpty()) {
            TextView icon = new TextView(ctx);
            icon.setText(iconGlyph);
            icon.setGravity(Gravity.CENTER);
            icon.setTextColor(ctx.getColor(R.color.white));
            icon.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            icon.setTypeface(null, Typeface.BOLD);
            icon.setBackground(roundedRect(ctx.getColor(iconBgColorRes), 7, 0, ctx));
            int sz = dp(ctx, 28);
            LinearLayout.LayoutParams iLp = new LinearLayout.LayoutParams(sz, sz);
            iLp.rightMargin = dp(ctx, 12);
            icon.setLayoutParams(iLp);
            row.addView(icon);
        }

        TextView tvTitle = new TextView(ctx);
        tvTitle.setText(title);
        tvTitle.setTextColor(ctx.getColor(R.color.text_primary));
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tvTitle.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
        row.addView(tvTitle);

        if (detail != null && !detail.isEmpty()) {
            TextView tvDetail = new TextView(ctx);
            tvDetail.setText(detail);
            tvDetail.setTextColor(ctx.getColor(R.color.text_secondary));
            tvDetail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            dLp.rightMargin = dp(ctx, 6);
            tvDetail.setLayoutParams(dLp);
            row.addView(tvDetail);
        }

        TextView chevron = new TextView(ctx);
        chevron.setText("›");
        chevron.setTextColor(ctx.getColor(R.color.chevron));
        chevron.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        row.addView(chevron);
        return row;
    }

    public static TextView createBadge(Context ctx, String text, int colorRes) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        int color = ctx.getColor(colorRes);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tv.setTypeface(null, Typeface.BOLD);
        int fill = (color & 0x00FFFFFF) | 0x22000000;
        tv.setBackground(roundedRect(fill, 99, 0, ctx));
        tv.setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4));
        return tv;
    }

    public static Button createPrimaryButton(Context ctx, String text, int bgColorRes) {
        Button btn = new Button(ctx);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setStateListAnimator(null);
        btn.setTextColor(ctx.getColor(R.color.white));
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        btn.setTypeface(null, Typeface.BOLD);
        btn.setBackground(roundedRect(ctx.getColor(bgColorRes), 12, 0, ctx));
        btn.setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 10));
        btn.setMinimumHeight(dp(ctx, 44));
        return btn;
    }

    public static Button createTintedButton(Context ctx, String text, int bgColorRes, int textColorRes) {
        Button btn = new Button(ctx);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setStateListAnimator(null);
        btn.setTextColor(ctx.getColor(textColorRes));
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        btn.setTypeface(null, Typeface.BOLD);
        btn.setBackground(roundedRect(ctx.getColor(bgColorRes), 10, 0, ctx));
        btn.setPadding(dp(ctx, 10), dp(ctx, 8), dp(ctx, 10), dp(ctx, 8));
        btn.setMinimumHeight(dp(ctx, 40));
        return btn;
    }

    public static Button createButton(Context ctx, String text, int bgColorRes) {
        boolean isLightSurface = (bgColorRes == R.color.bg_card_alt
                || bgColorRes == R.color.bg_card
                || bgColorRes == R.color.bg_segment);
        int txtColor = isLightSurface ? R.color.text_primary : R.color.white;
        int fillRes = (bgColorRes == R.color.bg_card_alt) ? R.color.bg_segment : bgColorRes;
        Button btn = new Button(ctx);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setStateListAnimator(null);
        btn.setTextColor(ctx.getColor(txtColor));
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        btn.setTypeface(null, isLightSurface ? Typeface.NORMAL : Typeface.BOLD);
        btn.setBackground(roundedRect(ctx.getColor(fillRes), 10, 0, ctx));
        btn.setPadding(dp(ctx, 10), dp(ctx, 8), dp(ctx, 10), dp(ctx, 8));
        btn.setMinimumHeight(dp(ctx, 40));
        return btn;
    }

    public static LinearLayout createButtonRow(Context ctx, Button... buttons) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(ctx, 8);
        row.setLayoutParams(rowLp);

        for (int i = 0; i < buttons.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f);
            if (i > 0) lp.leftMargin = dp(ctx, 8);
            buttons[i].setLayoutParams(lp);
            row.addView(buttons[i]);
        }
        return row;
    }

    public static EditText createInput(Context ctx, String hint, String initial, int inputType) {
        EditText et = new EditText(ctx);
        et.setHint(hint);
        et.setText(initial);
        et.setInputType(inputType);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        et.setTextColor(ctx.getColor(R.color.text_primary));
        et.setHintTextColor(ctx.getColor(R.color.text_secondary));
        et.setBackground(roundedRect(ctx.getColor(R.color.bg_card_alt), 10, 0, ctx));
        et.setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(ctx, 8);
        et.setLayoutParams(lp);
        return et;
    }

    public static LinearLayout createSegmentedControl(Context ctx, List<String> labels,
                                                      int selectedIndex, IntConsumer onSelect) {
        LinearLayout track = new LinearLayout(ctx);
        track.setOrientation(LinearLayout.HORIZONTAL);
        track.setBackground(roundedRect(ctx.getColor(R.color.bg_segment), 10, 0, ctx));
        int p = dp(ctx, 3);
        track.setPadding(p, p, p, p);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tLp.topMargin = dp(ctx, 6);
        tLp.bottomMargin = dp(ctx, 6);
        track.setLayoutParams(tLp);

        for (int i = 0; i < labels.size(); i++) {
            final int idx = i;
            boolean active = (i == selectedIndex);
            TextView seg = new TextView(ctx);
            seg.setText(labels.get(i));
            seg.setSingleLine(true);
            seg.setEllipsize(TextUtils.TruncateAt.END);
            seg.setGravity(Gravity.CENTER);
            seg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            seg.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
            seg.setTextColor(ctx.getColor(active ? R.color.text_primary : R.color.text_section));
            if (active) {
                seg.setBackground(roundedRect(ctx.getColor(R.color.bg_card), 8, 0, ctx));
            }
            seg.setPadding(dp(ctx, 8), dp(ctx, 7), dp(ctx, 8), dp(ctx, 7));
            seg.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
            seg.setOnClickListener(v -> onSelect.accept(idx));
            track.addView(seg);
        }
        return track;
    }
}

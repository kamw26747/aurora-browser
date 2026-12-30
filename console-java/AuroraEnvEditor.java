// Copyright 2026 Aurora Browser Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.aurora;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.Switch;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 环境编辑表单(注册表驱动,Console UI 第一/二批)。
 *
 * <p>控件、标签、contentDescription、支持级别说明全部来自 {@link AuroraFieldSpecs};本类只负责
 * 视图渲染与 Profile 收集。支持级别语义:
 * <ul>
 *   <li>KERNEL：可编辑,内核消费;</li>
 *   <li>STORED_ONLY / ENUM_ONLY：可编辑但标灰并提示「仅记录/仅枚举」;</li>
 *   <li>DERIVED：只读,跟随语言列表按 0027 规则实时派生 accept_language;</li>
 *   <li>NO_KERNEL：直接禁用并注明,保留原值以兼容旧 profile。</li>
 * </ul>
 *
 * <p>信息架构：按 {@link AuroraFieldSpecs#sections()} 生成分组卡片；常用分组默认展开，
 * 其余折叠为一行标题。字段的技术说明（补丁编号、内核参数名等）收进分组内默认折叠的
 * 「技术详情」，首屏只呈现用户语言。未生效字段一律不删、不丢原值：收集时原样保留
 * {@code mBase} 中的值。对模板字段展示「已覆盖 / 模板默认」badge（仅覆盖时可见）,
 * 可编辑字段提供单字段「恢复默认」,整页提供「重置为模板」与「另存为模板」。
 */
final class AuroraEnvEditor {
    interface Listener {
        void onSaveRequested(AuroraEnvEditor editor);

        void onCancelRequested();

        void onSaveAsTemplateRequested(AuroraEnvEditor editor);
    }

    private static final int BG = Color.rgb(244, 246, 251);
    private static final int CARD = Color.WHITE;
    private static final int TEXT = Color.rgb(23, 27, 38);
    private static final int MUTED = Color.rgb(100, 110, 128);
    private static final int ACCENT = Color.rgb(37, 99, 235);
    private static final int ACCENT_SOFT = Color.rgb(232, 240, 254);
    private static final int DANGER = Color.rgb(220, 38, 38);
    private static final int DANGER_SOFT = Color.rgb(254, 235, 235);
    private static final int OK = Color.rgb(21, 128, 61);
    private static final int OK_SOFT = Color.rgb(230, 246, 236);
    private static final int WARN = Color.rgb(180, 83, 9);
    private static final int WARN_SOFT = Color.rgb(255, 243, 224);
    private static final int BORDER = Color.rgb(224, 230, 240);
    private static final int FIELD_BG = Color.rgb(248, 250, 253);
    private static final int DISABLED_TEXT = Color.rgb(148, 157, 173);
    private static final int DISABLED_BG = Color.rgb(241, 243, 246);
    private static final int OVERRIDE_BG = WARN_SOFT;
    private static final int HINT = Color.rgb(148, 157, 173);
    private static final double[] OFFICIAL_DPR =
            {1.0, 1.25, 1.5, 1.75, 2.0, 2.25, 2.5, 2.75, 3.0, 3.5};

    private static final class FieldIssue {
        final String text;
        final boolean hard;

        FieldIssue(String text, boolean hard) {
            this.text = text;
            this.hard = hard;
        }
    }

    private static final class SectionUi {
        final String title;
        final LinearLayout body;
        LinearLayout techBody;
        TextView techToggle;
        TextView summary;
        TextView chevron;
        boolean expanded;
        boolean techExpanded;
        int overridden;

        SectionUi(String title, LinearLayout body) {
            this.title = title;
            this.body = body;
        }
    }

    private static final class FieldUi {
        final AuroraFieldSpecs.Spec spec;
        SectionUi section;
        View control;
        TextView valueView;
        TextView labelView;
        TextView badge;
        Button restore;
        TextView errorView;

        FieldUi(AuroraFieldSpecs.Spec spec) {
            this.spec = spec;
        }
    }

    private final Activity mActivity;
    private final AuroraProfileStore.EnvRecord mRec;
    private final JSONObject mBase;
    private final JSONObject mTemplate;
    private final Listener mListener;
    private final List<FieldUi> mFields = new ArrayList<>();
    private final Map<String, FieldUi> mIndex = new HashMap<>();
    private final List<SectionUi> mSections = new ArrayList<>();
    private boolean mSettingInitial;

    private TextView mValidationView;
    private TextView mCoveredView;

    AuroraEnvEditor(
            Activity activity,
            AuroraProfileStore.EnvRecord rec,
            JSONObject profile,
            Listener listener) {
        mActivity = activity;
        mRec = rec;
        mBase = profile == null ? new JSONObject() : profile;
        mTemplate = AuroraProfileStore.templateProfile(
                rec.template, rec.envId, rec.name, rec.slot);
        mListener = listener;
    }

    View createView() {
        mFields.clear();
        mIndex.clear();
        mSections.clear();
        mSettingInitial = true;

        LinearLayout root = new LinearLayout(mActivity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setPadding(dp(16), dp(18), dp(16), dp(28));

        TextView title = text("编辑环境", 24, TEXT, Typeface.BOLD);
        root.addView(title);
        TextView sub = text(mRec.name + " · 保存后下次打开该环境生效", 13, MUTED, Typeface.NORMAL);
        root.addView(sub, lp(0, dp(4), 0, dp(12)));

        mCoveredView = new TextView(mActivity);
        mCoveredView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        mCoveredView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        mCoveredView.setPadding(dp(12), dp(6), dp(12), dp(6));
        mCoveredView.setBackground(rounded(ACCENT_SOFT, Color.TRANSPARENT, 0, 16));
        mCoveredView.setContentDescription("覆盖统计");
        root.addView(mCoveredView, wrapLp(0, 0, 0, dp(10)));

        mValidationView = new TextView(mActivity);
        mValidationView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        mValidationView.setLineSpacing(dp(3), 1f);
        mValidationView.setPadding(dp(14), dp(10), dp(14), dp(10));
        mValidationView.setContentDescription(AuroraFieldSpecs.DESC_VALIDATION);
        root.addView(mValidationView, lp(0, 0, 0, dp(14)));

        for (AuroraFieldSpecs.Section section : AuroraFieldSpecs.sections()) {
            SectionUi sectionUi = section(root, section.title);
            for (AuroraFieldSpecs.Spec spec : section.specs) {
                addSpec(sectionUi, spec);
            }
            finishSection(sectionUi);
        }

        mSettingInitial = false;
        for (FieldUi ui : mFields) updateFieldUi(ui);
        updateDerived();
        updateCoveredSummary();
        refreshValidation();

        Button save = primaryButton("保存", AuroraFieldSpecs.DESC_SAVE);
        save.setOnClickListener(v -> mListener.onSaveRequested(this));
        root.addView(save, lp(0, dp(8), 0, dp(10)));

        Button saveTemplate = neutralButton("另存为模板", "另存为模板");
        saveTemplate.setOnClickListener(v -> mListener.onSaveAsTemplateRequested(this));
        root.addView(saveTemplate, lp(0, 0, 0, dp(10)));

        Button reset = neutralButton("重置为模板", "重置为模板");
        reset.setOnClickListener(v -> resetToTemplate());
        root.addView(reset, lp(0, 0, 0, dp(10)));

        Button cancel = neutralButton("取消", AuroraFieldSpecs.DESC_CANCEL);
        cancel.setOnClickListener(v -> mListener.onCancelRequested());
        root.addView(cancel);
        return root;
    }

    // ---------------------------------------------------------------- view building

    private SectionUi section(LinearLayout root, String label) {
        LinearLayout card = new LinearLayout(mActivity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(CARD, BORDER, 1, 16));
        card.setElevation(dp(1));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        root.addView(card, lp(0, 0, 0, dp(12)));

        LinearLayout header = new LinearLayout(mActivity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(0), dp(2), dp(0), dp(2));

        TextView titleView = text(label, 16, TEXT, Typeface.BOLD);
        header.addView(titleView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout body = new LinearLayout(mActivity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(0), dp(10), dp(0), dp(0));
        SectionUi ui = new SectionUi(label, body);

        ui.summary = text("", 12, ACCENT, Typeface.NORMAL);
        ui.summary.setVisibility(View.GONE);
        header.addView(ui.summary, wrapLp(0, 0, 8, 0));

        ui.chevron = text("", 13, MUTED, Typeface.NORMAL);
        header.addView(ui.chevron, wrapLp(0, 0, 0, 0));

        card.addView(header, lp(0, 0, 0, 0));
        card.addView(body, lp(0, 0, 0, 0));

        mSections.add(ui);
        ui.expanded = isExpandedByDefault(label);
        applySectionState(ui);
        header.setOnClickListener(v -> {
            ui.expanded = !ui.expanded;
            applySectionState(ui);
        });
        return ui;
    }

    private static boolean isExpandedByDefault(String title) {
        return title.equals("基本信息")
                || title.equals("模式与系统")
                || title.equals("屏幕")
                || title.equals("隐私保护");
    }

    private void applySectionState(SectionUi ui) {
        ui.body.setVisibility(ui.expanded ? View.VISIBLE : View.GONE);
        ui.chevron.setText(ui.expanded ? "▾" : "▸");
        ui.chevron.setContentDescription(ui.expanded ? "收起分组" : "展开分组");
    }

    private void addSpec(SectionUi section, AuroraFieldSpecs.Spec spec) {
        FieldUi ui = new FieldUi(spec);
        ui.section = section;
        mFields.add(ui);
        mIndex.put(spec.path, ui);
        boolean editable = spec.enabled
                && spec.kind != AuroraFieldSpecs.Kind.STORED
                && spec.kind != AuroraFieldSpecs.Kind.DERIVED;
        LinearLayout root = section.body;
        switch (spec.kind) {
            case BOOL:
                addBoolField(root, ui, editable);
                break;
            case RADIO:
                addRadioField(root, ui, editable);
                break;
            case TEXT:
            case INT:
            case DECIMAL:
                if (editable) addEditField(root, ui);
                else addReadOnlyText(root, ui);
                break;
            case DERIVED:
                addDerivedField(root, ui);
                break;
            case STORED:
            default:
                addStoredField(root, ui);
                break;
        }
        if (spec.kind != AuroraFieldSpecs.Kind.BOOL) addNote(section, ui);
    }

    private void addBoolField(LinearLayout root, FieldUi ui, boolean editable) {
        AuroraFieldSpecs.Spec spec = ui.spec;
        Switch box = new Switch(mActivity);
        box.setText(spec.label);
        box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        box.setTextColor(editable ? TEXT : DISABLED_TEXT);
        box.setChecked(asBool(rawValue(spec), false));
        box.setContentDescription(spec.desc);
        box.setPadding(dp(0), dp(8), dp(0), dp(8));
        box.setEnabled(editable);
        if (editable) {
            ColorStateList tint = ColorStateList.valueOf(ACCENT);
            box.setThumbTintList(tint);
            box.setTrackTintList(ColorStateList.valueOf(Color.rgb(190, 205, 235)));
        }
        if (!editable) box.setBackground(rounded(DISABLED_BG, Color.TRANSPARENT, 0, 10));
        ui.control = box;
        root.addView(box, lp(0, 0, 0, dp(2)));
        addMetaRow(root, ui, editable);
        if (editable) {
            box.setOnCheckedChangeListener((b, checked) -> onFieldChanged(ui));
        }
        addNote(ui.section, ui);
    }

    private void addRadioField(LinearLayout root, FieldUi ui, boolean editable) {
        AuroraFieldSpecs.Spec spec = ui.spec;
        addLabelRow(root, ui, editable);
        String selected = String.valueOf(rawValue(spec) == null ? "" : rawValue(spec));
        RadioGroup group = new RadioGroup(mActivity);
        group.setOrientation(RadioGroup.VERTICAL);
        group.setContentDescription(spec.desc);
        for (int i = 0; i < spec.options.length && i < spec.optionLabels.length; i++) {
            RadioButton radio = new RadioButton(mActivity);
            radio.setId(View.generateViewId());
            radio.setTag(spec.options[i]);
            radio.setText(spec.optionLabels[i]);
            radio.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            radio.setTextColor(editable ? TEXT : DISABLED_TEXT);
            radio.setContentDescription(spec.optionLabels[i]);
            radio.setPadding(dp(4), dp(10), dp(8), dp(10));
            radio.setButtonTintList(ColorStateList.valueOf(editable ? ACCENT : DISABLED_TEXT));
            radio.setEnabled(editable);
            group.addView(radio, new RadioGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            if (spec.options[i].equals(selected)) radio.setChecked(true);
        }
        group.setEnabled(editable);
        if (!editable) group.setBackground(rounded(DISABLED_BG, Color.TRANSPARENT, 0, 12));
        ui.control = group;
        root.addView(group, lp(0, 0, 0, dp(4)));
        if (editable) group.setOnCheckedChangeListener((g, id) -> onFieldChanged(ui));
    }

    private void addEditField(LinearLayout root, FieldUi ui) {
        AuroraFieldSpecs.Spec spec = ui.spec;
        addLabelRow(root, ui, true);
        EditText input = new EditText(mActivity);
        input.setHint(spec.hint);
        input.setText(displayValue(spec, rawValue(spec)));
        input.setSingleLine(true);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        input.setTextColor(TEXT);
        input.setHintTextColor(HINT);
        int type = InputType.TYPE_CLASS_TEXT;
        if (spec.input == AuroraFieldSpecs.Input.INTEGER) type = InputType.TYPE_CLASS_NUMBER;
        if (spec.input == AuroraFieldSpecs.Input.DECIMAL) {
            type = InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL;
        }
        input.setInputType(type);
        input.setPadding(dp(14), dp(11), dp(14), dp(11));
        input.setBackground(rounded(FIELD_BG, BORDER, 1, 12));
        input.setContentDescription(spec.desc);
        ui.control = input;
        root.addView(input, lp(0, 0, 0, dp(2)));
        ui.errorView = text("", 12, DANGER, Typeface.NORMAL);
        ui.errorView.setVisibility(View.GONE);
        ui.errorView.setContentDescription("字段提示 " + spec.desc);
        root.addView(ui.errorView, lp(0, dp(2), 0, dp(2)));
        input.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {}

            @Override
            public void afterTextChanged(Editable s) {
                if (mSettingInitial) return;
                onFieldChanged(ui);
            }
        });
    }

    private void addReadOnlyText(LinearLayout root, FieldUi ui) {
        AuroraFieldSpecs.Spec spec = ui.spec;
        addLabelRow(root, ui, false);
        TextView value = readOnlyValueView(spec, displayValue(spec, rawValue(spec)));
        ui.valueView = value;
        root.addView(value, lp(0, 0, 0, dp(6)));
    }

    private void addDerivedField(LinearLayout root, FieldUi ui) {
        AuroraFieldSpecs.Spec spec = ui.spec;
        addLabelRow(root, ui, false);
        TextView value = new TextView(mActivity);
        value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        value.setTextColor(TEXT);
        value.setPadding(dp(14), dp(10), dp(14), dp(10));
        value.setBackground(rounded(FIELD_BG, BORDER, 1, 12));
        value.setContentDescription(spec.desc);
        ui.valueView = value;
        root.addView(value, lp(0, 0, 0, dp(8)));
    }

    private void addStoredField(LinearLayout root, FieldUi ui) {
        AuroraFieldSpecs.Spec spec = ui.spec;
        LinearLayout row = new LinearLayout(mActivity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(0), dp(6), dp(0), dp(6));
        TextView label = text(spec.label, 15, DISABLED_TEXT, Typeface.NORMAL);
        ui.labelView = label;
        row.addView(label, weightLp(1f, 8));
        TextView value = new TextView(mActivity);
        value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        value.setTextColor(MUTED);
        value.setPadding(dp(10), dp(4), dp(10), dp(4));
        value.setBackground(rounded(DISABLED_BG, Color.TRANSPARENT, 0, 8));
        value.setContentDescription(spec.desc);
        ui.valueView = value;
        row.addView(value, wrapLp(0, 0, 0, 0));
        root.addView(row, lp(0, 0, 0, dp(4)));
    }

    private TextView readOnlyValueView(AuroraFieldSpecs.Spec spec, String value) {
        TextView tv = new TextView(mActivity);
        tv.setText(value);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tv.setTextColor(DISABLED_TEXT);
        tv.setPadding(dp(14), dp(10), dp(14), dp(10));
        tv.setBackground(rounded(DISABLED_BG, Color.TRANSPARENT, 0, 12));
        tv.setContentDescription(spec.desc);
        return tv;
    }

    private void addLabelRow(LinearLayout root, FieldUi ui, boolean editable) {
        AuroraFieldSpecs.Spec spec = ui.spec;
        LinearLayout row = new LinearLayout(mActivity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView label = text(spec.label, 15, editable ? TEXT : DISABLED_TEXT, Typeface.NORMAL);
        ui.labelView = label;
        row.addView(label, weightLp(1f, 6));
        if (spec.templateTracked) {
            TextView badge = new TextView(mActivity);
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            badge.setPadding(dp(8), dp(3), dp(8), dp(3));
            badge.setBackground(rounded(DISABLED_BG, Color.TRANSPARENT, 0, 10));
            badge.setVisibility(View.GONE);
            ui.badge = badge;
            row.addView(badge, wrapLp(0, 0, 4, 0));
        }
        if (editable && spec.templateTracked) {
            Button restore = miniButton("恢复默认", "恢复默认 " + spec.desc);
            restore.setOnClickListener(v -> restoreField(ui));
            ui.restore = restore;
            row.addView(restore, wrapLp(0, 0, 0, 0));
        }
        root.addView(row, lp(0, 0, 0, dp(6)));
    }

    private void addMetaRow(LinearLayout root, FieldUi ui, boolean editable) {
        AuroraFieldSpecs.Spec spec = ui.spec;
        if (!spec.templateTracked) return;
        LinearLayout row = new LinearLayout(mActivity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView badge = new TextView(mActivity);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        badge.setPadding(dp(8), dp(3), dp(8), dp(3));
        badge.setBackground(rounded(DISABLED_BG, Color.TRANSPARENT, 0, 10));
        badge.setVisibility(View.GONE);
        ui.badge = badge;
        row.addView(badge, wrapLp(0, 0, 0, 0));
        View spacer = new View(mActivity);
        row.addView(spacer, new LinearLayout.LayoutParams(0, dp(1), 1f));
        if (editable) {
            Button restore = miniButton("恢复默认", "恢复默认 " + spec.desc);
            restore.setOnClickListener(v -> restoreField(ui));
            ui.restore = restore;
            row.addView(restore, wrapLp(0, 0, 0, 0));
        }
        root.addView(row, lp(0, 0, 0, dp(4)));
    }

    /**
     * 字段说明。会影响用户决策的提示（未生效/仅记录/不会注入假设备/桌面专属限制）
     * 直接显示在字段下方；其余技术说明（补丁编号、内核参数名）收进分组内折叠的「技术详情」。
     */
    private void addNote(SectionUi section, FieldUi fieldUi) {
        AuroraFieldSpecs.Spec spec = fieldUi.spec;
        String note = AuroraFieldSpecs.supportNote(spec);
        note = AuroraFieldSpecs.filterNoteForPersonaClass(spec, note, personaClass());
        if (note == null || note.isEmpty()) return;
        int color = MUTED;
        if (spec.support != AuroraFieldSpecs.Support.KERNEL) color = DISABLED_TEXT;
        if (note.contains("M2") || note.contains("虚拟")) color = WARN;
        boolean inline = spec.support != AuroraFieldSpecs.Support.KERNEL
                || note.contains("不会注入假设备")
                || note.contains("只允许横屏");
        LinearLayout target = inline ? section.body : techBody(section);
        TextView tv = text(note, 12, color, Typeface.NORMAL);
        tv.setLineSpacing(dp(2), 1f);
        tv.setContentDescription("字段说明 " + spec.desc);
        target.addView(tv, lp(0, 0, 0, dp(10)));
    }

    private LinearLayout techBody(SectionUi section) {
        if (section.techBody == null) {
            section.techBody = new LinearLayout(mActivity);
            section.techBody.setOrientation(LinearLayout.VERTICAL);
            section.techBody.setPadding(dp(12), dp(10), dp(12), dp(4));
            section.techBody.setBackground(rounded(FIELD_BG, Color.TRANSPARENT, 0, 12));
            section.techBody.setVisibility(View.GONE);
        }
        return section.techBody;
    }

    private void finishSection(SectionUi section) {
        if (section.techBody == null) return;
        section.body.addView(section.techBody, lp(0, dp(4), 0, 0));
        section.techToggle = text("技术详情  ▸", 12, MUTED, Typeface.NORMAL);
        section.techToggle.setPadding(dp(0), dp(8), dp(0), dp(2));
        section.techToggle.setContentDescription("技术详情");
        section.techToggle.setOnClickListener(v -> {
            section.techExpanded = !section.techExpanded;
            section.techBody.setVisibility(section.techExpanded ? View.VISIBLE : View.GONE);
            section.techToggle.setText(section.techExpanded ? "技术详情  ▾" : "技术详情  ▸");
        });
        section.body.addView(section.techToggle, lp(0, 0, 0, 0));
    }

    // ---------------------------------------------------------------- value/state helpers

    /** 当前编辑中 Profile 的 persona.class(用于按 class 过滤字段提示)。 */
    private String personaClass() {
        Object v = AuroraFieldSpecs.getPath(mBase, "persona.class");
        return v == null ? "" : String.valueOf(v).trim();
    }

    private Object rawValue(AuroraFieldSpecs.Spec spec) {
        Object v = AuroraFieldSpecs.getPath(mBase, spec.path);
        if (v == null || v == JSONObject.NULL) {
            v = AuroraFieldSpecs.getPath(mTemplate, spec.path);
        }
        return v;
    }

    private Object defaultValue(AuroraFieldSpecs.Spec spec) {
        Object v = AuroraFieldSpecs.getPath(mTemplate, spec.path);
        if (v == null || v == JSONObject.NULL) {
            if (spec.kind == AuroraFieldSpecs.Kind.BOOL) return Boolean.FALSE;
            if (spec.kind == AuroraFieldSpecs.Kind.INT
                    || spec.kind == AuroraFieldSpecs.Kind.DECIMAL) return 0;
            return "";
        }
        return v;
    }

    private static boolean asBool(Object v, boolean fallback) {
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof String) return Boolean.parseBoolean((String) v);
        return fallback;
    }

    private static double asDouble(Object v, double fallback) {
        if (v instanceof Number) return ((Number) v).doubleValue();
        try {
            return Double.parseDouble(String.valueOf(v).trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private static String displayValue(AuroraFieldSpecs.Spec spec, Object v) {
        if (v == null || v == JSONObject.NULL) return "";
        // 语言列表等数组字段在输入框中显示为逗号分隔串(避免 JSONArray.toString 把 ["en-SG","en-US"] 字面量泄漏进 EditText)。
        if (v instanceof JSONArray) {
            JSONArray arr = (JSONArray) v;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                String item = arr.optString(i, "").trim();
                if (item.isEmpty()) continue;
                if (sb.length() > 0) sb.append(',');
                sb.append(item);
            }
            return sb.toString();
        }
        if (spec.path.equals("network.proxy.port")) {
            double d = asDouble(v, 0);
            return d > 0 ? String.valueOf((long) d) : "";
        }
        if (spec.kind == AuroraFieldSpecs.Kind.INT) {
            return String.valueOf((long) asDouble(v, 0));
        }
        if (spec.kind == AuroraFieldSpecs.Kind.DECIMAL) {
            return AuroraEnvSwitches.formatDecimal(asDouble(v, 0));
        }
        if (spec.kind == AuroraFieldSpecs.Kind.BOOL) return asBool(v, false) ? "true" : "false";
        return String.valueOf(v);
    }

    private static String trimEdit(EditText input) {
        return input == null ? "" : input.getText().toString().trim();
    }

    private static String selectedValue(RadioGroup group, String fallback) {
        int id = group.getCheckedRadioButtonId();
        if (id == View.NO_ID) return fallback;
        View v = group.findViewById(id);
        if (v == null || v.getTag() == null) return fallback;
        return String.valueOf(v.getTag());
    }

    /** 当前字段值(可比较形式)。 */
    private String currentValueForCompare(FieldUi ui) {
        AuroraFieldSpecs.Spec s = ui.spec;
        if (ui.control instanceof EditText) {
            return AuroraFieldSpecs.normalizeForCompare(s, trimEdit((EditText) ui.control));
        }
        if (ui.control instanceof RadioGroup) {
            return AuroraFieldSpecs.normalizeForCompare(
                    s, selectedValue((RadioGroup) ui.control, String.valueOf(defaultValue(s))));
        }
        if (ui.control instanceof CompoundButton) {
            return AuroraFieldSpecs.normalizeForCompare(s, ((CompoundButton) ui.control).isChecked());
        }
        return AuroraFieldSpecs.normalizeForCompare(s, rawValue(s));
    }

    private boolean isOverridden(FieldUi ui) {
        if (!ui.spec.templateTracked) return false;
        // 默认值经 displayValue 转成与输入框一致的展示串(如 languages JSONArray→"a,b,c")再比较,
        // 否则干净模板的数组默认值会被 String.valueOf(JSONArray) 误判为覆盖。
        String def = AuroraFieldSpecs.normalizeForCompare(
                ui.spec, displayValue(ui.spec, defaultValue(ui.spec)));
        String cur = currentValueForCompare(ui);
        return !def.equals(cur);
    }

    private void updateFieldUi(FieldUi ui) {
        AuroraFieldSpecs.Spec spec = ui.spec;
        boolean overridden = isOverridden(ui);
        if (ui.badge != null) {
            ui.badge.setText(overridden ? "已覆盖" : "模板默认");
            ui.badge.setTextColor(overridden ? WARN : MUTED);
            ui.badge.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            ui.badge.setBackground(rounded(overridden ? OVERRIDE_BG : DISABLED_BG,
                    Color.TRANSPARENT, 0, 8));
            ui.badge.setContentDescription(
                    "字段状态 " + spec.desc + (overridden ? " 已覆盖" : " 模板默认"));
            // 成熟设置页只在用户改动过模板默认值时才露出「已覆盖」，未改动时不展示噪音徽章。
            ui.badge.setVisibility(overridden ? View.VISIBLE : View.GONE);
        }
        if (ui.restore != null) {
            ui.restore.setVisibility(overridden ? View.VISIBLE : View.GONE);
        }
        if (ui.control instanceof EditText && spec.enabled) {
            EditText input = (EditText) ui.control;
            FieldIssue issue = validateNumericField(spec, trimEdit(input));
            if (issue != null) {
                if (ui.errorView != null) {
                    ui.errorView.setText(issue.text);
                    ui.errorView.setTextColor(issue.hard ? DANGER : WARN);
                    ui.errorView.setVisibility(View.VISIBLE);
                }
                input.setTextColor(issue.hard ? DANGER : WARN);
                input.setBackground(rounded(FIELD_BG, issue.hard ? DANGER : WARN, 1, 12));
                if (ui.labelView != null) {
                    ui.labelView.setTextColor(issue.hard ? DANGER : WARN);
                }
            } else {
                if (ui.errorView != null) ui.errorView.setVisibility(View.GONE);
                input.setTextColor(TEXT);
                input.setBackground(rounded(FIELD_BG, BORDER, 1, 12));
                if (ui.labelView != null) ui.labelView.setTextColor(TEXT);
            }
        }
    }

    private void updateDerived() {
        FieldUi acc = mIndex.get("persona.accept_language");
        FieldUi langsUi = mIndex.get("persona.languages");
        if (acc == null || acc.valueView == null) return;
        JSONArray langs = new JSONArray();
        if (langsUi != null && langsUi.control instanceof EditText) {
            langs = parseLanguages(trimEdit((EditText) langsUi.control));
        }
        String derived = AuroraFieldSpecs.deriveAcceptLanguage(langs);
        acc.valueView.setText(derived.isEmpty() ? "（语言列表为空）" : derived);
    }

    private void updateCoveredSummary() {
        if (mCoveredView == null) return;
        int n = 0;
        for (SectionUi sec : mSections) sec.overridden = 0;
        for (FieldUi ui : mFields) {
            if (ui.spec.templateTracked && isOverridden(ui)) {
                n++;
                if (ui.section != null) ui.section.overridden++;
            }
        }
        for (SectionUi sec : mSections) {
            if (sec.summary == null) continue;
            if (sec.overridden > 0) {
                sec.summary.setText("已改 " + sec.overridden + " 项");
                sec.summary.setVisibility(View.VISIBLE);
            } else {
                sec.summary.setText("");
                sec.summary.setVisibility(View.GONE);
            }
        }
        String tpl;
        String t = AuroraProfileStore.normalizeTemplate(mRec.template);
        if (t.equals("tablet")) tpl = "平板";
        else if (t.equals("desktop")) tpl = "桌面";
        else tpl = "手机";
        mCoveredView.setText("模板：" + tpl + " · 已覆盖 " + n + " 项");
        mCoveredView.setTextColor(n > 0 ? WARN : ACCENT);
        mCoveredView.setBackground(rounded(
                n > 0 ? OVERRIDE_BG : ACCENT_SOFT, Color.TRANSPARENT, 0, 16));
    }

    private void onFieldChanged(FieldUi ui) {
        if (mSettingInitial) return;
        updateFieldUi(ui);
        if (ui.spec.path.equals("persona.languages")) updateDerived();
        if (ui.spec.path.equals("network.proxy.type")) {
            FieldUi portUi = mIndex.get("network.proxy.port");
            if (portUi != null) updateFieldUi(portUi);
        }
        updateCoveredSummary();
        refreshValidation();
    }

    private void restoreField(FieldUi ui) {
        AuroraFieldSpecs.Spec spec = ui.spec;
        Object def = defaultValue(spec);
        if (ui.control instanceof EditText) {
            ((EditText) ui.control).setText(displayValue(spec, def));
        } else if (ui.control instanceof RadioGroup) {
            RadioGroup group = (RadioGroup) ui.control;
            String want = String.valueOf(def);
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = group.getChildAt(i);
                if (child instanceof RadioButton && child.getTag() != null
                        && want.equals(String.valueOf(child.getTag()))) {
                    ((RadioButton) child).setChecked(true);
                    break;
                }
            }
        } else if (ui.control instanceof CompoundButton) {
            ((CompoundButton) ui.control).setChecked(asBool(def, false));
        }
        onFieldChanged(ui);
    }

    /** 整页重置为模板：所有可编辑字段回到内置模板默认值(未生效字段保持原值)。 */
    private void resetToTemplate() {
        mSettingInitial = true;
        for (FieldUi ui : mFields) {
            if (!ui.spec.enabled) continue;
            Object def = defaultValue(ui.spec);
            if (ui.control instanceof EditText) {
                ((EditText) ui.control).setText(displayValue(ui.spec, def));
            } else if (ui.control instanceof RadioGroup) {
                RadioGroup group = (RadioGroup) ui.control;
                String want = String.valueOf(def);
                for (int i = 0; i < group.getChildCount(); i++) {
                    View child = group.getChildAt(i);
                    if (child instanceof RadioButton && child.getTag() != null
                            && want.equals(String.valueOf(child.getTag()))) {
                        ((RadioButton) child).setChecked(true);
                        break;
                    }
                }
            } else if (ui.control instanceof CompoundButton) {
                ((CompoundButton) ui.control).setChecked(asBool(def, false));
            }
        }
        mSettingInitial = false;
        for (FieldUi ui : mFields) updateFieldUi(ui);
        updateDerived();
        updateCoveredSummary();
        refreshValidation();
    }

    /** 保存时带回 Activity 的环境名(编辑框可能被清空,sanitize 交给 Store 兜底)。 */
    String editedName() {
        FieldUi nameUi = mIndex.get("name");
        if (nameUi != null && nameUi.control instanceof EditText) {
            return trimEdit((EditText) nameUi.control);
        }
        return mRec.name;
    }

    // ---------------------------------------------------------------- numeric validation

    private FieldIssue validateNumericField(
            AuroraFieldSpecs.Spec spec, String raw) {
        if (spec.kind != AuroraFieldSpecs.Kind.INT
                && spec.kind != AuroraFieldSpecs.Kind.DECIMAL) {
            return null;
        }
        boolean port = spec.path.equals("network.proxy.port");
        if (raw.isEmpty()) {
            if (port) return null;
            return new FieldIssue("「" + spec.desc + "」不能为空", true);
        }
        if (spec.kind == AuroraFieldSpecs.Kind.INT) {
            long v;
            try {
                v = Long.parseLong(raw);
            } catch (NumberFormatException e) {
                return new FieldIssue("「" + spec.desc + "」必须是整数，当前是 " + raw, true);
            }
            if (spec.path.equals("persona.screen.width")
                    || spec.path.equals("persona.screen.height")) {
                return v <= 0 ? new FieldIssue("「" + spec.desc + "」需大于 0", true) : null;
            }
            if (spec.path.equals("persona.device.cpu_cores")) {
                return v < 2 || v > 16
                        ? new FieldIssue("「" + spec.desc + "」需在 2..16（保存时夹取）", true)
                        : null;
            }
            if (spec.path.equals("persona.browser.major")) {
                if (v <= 0) return new FieldIssue("「" + spec.desc + "」需大于 0", true);
                return v == 162 ? null
                        : new FieldIssue("内核目前仅支持版本 162（保存会被 R2 拒绝）", true);
            }
            if (port) {
                if (v < 0 || v > 65535) {
                    return new FieldIssue("「" + spec.desc + "」需在 1..65535（留空=0）", true);
                }
                FieldUi typeUi = mIndex.get("network.proxy.type");
                String type = "";
                if (typeUi != null && typeUi.control instanceof EditText) {
                    type = trimEdit((EditText) typeUi.control);
                }
                return proxyTypeIssue(v, type);
            }
            if (spec.path.equals("media.device_count")) {
                return v < 0 || v > 8
                        ? new FieldIssue("「" + spec.desc + "」需在 0..8", true)
                        : null;
            }
            return null;
        }
        double v;
        try {
            v = Double.parseDouble(raw);
            if (Double.isNaN(v) || Double.isInfinite(v)) {
                return new FieldIssue("「" + spec.desc + "」必须是有限数字，当前是 " + raw, true);
            }
        } catch (NumberFormatException e) {
            return new FieldIssue("「" + spec.desc + "」必须是数字，当前是 " + raw, true);
        }
        if (spec.path.equals("persona.screen.dpr")) {
            return isOfficialDpr(v) ? null
                    : new FieldIssue("DPR 非官方取值（允许 1/1.25/1.5/1.75/2/2.25/2.5/2.75/3/3.5）",
                            true);
        }
        if (spec.path.equals("persona.device.memory_gb")) {
            if (v <= 0 || v > 8) {
                return new FieldIssue("「" + spec.desc + "」需在 0.25..8", true);
            }
            double tier = AuroraEnvSwitches.deviceMemoryTierOf(v);
            return tier == v ? null
                    : new FieldIssue("不是合法档位，保存时将按 R7 夹取为 "
                            + AuroraEnvSwitches.formatDecimal(tier), false);
        }
        return null;
    }

    private static boolean isOfficialDpr(double dpr) {
        for (double v : OFFICIAL_DPR) {
            if (v == dpr) return true;
        }
        return false;
    }

    private static FieldIssue proxyTypeIssue(long port, String type) {
        if (port == 0 && type != null && !type.isEmpty()) {
            return new FieldIssue("已启用代理时端口须在 1..65535", false);
        }
        return null;
    }

    // ---------------------------------------------------------------- collect

    /** 从表单收集 Profile(深拷贝原 Profile 后写入可编辑字段);输入非法时抛 IllegalArgument…。 */
    JSONObject collectProfile() throws Exception {
        JSONObject profile = new JSONObject(mBase.toString());
        JSONObject persona = ensureObject(profile, "persona");
        for (FieldUi ui : mFields) {
            AuroraFieldSpecs.Spec spec = ui.spec;
            if (spec.kind == AuroraFieldSpecs.Kind.DERIVED) continue;
            if (spec.kind == AuroraFieldSpecs.Kind.STORED) continue;
            if (!spec.enabled) continue; // 未生效字段保留 mBase 原值
            String path = spec.path;
            if (ui.control instanceof CompoundButton) {
                AuroraFieldSpecs.putPath(profile, path, ((CompoundButton) ui.control).isChecked());
            } else if (ui.control instanceof RadioGroup) {
                String value = selectedValue(
                        (RadioGroup) ui.control, String.valueOf(defaultValue(spec)));
                if (spec.input == AuroraFieldSpecs.Input.INTEGER) {
                    // 0098:color_depth 等整数枚举用 radio 控件,落盘仍写 JSON 整数。
                    AuroraFieldSpecs.putPath(profile, path, parseInt(spec.desc, value));
                } else {
                    AuroraFieldSpecs.putPath(profile, path, value);
                }
            } else if (ui.control instanceof EditText) {
                EditText input = (EditText) ui.control;
                String raw = trimEdit(input);
                if (spec.kind == AuroraFieldSpecs.Kind.INT) {
                    if (path.equals("network.proxy.port")) {
                        AuroraFieldSpecs.putPath(profile, path, parsePort(raw));
                    } else {
                        int v = parseInt(spec.desc, raw);
                        AuroraFieldSpecs.putPath(profile, path, v);
                    }
                } else if (spec.kind == AuroraFieldSpecs.Kind.DECIMAL) {
                    AuroraFieldSpecs.putPath(profile, path, parseDouble(spec.desc, raw));
                } else if (path.equals("persona.languages")) {
                    JSONArray langs = parseLanguages(raw);
                    if (langs.length() == 0) {
                        throw new IllegalArgumentException("语言列表不能为空");
                    }
                    AuroraFieldSpecs.putPath(profile, path, langs);
                } else if (path.equals("network.doh")) {
                    if (raw.isEmpty()) {
                        AuroraFieldSpecs.removePath(profile, "network.doh");
                    } else {
                        AuroraFieldSpecs.putPath(profile, "network.doh", raw);
                    }
                } else if (path.equals("network.proxy.type")
                        || path.equals("media.camera")
                        || path.equals("media.microphone")) {
                    AuroraFieldSpecs.putPath(profile, path, raw.toLowerCase(Locale.ROOT));
                } else {
                    AuroraFieldSpecs.putPath(profile, path, raw);
                }
            }
        }

        // languages 可能刚被修改/或来自旧的 R5 修正:accept_language 一律按 0027 规则派生。
        JSONArray finalLangs = persona.optJSONArray("languages");
        if (finalLangs != null && finalLangs.length() > 0) {
            persona.put("accept_language",
                    AuroraFieldSpecs.deriveAcceptLanguage(finalLangs));
        }
        return profile;
    }

    /** 即时校验:只读计算,不改 Profile、不落盘。 */
    private void refreshValidation() {
        if (mValidationView == null) return;
        JSONObject profile;
        try {
            profile = collectProfile();
        } catch (Exception e) {
            mValidationView.setBackground(rounded(DANGER_SOFT, Color.TRANSPARENT, 0, 12));
            mValidationView.setTextColor(DANGER);
            mValidationView.setText("还有内容需要完善：" + messageOf(e));
            return;
        }
        List<AuroraConsistencyValidator.Violation> violations =
                AuroraConsistencyValidator.validate(profile);
        int errors = 0;
        int warnings = 0;
        for (AuroraConsistencyValidator.Violation v : violations) {
            if (v.severity == AuroraConsistencyValidator.Severity.ERROR) errors++;
            else warnings++;
        }
        if (violations.isEmpty()) {
            mValidationView.setBackground(rounded(OK_SOFT, Color.TRANSPARENT, 0, 12));
            mValidationView.setTextColor(OK);
            mValidationView.setText("一致性检查通过，配置没有冲突");
            return;
        }
        StringBuilder sb = new StringBuilder();
        if (errors > 0) {
            sb.append("有 ").append(errors).append(" 处需要修正");
        } else {
            sb.append("有 ").append(warnings).append(" 条建议");
        }
        for (AuroraConsistencyValidator.Violation v : violations) {
            sb.append('\n')
                    .append(v.severity == AuroraConsistencyValidator.Severity.ERROR ? "错误：" : "提示：")
                    .append(v);
        }
        mValidationView.setBackground(rounded(
                (errors > 0 ? DANGER_SOFT : WARN_SOFT), Color.TRANSPARENT, 0, 12));
        mValidationView.setTextColor(errors > 0 ? DANGER : WARN);
        mValidationView.setText(sb.toString());
    }

    private static String messageOf(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    // ---- collection helpers

    private static JSONArray parseLanguages(String raw) {
        JSONArray arr = new JSONArray();
        String normalized = raw.replace('，', ',').replace('、', ',');
        for (String part : normalized.split(",")) {
            String v = part.trim();
            if (!v.isEmpty()) arr.put(v);
        }
        return arr;
    }

    private static int parseInt(String label, String raw) {
        if (raw.isEmpty()) throw new IllegalArgumentException("「" + label + "」不能为空");
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("「" + label + "」必须是整数，当前是 " + raw);
        }
    }

    private static double parseDouble(String label, String raw) {
        if (raw.isEmpty()) throw new IllegalArgumentException("「" + label + "」不能为空");
        try {
            double v = Double.parseDouble(raw);
            if (Double.isNaN(v) || Double.isInfinite(v)) {
                throw new IllegalArgumentException("「" + label + "」必须是有限数字，当前是 " + raw);
            }
            return v;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("「" + label + "」必须是数字，当前是 " + raw);
        }
    }

    private static int parsePort(String raw) {
        if (raw.isEmpty()) return 0;
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("代理端口必须是整数，当前是 " + raw);
        }
    }

    private static JSONObject ensureObject(JSONObject parent, String key) throws Exception {
        JSONObject child = parent.optJSONObject(key);
        if (child == null) {
            child = new JSONObject();
            parent.put(key, child);
        }
        return child;
    }

    // ---- view helpers

    private TextView text(String value, int sp, int color, int style) {
        TextView tv = new TextView(mActivity);
        tv.setText(value);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        tv.setTypeface(Typeface.DEFAULT, style);
        return tv;
    }

    private Button primaryButton(String label, String desc) {
        Button button = new Button(mActivity);
        button.setAllCaps(false);
        button.setText(label);
        button.setContentDescription(desc);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        button.setTextColor(Color.WHITE);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setBackground(rounded(ACCENT, Color.TRANSPARENT, 0, 10));
        button.setPadding(dp(16), dp(12), dp(16), dp(12));
        button.setMinHeight(dp(46));
        return button;
    }

    private Button neutralButton(String label, String desc) {
        Button button = new Button(mActivity);
        button.setAllCaps(false);
        button.setText(label);
        button.setContentDescription(desc);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        button.setTextColor(TEXT);
        button.setBackground(rounded(CARD, BORDER, 1, 10));
        button.setPadding(dp(16), dp(12), dp(16), dp(12));
        return button;
    }

    private Button miniButton(String label, String desc) {
        Button button = new Button(mActivity);
        button.setAllCaps(false);
        button.setText(label);
        button.setContentDescription(desc);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        button.setTextColor(ACCENT);
        button.setBackground(rounded(ACCENT_SOFT, Color.TRANSPARENT, 0, 12));
        button.setPadding(dp(8), dp(2), dp(8), dp(2));
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        return button;
    }

    private GradientDrawable rounded(int fill, int stroke, int strokeDp, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) d.setStroke(dp(strokeDp), stroke);
        return d;
    }

    private LinearLayout.LayoutParams lp(int left, int top, int right, int bottom) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(dp(left), dp(top), dp(right), dp(bottom));
        return params;
    }

    private LinearLayout.LayoutParams wrapLp(int left, int top, int right, int bottom) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(dp(left), dp(top), dp(right), dp(bottom));
        return params;
    }

    private LinearLayout.LayoutParams weightLp(float weight, int rightMarginDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
        params.rightMargin = dp(rightMarginDp);
        return params;
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, mActivity.getResources().getDisplayMetrics()));
    }
}

// Copyright 2026 Aurora Browser Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.aurora;

import android.app.Activity;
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
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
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
 * <p>未生效字段一律不删、不丢原值：收集时原样保留 {@code mBase} 中的值。对模板字段展示
 * 「已覆盖 / 模板默认」badge,可编辑字段提供单字段「恢复默认」,整页提供「重置为模板」与
 * 「另存为模板」。
 */
final class AuroraEnvEditor {
    interface Listener {
        void onSaveRequested(AuroraEnvEditor editor);

        void onCancelRequested();

        void onSaveAsTemplateRequested(AuroraEnvEditor editor);
    }

    private static final int TEXT = Color.rgb(32, 33, 36);
    private static final int MUTED = Color.rgb(95, 99, 104);
    private static final int ACCENT = Color.rgb(26, 115, 232);
    private static final int DANGER = Color.rgb(217, 48, 37);
    private static final int BORDER = Color.rgb(218, 220, 224);
    private static final int WARN = Color.rgb(180, 83, 9);
    private static final int OK = Color.rgb(24, 128, 56);
    private static final int CARD = Color.WHITE;
    private static final int BG_SOFT = Color.rgb(248, 249, 250);
    private static final int DISABLED_TEXT = Color.rgb(154, 160, 166);
    private static final int DISABLED_BG = Color.rgb(241, 243, 244);
    private static final int OVERRIDE_BG = Color.rgb(255, 243, 224);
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

    private static final class FieldUi {
        final AuroraFieldSpecs.Spec spec;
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
        mSettingInitial = true;

        LinearLayout root = new LinearLayout(mActivity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(28), dp(20), dp(32));

        TextView title = text("编辑环境", 24, TEXT, Typeface.BOLD);
        root.addView(title);
        TextView sub = text(mRec.envId + " · 保存后下次打开该环境生效", 12, MUTED, Typeface.NORMAL);
        sub.setTypeface(Typeface.MONOSPACE);
        root.addView(sub, lp(0, dp(4), 0, dp(8)));

        mCoveredView = new TextView(mActivity);
        mCoveredView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        mCoveredView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        mCoveredView.setPadding(dp(10), dp(6), dp(10), dp(6));
        mCoveredView.setBackground(rounded(BG_SOFT, BORDER, 1, 8));
        mCoveredView.setContentDescription("覆盖统计");
        root.addView(mCoveredView, lp(0, 0, 0, dp(8)));

        mValidationView = new TextView(mActivity);
        mValidationView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        mValidationView.setLineSpacing(dp(2), 1f);
        mValidationView.setPadding(dp(10), dp(8), dp(10), dp(8));
        mValidationView.setBackground(rounded(BG_SOFT, BORDER, 1, 8));
        mValidationView.setContentDescription(AuroraFieldSpecs.DESC_VALIDATION);
        root.addView(mValidationView, lp(0, 0, 0, dp(10)));

        for (AuroraFieldSpecs.Section section : AuroraFieldSpecs.sections()) {
            section(root, section.title);
            for (AuroraFieldSpecs.Spec spec : section.specs) {
                addSpec(root, spec);
            }
        }

        mSettingInitial = false;
        for (FieldUi ui : mFields) updateFieldUi(ui);
        updateDerived();
        updateCoveredSummary();
        refreshValidation();

        Button save = primaryButton("保存", AuroraFieldSpecs.DESC_SAVE);
        save.setOnClickListener(v -> mListener.onSaveRequested(this));
        root.addView(save, lp(0, dp(16), 0, dp(10)));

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

    private void addSpec(LinearLayout root, AuroraFieldSpecs.Spec spec) {
        FieldUi ui = new FieldUi(spec);
        mFields.add(ui);
        mIndex.put(spec.path, ui);
        boolean editable = spec.enabled
                && spec.kind != AuroraFieldSpecs.Kind.STORED
                && spec.kind != AuroraFieldSpecs.Kind.DERIVED;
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
        if (spec.kind != AuroraFieldSpecs.Kind.BOOL) addNote(root, spec);
    }

    private void addBoolField(LinearLayout root, FieldUi ui, boolean editable) {
        AuroraFieldSpecs.Spec spec = ui.spec;
        CheckBox box = new CheckBox(mActivity);
        box.setText(spec.label);
        box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        box.setTextColor(editable ? TEXT : DISABLED_TEXT);
        box.setChecked(asBool(rawValue(spec), false));
        box.setContentDescription(spec.desc);
        box.setPadding(dp(2), dp(8), dp(2), dp(8));
        box.setEnabled(editable);
        if (!editable) box.setBackground(rounded(DISABLED_BG, Color.TRANSPARENT, 0, 8));
        ui.control = box;
        root.addView(box, lp(0, 0, 0, dp(2)));
        addMetaRow(root, ui, editable);
        if (editable) {
            box.setOnCheckedChangeListener((b, checked) -> onFieldChanged(ui));
        }
        addNote(root, spec);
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
            radio.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            radio.setTextColor(editable ? TEXT : DISABLED_TEXT);
            radio.setContentDescription(spec.optionLabels[i]);
            radio.setPadding(dp(4), dp(6), dp(8), dp(6));
            radio.setEnabled(editable);
            group.addView(radio, new RadioGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            if (spec.options[i].equals(selected)) radio.setChecked(true);
        }
        group.setEnabled(editable);
        if (!editable) group.setBackground(rounded(DISABLED_BG, Color.TRANSPARENT, 0, 8));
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
        input.setHintTextColor(Color.rgb(150, 154, 160));
        int type = InputType.TYPE_CLASS_TEXT;
        if (spec.input == AuroraFieldSpecs.Input.INTEGER) type = InputType.TYPE_CLASS_NUMBER;
        if (spec.input == AuroraFieldSpecs.Input.DECIMAL) {
            type = InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL;
        }
        input.setInputType(type);
        input.setPadding(dp(12), dp(10), dp(12), dp(10));
        input.setBackground(rounded(CARD, BORDER, 1, 8));
        input.setContentDescription(spec.desc);
        ui.control = input;
        root.addView(input, lp(0, 0, 0, dp(2)));
        ui.errorView = text("", 11, DANGER, Typeface.NORMAL);
        ui.errorView.setVisibility(View.GONE);
        ui.errorView.setContentDescription("字段提示 " + spec.desc);
        root.addView(ui.errorView, lp(0, 0, 0, dp(2)));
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
        root.addView(value, lp(0, 0, 0, dp(4)));
    }

    private void addDerivedField(LinearLayout root, FieldUi ui) {
        AuroraFieldSpecs.Spec spec = ui.spec;
        addLabelRow(root, ui, false);
        TextView value = new TextView(mActivity);
        value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        value.setTextColor(TEXT);
        value.setTypeface(Typeface.MONOSPACE);
        value.setPadding(dp(10), dp(8), dp(10), dp(8));
        value.setBackground(rounded(DISABLED_BG, BORDER, 1, 8));
        value.setContentDescription(spec.desc);
        ui.valueView = value;
        root.addView(value, lp(0, 0, 0, dp(4)));
    }

    private void addStoredField(LinearLayout root, FieldUi ui) {
        AuroraFieldSpecs.Spec spec = ui.spec;
        LinearLayout row = new LinearLayout(mActivity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView label = text(spec.label, 12, DISABLED_TEXT, Typeface.NORMAL);
        ui.labelView = label;
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        labelLp.rightMargin = dp(8);
        row.addView(label, labelLp);
        TextView value = new TextView(mActivity);
        value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        value.setTextColor(MUTED);
        value.setTypeface(Typeface.MONOSPACE);
        value.setPadding(dp(8), dp(3), dp(8), dp(3));
        value.setBackground(rounded(DISABLED_BG, Color.TRANSPARENT, 0, 6));
        value.setContentDescription(spec.desc);
        ui.valueView = value;
        row.addView(value, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(row, lp(0, 0, 0, dp(2)));
    }

    private TextView readOnlyValueView(AuroraFieldSpecs.Spec spec, String value) {
        TextView tv = new TextView(mActivity);
        tv.setText(value);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setTextColor(DISABLED_TEXT);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setPadding(dp(10), dp(8), dp(10), dp(8));
        tv.setBackground(rounded(DISABLED_BG, BORDER, 1, 8));
        tv.setContentDescription(spec.desc);
        return tv;
    }

    private void addLabelRow(LinearLayout root, FieldUi ui, boolean editable) {
        AuroraFieldSpecs.Spec spec = ui.spec;
        LinearLayout row = new LinearLayout(mActivity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView label = text(spec.label, 12, editable ? MUTED : DISABLED_TEXT, Typeface.NORMAL);
        ui.labelView = label;
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        labelLp.rightMargin = dp(6);
        row.addView(label, labelLp);
        if (spec.templateTracked) {
            TextView badge = new TextView(mActivity);
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
            badge.setPadding(dp(6), dp(2), dp(6), dp(2));
            badge.setBackground(rounded(DISABLED_BG, Color.TRANSPARENT, 0, 8));
            ui.badge = badge;
            LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            badgeLp.rightMargin = dp(4);
            row.addView(badge, badgeLp);
        }
        if (editable && spec.templateTracked) {
            Button restore = miniButton("恢复默认", "恢复默认 " + spec.desc);
            restore.setOnClickListener(v -> restoreField(ui));
            ui.restore = restore;
            row.addView(restore, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        root.addView(row, lp(0, 0, 0, dp(4)));
    }

    private void addMetaRow(LinearLayout root, FieldUi ui, boolean editable) {
        AuroraFieldSpecs.Spec spec = ui.spec;
        if (!spec.templateTracked) return;
        LinearLayout row = new LinearLayout(mActivity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView badge = new TextView(mActivity);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        badge.setPadding(dp(6), dp(2), dp(6), dp(2));
        badge.setBackground(rounded(DISABLED_BG, Color.TRANSPARENT, 0, 8));
        ui.badge = badge;
        row.addView(badge, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        View spacer = new View(mActivity);
        row.addView(spacer, new LinearLayout.LayoutParams(
                0, dp(1), 1f));
        if (editable) {
            Button restore = miniButton("恢复默认", "恢复默认 " + spec.desc);
            restore.setOnClickListener(v -> restoreField(ui));
            ui.restore = restore;
            row.addView(restore, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        root.addView(row, lp(0, 0, 0, dp(2)));
    }

    private void addNote(LinearLayout root, AuroraFieldSpecs.Spec spec) {
        String note = AuroraFieldSpecs.supportNote(spec);
        note = AuroraFieldSpecs.filterNoteForPersonaClass(spec, note, personaClass());
        if (note == null || note.isEmpty()) return;
        int color = MUTED;
        if (spec.support != AuroraFieldSpecs.Support.KERNEL) color = DISABLED_TEXT;
        if (note.contains("M2") || note.contains("虚拟")) color = WARN;
        TextView tv = text(note, 11, color, Typeface.NORMAL);
        tv.setLineSpacing(dp(1), 1f);
        tv.setContentDescription("字段说明 " + spec.desc);
        root.addView(tv, lp(0, 0, 0, dp(8)));
    }

    private void section(LinearLayout root, String label) {
        TextView tv = text(label, 13, ACCENT, Typeface.BOLD);
        root.addView(tv, lp(0, dp(14), 0, dp(6)));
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
        if (ui.control instanceof CheckBox) {
            return AuroraFieldSpecs.normalizeForCompare(s, ((CheckBox) ui.control).isChecked());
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
                input.setBackground(rounded(CARD, issue.hard ? DANGER : WARN, 1, 8));
                if (ui.labelView != null) {
                    ui.labelView.setTextColor(issue.hard ? DANGER : WARN);
                }
            } else {
                if (ui.errorView != null) ui.errorView.setVisibility(View.GONE);
                input.setTextColor(TEXT);
                input.setBackground(rounded(CARD, BORDER, 1, 8));
                if (ui.labelView != null) ui.labelView.setTextColor(MUTED);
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
        for (FieldUi ui : mFields) {
            if (ui.spec.templateTracked && isOverridden(ui)) n++;
        }
        String tpl;
        String t = AuroraProfileStore.normalizeTemplate(mRec.template);
        if (t.equals("tablet")) tpl = "平板";
        else if (t.equals("desktop")) tpl = "桌面";
        else tpl = "手机";
        mCoveredView.setText("模板：" + tpl + " · 已覆盖 " + n + " 项");
        mCoveredView.setTextColor(n > 0 ? WARN : MUTED);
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
        } else if (ui.control instanceof CheckBox) {
            ((CheckBox) ui.control).setChecked(asBool(def, false));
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
            } else if (ui.control instanceof CheckBox) {
                ((CheckBox) ui.control).setChecked(asBool(def, false));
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
            if (ui.control instanceof CheckBox) {
                AuroraFieldSpecs.putPath(profile, path, ((CheckBox) ui.control).isChecked());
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
            mValidationView.setTextColor(DANGER);
            mValidationView.setText("输入不完整：" + messageOf(e));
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
            mValidationView.setTextColor(OK);
            mValidationView.setText("一致性检查通过：ERROR 0 · WARNING 0");
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("一致性检查：ERROR ").append(errors).append(" · WARNING ").append(warnings);
        for (AuroraConsistencyValidator.Violation v : violations) {
            sb.append('\n')
                    .append(v.severity == AuroraConsistencyValidator.Severity.ERROR ? "错误 " : "提示 ")
                    .append(v);
        }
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
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        button.setTextColor(ACCENT);
        button.setBackground(rounded(BG_SOFT, BORDER, 1, 6));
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

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, mActivity.getResources().getDisplayMetrics()));
    }
}

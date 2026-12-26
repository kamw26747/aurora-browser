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
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 环境编辑表单(M2 管理台,单 Activity 内的全屏编辑页)。
 *
 * 可编辑字段覆盖 Profile 的已有用户可见字段:名称、人格类别、系统名称/版本、浏览器主版本/
 * 完整版本、设备品牌/型号/架构、CPU 核心数、内存档位(deviceMemory 档,保存时按 R7 夹取)、
 * GPU 厂商/渲染器、屏幕宽高/DPR/方向、时区、语言、Accept-Language、默认 Locale、小时制、
 * 代理 type/host/port(不含凭据)、DoH、QUIC、WebRTC 策略、geo_align、噪声开关、媒体设备。
 *
 * 不在此编辑(保持原值):fonts、GPU tier、canvas amplitude 等高级参数、代理用户名/密码
 * (代理凭据只存在 Vault,永不写进 Profile/开关清单)。
 */
final class AuroraEnvEditor {
    interface Listener {
        void onSaveRequested(AuroraEnvEditor editor);

        void onCancelRequested();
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

    private final Activity mActivity;
    private final AuroraProfileStore.EnvRecord mRec;
    private final JSONObject mBase;
    private final Listener mListener;

    private TextView mValidationView;
    private final List<View> mWatchables = new ArrayList<>();

    private EditText mName;
    private RadioGroup mClassGroup;
    private EditText mOsName;
    private EditText mOsVersion;
    private EditText mBrowserMajor;
    private EditText mBrowserFullVersion;
    private EditText mBrand;
    private EditText mModel;
    private EditText mArch;
    private EditText mCores;
    private EditText mMemoryGb;
    private EditText mGpuVendor;
    private EditText mGpuRenderer;
    private EditText mScreenWidth;
    private EditText mScreenHeight;
    private EditText mDpr;
    private RadioGroup mOrientationGroup;
    private EditText mTimezone;
    private EditText mLanguages;
    private EditText mAcceptLanguage;
    private EditText mLocaleDefault;
    private RadioGroup mHourCycleGroup;
    private EditText mProxyType;
    private EditText mProxyHost;
    private EditText mProxyPort;
    private EditText mDoh;
    private CheckBox mQuic;
    private EditText mWebrtcPolicy;
    private CheckBox mGeoAlign;
    private CheckBox mCanvas;
    private CheckBox mWebgl;
    private CheckBox mWebgpu;
    private CheckBox mAudio;
    private CheckBox mSensors;
    private CheckBox mTextMetrics;
    private EditText mDeviceCount;
    private EditText mCamera;
    private EditText mMicrophone;

    AuroraEnvEditor(
            Activity activity,
            AuroraProfileStore.EnvRecord rec,
            JSONObject profile,
            Listener listener) {
        mActivity = activity;
        mRec = rec;
        mBase = profile;
        mListener = listener;
    }

    View createView() {
        LinearLayout root = new LinearLayout(mActivity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(28), dp(20), dp(32));

        TextView title = text("编辑环境", 24, TEXT, Typeface.BOLD);
        root.addView(title);
        TextView sub = text(mRec.envId + " · 保存后下次打开该环境生效", 12, MUTED, Typeface.NORMAL);
        sub.setTypeface(Typeface.MONOSPACE);
        root.addView(sub, lp(0, dp(4), 0, dp(10)));

        mValidationView = new TextView(mActivity);
        mValidationView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        mValidationView.setLineSpacing(dp(2), 1f);
        mValidationView.setPadding(dp(10), dp(8), dp(10), dp(8));
        mValidationView.setBackground(rounded(BG_SOFT, BORDER, 1, 8));
        mValidationView.setContentDescription("一致性检查");
        root.addView(mValidationView, lp(0, 0, 0, dp(14)));

        JSONObject persona = optObject(mBase, "persona");
        JSONObject os = optObject(persona, "os");
        JSONObject browser = optObject(persona, "browser");
        JSONObject device = optObject(persona, "device");
        JSONObject gpu = optObject(persona, "gpu");
        JSONObject screen = optObject(persona, "screen");
        JSONObject locale = optObject(persona, "locale");
        JSONObject network = optObject(mBase, "network");
        JSONObject proxy = optObject(network, "proxy");
        JSONObject noise = optObject(mBase, "noise");
        JSONObject media = optObject(mBase, "media");

        // 名称
        section(root, "名称");
        mName = field(root, "显示名称", mRec.name, "例如：工作环境", "环境名称",
                InputType.TYPE_CLASS_TEXT);

        // 人格与系统
        section(root, "人格与系统");
        mClassGroup = radioGroup(root, "人格类别", new String[] {
            AuroraProfileStore.PERSONA_PHONE,
            AuroraProfileStore.PERSONA_TABLET,
            AuroraProfileStore.PERSONA_DESKTOP,
        }, new String[] {
            AuroraProfileStore.personaTitle(AuroraProfileStore.PERSONA_PHONE),
            AuroraProfileStore.personaTitle(AuroraProfileStore.PERSONA_TABLET),
            AuroraProfileStore.personaTitle(AuroraProfileStore.PERSONA_DESKTOP),
        }, persona.optString("class", AuroraProfileStore.DEFAULT_PERSONA), false);
        mOsName = field(root, "系统名称（Android / Windows / macOS / Linux）",
                os.optString("name", ""), "Android", "系统名称", InputType.TYPE_CLASS_TEXT);
        mOsVersion = field(root, "系统版本", os.optString("version", ""), "例如 15 或 11",
                "系统版本", InputType.TYPE_CLASS_TEXT);

        // 浏览器版本
        section(root, "浏览器版本");
        mBrowserMajor = field(root, "主版本（须为内核支持版本 162）",
                String.valueOf(browser.optInt("major", 162)), "162", "浏览器主版本",
                InputType.TYPE_CLASS_NUMBER);
        mBrowserFullVersion = field(root, "完整版本（主版本须与上一项一致）",
                browser.optString("full_version", ""), "162.0.8228.27", "浏览器完整版本",
                InputType.TYPE_CLASS_TEXT);

        // 设备与硬件
        section(root, "设备与硬件");
        mBrand = field(root, "设备品牌", device.optString("brand", ""), "Google", "设备品牌",
                InputType.TYPE_CLASS_TEXT);
        mModel = field(root, "设备型号", device.optString("model", ""), "Pixel 8 Pro", "设备型号",
                InputType.TYPE_CLASS_TEXT);
        mArch = field(root, "CPU 架构（arm64 / x64 / arm / x86）", device.optString("arch", ""),
                "arm64", "CPU 架构", InputType.TYPE_CLASS_TEXT);
        mCores = field(root, "CPU 核心数（2..16）",
                String.valueOf(device.optInt("cpu_cores", 8)), "8", "CPU 核心数",
                InputType.TYPE_CLASS_NUMBER);
        mMemoryGb = field(root, "内存档位 GB（合法档位 0.25/0.5/1/2/4/8）",
                AuroraEnvSwitches.formatDecimal(device.optDouble("memory_gb", 8.0)), "8",
                "内存档位", InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        TextView memHint = text("非合法档位保存时按 R7 向下夹取并提示：6→4、0/缺→0.25、>8→8。",
                12, MUTED, Typeface.NORMAL);
        root.addView(memHint, lp(0, 0, 0, dp(10)));
        mGpuVendor = field(root, "GPU 厂商", gpu.optString("vendor", ""), "ARM", "GPU 厂商",
                InputType.TYPE_CLASS_TEXT);
        mGpuRenderer = field(root, "GPU 渲染器", gpu.optString("renderer", ""), "Mali-G715",
                "GPU 渲染器", InputType.TYPE_CLASS_TEXT);

        // 屏幕
        section(root, "屏幕");
        mScreenWidth = field(root, "宽度（物理像素）",
                String.valueOf(screen.optInt("width", 0)), "1344", "屏幕宽度",
                InputType.TYPE_CLASS_NUMBER);
        mScreenHeight = field(root, "高度（物理像素）",
                String.valueOf(screen.optInt("height", 0)), "2992", "屏幕高度",
                InputType.TYPE_CLASS_NUMBER);
        mDpr = field(root, "像素密度 DPR（官方取值 1/1.25/1.5/1.75/2/2.25/2.5/2.75/3/3.5）",
                AuroraEnvSwitches.formatDecimal(screen.optDouble("dpr", 1.0)), "3",
                "像素密度 DPR", InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        mOrientationGroup = radioGroup(root, "屏幕方向", new String[] {
            "portrait-primary", "landscape-primary",
        }, new String[] {"竖屏（portrait-primary）", "横屏（landscape-primary）"},
                screen.optString("orientation", "portrait-primary"), true);

        // 语言与时区
        section(root, "语言与时区");
        mTimezone = field(root, "时区（IANA，如 Asia/Shanghai）", persona.optString("timezone", ""),
                "Asia/Shanghai", "时区", InputType.TYPE_CLASS_TEXT);
        mLanguages = field(root, "语言列表（逗号分隔，如 zh-CN,zh,en）",
                joinLanguages(persona.optJSONArray("languages")), "zh-CN,en-US", "语言列表",
                InputType.TYPE_CLASS_TEXT);
        mAcceptLanguage = field(root, "Accept-Language",
                persona.optString("accept_language", ""), "zh-CN,zh;q=0.9,en;q=0.8",
                "Accept-Language", InputType.TYPE_CLASS_TEXT);
        mLocaleDefault = field(root, "默认 Locale", locale.optString("default", ""), "zh-CN",
                "默认 Locale", InputType.TYPE_CLASS_TEXT);
        mHourCycleGroup = radioGroup(root, "小时制", new String[] {"h23", "h12"},
                new String[] {"24 小时制（h23）", "12 小时制（h12）"},
                locale.optString("hour_cycle", "h23"), true);

        // 网络
        section(root, "网络");
        mProxyType = field(root, "代理类型（留空=不用代理；http / https / socks5）",
                proxy.optString("type", ""), "留空=直连", "代理类型", InputType.TYPE_CLASS_TEXT);
        mProxyHost = field(root, "代理主机", proxy.optString("host", ""), "127.0.0.1", "代理主机",
                InputType.TYPE_CLASS_TEXT);
        mProxyPort = field(root, "代理端口（1..65535）",
                proxy.optInt("port", 0) > 0 ? String.valueOf(proxy.optInt("port", 0)) : "",
                "7890", "代理端口", InputType.TYPE_CLASS_NUMBER);
        TextView proxyHint = text("管理台不保存代理用户名/密码；落盘清单不含凭据。", 12, MUTED,
                Typeface.NORMAL);
        root.addView(proxyHint, lp(0, 0, 0, dp(10)));
        mDoh = field(root, "DoH 模板（https:// 开头，留空=关闭）",
                network.optString("doh", ""), "https://dns.example/dns-query", "DoH 模板",
                InputType.TYPE_CLASS_TEXT);
        mQuic = checkBox(root, "开启 QUIC（对应 --fingerprint-disable-quic 的反面）",
                network.optBoolean("quic", false), "开启 QUIC");
        mWebrtcPolicy = field(root, "WebRTC 策略（default / default_public_interface_only / "
                        + "disable_non_proxied_udp / relay）",
                network.optString("webrtc_policy", "disable_non_proxied_udp"),
                "disable_non_proxied_udp", "WebRTC 策略", InputType.TYPE_CLASS_TEXT);
        mGeoAlign = checkBox(root, "按出口自动对齐语言/时区（geo_align）",
                network.optBoolean("geo_align", true), "按出口自动对齐语言/时区");

        // 噪声开关
        section(root, "指纹噪声开关");
        mCanvas = checkBox(root, "Canvas 2D 噪声", enabledOf(noise, "canvas2d", true), "Canvas 噪声");
        mWebgl = checkBox(root, "WebGL 噪声", enabledOf(noise, "webgl", true), "WebGL 噪声");
        mWebgpu = checkBox(root, "WebGPU 噪声", enabledOf(noise, "webgpu", true), "WebGPU 噪声");
        mAudio = checkBox(root, "Audio 噪声", enabledOf(noise, "audio", true), "Audio 噪声");
        mSensors = checkBox(root, "传感器噪声", enabledOf(noise, "sensors", true), "传感器噪声");
        mTextMetrics = checkBox(root, "TextMetrics 噪声", enabledOf(noise, "text_metrics", true),
                "TextMetrics 噪声");

        // 媒体设备
        section(root, "媒体设备");
        mDeviceCount = field(root, "媒体设备数量（0..8）",
                String.valueOf(media.optInt("device_count", 0)), "2", "媒体设备数量",
                InputType.TYPE_CLASS_NUMBER);
        mCamera = field(root, "摄像头模式（none / virtual:file / virtual:pattern）",
                media.optString("camera", "none"), "none", "摄像头模式",
                InputType.TYPE_CLASS_TEXT);
        mMicrophone = field(root, "麦克风模式（none / virtual:silence / virtual:file）",
                media.optString("microphone", "none"), "none", "麦克风模式",
                InputType.TYPE_CLASS_TEXT);

        // 即时一致性提示(每次输入/切换都刷新;保存时仍由 Activity 做最终校验与夹取)。
        for (View v : mWatchables) {
            if (v instanceof EditText) {
                ((EditText) v).addTextChangedListener(new TextWatcher() {
                    @Override
                    public void beforeTextChanged(CharSequence s, int a, int b, int c) {}

                    @Override
                    public void onTextChanged(CharSequence s, int a, int b, int c) {}

                    @Override
                    public void afterTextChanged(Editable s) {
                        refreshValidation();
                    }
                });
            } else if (v instanceof RadioGroup) {
                ((RadioGroup) v).setOnCheckedChangeListener((g, checkedId) -> refreshValidation());
            } else if (v instanceof CheckBox) {
                ((CheckBox) v).setOnCheckedChangeListener((b, checked) -> refreshValidation());
            }
        }
        refreshValidation();

        // 操作
        Button save = new Button(mActivity);
        save.setAllCaps(false);
        save.setText("保存");
        save.setContentDescription("保存环境");
        save.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        save.setTextColor(Color.WHITE);
        save.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        save.setBackground(rounded(ACCENT, Color.TRANSPARENT, 0, 10));
        save.setPadding(dp(16), dp(12), dp(16), dp(12));
        save.setMinHeight(dp(46));
        save.setOnClickListener(v -> mListener.onSaveRequested(this));
        root.addView(save, lp(0, dp(20), 0, dp(10)));

        Button cancel = new Button(mActivity);
        cancel.setAllCaps(false);
        cancel.setText("取消");
        cancel.setContentDescription("取消编辑");
        cancel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        cancel.setTextColor(TEXT);
        cancel.setBackground(rounded(CARD, BORDER, 1, 10));
        cancel.setPadding(dp(16), dp(12), dp(16), dp(12));
        cancel.setOnClickListener(v -> mListener.onCancelRequested());
        root.addView(cancel);
        return root;
    }

    /** 从表单收集 Profile(深拷贝原 Profile 后写入可编辑字段);输入非法时抛 IllegalArgument…。 */
    JSONObject collectProfile() throws Exception {
        JSONObject profile = new JSONObject(mBase.toString());
        JSONObject persona = ensureObject(profile, "persona");
        persona.put("class", selectedValue(mClassGroup, AuroraProfileStore.DEFAULT_PERSONA));

        JSONObject os = ensureObject(persona, "os");
        os.put("name", trimmed(mOsName));
        os.put("version", trimmed(mOsVersion));

        JSONObject browser = ensureObject(persona, "browser");
        browser.put("major", parseInt("浏览器主版本", mBrowserMajor));
        browser.put("full_version", trimmed(mBrowserFullVersion));

        JSONObject device = ensureObject(persona, "device");
        device.put("brand", trimmed(mBrand));
        device.put("model", trimmed(mModel));
        device.put("arch", trimmed(mArch));
        device.put("cpu_cores", parseInt("CPU 核心数", mCores));
        device.put("memory_gb", parseDouble("内存档位", mMemoryGb));

        JSONObject gpu = ensureObject(persona, "gpu");
        gpu.put("vendor", trimmed(mGpuVendor));
        gpu.put("renderer", trimmed(mGpuRenderer));

        JSONObject screen = ensureObject(persona, "screen");
        screen.put("width", parseInt("屏幕宽度", mScreenWidth));
        screen.put("height", parseInt("屏幕高度", mScreenHeight));
        screen.put("dpr", parseDouble("像素密度 DPR", mDpr));
        screen.put("orientation",
                selectedValue(mOrientationGroup, "portrait-primary"));

        persona.put("timezone", trimmed(mTimezone));
        JSONArray langs = parseLanguages(trimmed(mLanguages));
        if (langs.length() == 0) throw new IllegalArgumentException("语言列表不能为空");
        persona.put("languages", langs);
        persona.put("accept_language", trimmed(mAcceptLanguage));

        JSONObject locale = ensureObject(persona, "locale");
        locale.put("default", trimmed(mLocaleDefault));
        locale.put("hour_cycle", selectedValue(mHourCycleGroup, "h23"));

        JSONObject network = ensureObject(profile, "network");
        JSONObject proxy = ensureObject(network, "proxy");
        String proxyType = trimmed(mProxyType).toLowerCase(Locale.ROOT);
        proxy.put("type", proxyType);
        proxy.put("host", trimmed(mProxyHost));
        proxy.put("port", parsePort(trimmed(mProxyPort)));
        String doh = trimmed(mDoh);
        if (doh.isEmpty()) {
            network.remove("doh");
        } else {
            network.put("doh", doh);
        }
        network.put("quic", mQuic.isChecked());
        network.put("webrtc_policy", trimmed(mWebrtcPolicy));
        network.put("geo_align", mGeoAlign.isChecked());

        JSONObject noise = ensureObject(profile, "noise");
        putEnabled(noise, "canvas2d", mCanvas.isChecked());
        putEnabled(noise, "webgl", mWebgl.isChecked());
        putEnabled(noise, "webgpu", mWebgpu.isChecked());
        putEnabled(noise, "audio", mAudio.isChecked());
        putEnabled(noise, "sensors", mSensors.isChecked());
        putEnabled(noise, "text_metrics", mTextMetrics.isChecked());

        JSONObject media = ensureObject(profile, "media");
        media.put("device_count", parseInt("媒体设备数量", mDeviceCount));
        media.put("camera", trimmed(mCamera).toLowerCase(Locale.ROOT));
        media.put("microphone", trimmed(mMicrophone).toLowerCase(Locale.ROOT));

        return profile;
    }

    String editedName() {
        return trimmed(mName);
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

    private static String joinLanguages(JSONArray langs) {
        if (langs == null) return "";
        List<String> out = new ArrayList<>();
        for (int i = 0; i < langs.length(); i++) {
            String v = langs.optString(i, "").trim();
            if (!v.isEmpty()) out.add(v);
        }
        return String.join(",", out);
    }

    private static int parseInt(String label, EditText input) {
        String raw = trimmed(input);
        if (raw.isEmpty()) throw new IllegalArgumentException("「" + label + "」不能为空");
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("「" + label + "」必须是整数，当前是 " + raw);
        }
    }

    private static double parseDouble(String label, EditText input) {
        String raw = trimmed(input);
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

    private static String trimmed(EditText input) {
        return input == null ? "" : input.getText().toString().trim();
    }

    private static String selectedValue(RadioGroup group, String fallback) {
        int id = group.getCheckedRadioButtonId();
        if (id == View.NO_ID) return fallback;
        View v = group.findViewById(id);
        if (v == null || v.getTag() == null) return fallback;
        return String.valueOf(v.getTag());
    }

    private static JSONObject optObject(JSONObject parent, String key) {
        JSONObject child = parent.optJSONObject(key);
        return child == null ? new JSONObject() : child;
    }

    private static JSONObject ensureObject(JSONObject parent, String key) throws Exception {
        JSONObject child = parent.optJSONObject(key);
        if (child == null) {
            child = new JSONObject();
            parent.put(key, child);
        }
        return child;
    }

    private static boolean enabledOf(JSONObject noise, String key, boolean fallback) {
        JSONObject o = noise.optJSONObject(key);
        return o == null ? fallback : o.optBoolean("enabled", fallback);
    }

    private static void putEnabled(JSONObject noise, String key, boolean enabled) throws Exception {
        JSONObject o = ensureObject(noise, key);
        o.put("enabled", enabled);
    }

    // ---- view helpers

    private void section(LinearLayout root, String label) {
        TextView tv = text(label, 13, ACCENT, Typeface.BOLD);
        root.addView(tv, lp(0, dp(14), 0, dp(6)));
    }

    private EditText field(
            LinearLayout root, String label, String value, String hint, String desc, int inputType) {
        TextView labelView = text(label, 12, MUTED, Typeface.NORMAL);
        root.addView(labelView, lp(0, 0, 0, dp(4)));
        EditText input = new EditText(mActivity);
        input.setHint(hint);
        input.setText(value == null ? "" : value);
        input.setSingleLine(true);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        input.setTextColor(TEXT);
        input.setHintTextColor(Color.rgb(150, 154, 160));
        input.setInputType(inputType);
        input.setPadding(dp(12), dp(10), dp(12), dp(10));
        input.setBackground(rounded(CARD, BORDER, 1, 10));
        input.setContentDescription(desc);
        mWatchables.add(input);
        root.addView(input, lp(0, 0, 0, dp(10)));
        return input;
    }

    private RadioGroup radioGroup(
            LinearLayout root,
            String label,
            String[] values,
            String[] labels,
            String selected,
            boolean horizontal) {
        TextView labelView = text(label, 12, MUTED, Typeface.NORMAL);
        root.addView(labelView, lp(0, 0, 0, dp(4)));
        RadioGroup group = new RadioGroup(mActivity);
        group.setOrientation(horizontal ? RadioGroup.HORIZONTAL : RadioGroup.VERTICAL);
        group.setContentDescription(label);
        for (int i = 0; i < values.length && i < labels.length; i++) {
            RadioButton radio = new RadioButton(mActivity);
            radio.setId(View.generateViewId());
            radio.setTag(values[i]);
            radio.setText(labels[i]);
            radio.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            radio.setTextColor(TEXT);
            radio.setContentDescription(labels[i]);
            radio.setPadding(dp(4), dp(6), dp(8), dp(6));
            group.addView(radio, new RadioGroup.LayoutParams(
                    horizontal ? ViewGroup.LayoutParams.WRAP_CONTENT
                            : ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            if (values[i].equals(selected)) radio.setChecked(true);
        }
        mWatchables.add(group);
        root.addView(group, lp(0, 0, 0, dp(10)));
        return group;
    }

    private CheckBox checkBox(LinearLayout root, String label, boolean checked, String desc) {
        CheckBox box = new CheckBox(mActivity);
        box.setText(label);
        box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        box.setTextColor(TEXT);
        box.setChecked(checked);
        box.setContentDescription(desc);
        box.setPadding(dp(2), dp(8), dp(2), dp(8));
        mWatchables.add(box);
        root.addView(box, lp(0, 0, 0, dp(4)));
        return box;
    }

    private TextView text(String value, int sp, int color, int style) {
        TextView tv = new TextView(mActivity);
        tv.setText(value);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        tv.setTypeface(Typeface.DEFAULT, style);
        return tv;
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

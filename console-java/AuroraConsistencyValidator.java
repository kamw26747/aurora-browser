// Copyright 2026 Aurora Browser Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.aurora;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 保存前一致性校验(与外部 Console 的 ConsistencyValidator.kt / docs/02 §4.5 的 R1~R7
 * 子集逐条对齐):
 *
 *   - ERROR 级:拒绝保存,由管理台列出条例让用户改;
 *   - WARNING 级:由 {@link #sanitize} 自动修正并回写 Profile(R3 核心数容差、R7
 *     deviceMemory 档位、R5 geo_align=true 时区↔语言对齐)。
 *
 * 与 Kotlin 版的差异:
 *   - 直接读写 JSONObject(管理台不持有 Kotlin model),缺字段按宽容默认解析;
 *   - sanitize 不自行递增 revision,由 AuroraProfileStore.update 统一 +1(避免双跳)。
 */
final class AuroraConsistencyValidator {
    private static final int KERNEL_SUPPORTED_MAJOR = 162;
    private static final String[] DEVICE_MEMORY_TIER_TEXT = {"0.25", "0.5", "1", "2", "4", "8"};
    private static final double[] OFFICIAL_DPR =
            {1.0, 1.25, 1.5, 1.75, 2.0, 2.25, 2.5, 2.75, 3.0, 3.5};
    private static final Map<String, String[]> TIMEZONE_LANG = new HashMap<>();

    static {
        TIMEZONE_LANG.put("Asia/Shanghai", new String[] {"zh-CN", "CN"});
        TIMEZONE_LANG.put("Asia/Hong_Kong", new String[] {"zh-HK", "HK"});
        TIMEZONE_LANG.put("Asia/Taipei", new String[] {"zh-TW", "TW"});
        TIMEZONE_LANG.put("Asia/Tokyo", new String[] {"ja-JP", "JP"});
        TIMEZONE_LANG.put("Asia/Seoul", new String[] {"ko-KR", "KR"});
        TIMEZONE_LANG.put("Asia/Singapore", new String[] {"en-SG", "SG"});
        TIMEZONE_LANG.put("Asia/Bangkok", new String[] {"th-TH", "TH"});
        TIMEZONE_LANG.put("Asia/Jakarta", new String[] {"id-ID", "ID"});
        TIMEZONE_LANG.put("Asia/Kolkata", new String[] {"en-IN", "IN"});
        TIMEZONE_LANG.put("Asia/Dubai", new String[] {"en-AE", "AE"});
        TIMEZONE_LANG.put("Europe/London", new String[] {"en-GB", "GB"});
        TIMEZONE_LANG.put("Europe/Berlin", new String[] {"de-DE", "DE"});
        TIMEZONE_LANG.put("Europe/Paris", new String[] {"fr-FR", "FR"});
        TIMEZONE_LANG.put("Europe/Madrid", new String[] {"es-ES", "ES"});
        TIMEZONE_LANG.put("Europe/Moscow", new String[] {"ru-RU", "RU"});
        TIMEZONE_LANG.put("America/New_York", new String[] {"en-US", "US"});
        TIMEZONE_LANG.put("America/Chicago", new String[] {"en-US", "US"});
        TIMEZONE_LANG.put("America/Denver", new String[] {"en-US", "US"});
        TIMEZONE_LANG.put("America/Los_Angeles", new String[] {"en-US", "US"});
        TIMEZONE_LANG.put("America/Sao_Paulo", new String[] {"pt-BR", "BR"});
        TIMEZONE_LANG.put("America/Toronto", new String[] {"en-CA", "CA"});
        TIMEZONE_LANG.put("Australia/Sydney", new String[] {"en-AU", "AU"});
    }

    enum Severity { ERROR, WARNING }

    static final class Violation {
        final String rule;
        final Severity severity;
        final String message;

        Violation(String rule, Severity severity, String message) {
            this.rule = rule;
            this.severity = severity;
            this.message = message;
        }

        @Override
        public String toString() {
            return "[" + rule + "] " + message;
        }
    }

    private AuroraConsistencyValidator() {}

    /** 校验全部规则;ERROR = 拒绝保存,WARNING = 建议修正(sanitize 会处理)。 */
    static List<Violation> validate(JSONObject profile) {
        List<Violation> out = new ArrayList<>();
        JSONObject persona = profile == null ? null : profile.optJSONObject("persona");
        if (persona == null) {
            out.add(new Violation("R1", Severity.ERROR, "Profile 缺少 persona"));
            return out;
        }
        platformConsistency(persona, out);
        versionConsistency(persona, out);
        deviceConsistency(persona, out);
        displayConsistency(persona, out);
        geographyConsistency(profile, persona, out);
        desktopEmulationConsistency(persona, out);
        deviceMemoryConsistency(persona, out);
        return out;
    }

    /**
     * 就地修正 WARNING 级违例(R3 核心数容差 / R7 memory_gb 合法档位 / R5 geo_align 对齐),
     * 返回修正说明列表;有修正时调用方需在保存时递增 revision 并把说明告知用户。
     */
    static List<String> sanitize(JSONObject profile) {
        List<String> fixes = new ArrayList<>();
        JSONObject persona = profile == null ? null : profile.optJSONObject("persona");
        if (persona == null) return fixes;

        // R3:机型容差自动修正 cpu_cores 2..16。
        JSONObject device = ensureObject(persona, "device");
        int cores = device.optInt("cpu_cores", 0);
        if (cores < 2 || cores > 16) {
            int fixed = Math.max(2, Math.min(16, cores));
            putQuiet(device, "cpu_cores", fixed);
            fixes.add("R3: cpu_cores " + cores + " 超出机型容差 2..16，已夹取为 " + fixed);
        }

        // R7(0058): memory_gb → navigator.deviceMemory 合法档位 {0.25,0.5,1,2,4,8}。
        double mem = readMemoryGb(device);
        double tier = AuroraEnvSwitches.deviceMemoryTierOf(mem);
        if (Double.isNaN(mem) || tier != mem) {
            putQuiet(device, "memory_gb", tier);
            fixes.add("R7 WARNING: memory_gb "
                    + (Double.isNaN(mem) ? "NaN" : AuroraEnvSwitches.formatDecimal(mem))
                    + " 不在合法档位 {" + joinTiers() + "}，已向下夹取为 "
                    + AuroraEnvSwitches.formatDecimal(tier) + " 并回写配置");
        }

        // R5: geo_align=true 且时区在映射表内时,语言/区域自动对齐时区。
        JSONObject network = profile.optJSONObject("network");
        boolean geoAlign = network != null && network.optBoolean("geo_align", false);
        if (geoAlign) {
            String tz = persona.optString("timezone", "").trim();
            String[] expected = TIMEZONE_LANG.get(tz);
            if (expected != null) {
                String lang = expected[0];
                String region = expected[1];
                String langPrefix = Locale.forLanguageTag(lang).getLanguage();
                JSONArray langs = persona.optJSONArray("languages");
                String first = langs != null && langs.length() > 0 ? langs.optString(0, "") : "";
                if (!first.startsWith(langPrefix)) {
                    JSONArray fixedLangs = new JSONArray();
                    fixedLangs.put(lang);
                    if (langs != null) {
                        for (int i = 1; i < langs.length(); i++) fixedLangs.put(langs.opt(i));
                    }
                    putQuiet(persona, "languages", fixedLangs);
                    // 语言列表已改:同步按内核 0027 规则重算完整 Accept-Language 头。
                    putQuiet(persona, "accept_language",
                            AuroraFieldSpecs.deriveAcceptLanguage(fixedLangs));
                    JSONObject locale = ensureObject(persona, "locale");
                    String regionLang = langPrefix + "-" + region;
                    putQuiet(locale, "default", regionLang);
                    fixes.add("R5: 时区 " + tz + " 与语言不一致，已对齐为 " + lang + "/" + regionLang
                            + "（geo_align=true）");
                }
            }
        }
        return fixes;
    }

    /** 到位 WARNING 修正 + ERROR 文本汇总;无 ERROR 返回 null。 */
    static String firstErrorBlock(List<Violation> violations) {
        StringBuilder sb = new StringBuilder();
        for (Violation v : violations) {
            if (v.severity != Severity.ERROR) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(v.toString());
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    // ---- R1 平台自洽:class=android_* ⇒ os.name=Android ----
    private static void platformConsistency(JSONObject persona, List<Violation> out) {
        String cls = persona.optString("class", "").trim();
        String osName = osNameOf(persona);
        if (cls.startsWith("android_") && !osName.equalsIgnoreCase("Android")) {
            out.add(new Violation("R1", Severity.ERROR,
                    "class=" + cls + " 要求 os.name=Android，当前是 " + osName));
        }
    }

    // ---- R2 版本自洽:major == full_version 主版本,且在内核支持矩阵内 ----
    private static void versionConsistency(JSONObject persona, List<Violation> out) {
        JSONObject browser = persona.optJSONObject("browser");
        int major = browser == null ? -1 : browser.optInt("major", -1);
        String full = browser == null ? "" : browser.optString("full_version", "").trim();
        int fullMajor = parseMajor(full);
        if (fullMajor < 0 || fullMajor != major) {
            out.add(new Violation("R2", Severity.ERROR,
                    "browser.major=" + major + " 与 full_version=" + full + " 主版本不一致"));
        }
        if (major != KERNEL_SUPPORTED_MAJOR) {
            out.add(new Violation("R2", Severity.ERROR,
                    "browser.major=" + major + " 不在内核支持矩阵 {" + KERNEL_SUPPORTED_MAJOR
                            + "} 内：跨大版本伪装会让 TLS/HTTP2 指纹与声称版本不一致"));
        }
    }

    // ---- R3 设备自洽(仅拒绝级;容差由 sanitize 夹取;memory_gb 归 R7) ----
    private static void deviceConsistency(JSONObject persona, List<Violation> out) {
        JSONObject device = persona.optJSONObject("device");
        int cores = device == null ? 0 : device.optInt("cpu_cores", 0);
        if (cores <= 0 || cores > 64) {
            out.add(new Violation("R3", Severity.ERROR, "cpu_cores=" + cores + " 不可信"));
        }
        JSONObject gpu = persona.optJSONObject("gpu");
        String vendor = gpu == null ? "" : gpu.optString("vendor", "").trim();
        String renderer = gpu == null ? "" : gpu.optString("renderer", "").trim();
        if (vendor.isEmpty() || renderer.isEmpty()) {
            out.add(new Violation("R3", Severity.ERROR, "gpu vendor/renderer 不能为空"));
        }
    }

    // ---- R4 显示自洽:物理分辨率与 DPR 官方值 ----
    private static void displayConsistency(JSONObject persona, List<Violation> out) {
        JSONObject screen = persona.optJSONObject("screen");
        int w = screen == null ? 0 : screen.optInt("width", 0);
        int h = screen == null ? 0 : screen.optInt("height", 0);
        double dpr = screen == null ? 0.0 : screen.optDouble("dpr", 0.0);
        String orientation = screen == null ? "" : screen.optString("orientation", "").trim();
        if (w <= 0 || h <= 0) {
            out.add(new Violation("R4", Severity.ERROR, "screen " + w + "x" + h + " 非法"));
            return;
        }
        if (w > h && orientation.startsWith("portrait")) {
            out.add(new Violation("R4", Severity.ERROR,
                    "orientation=portrait 但 " + w + "x" + h + " 是横向（宽>高）"));
        }
        if (w < h && orientation.startsWith("landscape")) {
            out.add(new Violation("R4", Severity.ERROR,
                    "orientation=landscape 但 " + w + "x" + h + " 是纵向（宽<高）"));
        }
        if (!isOfficialDpr(dpr)) {
            out.add(new Violation("R4", Severity.ERROR,
                    "dpr=" + AuroraEnvSwitches.formatDecimal(dpr)
                            + " 不是官方取值（允许: 1, 1.25, 1.5, 1.75, 2, 2.25, 2.5, 2.75, 3, 3.5）"));
        }
    }

    // ---- R5 地理自洽:只拦 geo_align=false 且明显不自洽的组合 ----
    private static void geographyConsistency(
            JSONObject profile, JSONObject persona, List<Violation> out) {
        String tz = persona.optString("timezone", "").trim();
        String[] expected = TIMEZONE_LANG.get(tz);
        if (expected == null) return;
        JSONObject network = profile.optJSONObject("network");
        boolean geoAlign = network != null && network.optBoolean("geo_align", false);
        String langPrefix = Locale.forLanguageTag(expected[0]).getLanguage();
        JSONArray langs = persona.optJSONArray("languages");
        String first = langs != null && langs.length() > 0 ? langs.optString(0, "") : "";
        if (!geoAlign && !first.isEmpty() && !first.startsWith(langPrefix)) {
            out.add(new Violation("R5", Severity.ERROR,
                    "geo_align=false 但时区 " + tz + " 与语言 " + first + " 不匹配（对齐到 "
                            + expected[0] + " 需打开 network.geo_align）"));
        }
    }

    // ---- R6 桌面仿真:class=desktop_emulated 的派生约束 ----
    private static void desktopEmulationConsistency(JSONObject persona, List<Violation> out) {
        String cls = persona.optString("class", "").trim();
        if (!cls.equals("desktop_emulated")) return;
        if (osNameOf(persona).equalsIgnoreCase("Android")) {
            out.add(new Violation("R6", Severity.ERROR,
                    "desktop_emulated 要求桌面 OS（Windows/macOS/Linux），当前是 Android"));
        }
        JSONObject screen = persona.optJSONObject("screen");
        double dpr = screen == null ? 0.0 : screen.optDouble("dpr", 0.0);
        if (dpr > 2.0) {
            out.add(new Violation("R6", Severity.ERROR,
                    "desktop_emulated 的 dpr=" + AuroraEnvSwitches.formatDecimal(dpr)
                            + " 超出桌面常见范围（<=2.0）"));
        }
        String orientation = screen == null ? "" : screen.optString("orientation", "").trim();
        if (!orientation.startsWith("landscape")) {
            out.add(new Violation("R6", Severity.ERROR,
                    "desktop_emulated 只允许横屏（orientation=landscape-*），当前是 "
                            + (orientation.isEmpty() ? "空" : orientation)));
        }
    }

    // ---- R7 deviceMemory 档位(0058):非合法档位 WARNING,sanitize 负责夹取回写 ----
    private static void deviceMemoryConsistency(JSONObject persona, List<Violation> out) {
        JSONObject device = persona.optJSONObject("device");
        double mem = readMemoryGb(device);
        double tier = AuroraEnvSwitches.deviceMemoryTierOf(mem);
        if (Double.isNaN(mem) || tier != mem) {
            out.add(new Violation("R7", Severity.WARNING,
                    "memory_gb " + (Double.isNaN(mem) ? "NaN"
                            : AuroraEnvSwitches.formatDecimal(mem))
                            + " 不是 navigator.deviceMemory 合法档位 {" + joinTiers()
                            + "}，保存时将向下夹取为 " + AuroraEnvSwitches.formatDecimal(tier)
                            + " 并回写配置"));
        }
    }

    private static double readMemoryGb(JSONObject device) {
        if (device == null || !device.has("memory_gb") || device.isNull("memory_gb")) {
            return 8.0;
        }
        return device.optDouble("memory_gb", 8.0);
    }

    private static String osNameOf(JSONObject persona) {
        JSONObject os = persona.optJSONObject("os");
        return os == null ? "" : os.optString("name", "").trim();
    }

    private static int parseMajor(String fullVersion) {
        if (fullVersion.isEmpty()) return -1;
        int dot = fullVersion.indexOf('.');
        String head = dot < 0 ? fullVersion : fullVersion.substring(0, dot);
        try {
            return Integer.parseInt(head);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static boolean isOfficialDpr(double dpr) {
        for (double v : OFFICIAL_DPR) {
            if (v == dpr) return true;
        }
        return false;
    }

    private static String joinTiers() {
        return String.join(",", DEVICE_MEMORY_TIER_TEXT);
    }

    private static JSONObject ensureObject(JSONObject parent, String key) {
        JSONObject child = parent.optJSONObject(key);
        if (child == null) {
            child = new JSONObject();
            putQuiet(parent, key, child);
        }
        return child;
    }

    private static void putQuiet(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (Exception ignored) {
            // JSONObject.put 仅在 key 为 null 或数值 NaN/Infinity 时抛异常。
        }
    }
}

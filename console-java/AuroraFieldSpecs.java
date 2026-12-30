// Copyright 2026 Aurora Browser Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.aurora;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 环境编辑器字段注册表(Console UI 第一/二批)。
 *
 * <p>每个可调/展示字段集中声明为一条 {@link Spec}:路径、标签、contentDescription(冒烟断言依赖)、
 * 控件类型、内核支持级别与说明。{@code AuroraEnvEditor} 由本表驱动生成视图与收集 Profile,
 * 新增字段只改这一处声明(加校验/schema/内核开关另算),不再手工改 6 个类。
 *
 * <p>支持级别(诚实性标注):
 * <ul>
 *   <li>{@link Support#KERNEL}：内核消费该字段(经 AuroraEnvSwitches 输出开关或直接校验);</li>
 *   <li>{@link Support#STORED_ONLY}：仅记录/保留原值,内核当前版本未消费,修改不会改变指纹;</li>
 *   <li>{@link Support#ENUM_ONLY}：仅枚举(gpu.tier),内核按 seed 从静态池选取;</li>
 *   <li>{@link Support#DERIVED}：只读派生(accept_language 由 languages 按 0027 规则推导);</li>
 *   <li>{@link Support#NO_KERNEL}：当前内核无实现/无参数(webgpu.*、allow_local_font_access 等),
 *       UI 直接禁用并要求保留原值以兼容旧 profile。</li>
 * </ul>
 *
 * <p>本类不依赖任何 android.* 类型(仅 org.json + JDK),可被纯 JVM 的
 * {@code tools/console-smoke/FieldSpecCheck.java} 静态校验。
 */
final class AuroraFieldSpecs {
    private AuroraFieldSpecs() {}

    // 纯 JVM 单测(FieldSpecCheck)不依赖 AuroraProfileStore/Android,这里保留与 Store 一致的人格标识。
    private static final String PERSONA_PHONE_ID = "android_phone";
    private static final String PERSONA_TABLET_ID = "android_tablet";
    private static final String PERSONA_DESKTOP_ID = "desktop_emulated";

    /** 只对 desktop_emulated 成立的提示句;手机/平板人格不应看到。 */
    static final String DESKTOP_ONLY_ORIENTATION_NOTE =
            "桌面仿真(class=desktop_emulated)只允许横屏(landscape-*)。";

    private static String personaLabel(String persona) {
        if (persona.equals(PERSONA_TABLET_ID)) return "平板 · Galaxy Tab A9";
        if (persona.equals(PERSONA_DESKTOP_ID)) return "桌面仿真 · Windows 11";
        return "手机 · Pixel 8 Pro";
    }

    enum Kind { TEXT, INT, DECIMAL, RADIO, BOOL, DERIVED, STORED }

    enum Support { KERNEL, STORED_ONLY, ENUM_ONLY, DERIVED, NO_KERNEL }

    enum Input { TEXT, INTEGER, DECIMAL }

    static final class Spec {
        final String path;
        final String label;
        final String desc;
        final String hint;
        final Kind kind;
        final Support support;
        final boolean enabled;
        final boolean templateTracked;
        final Input input;
        final String[] options;
        final String[] optionLabels;
        final String extraNote;
        final boolean readOnlyCompact;

        Spec(
                String path,
                String label,
                String desc,
                String hint,
                Kind kind,
                Support support,
                boolean enabled,
                boolean templateTracked,
                Input input,
                String[] options,
                String[] optionLabels,
                String extraNote,
                boolean readOnlyCompact) {
            this.path = path;
            this.label = label == null ? "" : label;
            this.desc = desc == null ? this.label : desc;
            this.hint = hint == null ? "" : hint;
            this.kind = kind;
            this.support = support;
            this.enabled = enabled;
            this.templateTracked = templateTracked;
            this.input = input == null ? Input.TEXT : input;
            this.options = options == null ? new String[0] : options;
            this.optionLabels = optionLabels == null ? this.options : optionLabels;
            this.extraNote = extraNote == null ? "" : extraNote;
            this.readOnlyCompact = readOnlyCompact;
        }
    }

    static final class Section {
        final String title;
        final List<Spec> specs;

        Section(String title, List<Spec> specs) {
            this.title = title;
            this.specs = specs;
        }
    }

    // ---- 冒烟断言硬依赖的匹配串(不得更名;AuroraEnvEditor 与选控件保持一致) ----
    static final String DESC_NAME = "环境名称";
    static final String DESC_SCREEN_WIDTH = "屏幕宽度";
    static final String DESC_SAVE = "保存环境";
    static final String DESC_CANCEL = "取消编辑";
    static final String DESC_VALIDATION = "一致性检查";
    static final String LABEL_CANVAS = "Canvas 2D 噪声";
    static final String DESC_CANVAS = "Canvas 噪声";

    private static Spec text(
            String path,
            String label,
            String desc,
            String hint,
            Support support,
            boolean enabled,
            boolean tracked,
            String extraNote) {
        return new Spec(path, label, desc, hint, Kind.TEXT, support, enabled, tracked,
                Input.TEXT, null, null, extraNote, false);
    }

    private static Spec num(
            String path,
            String label,
            String desc,
            String hint,
            Input input,
            boolean tracked,
            String extraNote) {
        Kind kind = input == Input.DECIMAL ? Kind.DECIMAL : Kind.INT;
        return new Spec(path, label, desc, hint, kind, Support.KERNEL, true, tracked, input,
                null, null, extraNote, false);
    }

    private static Spec radio(
            String path,
            String label,
            String desc,
            String[] options,
            String[] optionLabels,
            Support support,
            boolean enabled,
            boolean tracked,
            String extraNote) {
        return new Spec(path, label, desc, "", Kind.RADIO, support, enabled, tracked, Input.TEXT,
                options, optionLabels, extraNote, false);
    }

    /** RADIO 但底层 JSON 值为整数(如 color_depth 24/30),options 仍用十进制字符串。 */
    private static Spec radioInt(
            String path,
            String label,
            String desc,
            String[] options,
            String[] optionLabels,
            boolean tracked,
            String extraNote) {
        return new Spec(path, label, desc, "", Kind.RADIO, Support.KERNEL, true, tracked,
                Input.INTEGER, options, optionLabels, extraNote, false);
    }

    private static Spec bool(
            String path,
            String label,
            String desc,
            Support support,
            boolean enabled,
            boolean tracked,
            String extraNote) {
        return new Spec(path, label, desc, "", Kind.BOOL, support, enabled, tracked, Input.TEXT,
                null, null, extraNote, false);
    }

    private static Spec stored(String path, String label, String desc, String extraNote) {
        return new Spec(path, label, desc, "", Kind.STORED, Support.STORED_ONLY, false, false,
                Input.TEXT, null, null, extraNote, true);
    }

    private static Spec noKernelStored(String path, String label, String desc, String extraNote) {
        return new Spec(path, label, desc, "", Kind.STORED, Support.NO_KERNEL, false, false,
                Input.TEXT, null, null, extraNote, true);
    }

    private static Spec derived(String path, String label, String desc, String extraNote) {
        return new Spec(path, label, desc, "", Kind.DERIVED, Support.DERIVED, false, false,
                Input.TEXT, null, null, extraNote, true);
    }

    /** 编辑器分区与字段(顺序即界面顺序;冒烟依赖的 屏幕宽度 保持在前半段)。 */
    static List<Section> sections() {
        List<Section> out = new ArrayList<>();

        List<Spec> name = new ArrayList<>();
        name.add(text("name", "显示名称", DESC_NAME, "例如：工作环境", Support.KERNEL, true, false,
                "保存时写入 registry 与 profile.name。"));
        out.add(new Section("名称", name));

        List<Spec> persona = new ArrayList<>();
        persona.add(radio("persona.class", "人格类别", "人格类别", new String[] {
            PERSONA_PHONE_ID,
            PERSONA_TABLET_ID,
            PERSONA_DESKTOP_ID,
        }, new String[] {
            personaLabel(PERSONA_PHONE_ID),
            personaLabel(PERSONA_TABLET_ID),
            personaLabel(PERSONA_DESKTOP_ID),
        }, Support.KERNEL, true, false,
                "切换人格会同步重设 registry 的模板归属(手机/平板/桌面)。"));
        persona.add(text("persona.os.name", "系统名称（Android / Windows / macOS / Linux）",
                "系统名称", "Android", Support.KERNEL, true, true, null));
        persona.add(text("persona.os.version", "系统版本", "系统版本", "例如 15 或 11",
                Support.KERNEL, true, true, null));
        out.add(new Section("人格与系统", persona));

        List<Spec> browser = new ArrayList<>();
        browser.add(num("persona.browser.major", "主版本（须为内核支持版本 162）", "浏览器主版本",
                "162", Input.INTEGER, true, null));
        browser.add(text("persona.browser.full_version", "完整版本（主版本须与上一项一致）",
                "浏览器完整版本", "162.0.8228.27", Support.KERNEL, true, true, null));
        out.add(new Section("浏览器版本", browser));

        List<Spec> device = new ArrayList<>();
        device.add(text("persona.device.brand", "设备品牌", "设备品牌", "Google", Support.KERNEL, true,
                true, null));
        device.add(text("persona.device.model", "设备型号", "设备型号", "Pixel 8 Pro",
                Support.KERNEL, true, true, null));
        device.add(text("persona.device.arch", "CPU 架构（arm64 / x64 / arm / x86）", "CPU 架构",
                "arm64", Support.STORED_ONLY, true, true,
                "内核按资源目录/平台推导 ABI,不读取 device.arch。"));
        device.add(num("persona.device.cpu_cores", "CPU 核心数（2..16）", "CPU 核心数", "8",
                Input.INTEGER, true, null));
        device.add(num("persona.device.memory_gb", "内存档位 GB（合法档位 0.25/0.5/1/2/4/8）",
                "内存档位", "8", Input.DECIMAL, true,
                "非合法档位保存时按 R7 向下夹取并提示：6→4、0/缺→0.25、>8→8。"));
        device.add(text("persona.gpu.vendor", "GPU 厂商", "GPU 厂商", "ARM",
                Support.KERNEL, true, true,
                "0097 已生效:内核按 --fingerprint-webgl-vendor 在平台 WebGL 池中精确匹配"
                        + " UNMASKED_VENDOR_WEBGL 并整份选用池配置(masked vendor 随 0089 同取"
                        + "池值);未命中池项时回落 seed 选取。"));
        device.add(text("persona.gpu.renderer", "GPU 渲染器", "GPU 渲染器", "Mali-G715",
                Support.KERNEL, true, true,
                "0084 已生效:内核按 --fingerprint-webgl-renderer 在平台 WebGL 池中精确匹配"
                        + " UNMASKED_RENDERER_WEBGL 并整份选用池配置(同时给厂商时渲染器优先);"
                        + "未命中池项时回落 seed 选取。"));
        device.add(radio("persona.gpu.tier", "GPU 档位（flagship / high / mid / low）", "GPU 档位",
                new String[] {"flagship", "high", "mid", "low"}, new String[] {
                    "flagship", "high", "mid", "low",
                }, Support.ENUM_ONLY, false, true,
                "仅枚举:内核 GPU 池自带档位,不读取此字段。"));
        out.add(new Section("设备与硬件", device));

        List<Spec> screen = new ArrayList<>();
        screen.add(num("persona.screen.width", "宽度（物理像素）", DESC_SCREEN_WIDTH, "1344",
                Input.INTEGER, true, null));
        screen.add(num("persona.screen.height", "高度（物理像素）", "屏幕高度", "2992",
                Input.INTEGER, true, null));
        screen.add(num("persona.screen.dpr",
                "像素密度 DPR（官方取值 1/1.25/1.5/1.75/2/2.25/2.5/2.75/3/3.5）",
                "像素密度 DPR", "3", Input.DECIMAL, true, null));
        screen.add(radio("persona.screen.orientation", "屏幕方向", "屏幕方向", new String[] {
            "portrait-primary",
            "landscape-primary",
            "portrait-secondary",
            "landscape-secondary",
        }, new String[] {
            "竖屏（portrait-primary）",
            "横屏（landscape-primary）",
            "倒竖屏（portrait-secondary）",
            "倒横屏（landscape-secondary）",
        }, Support.KERNEL, true, true, DESKTOP_ONLY_ORIENTATION_NOTE));
        screen.add(radioInt("persona.screen.color_depth", "色深 color_depth", "色深",
                new String[] {"24", "30"}, new String[] {"24 位（8 bit/通道）", "30 位（10 bit/通道）"},
                true,
                "0098 已生效:内核按 --fingerprint-screen-color-depth 覆盖 screen.colorDepth()"
                        + " 与 pixelDepth();仅接受 24/30,缺省 24。"));
        out.add(new Section("屏幕", screen));

        List<Spec> fonts = new ArrayList<>();
        fonts.add(text("persona.fonts.profile", "字体配置 fonts.profile", "字体配置",
                "android_15_aosp", Support.KERNEL, true, true,
                "0102 已生效:Console 下发 --fingerprint-fonts-profile,内核按词元选择字体集:"
                        + "含 aosp → 0017/0088 AOSP 字体与桌面别名;含 samsung → 另放行"
                        + " Samsung 自家字体族(samsung 前缀,如 SamsungOne/SamsungSans);"
                        + "含 windows → 0052/0080 Windows 核心字体;未识别取值回落旧的平台过滤。"
                        + "取值限 [a-z0-9_],最长 48。"));
        fonts.add(bool("persona.fonts.allow_local_font_access",
                "允许本地字体访问（allow_local_font_access）", "允许本地字体访问",
                Support.NO_KERNEL, false, false,
                "内核无对应实现/开关(本地字体访问恒为关闭);禁用并保留原值。"));
        out.add(new Section("字体", fonts));

        List<Spec> lang = new ArrayList<>();
        lang.add(text("persona.timezone", "时区（IANA，如 Asia/Shanghai）", "时区", "Asia/Shanghai",
                Support.KERNEL, true, true,
                "geo_align=true 时保存会按出口/时区对齐语言(R5 自动修正并回显)。"));
        lang.add(text("persona.languages", "语言列表（逗号分隔，如 zh-CN,zh,en）", "语言列表",
                "zh-CN,en-US", Support.KERNEL, true, true,
                "由 --fingerprint-language 消费,同时驱动 navigator.languages、ICU 与 Accept-Language。"));
        lang.add(derived("persona.accept_language", "Accept-Language（只读，由语言列表派生）",
                "Accept-Language",
                "由内核 0027 规则从语言列表生成 q 阶梯,只读展示;保存时按派生结果写回。"));
        lang.add(text("persona.locale.default", "默认 Locale", "默认 Locale", "zh-CN",
                Support.KERNEL, true, true, null));
        lang.add(radio("persona.locale.calendar", "日历系统 locale.calendar", "日历系统",
                new String[] {"gregory", "buddhist", "japanese", "roc", "islamic"},
                new String[] {"公历（gregory）", "佛历（buddhist）", "和历（japanese）",
                    "民国历（roc）", "伊斯兰历（islamic）"},
                Support.KERNEL, true, true,
                "0099 已生效:下发 --fingerprint-locale-calendar,内核把它作为 BCP-47 -u-ca-"
                        + " 扩展并入默认 ICU locale;Intl.DateTimeFormat 等未显式传 calendar 时"
                        + " 按该值取默认,显式 JS options 仍优先。"));
        lang.add(radio("persona.locale.numbering_system", "数字系统 locale.numbering_system",
                "数字系统", new String[] {"latn", "arab", "deva"},
                new String[] {"拉丁数字（latn）", "阿拉伯-印度数字（arab）", "天城文数字（deva）"},
                Support.KERNEL, true, true,
                "0100 已生效:下发 --fingerprint-locale-numbering-system,内核把它作为 BCP-47 -u-nu-"
                        + " 扩展并入默认 ICU locale;Intl.NumberFormat/DateTimeFormat 等未显式传"
                        + " numberingSystem 时按该值取默认,显式 JS options 仍优先。"));
        lang.add(radio("persona.locale.hour_cycle", "小时制", "小时制", new String[] {"h23", "h12"},
                new String[] {"24 小时制（h23）", "12 小时制（h12）"}, Support.KERNEL, true, true,
                "0101 已生效:下发 --fingerprint-locale-hour-cycle,内核把它作为 BCP-47 -u-hc-"
                        + " 扩展并入默认 ICU locale;Intl.DateTimeFormat 等未显式传 hourCycle/hour12"
                        + " 时按该值取默认,显式 JS options 仍优先。"));
        out.add(new Section("语言与时区", lang));

        List<Spec> network = new ArrayList<>();
        network.add(text("network.proxy.type", "代理类型（留空=不用代理；http / https / socks5）",
                "代理类型", "留空=直连", Support.KERNEL, true, true,
                "留空时与 host=\"\"/port=0 成套作为「未启用代理」空哨兵写入 profile。"));
        network.add(text("network.proxy.host", "代理主机", "代理主机", "127.0.0.1",
                Support.KERNEL, true, true, null));
        network.add(num("network.proxy.port", "代理端口（1..65535）", "代理端口", "7890",
                Input.INTEGER, true, "留空=0(仅在不使用代理时合法)。"));
        network.add(text("network.doh", "DoH 模板（https:// 开头，留空=关闭）", "DoH 模板",
                "https://dns.example/dns-query", Support.KERNEL, true, true,
                "管理台不保存代理用户名/密码;落盘清单不含凭据;留空时移除 doh 字段。"));
        network.add(bool("network.quic", "开启 QUIC（对应 --fingerprint-disable-quic 的反面）",
                "开启 QUIC", Support.KERNEL, true, true, null));
        network.add(radio("network.webrtc_policy", "WebRTC 策略（default / "
                        + "default_public_interface_only / disable_non_proxied_udp / relay）",
                "WebRTC 策略", new String[] {
                    "disable_non_proxied_udp",
                    "default_public_interface_only",
                    "default",
                    "relay",
                }, new String[] {
                    "disable_non_proxied_udp",
                    "default_public_interface_only",
                    "default",
                    "relay",
                }, Support.KERNEL, true, true, null));
        network.add(bool("network.geo_align", "按出口自动对齐语言/时区（geo_align）",
                "按出口自动对齐语言/时区", Support.KERNEL, true, true,
                "开启后保存会按出口/时区自动对齐语言(R5),修正结果会在保存提示中列出。"));
        out.add(new Section("网络", network));

        List<Spec> noise = new ArrayList<>();
        noise.add(bool("noise.canvas2d.enabled", LABEL_CANVAS, DESC_CANVAS, Support.KERNEL, true,
                true, null));
        noise.add(bool("noise.webgl.enabled", "WebGL 噪声", "WebGL 噪声", Support.KERNEL, true, true,
                null));
        noise.add(bool("noise.webgpu.enabled", "WebGPU 噪声", "WebGPU 噪声", Support.NO_KERNEL,
                false, true, "上游/内核均无 WebGPU 噪声开关,禁用并保留原值。"));
        noise.add(bool("noise.audio.enabled", "Audio 噪声", "Audio 噪声", Support.KERNEL, true, true,
                null));
        noise.add(bool("noise.sensors.enabled", "传感器噪声", "传感器噪声", Support.KERNEL, true,
                true, null));
        noise.add(bool("noise.text_metrics.enabled", "TextMetrics 噪声", "TextMetrics 噪声",
                Support.KERNEL, true, true, null));
        out.add(new Section("指纹噪声开关", noise));

        List<Spec> noiseAdv = new ArrayList<>();
        noiseAdv.add(num("noise.canvas2d.amplitude", "Canvas 幅度 noise.canvas2d.amplitude",
                "Canvas 幅度", "0..8", Input.INTEGER, true,
                "0092:内核 --fingerprint-canvas-noise=<0..8 LSB>;0=不改像素,缺省/非法=1(旧 ±1 LSB)。"));
        noiseAdv.add(num("noise.webgl.amplitude", "WebGL 幅度 noise.webgl.amplitude",
                "WebGL 幅度", "0..4", Input.INTEGER, true,
                "0093:内核 --fingerprint-webgl-noise=<0..4 LSB>;0=不改 WebGL readPixels,缺省=1。"));
        noiseAdv.add(bool("noise.webgl.spoof_params", "WebGL spoof_params",
                "WebGL spoof_params", Support.KERNEL, true, true,
                "0103 已生效:内核 --fingerprint-webgl-params 在默认帧缓冲下合成池外"
                        + " getParameter(RED/GREEN/BLUE/ALPHA/DEPTH/STENCIL_BITS、"
                        + "SAMPLE_BUFFERS/SAMPLES、MIN_PROGRAM_TEXEL_OFFSET、"
                        + "WebGL1 MAX_COLOR_ATTACHMENTS_EXT);关闭则保持原行为。"));
        noiseAdv.add(noKernelStored("noise.webgpu.spoof_adapter", "WebGPU spoof_adapter",
                "WebGPU spoof_adapter", "内核无 WebGPU 噪声实现;仅保留原值。"));
        noiseAdv.add(num("noise.audio.amplitude_ppm", "Audio ppm noise.audio.amplitude_ppm",
                "Audio ppm", "0..1000 ppm", Input.DECIMAL, true,
                "0094:内核 --fingerprint-audio-noise=<0..1000 ppm>;缺省=1.0(旧 ±1e-6)。"));
        noiseAdv.add(num("noise.sensors.jitter", "传感器抖动 noise.sensors.jitter",
                "传感器抖动", "0..0.5", Input.DECIMAL, true,
                "0095:内核 --fingerprint-sensor-jitter=<0..0.5>;缺省=0.02(旧幅度),0=只留种子常量偏移。"));
        noiseAdv.add(num("noise.text_metrics.width_scale_ppm",
                "TextMetrics ppm noise.text_metrics.width_scale_ppm", "TextMetrics ppm",
                "0..2000 ppm", Input.DECIMAL, true,
                "0096:内核 --fingerprint-textmetrics-noise=<0..2000 ppm>;缺省=10(旧 ±1e-5),0=精确宽度。"));
        out.add(new Section("噪声高级参数（0092~0096 内核开关已接入）", noiseAdv));

        List<Spec> media = new ArrayList<>();
        media.add(num("media.device_count", "媒体设备数量（0..8）", "媒体设备数量", "2",
                Input.INTEGER, true,
                "上限截断语义:仅作为设备数量上限,真实设备少于该值按真实数量呈现。"));
        media.add(radio("media.camera", "摄像头模式（none / virtual:file / virtual:pattern）",
                "摄像头模式", new String[] {"none", "virtual:file", "virtual:pattern"},
                new String[] {"none（关闭）", "virtual:file（仅枚举，属 M2）",
                    "virtual:pattern（仅枚举，属 M2）",
                }, Support.KERNEL, true, true,
                "仅枚举，虚拟流属 M2：virtual:* 虚拟源待实现，当前内核仅 none 生效，选择 virtual:* 不会注入假设备。"));
        media.add(radio("media.microphone", "麦克风模式（none / virtual:silence / virtual:file）",
                "麦克风模式", new String[] {"none", "virtual:silence", "virtual:file"},
                new String[] {"none（关闭）", "virtual:silence（仅枚举，属 M2）",
                    "virtual:file（仅枚举，属 M2）",
                }, Support.KERNEL, true, true,
                "仅枚举，虚拟流属 M2：virtual:* 虚拟源待实现，当前内核仅 none 生效，选择 virtual:* 不会注入假设备。"));
        out.add(new Section("媒体设备", media));

        return out;
    }

    static List<Spec> allSpecs() {
        List<Spec> out = new ArrayList<>();
        for (Section s : sections()) out.addAll(s.specs);
        return out;
    }

    static Spec specByPath(String path) {
        for (Spec s : allSpecs()) {
            if (s.path.equals(path)) return s;
        }
        return null;
    }

    /** 一处声明的支持级别说明(灰色提示文案)。DERIVED 的正文由编辑动态生成。 */
    static String supportNote(Spec s) {
        String head;
        switch (s.support) {
            case KERNEL:
                head = "";
                break;
            case STORED_ONLY:
                head = "仅记录：内核当前版本未消费该字段，修改不会改变实际指纹，仅保留原值以兼容旧配置。";
                break;
            case ENUM_ONLY:
                head = "仅枚举：内核按 seed 从静态池选取，此项仅用于记录/展示，不参与实际渲染。";
                break;
            case DERIVED:
                head = "只读派生：由语言列表按内核 0027 规则生成，保存时自动写回。";
                break;
            case NO_KERNEL:
            default:
                head = "未生效（已禁用）：内核当前版本无该实现/参数，仅保留原值以兼容旧配置。";
                break;
        }
        if (head.isEmpty()) return s.extraNote;
        if (s.extraNote.isEmpty()) return head;
        return head + " " + s.extraNote;
    }

    /**
     * 按 persona class 过滤 supportNote 里的 class 专属句:当前唯一一处是
     * persona.screen.orientation 的「桌面仿真只允许横屏」,只应显示给
     * desktop_emulated;手机/平板人格(index 里的 class 是 android_phone /
     * android_tablet)看不到这句,但 KERNEL 支持级本身不变(内核 0090 已消费)。
     * 保留原 {@link #supportNote(Spec)} 不变,供既有审计锚点与其他调用方使用。
     */
    static String supportNoteForPersonaClass(Spec s, String personaClass) {
        return filterNoteForPersonaClass(s, supportNote(s), personaClass);
    }

    /** 把已取到的 supportNote 文本按 persona class 过滤(class 专属句目前仅方向项一条)。 */
    static String filterNoteForPersonaClass(Spec s, String note, String personaClass) {
        if (note == null || note.isEmpty()) return note;
        if (!"persona.screen.orientation".equals(s.path)) return note;
        if (PERSONA_DESKTOP_ID.equals(personaClass == null ? "" : personaClass.trim())) {
            return note;
        }
        String filtered = note.replace(DESKTOP_ONLY_ORIENTATION_NOTE, "").trim();
        return filtered;
    }

    /**
     * Accept-Language 派生,逐字对齐内核 0027 的 BuildAuroraAcceptLanguageHeader:
     * 取前 4 个非空标签原样入列(主标签无 q,其余 q 从 0.9 逐级降),再按出现顺序补
     * 各带 "-" 标签的语言基干,最后补 en-US 与 en 兜底;重复 token 跳过;q 最低 0.2。
     */
    static String deriveAcceptLanguage(List<String> rawTags) {
        List<String> tags = new ArrayList<>();
        if (rawTags != null) {
            for (String raw : rawTags) {
                if (raw == null) continue;
                String tag = raw.trim();
                if (!tag.isEmpty() && tags.size() < 4) tags.add(tag);
            }
        }
        if (tags.isEmpty()) return "";
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        StringBuilder header = new StringBuilder();
        int[] qTenths = {9};
        addToken(header, seen, qTenths, tags.get(0));
        for (int i = 1; i < tags.size(); i++) addToken(header, seen, qTenths, tags.get(i));
        for (String tag : tags) {
            int dash = tag.indexOf('-');
            if (dash > 0) addToken(header, seen, qTenths, tag.substring(0, dash));
        }
        addToken(header, seen, qTenths, "en-US");
        addToken(header, seen, qTenths, "en");
        return header.toString();
    }

    private static void addToken(
            StringBuilder header, LinkedHashSet<String> seen, int[] qTenths, String tag) {
        if (tag.isEmpty() || seen.contains(tag)) return;
        seen.add(tag);
        if (header.length() == 0) {
            header.append(tag);
            return;
        }
        header.append(',')
                .append(tag)
                .append(";q=0.")
                .append(qTenths[0]);
        if (qTenths[0] > 2) qTenths[0]--;
    }

    /** 从 languages 数组(JSONArray)派生 Accept-Language;语言为空返回 ""。 */
    static String deriveAcceptLanguage(JSONArray languages) {
        List<String> tags = new ArrayList<>();
        if (languages != null) {
            for (int i = 0; i < languages.length(); i++) {
                tags.add(languages.optString(i, ""));
            }
        }
        return deriveAcceptLanguage(tags);
    }

    // ---- JSON path helpers ----

    static Object getPath(JSONObject root, String path) {
        if (root == null || path == null || path.isEmpty()) return null;
        String[] parts = path.split("\\.");
        JSONObject cur = root;
        for (int i = 0; i < parts.length - 1; i++) {
            JSONObject next = cur.optJSONObject(parts[i]);
            if (next == null) return null;
            cur = next;
        }
        return cur.has(parts[parts.length - 1]) ? cur.opt(parts[parts.length - 1]) : null;
    }

    static void putPath(JSONObject root, String path, Object value) {
        try {
            String[] parts = path.split("\\.");
            JSONObject cur = root;
            for (int i = 0; i < parts.length - 1; i++) {
                JSONObject next = cur.optJSONObject(parts[i]);
                if (next == null) {
                    next = new JSONObject();
                    cur.put(parts[i], next);
                }
                cur = next;
            }
            cur.put(parts[parts.length - 1], value);
        } catch (Exception e) {
            throw new IllegalArgumentException("写入字段失败: " + path + " (" + e.getMessage() + ")");
        }
    }

    static void removePath(JSONObject root, String path) {
        if (root == null || path == null || path.isEmpty()) return;
        String[] parts = path.split("\\.");
        JSONObject cur = root;
        for (int i = 0; i < parts.length - 1; i++) {
            JSONObject next = cur.optJSONObject(parts[i]);
            if (next == null) return;
            cur = next;
        }
        cur.remove(parts[parts.length - 1]);
    }

    /** 值 → 可比较的规范化字符串(覆盖判定用):数值按 double 归一,布尔 "true"/"false"。 */
    static String normalizeForCompare(Spec spec, Object value) {
        if (value == null || value == JSONObject.NULL) return "";
        // 布尔字段的默认值可能已由 displayValue 转成展示串 "true"/"false"，
        // 这里对 Boolean 与字符串统一按 Boolean.parseBoolean 归一，避免 true 被误当成 false。
        if (spec.kind == Kind.BOOL) return String.valueOf(Boolean.parseBoolean(String.valueOf(value)));
        if (spec.kind == Kind.INT || spec.kind == Kind.DECIMAL) {
            try {
                double d = value instanceof Number ? ((Number) value).doubleValue()
                        : Double.parseDouble(String.valueOf(value).trim());
                if (d == Math.rint(d)) return String.valueOf((long) d);
                return String.valueOf(d);
            } catch (Exception e) {
                return String.valueOf(value).trim();
            }
        }
        return String.valueOf(value).trim().toLowerCase(Locale.ROOT).equals("null")
                ? ""
                : String.valueOf(value).trim();
    }
}

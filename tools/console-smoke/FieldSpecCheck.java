// Copyright 2026 Aurora Browser Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.aurora;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * AuroraFieldSpecs 的纯 JVM 单测(不依赖 Android/设备/模拟器)。
 *
 * <p>编译运行(仅需 JDK 17 + org.json:json):
 * <pre>
 *   javac -encoding UTF-8 -cp org.json.jar -d out \
 *       console-java/AuroraFieldSpecs.java tools/console-smoke/FieldSpecCheck.java
 *   java -cp out:org.json.jar org.chromium.chrome.browser.aurora.FieldSpecCheck
 * </pre>
 *
 * <p>退出码 0 = 全部通过;失败时打印失败项并退出 1。
 */
public final class FieldSpecCheck {
    private FieldSpecCheck() {}

    private static int sPassed = 0;
    private static final List<String> FAILURES = new ArrayList<>();

    private static void check(String name, boolean ok) {
        if (ok) {
            sPassed++;
        } else {
            FAILURES.add(name);
            System.out.println("FAIL: " + name);
        }
    }

    private static void eq(String name, Object actual, Object expected) {
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        if (!ok) {
            System.out.println("  expected=[" + expected + "] actual=[" + actual + "]");
        }
        check(name, ok);
    }

    public static void main(String[] args) {
        registryIntegrity();
        smokeAnchors();
        supportLevels();
        acceptLanguageDerivation();
        normalizeForCompare();
        jsonPathHelpers();
        mediaNotes();
        orientationNotesByPersonaClass();

        System.out.println("FieldSpecCheck: " + sPassed + " passed, "
                + FAILURES.size() + " failed");
        if (!FAILURES.isEmpty()) {
            System.out.println("FAILED:");
            for (String f : FAILURES) System.out.println("  - " + f);
            System.exit(1);
        }
    }

    private static void registryIntegrity() {
        List<AuroraFieldSpecs.Section> sections = AuroraFieldSpecs.sections();
        check("sections non-empty", sections.size() >= 10);
        Set<String> paths = new HashSet<>();
        int total = 0;
        int duplicates = 0;
        int blankLabel = 0;
        int blankDesc = 0;
        int radioMissingLabels = 0;
        int badRadioOption = 0;
        for (AuroraFieldSpecs.Section s : sections) {
            check("section title non-empty", s.title != null && !s.title.trim().isEmpty());
            check("section has specs: " + s.title, s.specs != null && !s.specs.isEmpty());
            for (AuroraFieldSpecs.Spec spec : s.specs) {
                total++;
                if (!paths.add(spec.path)) duplicates++;
                if (spec.label == null || spec.label.trim().isEmpty()) blankLabel++;
                if (spec.desc == null || spec.desc.trim().isEmpty()) blankDesc++;
                if (spec.kind == AuroraFieldSpecs.Kind.RADIO) {
                    if (spec.options.length == 0
                            || spec.options.length != spec.optionLabels.length) {
                        radioMissingLabels++;
                    }
                    for (String opt : spec.options) {
                        if (opt == null || opt.trim().isEmpty()) badRadioOption++;
                    }
                }
            }
        }
        eq("no duplicate field paths", 0, duplicates);
        eq("no blank labels", 0, blankLabel);
        eq("no blank descs", 0, blankDesc);
        eq("radio options/labels aligned", 0, radioMissingLabels);
        eq("radio option values non-blank", 0, badRadioOption);
        eq("allSpecs count == section total", total, AuroraFieldSpecs.allSpecs().size());
        check("has at least 50 fields", total >= 50);
    }

    private static void smokeAnchors() {
        // 现有 test-android.yml 151 条断言依赖的匹配串必须保持逐字不变。
        eq("DESC_NAME", "环境名称", AuroraFieldSpecs.DESC_NAME);
        eq("DESC_SCREEN_WIDTH", "屏幕宽度", AuroraFieldSpecs.DESC_SCREEN_WIDTH);
        eq("DESC_SAVE", "保存环境", AuroraFieldSpecs.DESC_SAVE);
        eq("DESC_CANCEL", "取消编辑", AuroraFieldSpecs.DESC_CANCEL);
        eq("DESC_VALIDATION", "一致性检查", AuroraFieldSpecs.DESC_VALIDATION);
        eq("LABEL_CANVAS", "Canvas 2D 噪声", AuroraFieldSpecs.LABEL_CANVAS);
        eq("DESC_CANVAS", "Canvas 噪声", AuroraFieldSpecs.DESC_CANVAS);

        AuroraFieldSpecs.Spec name = AuroraFieldSpecs.specByPath("name");
        check("name field exists", name != null);
        if (name != null) {
            eq("name desc", AuroraFieldSpecs.DESC_NAME, name.desc);
            check("name editable TEXT", name.enabled
                    && name.kind == AuroraFieldSpecs.Kind.TEXT);
            check("name not template tracked", !name.templateTracked);
        }
        AuroraFieldSpecs.Spec width = AuroraFieldSpecs.specByPath("persona.screen.width");
        check("width field exists", width != null);
        if (width != null) {
            eq("width desc", AuroraFieldSpecs.DESC_SCREEN_WIDTH, width.desc);
            check("width editable INT", width.enabled
                    && width.kind == AuroraFieldSpecs.Kind.INT
                    && width.input == AuroraFieldSpecs.Input.INTEGER);
            check("width tracked", width.templateTracked);
        }
        AuroraFieldSpecs.Spec canvas = AuroraFieldSpecs.specByPath("noise.canvas2d.enabled");
        check("canvas field exists", canvas != null);
        if (canvas != null) {
            eq("canvas label", AuroraFieldSpecs.LABEL_CANVAS, canvas.label);
            eq("canvas desc", AuroraFieldSpecs.DESC_CANVAS, canvas.desc);
            check("canvas editable BOOL", canvas.enabled
                    && canvas.kind == AuroraFieldSpecs.Kind.BOOL);
        }
        AuroraFieldSpecs.Spec save = AuroraFieldSpecs.specByPath("__save");
        check("save is UI action not registry field", save == null);
        // 冒烟依赖的两个字段必须位于列表前半段(编辑页滚屏时间预算)。
        List<AuroraFieldSpecs.Spec> all = AuroraFieldSpecs.allSpecs();
        int widthIdx = -1;
        int canvasIdx = -1;
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).path.equals("persona.screen.width")) widthIdx = i;
            if (all.get(i).path.equals("noise.canvas2d.enabled")) canvasIdx = i;
        }
        check("width within first half", widthIdx >= 0 && widthIdx < all.size() / 2);
        check("canvas within first 3/4", canvasIdx >= 0 && canvasIdx < all.size() * 3 / 4);
    }

    private static void supportLevels() {
        Set<String> disabledExpected = new HashSet<>();
        disabledExpected.add("persona.gpu.tier");
        disabledExpected.add("persona.fonts.allow_local_font_access");
        disabledExpected.add("noise.webgpu.enabled");
        disabledExpected.add("noise.webgpu.spoof_adapter");
        check("webgl.spoof_params 不在 disabledExpected(0103 已生效)",
                !disabledExpected.contains("noise.webgl.spoof_params"));
        for (String path : disabledExpected) {
            AuroraFieldSpecs.Spec s = AuroraFieldSpecs.specByPath(path);
            check("disabled field exists: " + path, s != null);
            if (s != null) {
                check("disabled field disabled: " + path, !s.enabled);
                String note = AuroraFieldSpecs.supportNote(s);
                if (s.support == AuroraFieldSpecs.Support.NO_KERNEL) {
                    check("NO_KERNEL note says 未生效（已禁用）: " + path,
                            note.contains("未生效（已禁用）"));
                } else if (s.support == AuroraFieldSpecs.Support.ENUM_ONLY) {
                    check("ENUM_ONLY note says 仅枚举: " + path, note.contains("仅枚举"));
                } else if (s.support == AuroraFieldSpecs.Support.STORED_ONLY) {
                    check("STORED_ONLY note says 仅记录: " + path, note.contains("仅记录"));
                }
            }
        }
        // 所有 disabled 字段都不能被编辑器写回;KERNEL 字段必须 enabled。
        int kernelDisabled = 0;
        int enabledNonKernelKind = 0;
        int kernelMissingNote = 0;
        int storedEditableWithKernelNote = 0;
        for (AuroraFieldSpecs.Spec s : AuroraFieldSpecs.allSpecs()) {
            if (!s.enabled) {
                check("disabled note non-empty: " + s.path,
                        !AuroraFieldSpecs.supportNote(s).trim().isEmpty());
                if (s.support == AuroraFieldSpecs.Support.KERNEL) kernelDisabled++;
            }
            if (s.enabled && (s.support == AuroraFieldSpecs.Support.NO_KERNEL
                    || s.support == AuroraFieldSpecs.Support.DERIVED
                    || s.kind == AuroraFieldSpecs.Kind.STORED)) {
                enabledNonKernelKind++;
            }
            if (s.support == AuroraFieldSpecs.Support.STORED_ONLY
                    || s.support == AuroraFieldSpecs.Support.ENUM_ONLY
                    || s.support == AuroraFieldSpecs.Support.DERIVED
                    || s.support == AuroraFieldSpecs.Support.NO_KERNEL) {
                check("non-kernel note present: " + s.path,
                        !AuroraFieldSpecs.supportNote(s).trim().isEmpty());
                if (s.enabled && s.kind != AuroraFieldSpecs.Kind.STORED
                        && s.support == AuroraFieldSpecs.Support.STORED_ONLY) {
                    // 少数可编辑但仅记录的字段(如 device.arch):必须带“仅记录”说明。
                    if (!AuroraFieldSpecs.supportNote(s).contains("仅记录")) {
                        storedEditableWithKernelNote++;
                    }
                }
            }
        }
        eq("KERNEL fields are enabled", 0, kernelDisabled);
        eq("no editable NO_KERNEL/DERIVED/STORED-kind field", 0, enabledNonKernelKind);
        eq("editable STORED_ONLY fields carry 仅记录 note", 0, storedEditableWithKernelNote);
        // 0084/0097:persona.gpu.renderer / persona.gpu.vendor 已由内核开关消费,不再"仅记录"。
        for (String gpuPath : new String[] {"persona.gpu.vendor", "persona.gpu.renderer"}) {
            AuroraFieldSpecs.Spec gpu = AuroraFieldSpecs.specByPath(gpuPath);
            check("gpu field exists: " + gpuPath, gpu != null);
            if (gpu == null) continue;
            eq(gpuPath + " is KERNEL", AuroraFieldSpecs.Support.KERNEL, gpu.support);
            check(gpuPath + " editable TEXT", gpu.enabled
                    && gpu.kind == AuroraFieldSpecs.Kind.TEXT);
            String gpuNote = AuroraFieldSpecs.supportNote(gpu);
            check(gpuPath + " note no longer stale",
                    !gpuNote.contains("仅记录") && !gpuNote.contains("未生效")
                            && gpuNote.contains("WebGL"));
        }
        AuroraFieldSpecs.Spec tier = AuroraFieldSpecs.specByPath("persona.gpu.tier");
        if (tier != null) {
            eq("gpu.tier ENUM_ONLY", AuroraFieldSpecs.Support.ENUM_ONLY, tier.support);
            check("gpu.tier note says 仅枚举", AuroraFieldSpecs.supportNote(tier).contains("仅枚举"));
        }
        AuroraFieldSpecs.Spec arch = AuroraFieldSpecs.specByPath("persona.device.arch");
        if (arch != null) {
            eq("arch STORED_ONLY", AuroraFieldSpecs.Support.STORED_ONLY, arch.support);
            check("arch editable but grey", arch.enabled
                    && AuroraFieldSpecs.supportNote(arch).contains("仅记录"));
        }
        AuroraFieldSpecs.Spec acc = AuroraFieldSpecs.specByPath("persona.accept_language");
        check("accept_language DERIVED readonly", acc != null && !acc.enabled
                && acc.kind == AuroraFieldSpecs.Kind.DERIVED
                && acc.support == AuroraFieldSpecs.Support.DERIVED);
        AuroraFieldSpecs.Spec hourCycle = AuroraFieldSpecs.specByPath("persona.locale.hour_cycle");
        check("hour_cycle 0101 KERNEL radio", hourCycle != null && hourCycle.enabled
                && hourCycle.support == AuroraFieldSpecs.Support.KERNEL
                && hourCycle.kind == AuroraFieldSpecs.Kind.RADIO
                && java.util.Arrays.equals(hourCycle.options, new String[] {"h23", "h12"})
                && AuroraFieldSpecs.supportNote(hourCycle).contains("0101"));
        AuroraFieldSpecs.Spec numbering = AuroraFieldSpecs.specByPath("persona.locale.numbering_system");
        check("numbering_system 0100 KERNEL radio", numbering != null && numbering.enabled
                && numbering.support == AuroraFieldSpecs.Support.KERNEL
                && numbering.kind == AuroraFieldSpecs.Kind.RADIO
                && java.util.Arrays.equals(numbering.options, new String[] {"latn", "arab", "deva"})
                && AuroraFieldSpecs.supportNote(numbering).contains("0100"));
        AuroraFieldSpecs.Spec calendar = AuroraFieldSpecs.specByPath("persona.locale.calendar");
        check("calendar 0099 KERNEL radio", calendar != null && calendar.enabled
                && calendar.support == AuroraFieldSpecs.Support.KERNEL
                && calendar.kind == AuroraFieldSpecs.Kind.RADIO
                && java.util.Arrays.equals(calendar.options,
                        new String[] {"gregory", "buddhist", "japanese", "roc", "islamic"})
                && AuroraFieldSpecs.supportNote(calendar).contains("0099"));
        AuroraFieldSpecs.Spec depth = AuroraFieldSpecs.specByPath("persona.screen.color_depth");
        check("color_depth 0098 KERNEL radioInt", depth != null && depth.enabled
                && depth.support == AuroraFieldSpecs.Support.KERNEL
                && depth.kind == AuroraFieldSpecs.Kind.RADIO
                && depth.input == AuroraFieldSpecs.Input.INTEGER
                && java.util.Arrays.equals(depth.options, new String[] {"24", "30"})
                && AuroraFieldSpecs.supportNote(depth).contains("0098"));
        AuroraFieldSpecs.Spec fontProfile = AuroraFieldSpecs.specByPath("persona.fonts.profile");
        check("fonts.profile 0102 KERNEL editable text", fontProfile != null && fontProfile.enabled
                && fontProfile.support == AuroraFieldSpecs.Support.KERNEL
                && fontProfile.kind == AuroraFieldSpecs.Kind.TEXT
                && fontProfile.templateTracked
                && AuroraFieldSpecs.supportNote(fontProfile).contains("0102 已生效"));
        check("fonts.profile no longer STORED_ONLY",
                fontProfile != null
                        && fontProfile.support != AuroraFieldSpecs.Support.STORED_ONLY);
        AuroraFieldSpecs.Spec webglSpoof = AuroraFieldSpecs.specByPath("noise.webgl.spoof_params");
        check("webgl.spoof_params 0103 KERNEL bool", webglSpoof != null && webglSpoof.enabled
                && webglSpoof.support == AuroraFieldSpecs.Support.KERNEL
                && webglSpoof.kind == AuroraFieldSpecs.Kind.BOOL
                && AuroraFieldSpecs.supportNote(webglSpoof).contains("0103")
                && AuroraFieldSpecs.supportNote(webglSpoof).contains("--fingerprint-webgl-params"));
        AuroraFieldSpecs.Spec font = AuroraFieldSpecs.specByPath(
                "persona.fonts.allow_local_font_access");
        if (font != null) {
            eq("font access NO_KERNEL", AuroraFieldSpecs.Support.NO_KERNEL, font.support);
        }
    }

    private static void acceptLanguageDerivation() {
        // 内核 0027 逐字样例:ja-JP,en-US → ja-JP,en-US;q=0.9,ja;q=0.8,en;q=0.7
        eq("0027 ja-JP,en-US (List)", "ja-JP,en-US;q=0.9,ja;q=0.8,en;q=0.7",
                AuroraFieldSpecs.deriveAcceptLanguage(
                        new ArrayList<>(java.util.Arrays.asList("ja-JP", "en-US"))));
        JSONArray jaEn = new JSONArray().put("ja-JP").put("en-US");
        eq("0027 ja-JP,en-US (JSONArray)", "ja-JP,en-US;q=0.9,ja;q=0.8,en;q=0.7",
                AuroraFieldSpecs.deriveAcceptLanguage(jaEn));

        JSONArray zhEn = new JSONArray().put("zh-CN").put("en-US");
        eq("0027 zh-CN,en-US", "zh-CN,en-US;q=0.9,zh;q=0.8,en;q=0.7",
                AuroraFieldSpecs.deriveAcceptLanguage(zhEn));
        JSONArray enOnly = new JSONArray().put("en-US");
        eq("0027 en-US only", "en-US,en;q=0.9", AuroraFieldSpecs.deriveAcceptLanguage(enOnly));
        JSONArray zhOnly = new JSONArray().put("zh-CN");
        eq("0027 zh-CN only", "zh-CN,zh;q=0.9,en-US;q=0.8,en;q=0.7",
                AuroraFieldSpecs.deriveAcceptLanguage(zhOnly));
        eq("empty array -> empty", "", AuroraFieldSpecs.deriveAcceptLanguage(new JSONArray()));
        eq("null array -> empty", "", AuroraFieldSpecs.deriveAcceptLanguage((JSONArray) null));
        eq("empty list -> empty", "", AuroraFieldSpecs.deriveAcceptLanguage(
                new ArrayList<String>()));
        // 去重:重复 token 不重复出现
        JSONArray dup = new JSONArray().put("en-US").put("en-US").put("en");
        String dupOut = AuroraFieldSpecs.deriveAcceptLanguage(dup);
        eq("duplicate raw en-US,en-US,en", "en-US,en;q=0.9", dupOut);
        // 超过 4 个语言只取前 4 个,基干与兜底仍补齐
        JSONArray many = new JSONArray().put("ja-JP").put("en-US").put("zh-CN").put("fr-FR")
                .put("de-DE");
        String manyOut = AuroraFieldSpecs.deriveAcceptLanguage(many);
        check("caps raw list at 4", manyOut.startsWith("ja-JP,en-US;q=0.9,zh-CN;q=0.8,fr-FR;q=0.7"));
        check("does not include 5th raw de-DE",
                !manyOut.contains("de-DE;") && !manyOut.startsWith("de-DE"));
        check("appends base tags and en fallback",
                manyOut.contains("ja;q=") && manyOut.contains("zh;q=")
                        && manyOut.contains("en-US;q=") || manyOut.contains("en;q="));
        // q 最低 0.2
        JSONArray low = new JSONArray().put(" ja-JP ").put(" en-US ");
        eq("trims raw tags", "ja-JP,en-US;q=0.9,ja;q=0.8,en;q=0.7",
                AuroraFieldSpecs.deriveAcceptLanguage(low));
    }

    private static void normalizeForCompare() {
        AuroraFieldSpecs.Spec width = AuroraFieldSpecs.specByPath("persona.screen.width");
        AuroraFieldSpecs.Spec dpr = AuroraFieldSpecs.specByPath("persona.screen.dpr");
        AuroraFieldSpecs.Spec mem = AuroraFieldSpecs.specByPath("persona.device.memory_gb");
        AuroraFieldSpecs.Spec canvas = AuroraFieldSpecs.specByPath("noise.canvas2d.enabled");
        AuroraFieldSpecs.Spec model = AuroraFieldSpecs.specByPath("persona.device.model");
        if (width == null || dpr == null || mem == null || canvas == null || model == null) {
            check("normalize prerequisites", false);
            return;
        }
        eq("int 1080 vs '1080'", "1080",
                AuroraFieldSpecs.normalizeForCompare(width, 1080));
        eq("int ' 1080 '", "1080",
                AuroraFieldSpecs.normalizeForCompare(width, " 1080 "));
        eq("int 1080.0 -> 1080", "1080",
                AuroraFieldSpecs.normalizeForCompare(width, 1080.0));
        eq("decimal 3 vs '3.00'", "3",
                AuroraFieldSpecs.normalizeForCompare(dpr, "3.00"));
        eq("decimal 3.5 vs 3.5", "3.5",
                AuroraFieldSpecs.normalizeForCompare(dpr, 3.5));
        eq("decimal 8 vs 8.0", "8",
                AuroraFieldSpecs.normalizeForCompare(mem, 8.0));
        eq("bool Boolean.TRUE", "true",
                AuroraFieldSpecs.normalizeForCompare(canvas, Boolean.TRUE));
        eq("bool Boolean.FALSE", "false",
                AuroraFieldSpecs.normalizeForCompare(canvas, Boolean.FALSE));
        eq("bool invalid string falls back false", "false",
                AuroraFieldSpecs.normalizeForCompare(canvas, "not-a-bool"));
        // 覆盖判定默认值先经 displayValue 转成展示串("true"/"false")再归一，
        // 字符串 "true" 必须仍为 true，不能回落成 false 导致默认 true 的布尔字段被误判已覆盖。
        eq("bool display string 'true'", "true",
                AuroraFieldSpecs.normalizeForCompare(canvas, "true"));
        eq("bool display string 'false'", "false",
                AuroraFieldSpecs.normalizeForCompare(canvas, "false"));
        eq("text trims", "Pixel 8 Pro",
                AuroraFieldSpecs.normalizeForCompare(model, "  Pixel 8 Pro "));
        eq("null -> empty", "",
                AuroraFieldSpecs.normalizeForCompare(model, null));
        eq("JSONObject.NULL -> empty", "",
                AuroraFieldSpecs.normalizeForCompare(model, JSONObject.NULL));
    }

    private static void jsonPathHelpers() {
        JSONObject root = new JSONObject();
        AuroraFieldSpecs.putPath(root, "persona.screen.width", 1080);
        eq("putPath creates nested object", 1080,
                AuroraFieldSpecs.getPath(root, "persona.screen.width"));
        check("getPath missing returns null",
                AuroraFieldSpecs.getPath(root, "persona.screen.height") == null);
        AuroraFieldSpecs.putPath(root, "network.proxy.port", 0);
        eq("putPath port 0", 0, AuroraFieldSpecs.getPath(root, "network.proxy.port"));
        AuroraFieldSpecs.removePath(root, "network.proxy.port");
        check("removePath deletes leaf",
                AuroraFieldSpecs.getPath(root, "network.proxy.port") == null);
        check("removePath keeps parent", root.has("network")
                && root.optJSONObject("network") != null);
        AuroraFieldSpecs.putPath(root, "name", "测试环境");
        eq("putPath top-level string", "测试环境",
                AuroraFieldSpecs.getPath(root, "name"));
        check("getPath null root", AuroraFieldSpecs.getPath(null, "name") == null);
        check("getPath empty path", AuroraFieldSpecs.getPath(root, "") == null);
    }

    private static void mediaNotes() {
        for (String path : new String[] {"media.camera", "media.microphone"}) {
            AuroraFieldSpecs.Spec s = AuroraFieldSpecs.specByPath(path);
            check("media field exists: " + path, s != null);
            if (s == null) continue;
            String note = AuroraFieldSpecs.supportNote(s);
            check("media note has 仅枚举，虚拟流属 M2: " + path,
                    note.contains("仅枚举，虚拟流属 M2"));
            check("media note warns no fake device: " + path,
                    note.contains("不会注入假设备"));
            boolean hasVirtual = false;
            for (String opt : s.options) {
                if (opt.startsWith("virtual:")) hasVirtual = true;
            }
            check("media has virtual:* option: " + path, hasVirtual);
            check("media still editable KERNEL: " + path,
                    s.enabled && s.kind == AuroraFieldSpecs.Kind.RADIO);
        }
        AuroraFieldSpecs.Spec count = AuroraFieldSpecs.specByPath("media.device_count");
        check("device_count exists and is INT", count != null && count.kind
                == AuroraFieldSpecs.Kind.INT);
    }

    private static void orientationNotesByPersonaClass() {
        AuroraFieldSpecs.Spec orientation = AuroraFieldSpecs.specByPath("persona.screen.orientation");
        check("orientation field exists", orientation != null);
        if (orientation == null) return;
        eq("orientation support is KERNEL", AuroraFieldSpecs.Support.KERNEL, orientation.support);
        // 原 supportNote 保持不动(audit 锚点 + 桌面人格提示依赖它)
        check(
            "raw supportNote keeps desktop-only orientation sentence",
            AuroraFieldSpecs.supportNote(orientation).contains("只允许横屏")
                && AuroraFieldSpecs.supportNote(orientation).contains("desktop_emulated"));
        // 桌面人格保留提示
        check(
            "desktop class keeps orientation desktop-only note",
            AuroraFieldSpecs.supportNoteForPersonaClass(orientation, "desktop_emulated")
                .contains("只允许横屏"));
        // 手机/平板人格不能看到"桌面仿真只允许横屏"
        for (String cls : new String[] {"android_phone", "android_tablet", ""}) {
            String note = AuroraFieldSpecs.supportNoteForPersonaClass(orientation, cls);
            check(
                "class " + cls + " hides desktop-only orientation note",
                !note.contains("只允许横屏") && !note.contains("desktop_emulated"));
            eq("class " + cls + " orientation note becomes blank", "", note);
        }
        // filter 只对方向项生效,其他字段原样保留
        AuroraFieldSpecs.Spec dpr = AuroraFieldSpecs.specByPath("persona.screen.dpr");
        check("dpr field exists", dpr != null);
        if (dpr != null) {
            eq(
                "non-orientation note unchanged by class filter",
                AuroraFieldSpecs.supportNote(dpr),
                AuroraFieldSpecs.supportNoteForPersonaClass(dpr, "android_phone"));
        }
    }

}

#!/usr/bin/env python3
"""0103 回归:--fingerprint-webgl-params 的注册链与 getParameter 参数级合成。

0103 必须:1) 定义并导出开关 kFingerprintWebglParams,并在白名单与
browser->renderer 透传列表里都出现;2) 仅改 webgl_fingerprint.{h,cc}、
webgl_rendering_context_base.cc、webgl2_rendering_context_base.cc 与
开关注册文件,不改 webgl_config_data.h;3) 开关缺省关闭(未设开关时
SpoofWebGLParameter 直接返回 false,池查询路径不变);4) 打开时合成
RED/GREEN/BLUE/ALPHA/DEPTH/STENCIL_BITS、SAMPLE_BUFFERS/SAMPLES、
WebGL2 MIN_PROGRAM_TEXEL_OFFSET,且依赖默认帧缓冲标记;5) WebGL1
MAX_COLOR_ATTACHMENTS_EXT 在扩展门之后读 gl2 池;6) Console 仅
webgl.enabled && spoof_params 时恒下发,字段标注改为 KERNEL。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PATCH_DIR = ROOT / "kernel" / "patches"

KERNEL_FILES = [
    "components/ungoogled/ungoogled_switches.cc",
    "components/ungoogled/ungoogled_switches.h",
    "content/browser/renderer_host/aurora_env_switches.cc",
    "content/browser/renderer_host/render_process_host_impl.cc",
    "third_party/blink/renderer/modules/webgl/webgl2_rendering_context_base.cc",
    "third_party/blink/renderer/modules/webgl/webgl_fingerprint.cc",
    "third_party/blink/renderer/modules/webgl/webgl_fingerprint.h",
    "third_party/blink/renderer/modules/webgl/webgl_rendering_context_base.cc",
]


class WebglParamsSpoofPatchTest(unittest.TestCase):
    def setUp(self) -> None:
        patches = sorted(PATCH_DIR.glob("0103-*.patch"))
        self.assertEqual(len(patches), 1, "缺 0103 WebGL getParameter 参数伪装补丁")
        self.text = patches[0].read_text(encoding="utf-8")
        self.added = "\n".join(
            line[1:]
            for line in self.text.splitlines()
            if line.startswith("+") and not line.startswith("+++")
        )
        self.code = "\n".join(
            line.split("//", 1)[0] for line in self.added.splitlines()
        )

    def section(self, path: str) -> str:
        return self.text.split(f"+++ b/{path}", 1)[1].split("diff --git ", 1)[0]

    def added_of(self, path: str) -> str:
        return "\n".join(
            line[1:]
            for line in self.section(path).splitlines()
            if line.startswith("+") and not line.startswith("+++")
        )

    def test_only_expected_files(self) -> None:
        files = re.findall(r"^\+\+\+ b/(\S+)", self.text, re.M)
        self.assertEqual(sorted(files), sorted(KERNEL_FILES))
        # 不改配置池:0008/0089/0097 的池数据与对齐保持不变
        self.assertFalse(any("webgl_config_data" in f for f in files))
        self.assertNotIn("diff --git a/components/ungoogled/webgl_config_data.h", self.text)

    def test_switch_defined_in_both_ungoogled_switches(self) -> None:
        self.assertIn(
            'const char kFingerprintWebglParams[] = "fingerprint-webgl-params";',
            self.added,
        )
        self.assertIn(
            "extern const char kFingerprintWebglParams[];",
            self.added,
        )

    def test_switch_registered_in_allowlist_and_propagation(self) -> None:
        for expected in (
            "content/browser/renderer_host/aurora_env_switches.cc",
            "content/browser/renderer_host/render_process_host_impl.cc",
        ):
            self.assertIn("switches::kFingerprintWebglParams", self.added_of(expected), expected)

    def test_switch_default_off_keeps_pool_lookup(self) -> None:
        # 开关只在 HasSwitch 为真时放行,缺省关 => SpoofWebGLParameter 不生效
        self.assertIn(
            "base::CommandLine::ForCurrentProcess()->HasSwitch(\n"
            "      ::switches::kFingerprintWebglParams);",
            self.added,
        )
        fp = self.added_of("third_party/blink/renderer/modules/webgl/webgl_fingerprint.cc")
        self.assertIn(
            "if (LookupWebGLParameter(script_state, pname, is_webgl2, out)) {\n"
            "    return true;\n"
            "  }",
            fp,
        )
        self.assertIn("if (!IsWebGLParamsSpoofEnabled()) {", fp)
        self.assertIn("if (!config) {", fp)
        self.assertIn("if (!IsWebGLParamsSpoofEnabled()) {\n    return false;\n  }", fp)

    def test_synthesized_values_consistent_with_context_and_pool(self) -> None:
        for snippet in (
            "struct WebGLFingerprintContext",
            "bool default_framebuffer = false;",
            "constexpr unsigned kParamRedBits = 0x0D52;",
            "constexpr unsigned kParamGreenBits = 0x0D53;",
            "constexpr unsigned kParamBlueBits = 0x0D54;",
            "constexpr unsigned kParamAlphaBits = 0x0D55;",
            "constexpr unsigned kParamDepthBits = 0x0D56;",
            "constexpr unsigned kParamStencilBits = 0x0D57;",
            "constexpr unsigned kParamSampleBuffers = 0x80A8;",
            "constexpr unsigned kParamSamples = 0x80A9;",
            "constexpr unsigned kParamMinProgramTexelOffset = 0x8904;",
            "constexpr unsigned kParamMaxProgramTexelOffset = 0x8905;",
            "*out = WebGLAny(script_state, 8);",
            "*out = WebGLAny(script_state, context.has_alpha ? 8 : 0);",
            "*out = WebGLAny(script_state, context.has_depth ? 24 : 0);",
            "*out = WebGLAny(script_state, context.has_stencil ? 8 : 0);",
            "if (!ActiveParamSet(config, is_webgl2).antialias) {",
            "*out = WebGLAny(script_state, pname == kParamSampleBuffers ? 1 : 4);",
            "if (!is_webgl2) {",
            "*out = WebGLAny(script_state, -(max_offset + 1));",
        ):
            self.assertIn(snippet, self.added, snippet)
        # 通道/采样位只在默认帧缓冲下合成(避免给 FBO 报假值)
        self.assertGreaterEqual(self.added.count("if (!context.default_framebuffer) {"), 5)
        # 池外且无可靠值的 pname 不合成,走回退
        for absent in ("0x8A34", "0x9631", "0x88F0", "COMPRESSED_TEXTURE_FORMATS", "0x86A3"):
            self.assertNotIn(absent, self.code, absent)

    def test_context_built_from_drawing_buffer_attributes(self) -> None:
        for path in (
            "third_party/blink/renderer/modules/webgl/webgl_rendering_context_base.cc",
            "third_party/blink/renderer/modules/webgl/webgl2_rendering_context_base.cc",
        ):
            added = self.added_of(path)
            section = self.section(path)
            for snippet in (
                "WebGLFingerprintContext fingerprint_context;",
                "fingerprint_context.default_framebuffer = !framebuffer_binding_;",
                "CreationAttributes().alpha",
                "CreationAttributes().depth",
                "CreationAttributes().stencil",
                "RequiresAlphaChannelToBePreserved()",
                "HasDepthBuffer()",
                "HasStencilBuffer()",
                "fingerprint_context, &fingerprint_value)",
            ):
                self.assertIn(snippet, added, (path, snippet))
            self.assertIn(
                "TryGetWebGLParameter(script_state, pname, IsWebGL2(),", section, path
            )

    def test_webgl1_max_color_attachments_after_extension_gate(self) -> None:
        added = self.added_of(
            "third_party/blink/renderer/modules/webgl/webgl_rendering_context_base.cc"
        )
        self.assertIn(
            "if (ExtensionEnabled(kWebGLDrawBuffersName) || IsWebGL2()) {", added
        )
        self.assertIn(
            "TryGetWebGLParamsInteger(GL_MAX_COLOR_ATTACHMENTS_EXT,\n"
            "                                     /*is_webgl2=*/true,\n"
            "                                     &fingerprint_max_color_attachments)",
            added,
        )
        # 扩展门之后才读池,且原生 MaxColorAttachments() 仍是回退
        self.assertLess(
            added.index("if (ExtensionEnabled(kWebGLDrawBuffersName) || IsWebGL2()) {"),
            added.index("TryGetWebGLParamsInteger(GL_MAX_COLOR_ATTACHMENTS_EXT"),
        )
        section = self.section(
            "third_party/blink/renderer/modules/webgl/webgl_rendering_context_base.cc"
        )
        self.assertIn("return WebGLAny(script_state, MaxColorAttachments());", section)
        fp = self.added_of("third_party/blink/renderer/modules/webgl/webgl_fingerprint.cc")
        self.assertIn(
            "bool TryGetWebGLParamsInteger(unsigned pname, bool is_webgl2, int* out) {",
            fp,
        )

    def test_console_wires_switch_and_marks_field_kernel(self) -> None:
        java_switches = (ROOT / "console-java" / "AuroraEnvSwitches.java").read_text(
            encoding="utf-8"
        )
        self.assertIn('webgl.optBoolean("spoof_params", true)', java_switches)
        self.assertIn('lines.add("--fingerprint-webgl-params");', java_switches)
        self.assertIn("if (webglEnabled && webglSpoofParams) {", java_switches)

        kt_switches = (
            ROOT / "console" / "app" / "src" / "main" / "java" / "com" / "aurora"
            / "console" / "env" / "EnvSwitches.kt"
        ).read_text(encoding="utf-8")
        self.assertIn('lines += "--fingerprint-webgl-params"', kt_switches)
        self.assertIn("if (n.webglEnabled && n.webglSpoofParams) {", kt_switches)

        profile_kt = (
            ROOT / "console" / "app" / "src" / "main" / "java" / "com" / "aurora"
            / "console" / "model" / "FingerprintProfile.kt"
        ).read_text(encoding="utf-8")
        self.assertIn("val webglSpoofParams: Boolean = true,", profile_kt)
        self.assertIn('.put("spoof_params", webglSpoofParams)', profile_kt)
        self.assertIn('optBoolean("spoof_params", true)', profile_kt)

        specs = (ROOT / "console-java" / "AuroraFieldSpecs.java").read_text(encoding="utf-8")
        self.assertNotIn('stored("noise.webgl.spoof_params"', specs)
        block = specs.split('"noise.webgl.spoof_params"', 1)[1][:500]
        self.assertIn("Support.KERNEL, true, true", block)
        self.assertIn("--fingerprint-webgl-params", block)

        field_check = (
            ROOT / "tools" / "console-smoke" / "FieldSpecCheck.java"
        ).read_text(encoding="utf-8")
        self.assertIn('specByPath("noise.webgl.spoof_params")', field_check)

        schema = (ROOT / "schema" / "fingerprint_profile.schema.json").read_text(
            encoding="utf-8"
        )
        webgl_block = schema.split('"webgl": {', 1)[1].split('"webgpu": {', 1)[0]
        self.assertIn('"spoof_params"', webgl_block)
        self.assertIn("--fingerprint-webgl-params", webgl_block)


if __name__ == "__main__":
    unittest.main()

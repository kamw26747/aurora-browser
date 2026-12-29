#!/usr/bin/env python3
"""0091 回归:Worker 作用域(SharedWorker/ServiceWorker)的 UA 按环境清单计算。

creepjs 三环境实测:页面 navigator.userAgent 已按 persona 生效,但 worker
scope 仍是宿主默认 Android UA。上游 162 的两处浏览器进程取 UA 点
(SharedWorkerHost::Start / ServiceWorkerVersion::StartWorkerInternal)必须
包在 ScopedFingerprintSwitchOverrides(ReadEnvSwitchesForPartition(...)) 里,
且 renderer/blink 侧(父文档 UA 路径)不应被改动。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PATCH_DIR = ROOT / "kernel" / "patches"


def added_lines(section: str) -> str:
    return "\n".join(
        line[1:]
        for line in section.splitlines()
        if line.startswith("+") and not line.startswith("+++")
    )


class WorkerUaEnvScopeTest(unittest.TestCase):
    def setUp(self) -> None:
        patches = sorted(PATCH_DIR.glob("0091-*.patch"))
        self.assertEqual(len(patches), 1, "缺 0091 worker UA 环境作用域补丁")
        self.text = patches[0].read_text(encoding="utf-8")
        self.added = added_lines(self.text)
        self.plus_and_context = "\n".join(
            line[1:] for line in self.text.splitlines() if line.startswith((" ", "+"))
        )

    def section(self, path: str) -> str:
        self.assertIn(f"+++ b/{path}", self.text)
        return self.text.split(f"+++ b/{path}", 1)[1].split("diff --git ", 1)[0]

    def test_only_browser_process_files_touched(self) -> None:
        files = re.findall(r"^\+\+\+ b/(\S+)", self.text, re.M)
        self.assertEqual(
            sorted(files),
            [
                "content/browser/service_worker/service_worker_version.cc",
                "content/browser/worker_host/shared_worker_host.cc",
            ],
        )
        # 不能碰 renderer/blink 的页面 UA 覆盖(0049/0004/0004b)
        for path in files:
            self.assertTrue(path.startswith("content/browser/"), path)

    def test_includes_added(self) -> None:
        for path in (
            "content/browser/worker_host/shared_worker_host.cc",
            "content/browser/service_worker/service_worker_version.cc",
        ):
            added = added_lines(self.section(path))
            self.assertIn(
                '#include "components/ungoogled/ungoogled_switches.h"', added, path
            )
            self.assertIn(
                '#include "content/browser/renderer_host/aurora_env_switches.h"',
                added,
                path,
            )
        sw = added_lines(self.section("content/browser/service_worker/service_worker_version.cc"))
        self.assertIn('#include "content/public/browser/browser_context.h"', sw)

    def test_shared_worker_host_scopes_create_params(self) -> None:
        added = added_lines(self.section("content/browser/worker_host/shared_worker_host.cc"))
        for snippet in (
            "ungoogled::ScopedFingerprintSwitchOverrides scoped_switches(",
            "content::aurora::ReadEnvSwitchesForPartition(browser_context->GetPath());",
            "if (BrowserContext* browser_context = GetProcessHost()->GetBrowserContext()) {",
            "std::move(env_switches));",
        ):
            self.assertIn(snippet, added, snippet)
        # 取 UA / UA-CH 的调用仍在作用域块内(缩进后紧跟 CreateSharedWorker)
        self.assertIn(
            "    factory_->CreateSharedWorker(\n"
            "        std::move(info), token_, constructor_key_for_renderer,",
            added,
        )
        self.assertIn("GetContentClient()->browser()->GetUserAgent(),", added)
        self.assertIn("GetContentClient()->browser()->GetUserAgentMetadata(),", added)
        # 作用域块在 CreateSharedWorker 调用之前打开
        self.assertLess(
            added.index("ScopedFingerprintSwitchOverrides scoped_switches("),
            added.index("factory_->CreateSharedWorker("),
        )

    def test_service_worker_version_scopes_start_params(self) -> None:
        added = added_lines(self.section("content/browser/service_worker/service_worker_version.cc"))
        for snippet in (
            "ServiceWorkerContextWrapper* wrapper =",
            "context_ ? context_->wrapper() : nullptr;",
            "wrapper ? wrapper->browser_context() : nullptr",
            "env_switches = content::aurora::ReadEnvSwitchesForPartition(",
            "browser_context->GetPath());",
            "ungoogled::ScopedFingerprintSwitchOverrides scoped_switches(",
            "params->user_agent = browser_client->GetUserAgent();",
            "params->ua_metadata = browser_client->GetUserAgentMetadata();",
        ):
            self.assertIn(snippet, added, snippet)
        self.assertLess(
            added.index("ScopedFingerprintSwitchOverrides scoped_switches("),
            added.index("params->user_agent = browser_client->GetUserAgent();"),
        )

    def test_no_global_command_line_or_flag_change(self) -> None:
        # 只包同步调用作用域,不改进程全局命令行 / 不新增开关
        self.assertNotIn("AppendSwitch", self.text)
        self.assertNotIn("ungoogled_switches.cc", self.text)
        # 原有调用点保留(上下文或新增行),不是删掉绕过
        self.assertIn(
            "GetContentClient()->browser()->GetUserAgent(),",
            self.plus_and_context,
        )
        self.assertIn(
            "params->ua_metadata = browser_client->GetUserAgentMetadata();",
            self.plus_and_context,
        )


if __name__ == "__main__":
    unittest.main()

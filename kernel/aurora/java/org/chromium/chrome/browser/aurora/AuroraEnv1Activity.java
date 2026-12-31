// Copyright 2026 Aurora Browser Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.aurora;

import org.chromium.chrome.browser.ChromeTabbedActivity;

/**
 * Aurora(0073): 双槽并行环境的槽 1({@code :env1})浏览器 Activity。
 *
 * <p>与 {@link AuroraEnv0Activity} 对应,承载槽 1 的独立浏览器进程({@code android:process=
 * ":env1"}、独立 taskAffinity、singleTask、exported=false)。槽 1 进程的 privileged/GPU 子
 * 服务见 0074 的 {@code AuroraEnv1PrivilegedProcessService0..9} /
 * {@code AuroraEnv1SandboxedGpuProcessService0..1}。
 */
public class AuroraEnv1Activity extends ChromeTabbedActivity {}

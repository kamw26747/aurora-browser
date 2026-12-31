// Copyright 2026 Aurora Browser Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.aurora;

import org.chromium.chrome.browser.ChromeTabbedActivity;

/**
 * Aurora(0073): 双槽并行环境的槽 0({@code :env0})浏览器 Activity。
 *
 * <p>M2b 把每个环境槽做成独立 Chromium 浏览器进程(manifest 里 {@code android:process=":env0"}、
 * 独立 taskAffinity、singleTask、exported=false),因此两个槽可以同时存活:Aurora(0063) 的单
 * 进程模型下切换环境必须杀掉当前进程,Android 10 上两个环境无法并存。这里直接继承
 * {@link ChromeTabbedActivity},不覆盖任何生命周期逻辑;进程名 {@code :env0} 让
 * SplitCompatApplication 把它视为浏览器进程(0073),AuroraEnvFiles.slotForThisProcess()
 * 据此走槽 0 的 per-env user-data-dir 与控制面。
 */
public class AuroraEnv0Activity extends ChromeTabbedActivity {}

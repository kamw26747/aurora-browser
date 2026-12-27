// Copyright 2026 Aurora Browser Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.aurora;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;

/**
 * 内嵌精简管理台(路线 A,GN 编入 chrome_java,独立 :aurora_console 进程)。
 *
 * 功能(M1 + M2 单 APK 管理台):
 *   - 首次启动(无任何环境)显示引导,创建第一个环境并选择/记住默认人格;
 *   - 环境列表:状态胶囊(运行中/未运行 · 进程/标签数/自检,每 2s 轮询状态文件)、
 *     新建(模板+人格)、打开/切换、关闭(仅运行中)、编辑、删除(带确认);
 *   - 编辑页:修改 Profile 已有字段并做一致性检查(R1~R7 子集,ERROR 拒绝保存,
 *     WARNING 自动修正回写),保存前干跑 switches 渲染,失败不落半更新;
 *   - 数据存储:profiles/<envId>.json + AuroraEnvs/registry.json +
 *     AuroraProfiles/<envId>/aurora-env.switches(内核运行期唯一读取的开关清单);旧
 *     AuroraEnvs/<envId>/aurora-env.switches 仅作迁移前只读兜底;删除时管理台同步清掉
 *     AuroraProfiles/<envId>/ 与旧目录;不落盘代理凭据,不写 SharedPreferences;
 *   - 打开/切换/关闭只通过 {@link AuroraEnvBridge}(aurora/pending_env.json) 交给内核,
 *     不发送旧 aurora.* extras,也不发送已退场的旧停止动作。
 */
public class AuroraConsoleActivity extends Activity {
    private static final String TAG = "AuroraConsole";
    private static final int BG = Color.rgb(248, 249, 250);
    private static final int CARD = Color.WHITE;
    private static final int TEXT = Color.rgb(32, 33, 36);
    private static final int MUTED = Color.rgb(95, 99, 104);
    private static final int ACCENT = Color.rgb(26, 115, 232);
    private static final int DANGER = Color.rgb(217, 48, 37);
    private static final int BORDER = Color.rgb(218, 220, 224);
    private static final int OK_GREEN = Color.rgb(24, 128, 56);

    private static final long POLL_INTERVAL_MS = 2000L;
    // Aurora(0070): 打开/切换请求发出后不再立刻 setLastActive,而是按此节奏轮询目标环境的
    // status 文件,等内核真正写 running 后再切 last_active_env;失败/超时给可见提示。
    private static final long LAUNCH_POLL_INTERVAL_MS = 300L;
    private static final long LAUNCH_TIMEOUT_MS = 20000L;
    // 失败状态要稳定这么久才当成最终失败,避免暖聚焦回退冷启瞬间写的 lastError 被误报。
    private static final long LAUNCH_FAILURE_GRACE_MS = 4000L;

    private AuroraProfileStore mStore;
    private boolean mDeletePending;
    private boolean mFirstResume = true;
    private String mLastStatusSig = "";
    private EditorState mEditing;
    private Runnable mLaunchWatch;

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final Runnable mPollRunnable = new Runnable() {
        @Override
        public void run() {
            if (isFinishing() || isDestroyed()) return;
            if (mEditing == null) {
                List<AuroraProfileStore.EnvRecord> records = mStore.list();
                if (!records.isEmpty()) {
                    String sig = statusSignature(records);
                    if (!sig.equals(mLastStatusSig)) render();
                }
            }
            mMainHandler.postDelayed(this, POLL_INTERVAL_MS);
        }
    };

    private static final class EditorState {
        final AuroraProfileStore.EnvRecord rec;
        final AuroraEnvEditor editor;

        EditorState(AuroraProfileStore.EnvRecord rec, AuroraEnvEditor editor) {
            this.rec = rec;
            this.editor = editor;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mStore = new AuroraProfileStore(this);
        Log.i(TAG, "onCreate pkg=" + getPackageName());
        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (mFirstResume) {
            mFirstResume = false;
        } else if (mEditing == null) {
            render();
        }
        startPolling();
    }

    @Override
    protected void onPause() {
        stopPolling();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        stopPolling();
        cancelLaunchWatch();
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (mEditing == null) render();
    }

    private void startPolling() {
        mMainHandler.removeCallbacks(mPollRunnable);
        mMainHandler.postDelayed(mPollRunnable, POLL_INTERVAL_MS);
    }

    private void stopPolling() {
        mMainHandler.removeCallbacks(mPollRunnable);
    }

    private void render() {
        List<AuroraProfileStore.EnvRecord> records = mStore.list();
        if (records.isEmpty()) {
            mLastStatusSig = "";
            showOnboarding();
        } else {
            showEnvList(records);
        }
    }

    private void setRoot(View view) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BG);
        scroll.setFitsSystemWindows(true);
        scroll.addView(
                view,
                new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);
    }

    // ---------------------------------------------------------------- onboarding

    private void showOnboarding() {
        Log.i(TAG, "screen=onboarding envCount=0 defaultPersona=" + mStore.defaultPersona());
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(48), dp(24), dp(32));

        TextView brand = text("Polydact", 16, ACCENT, Typeface.BOLD);
        root.addView(brand);

        TextView title = text("欢迎使用 Polydact", 28, TEXT, Typeface.BOLD);
        LinearLayout.LayoutParams titleLp = lp(0, 0, 0, dp(12));
        root.addView(title, titleLp);

        TextView lead =
                text("为每个环境隔离人格与存储。先创建你的第一个环境。", 15, MUTED, Typeface.NORMAL);
        lead.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams leadLp = lp(0, 0, 0, dp(28));
        root.addView(lead, leadLp);

        TextView nameLabel = text("环境名称", 13, TEXT, Typeface.BOLD);
        root.addView(nameLabel, lp(0, 0, 0, dp(8)));

        EditText nameInput = new EditText(this);
        nameInput.setHint("例如：工作环境");
        nameInput.setText("我的环境 1");
        nameInput.setSingleLine(true);
        nameInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        nameInput.setTextColor(TEXT);
        nameInput.setHintTextColor(Color.rgb(150, 154, 160));
        nameInput.setInputType(InputType.TYPE_CLASS_TEXT);
        nameInput.setPadding(dp(14), dp(12), dp(14), dp(12));
        nameInput.setBackground(rounded(CARD, BORDER, 1, 10));
        root.addView(nameInput, lp(0, 0, 0, dp(24)));

        TextView personaLabel = text("默认人格", 13, TEXT, Typeface.BOLD);
        root.addView(personaLabel, lp(0, 0, 0, dp(4)));
        TextView personaHint =
                text("默认人格会被记住，之后新建环境时自动预选。", 12, MUTED, Typeface.NORMAL);
        root.addView(personaHint, lp(0, 0, 0, dp(8)));

        String defaultPersona = mStore.defaultPersona();
        List<RadioButton> radios = new ArrayList<>();
        RadioGroup group = new RadioGroup(this);
        group.setOrientation(RadioGroup.VERTICAL);
        addPersonaOption(group, radios, AuroraProfileStore.PERSONA_PHONE, defaultPersona);
        addPersonaOption(group, radios, AuroraProfileStore.PERSONA_TABLET, defaultPersona);
        addPersonaOption(group, radios, AuroraProfileStore.PERSONA_DESKTOP, defaultPersona);
        root.addView(group, lp(0, 0, 0, dp(24)));

        Button create = primaryButton("创建第一个环境");
        create.setOnClickListener(v -> {
            String name = nameInput.getText().toString();
            String persona = selectedPersona(radios, mStore.defaultPersona());
            String envId = mStore.create(name, persona);
            if (envId == null) {
                Toast.makeText(this, "创建环境失败，请重试", Toast.LENGTH_SHORT).show();
                return;
            }
            Log.i(TAG, "onboarding created envId=" + envId
                    + " defaultPersona=" + mStore.defaultPersona());
            AuroraProfileStore.EnvRecord created = findRecord(envId);
            if (created != null) {
                launchEnv(created, AuroraEnvStatus.read(getFilesDir(), created.envId));
            }
            render();
        });
        root.addView(create, lp(0, 0, 0, dp(12)));

        TextView footer = text("数据仅保存在本机；每个环境使用独立的 Profile 目录。", 12, MUTED,
                Typeface.NORMAL);
        footer.setGravity(Gravity.CENTER_HORIZONTAL);
        root.addView(footer);

        setRoot(root);
    }

    private AuroraProfileStore.EnvRecord findRecord(String envId) {
        for (AuroraProfileStore.EnvRecord r : mStore.list()) {
            if (r.envId.equals(envId)) return r;
        }
        return null;
    }

    // ---------------------------------------------------------------- env list

    private void showEnvList(List<AuroraProfileStore.EnvRecord> records) {
        String lastActive = mStore.lastActiveEnv();
        int runningCount = 0;
        List<AuroraEnvStatus.State> states = new ArrayList<>();
        for (AuroraProfileStore.EnvRecord rec : records) {
            AuroraEnvStatus.State st = AuroraEnvStatus.read(getFilesDir(), rec.envId);
            states.add(st);
            if (st.running) runningCount++;
        }
        mLastStatusSig = statusSignature(records);
        Log.i(TAG, "screen=env_list envCount=" + records.size() + " runningCount=" + runningCount
                + " lastActive=" + lastActive + " defaultPersona=" + mStore.defaultPersona());
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(36), dp(20), dp(32));

        TextView title = text("Aurora 环境", 26, TEXT, Typeface.BOLD);
        root.addView(title);

        TextView lead = text("每个环境独立存储与网络出口；可在运行中直接切换环境窗口。", 14, MUTED,
                Typeface.NORMAL);
        lead.setLineSpacing(dp(2), 1f);
        root.addView(lead, lp(0, dp(6), 0, dp(10)));

        TextView summary = text("共 " + records.size() + " 个环境 · 运行中 " + runningCount + " 个",
                13, runningCount > 0 ? ACCENT : MUTED, Typeface.BOLD);
        root.addView(summary, lp(0, 0, 0, dp(14)));

        Button newBtn = primaryButton("＋ 新建环境");
        newBtn.setOnClickListener(v -> showNewDialog());
        root.addView(newBtn, lp(0, 0, 0, dp(12)));

        TextView defaultInfo = text(
                "默认人格：" + AuroraProfileStore.personaTitle(mStore.defaultPersona())
                        + "（新建时可更改）",
                12, MUTED, Typeface.NORMAL);
        root.addView(defaultInfo, lp(0, 0, 0, dp(16)));

        for (int i = 0; i < records.size(); i++) {
            AuroraProfileStore.EnvRecord rec = records.get(i);
            boolean active = rec.envId.equals(lastActive);
            root.addView(buildEnvCard(rec, active, states.get(i)),
                    lp(0, 0, 0, dp(12)));
        }

        TextView footer = text("删除环境会同时清除该环境的 Profile 与本地数据，操作不可恢复。", 12,
                MUTED, Typeface.NORMAL);
        footer.setGravity(Gravity.CENTER_HORIZONTAL);
        footer.setPadding(0, dp(8), 0, 0);
        root.addView(footer);

        setRoot(root);
    }

    private String statusSignature(List<AuroraProfileStore.EnvRecord> records) {
        StringBuilder sb = new StringBuilder();
        for (AuroraProfileStore.EnvRecord rec : records) {
            AuroraEnvStatus.State st = AuroraEnvStatus.read(getFilesDir(), rec.envId);
            sb.append(rec.envId)
                    .append('|')
                    .append(st.statusKnown)
                    .append(st.running)
                    .append('|')
                    .append(st.pid)
                    .append('|')
                    .append(st.windowCount)
                    .append('|')
                    .append(st.slot)
                    .append('|')
                    .append(st.selfTestReported)
                    .append('|')
                    .append(st.lastError)
                    .append('|')
                    .append(st.snapshotKnown)
                    .append('|')
                    .append(st.tabCount)
                    .append('|')
                    .append(String.join(",", st.titles))
                    .append(';');
        }
        return sb.toString();
    }

    private View buildEnvCard(
            AuroraProfileStore.EnvRecord rec, boolean active, AuroraEnvStatus.State state) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(16), dp(16), dp(14));
        card.setBackground(rounded(CARD, active ? ACCENT : BORDER, active ? 2 : 1, 14));
        if (active) card.setElevation(dp(2));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        View dot = new View(this);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        try {
            dotBg.setColor(Color.parseColor(rec.color));
        } catch (Exception e) {
            dotBg.setColor(ACCENT);
        }
        dot.setBackground(dotBg);
        header.addView(dot, new LinearLayout.LayoutParams(dp(12), dp(12)));

        TextView name = text(rec.name, 18, TEXT, Typeface.BOLD);
        LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        nameLp.leftMargin = dp(10);
        header.addView(name, nameLp);

        if (active) {
            TextView badge = text("上次使用", 11, ACCENT, Typeface.BOLD);
            badge.setPadding(dp(8), dp(3), dp(8), dp(3));
            badge.setBackground(rounded(Color.rgb(232, 240, 254), Color.TRANSPARENT, 0, 12));
            header.addView(badge);
        }
        card.addView(header, lp(0, 0, 0, dp(10)));

        JSONObject profile = mStore.profileFor(rec);
        TextView persona = text(
                AuroraProfileStore.personaTitle(rec.persona) + "\n" + profileSummary(profile, rec),
                13, MUTED, Typeface.NORMAL);
        persona.setLineSpacing(dp(3), 1f);
        card.addView(persona, lp(0, 0, 0, dp(8)));

        TextView idView = text(rec.envId, 11, Color.rgb(128, 134, 139), Typeface.NORMAL);
        idView.setTypeface(Typeface.MONOSPACE);
        idView.setLetterSpacing(0.02f);
        card.addView(idView, lp(0, 0, 0, dp(8)));

        // M2 状态胶囊(读内核写的 aurora/status/<envId>.json + snapshot.json)
        String pill = AuroraEnvStatus.pillText(state);
        TextView statusView = text(pill, 12, state.running ? OK_GREEN : MUTED, Typeface.BOLD);
        statusView.setPadding(dp(8), dp(3), dp(8), dp(3));
        statusView.setBackground(rounded(
                state.running ? Color.rgb(230, 244, 234) : Color.rgb(241, 243, 244),
                Color.TRANSPARENT, 0, 12));
        statusView.setContentDescription("环境状态 " + rec.name + " " + pill);
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        card.addView(statusView, statusLp);

        if (!state.running && !state.titles.isEmpty()) {
            TextView snap = text("标签：" + String.join(" / ", state.titles), 11,
                    Color.rgb(128, 134, 139), Typeface.NORMAL);
            card.addView(snap, lp(0, dp(6), 0, 0));
        }
        if (!state.lastError.isEmpty()) {
            TextView err = text("上次错误：" + state.lastError, 11, DANGER, Typeface.NORMAL);
            card.addView(err, lp(0, dp(6), 0, 0));
        }

        // 第一行操作:打开/切换 + 关闭(仅运行中)
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actionsLp = lp(0, dp(12), 0, 0);
        card.addView(actions, actionsLp);

        String launchLabel;
        String launchDesc;
        if (state.running) {
            launchLabel = active ? "打开环境" : "切换";
            launchDesc = (active ? "打开环境 " : "切换环境 ") + rec.name;
        } else {
            launchLabel = active ? "打开环境" : "启动 / 切换";
            launchDesc = (active ? "打开环境 " : "启动环境 ") + rec.name;
        }
        Button launch = primaryButton(launchLabel);
        launch.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        launch.setContentDescription(launchDesc);
        launch.setOnClickListener(v -> launchEnv(rec, AuroraEnvStatus.read(getFilesDir(), rec.envId)));
        LinearLayout.LayoutParams launchLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        actions.addView(launch, launchLp);

        if (state.running) {
            Button close = new Button(this);
            close.setAllCaps(false);
            close.setText("关闭");
            close.setContentDescription("关闭环境 " + rec.name);
            close.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            close.setTextColor(DANGER);
            close.setBackground(rounded(CARD, BORDER, 1, 10));
            close.setPadding(dp(14), dp(10), dp(14), dp(10));
            LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            closeLp.leftMargin = dp(10);
            close.setOnClickListener(v -> closeEnv(rec));
            actions.addView(close, closeLp);
        }

        // 第二行操作:编辑 + 删除
        LinearLayout manage = new LinearLayout(this);
        manage.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams manageLp = lp(0, dp(8), 0, 0);
        card.addView(manage, manageLp);

        Button edit = new Button(this);
        edit.setAllCaps(false);
        edit.setText("编辑");
        edit.setContentDescription("编辑环境 " + rec.name);
        edit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        edit.setTextColor(ACCENT);
        edit.setBackground(rounded(CARD, BORDER, 1, 10));
        edit.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout.LayoutParams editLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        edit.setOnClickListener(v -> openEditor(rec));
        manage.addView(edit, editLp);

        Button delete = new Button(this);
        delete.setAllCaps(false);
        delete.setText("删除");
        delete.setContentDescription("删除环境 " + rec.name);
        delete.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        delete.setTextColor(DANGER);
        delete.setBackground(rounded(CARD, BORDER, 1, 10));
        delete.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout.LayoutParams deleteLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        deleteLp.leftMargin = dp(10);
        manage.addView(delete, deleteLp);
        delete.setOnClickListener(
                v -> showDeleteDialog(rec, AuroraEnvStatus.read(getFilesDir(), rec.envId)));
        return card;
    }

    private String profileSummary(JSONObject profile, AuroraProfileStore.EnvRecord rec) {
        try {
            JSONObject persona = profile.optJSONObject("persona");
            if (persona == null) return AuroraProfileStore.templateSubtitle(rec.template);
            JSONObject os = persona.optJSONObject("os");
            JSONObject screen = persona.optJSONObject("screen");
            JSONObject device = persona.optJSONObject("device");
            String osName = os == null ? "" : os.optString("name", "");
            String osVer = os == null ? "" : os.optString("version", "");
            String osPart = (osName + " " + osVer).trim();
            StringBuilder sb = new StringBuilder();
            if (!osPart.isEmpty()) sb.append(osPart);
            if (screen != null) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append(screen.optInt("width", 0))
                        .append("×")
                        .append(screen.optInt("height", 0))
                        .append(" @")
                        .append(AuroraEnvSwitches.formatDecimal(screen.optDouble("dpr", 1.0)))
                        .append("x");
            }
            if (device != null) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append(device.optInt("cpu_cores", 0)).append(" 核 ");
                sb.append(AuroraEnvSwitches.formatDecimal(device.optDouble("memory_gb", 0.0)))
                        .append("GB");
            }
            String tz = persona.optString("timezone", "");
            if (!tz.isEmpty()) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append(tz);
            }
            return sb.length() == 0 ? AuroraProfileStore.templateSubtitle(rec.template) : sb.toString();
        } catch (Exception e) {
            return AuroraProfileStore.templateSubtitle(rec.template);
        }
    }

    // ---------------------------------------------------------------- create dialog

    private void showNewDialog() {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(8), dp(20), dp(4));

        EditText nameInput = new EditText(this);
        nameInput.setHint("环境名称");
        nameInput.setText("我的环境 " + (mStore.list().size() + 1));
        nameInput.setSingleLine(true);
        nameInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        nameInput.setInputType(InputType.TYPE_CLASS_TEXT);
        content.addView(nameInput, lp(0, 0, 0, dp(12)));

        TextView label = text("人格（同时设为默认人格）", 13, TEXT, Typeface.BOLD);
        content.addView(label, lp(0, 0, 0, dp(4)));

        String defaultPersona = mStore.defaultPersona();
        List<RadioButton> radios = new ArrayList<>();
        RadioGroup group = new RadioGroup(this);
        group.setOrientation(RadioGroup.VERTICAL);
        addPersonaOption(group, radios, AuroraProfileStore.PERSONA_PHONE, defaultPersona);
        addPersonaOption(group, radios, AuroraProfileStore.PERSONA_TABLET, defaultPersona);
        addPersonaOption(group, radios, AuroraProfileStore.PERSONA_DESKTOP, defaultPersona);
        content.addView(group);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("新建环境")
                .setView(content)
                .setNegativeButton("取消", null)
                .setPositiveButton("创建", null)
                .create();
        dialog.setOnShowListener(d -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                String name = nameInput.getText().toString();
                String persona = selectedPersona(radios, mStore.defaultPersona());
                String envId = mStore.create(name, persona);
                if (envId == null) {
                    Toast.makeText(this, "创建环境失败，请重试", Toast.LENGTH_SHORT).show();
                    return;
                }
                Log.i(TAG, "dialog created envId=" + envId
                        + " defaultPersona=" + mStore.defaultPersona());
                dialog.dismiss();
                Toast.makeText(this, "已创建环境", Toast.LENGTH_SHORT).show();
                render();
            });
        });
        dialog.show();
    }

    // ---------------------------------------------------------------- editor

    private void openEditor(AuroraProfileStore.EnvRecord rec) {
        JSONObject profile = mStore.profileFor(rec);
        if (profile == null) {
            Log.e(TAG, "edit failed: profile unreadable envId=" + rec.envId);
            Toast.makeText(this, "读取环境配置失败", Toast.LENGTH_SHORT).show();
            return;
        }
        Log.i(TAG, "screen=editor envId=" + rec.envId);
        AuroraEnvEditor editor = new AuroraEnvEditor(this, rec, profile,
                new AuroraEnvEditor.Listener() {
                    @Override
                    public void onSaveRequested(AuroraEnvEditor ed) {
                        saveEditor(ed);
                    }

                    @Override
                    public void onCancelRequested() {
                        Log.i(TAG, "editor cancelled envId=" + rec.envId);
                        mEditing = null;
                        render();
                    }
                });
        mEditing = new EditorState(rec, editor);
        setRoot(editor.createView());
    }

    private void saveEditor(AuroraEnvEditor editor) {
        EditorState editing = mEditing;
        if (editing == null) return;
        String envId = editing.rec.envId;
        JSONObject collected;
        try {
            collected = editor.collectProfile();
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            Log.w(TAG, "save input rejected envId=" + envId + ": " + msg);
            Toast.makeText(this, "无法保存：" + msg, Toast.LENGTH_LONG).show();
            return;
        }
        List<AuroraConsistencyValidator.Violation> violations =
                AuroraConsistencyValidator.validate(collected);
        String errors = AuroraConsistencyValidator.firstErrorBlock(violations);
        if (errors != null) {
            Log.w(TAG, "save consistency rejected envId=" + envId);
            new AlertDialog.Builder(this)
                    .setTitle("无法保存：配置不一致")
                    .setMessage(errors)
                    .setPositiveButton("返回修改", null)
                    .show();
            return;
        }
        List<String> fixes = AuroraConsistencyValidator.sanitize(collected);
        AuroraProfileStore.UpdateResult result =
                mStore.update(envId, editor.editedName(), collected);
        if (!result.ok) {
            Log.e(TAG, "save failed envId=" + envId + ": " + result.error);
            new AlertDialog.Builder(this)
                    .setTitle("保存失败")
                    .setMessage(result.error)
                    .setPositiveButton("知道了", null)
                    .show();
            return;
        }
        for (String fix : fixes) {
            Log.i(TAG, "save sanitized envId=" + envId + " " + fix);
        }
        Log.i(TAG, "editor saved envId=" + envId + " revision=" + result.revision
                + " fixes=" + fixes.size());
        mEditing = null;
        String toast = fixes.isEmpty()
                ? "已保存环境"
                : "已保存环境（自动修正 " + fixes.size() + " 项）";
        Toast.makeText(this, toast, Toast.LENGTH_LONG).show();
        render();
    }

    // ---------------------------------------------------------------- delete

    private void showDeleteDialog(AuroraProfileStore.EnvRecord rec, AuroraEnvStatus.State state) {
        final boolean running = state.running;
        String message = running
                ? "「" + rec.name + "」正在运行，请先在卡片上点「关闭」，等状态变为未运行后再删除。"
                : "确定删除「" + rec.name + "」吗？该环境的 Profile 和本地数据将一并删除，无法恢复。";
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("删除环境")
                .setMessage(message)
                .setNegativeButton("取消", null)
                .setPositiveButton(running ? "知道了" : "确认删除", null)
                .create();
        dialog.setOnShowListener(d -> {
            Button positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            if (running) {
                positive.setOnClickListener(v -> dialog.dismiss());
                return;
            }
            positive.setTextColor(DANGER);
            positive.setOnClickListener(v -> {
                if (mDeletePending) return;
                mDeletePending = true;
                boolean wasActive = rec.envId.equals(mStore.lastActiveEnv());
                dialog.dismiss();
                // 运行中的环境在上面已被拦住(必须先关闭);这里只做本地删除,不再发
                // 旧停止动作或任何旧控制协议。内核侧按 registry 兜底清孤儿,管理台同步清
                // AuroraProfiles/<envId>。
                mDeletePending = false;
                if (mLaunchWatch != null && rec.envId.equals(mWatchingEnvId)) cancelLaunchWatch();
                boolean ok = mStore.delete(rec.envId);
                Log.i(TAG, "delete confirmed envId=" + rec.envId
                        + " wasActive=" + wasActive + " ok=" + ok);
                Toast.makeText(this, ok ? "已删除环境" : "删除失败", Toast.LENGTH_SHORT).show();
                if (mEditing != null && rec.envId.equals(mEditing.rec.envId)) mEditing = null;
                render();
            });
        });
        dialog.show();
    }

    // ---------------------------------------------------------------- open/switch/close

    private boolean launchEnv(AuroraProfileStore.EnvRecord rec, AuroraEnvStatus.State state) {
        String[] switches = mStore.switchesFor(rec);
        if (switches.length == 0) {
            Log.e(TAG, "launch failed: empty switches envId=" + rec.envId);
            Toast.makeText(this, "环境清单生成失败，请检查 Profile", Toast.LENGTH_SHORT).show();
            return false;
        }
        // M2 单 APK / M2b 双槽:按 registry.json 的 slot 写 pending_env_<slot>.json 再唤醒该槽
        // Activity(AuroraEnv0Activity/AuroraEnv1Activity);switchesFor 先落盘
        // AuroraProfiles/<envId>/aurora-env.switches(旧 AuroraEnvs 路径仅迁移前只读兜底)。
        // 不再随唤醒 Intent 携带 aurora.envId / aurora.envSwitches 旧 extras。
        // 切到另一槽只聚焦/唤醒目标槽,不触碰旧槽进程;同槽换环境由内核冷启替换。
        AuroraEnvBridge.Result result = state.running
                ? AuroraEnvBridge.requestFocus(this, rec.envId)
                : AuroraEnvBridge.requestOpen(this, rec.envId, null);
        final String action = state.running ? "focus" : "open";
        if (!result.ok()) {
            Log.e(TAG, "launch failed envId=" + rec.envId + ": " + result.error);
            Toast.makeText(this, "启动失败：" + result.error, Toast.LENGTH_SHORT).show();
            return false;
        }
        // Aurora(0070): 不再在请求发出时就 setLastActive(内核可能还没真正切过去,失败时
        // 管理台会一直显示"上次使用"指向没起来的环境);改为监视目标环境 status 文件,
        // 等内核写 running(updatedAt >= 本次请求时间)后再切 last_active_env。
        long requestedAt = System.currentTimeMillis();
        Log.i(TAG, "env_request sent action=" + action + " envId=" + rec.envId
                + " switches=" + switches.length + " wake=" + result.wakeStarted
                + " slot=" + result.slot);
        if (!result.wakeStarted) {
            Toast.makeText(this, "已登记请求，但无法唤醒浏览器，请稍后重试", Toast.LENGTH_LONG).show();
        } else if (state.running) {
            Toast.makeText(this, "正在切换到「" + rec.name + "」…", Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, "正在打开「" + rec.name + "」…", Toast.LENGTH_SHORT).show();
        }
        watchLaunchResult(rec.envId, rec.name, action, requestedAt);
        render();
        return true;
    }

    private String mWatchingEnvId = "";

    private void cancelLaunchWatch() {
        if (mLaunchWatch != null) {
            mMainHandler.removeCallbacks(mLaunchWatch);
            mLaunchWatch = null;
        }
        mWatchingEnvId = "";
    }

    /**
     * Aurora(0070): 轮询 launchEnv 目标环境的 status 文件直到进入终态:
     *   - running 且 updatedAt >= 请求时间 → setLastActive(envId) + 提示已切换;
     *   - 状态稳定为失败(非 running、带 lastError、updatedAt >= 请求时间且已持续
     *     LAUNCH_FAILURE_GRACE_MS)→ 提示 lastError,不切 last_active_env;
     *   - 超过 LAUNCH_TIMEOUT_MS 仍未就绪 → 提示超时。
     * 新的 launch/close 会取消上一次监视。
     */
    private void watchLaunchResult(
            final String envId, final String name, final String action, final long requestedAt) {
        cancelLaunchWatch();
        mWatchingEnvId = envId;
        final Runnable watch = new Runnable() {
            @Override
            public void run() {
                if (mLaunchWatch != this) return;
                if (isFinishing() || isDestroyed()) {
                    mLaunchWatch = null;
                    mWatchingEnvId = "";
                    return;
                }
                long now = System.currentTimeMillis();
                AuroraEnvStatus.State st = AuroraEnvStatus.read(getFilesDir(), envId);
                boolean fresh = st.updatedAt >= requestedAt;
                if (st.running && fresh) {
                    mLaunchWatch = null;
                    mWatchingEnvId = "";
                    mStore.setLastActive(envId);
                    Log.i(TAG, "env_ready envId=" + envId + " action=" + action
                            + " slot=" + st.slot + " pid=" + st.pid);
                    Toast.makeText(AuroraConsoleActivity.this,
                            "已切换到「" + name + "」", Toast.LENGTH_SHORT).show();
                    render();
                    return;
                }
                if (st.statusKnown && !st.running && fresh && !st.lastError.isEmpty()
                        && now - st.updatedAt >= LAUNCH_FAILURE_GRACE_MS) {
                    mLaunchWatch = null;
                    mWatchingEnvId = "";
                    Log.w(TAG, "env_ready_failed envId=" + envId + " action=" + action
                            + " lastError=" + st.lastError);
                    Toast.makeText(AuroraConsoleActivity.this,
                            "打开「" + name + "」失败：" + st.lastError, Toast.LENGTH_LONG).show();
                    render();
                    return;
                }
                if (now - requestedAt >= LAUNCH_TIMEOUT_MS) {
                    mLaunchWatch = null;
                    mWatchingEnvId = "";
                    Log.w(TAG, "env_wait_timeout envId=" + envId + " action=" + action);
                    Toast.makeText(AuroraConsoleActivity.this,
                            "等待「" + name + "」启动超时，请稍后重试", Toast.LENGTH_LONG).show();
                    render();
                    return;
                }
                mMainHandler.postDelayed(this, LAUNCH_POLL_INTERVAL_MS);
            }
        };
        mLaunchWatch = watch;
        mMainHandler.postDelayed(watch, LAUNCH_POLL_INTERVAL_MS);
    }

    private void closeEnv(AuroraProfileStore.EnvRecord rec) {
        if (mLaunchWatch != null && rec.envId.equals(mWatchingEnvId)) cancelLaunchWatch();
        AuroraEnvBridge.Result result = AuroraEnvBridge.requestClose(this, rec.envId);
        if (!result.ok()) {
            Log.e(TAG, "close failed envId=" + rec.envId + ": " + result.error);
            Toast.makeText(this, "关闭失败：" + result.error, Toast.LENGTH_SHORT).show();
            return;
        }
        Log.i(TAG, "close requested envId=" + rec.envId + " slot=" + result.slot
                + " wake=" + result.wakeStarted);
        if (!result.wakeStarted) {
            Toast.makeText(this, "已登记关闭请求，等待内核处理", Toast.LENGTH_LONG).show();
        } else {
            Toast.makeText(this, "正在关闭「" + rec.name + "」…", Toast.LENGTH_SHORT).show();
        }
    }

    // ---------------------------------------------------------------- ui helpers

    private void addPersonaOption(
            RadioGroup group,
            List<RadioButton> radios,
            String persona,
            String defaultPersona) {
        RadioButton radio = new RadioButton(this);
        radio.setTag(persona);
        radio.setText(AuroraProfileStore.personaTitle(persona));
        radio.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        radio.setTextColor(TEXT);
        radio.setPadding(dp(4), dp(8), dp(4), dp(8));
        // 先加入 RadioGroup 再设 checked:确保 RadioGroup 记录 mCheckedId,
        // 之后切换选项时能正确互斥取消默认项。
        radio.setId(View.generateViewId());
        group.addView(radio, new RadioGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (persona.equals(defaultPersona)) radio.setChecked(true);
        radios.add(radio);
    }

    private String selectedPersona(List<RadioButton> radios, String fallback) {
        for (RadioButton radio : radios) {
            if (radio.isChecked()) return String.valueOf(radio.getTag());
        }
        return fallback;
    }

    private TextView text(String value, int sp, int color, int style) {
        TextView tv = new TextView(this);
        tv.setText(value);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        tv.setTypeface(Typeface.DEFAULT, style);
        return tv;
    }

    private Button primaryButton(String label) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(label);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        button.setTextColor(Color.WHITE);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setBackground(rounded(ACCENT, Color.TRANSPARENT, 0, 10));
        button.setPadding(dp(16), dp(12), dp(16), dp(12));
        button.setMinHeight(dp(46));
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
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }
}

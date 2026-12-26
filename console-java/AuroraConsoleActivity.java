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
 * 功能:
 *   - 首次启动(无任何环境)显示引导,创建第一个环境并选择/记住默认人格;
 *   - 环境列表:新建(模板+人格)、启动/切换、删除(带确认);
 *   - 数据存储与外部 Console 兼容(profiles/<envId>.json + AuroraEnvs/registry.json
 *     + AuroraEnvs/<envId>/aurora-env.switches),不落盘代理凭据。
 */
public class AuroraConsoleActivity extends Activity {
    private static final String TAG = "AuroraConsole";
    private static final String CHROME_ACTIVITY =
            "org.chromium.chrome.browser.ChromeTabbedActivity";
    private static final String ACTION_STOP_ENV = "org.aurora.action.STOP_ENV";
    private static final String EXTRA_ENV_ID = "aurora.envId";
    private static final String EXTRA_ENV_SWITCHES = "aurora.envSwitches";

    private static final int BG = Color.rgb(248, 249, 250);
    private static final int CARD = Color.WHITE;
    private static final int TEXT = Color.rgb(32, 33, 36);
    private static final int MUTED = Color.rgb(95, 99, 104);
    private static final int ACCENT = Color.rgb(26, 115, 232);
    private static final int DANGER = Color.rgb(217, 48, 37);
    private static final int BORDER = Color.rgb(218, 220, 224);

    // 删除当前环境时先发 STOP_ENV，等内核异步刷完 cookie 并退出进程后再删文件。
    private static final long ACTIVE_DELETE_SETTLE_MS = 2500L;

    private AuroraProfileStore mStore;
    private boolean mDeletePending;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mStore = new AuroraProfileStore(this);
        Log.i(TAG, "onCreate pkg=" + getPackageName());
        render();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        render();
    }

    private void render() {
        List<AuroraProfileStore.EnvRecord> records = mStore.list();
        if (records.isEmpty()) {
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
            AuroraProfileStore.EnvRecord created = mStore.find(envId);
            if (created != null) launchEnv(created);
            render();
        });
        root.addView(create, lp(0, 0, 0, dp(12)));

        TextView footer = text("数据仅保存在本机；每个环境使用独立的 Profile 目录。", 12, MUTED,
                Typeface.NORMAL);
        footer.setGravity(Gravity.CENTER_HORIZONTAL);
        root.addView(footer);

        setRoot(root);
    }

    // ---------------------------------------------------------------- env list

    private void showEnvList(List<AuroraProfileStore.EnvRecord> records) {
        String lastActive = mStore.lastActiveEnv();
        Log.i(TAG, "screen=env_list envCount=" + records.size()
                + " lastActive=" + lastActive + " defaultPersona=" + mStore.defaultPersona());
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(36), dp(20), dp(32));

        TextView title = text("Aurora 环境", 26, TEXT, Typeface.BOLD);
        root.addView(title);

        TextView lead = text("每个环境独立存储与网络出口，切换时自动重启浏览器。", 14, MUTED,
                Typeface.NORMAL);
        lead.setLineSpacing(dp(2), 1f);
        root.addView(lead, lp(0, dp(6), 0, dp(18)));

        Button newBtn = primaryButton("＋ 新建环境");
        newBtn.setOnClickListener(v -> showNewDialog());
        root.addView(newBtn, lp(0, 0, 0, dp(12)));

        TextView defaultInfo = text(
                "默认人格：" + AuroraProfileStore.personaTitle(mStore.defaultPersona())
                        + "（新建时可更改）",
                12, MUTED, Typeface.NORMAL);
        root.addView(defaultInfo, lp(0, 0, 0, dp(16)));

        for (AuroraProfileStore.EnvRecord rec : records) {
            boolean active = rec.envId.equals(lastActive);
            root.addView(buildEnvCard(rec, active),
                    lp(0, 0, 0, dp(12)));
        }

        TextView footer = text("删除环境会同时清除该环境的 Profile 与本地数据，操作不可恢复。", 12,
                MUTED, Typeface.NORMAL);
        footer.setGravity(Gravity.CENTER_HORIZONTAL);
        footer.setPadding(0, dp(8), 0, 0);
        root.addView(footer);

        setRoot(root);
    }

    private View buildEnvCard(AuroraProfileStore.EnvRecord rec, boolean active) {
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
        card.addView(idView, lp(0, 0, 0, dp(12)));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Button launch = primaryButton(active ? "打开环境" : "启动 / 切换");
        launch.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        launch.setContentDescription((active ? "打开环境 " : "启动环境 ") + rec.name);
        launch.setOnClickListener(v -> launchEnv(rec));
        LinearLayout.LayoutParams launchLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        actions.addView(launch, launchLp);

        Button delete = new Button(this);
        delete.setAllCaps(false);
        delete.setText("删除");
        delete.setContentDescription("删除环境 " + rec.name);
        delete.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        delete.setTextColor(DANGER);
        delete.setBackground(rounded(CARD, BORDER, 1, 10));
        LinearLayout.LayoutParams deleteLp =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        deleteLp.leftMargin = dp(10);
        delete.setOnClickListener(v -> showDeleteDialog(rec));
        actions.addView(delete, deleteLp);

        card.addView(actions);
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

    // ---------------------------------------------------------------- delete

    private void showDeleteDialog(AuroraProfileStore.EnvRecord rec) {
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("删除环境")
                .setMessage("确定删除「" + rec.name + "」吗？该环境的 Profile 和本地数据将一并删除，无法恢复。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认删除", null)
                .create();
        dialog.setOnShowListener(d -> {
            Button positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            positive.setTextColor(DANGER);
            positive.setOnClickListener(v -> {
                if (mDeletePending) return;
                mDeletePending = true;
                boolean wasActive = rec.envId.equals(mStore.lastActiveEnv());
                if (wasActive) stopChromeProcess();
                dialog.dismiss();
                Runnable finishDelete = () -> {
                    mDeletePending = false;
                    boolean ok = mStore.delete(rec.envId);
                    Log.i(TAG, "delete confirmed envId=" + rec.envId
                            + " wasActive=" + wasActive + " ok=" + ok);
                    Toast.makeText(this, ok ? "已删除环境" : "删除失败", Toast.LENGTH_SHORT).show();
                    render();
                };
                if (wasActive) {
                    Toast.makeText(this, "正在停止并删除「" + rec.name + "」…", Toast.LENGTH_SHORT)
                            .show();
                    new Handler(Looper.getMainLooper())
                            .postDelayed(finishDelete, ACTIVE_DELETE_SETTLE_MS);
                } else {
                    finishDelete.run();
                }
            });
        });
        dialog.show();
    }

    // ---------------------------------------------------------------- launch/stop

    private boolean launchEnv(AuroraProfileStore.EnvRecord rec) {
        String[] switches = mStore.switchesFor(rec);
        if (switches.length == 0) {
            Log.e(TAG, "launch failed: empty switches envId=" + rec.envId);
            Toast.makeText(this, "环境清单生成失败，请检查 Profile", Toast.LENGTH_SHORT).show();
            return false;
        }
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setClassName(getPackageName(), CHROME_ACTIVITY);
        intent.putExtra(EXTRA_ENV_ID, rec.envId);
        // 代理凭据永不在此处注入/落盘;落盘清单自身不带 userinfo。
        intent.putExtra(EXTRA_ENV_SWITCHES, switches);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(intent);
            mStore.setLastActive(rec.envId);
            Log.i(TAG, "launch envId=" + rec.envId + " switches=" + switches.length
                    + " active=" + rec.envId);
            Toast.makeText(this, "正在打开「" + rec.name + "」…", Toast.LENGTH_SHORT).show();
            return true;
        } catch (Exception e) {
            Log.e(TAG, "launch failed envId=" + rec.envId + ": " + e.getMessage());
            Toast.makeText(this, "启动浏览器失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
            return false;
        }
    }

    private void stopChromeProcess() {
        Intent stop = new Intent(ACTION_STOP_ENV);
        stop.setClassName(getPackageName(), CHROME_ACTIVITY);
        stop.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(stop);
            Log.i(TAG, "stop chrome requested");
        } catch (Exception e) {
            Log.w(TAG, "stop chrome failed: " + e.getMessage());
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

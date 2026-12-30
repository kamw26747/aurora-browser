#!/usr/bin/env bash
# Aurora Console UI 审计冒烟断言(第一/二批),纯宿主侧、不需要设备/模拟器。
#
# 用法:
#   bash tools/console-smoke/console_ui_audit_asserts.sh
#   REPO=/path/to/aurora-browser bash tools/console-smoke/console_ui_audit_asserts.sh
#   OUT=/tmp/aurora-out bash tools/console-smoke/console_ui_audit_asserts.sh
#
# 断言对象是 console-java/ 源码里真实存在的界面文本与实现标记(锚点):
#   1) 字段注册表驱动编辑器(AuroraFieldSpecs -> AuroraEnvEditor)
#   2) 覆盖 / 模板默认 badge、单字段「恢复默认」、整页「重置为模板」
#   3) accept_language 只读派生、color_depth 只读、未生效字段灰显并注明原因
#   4) 列表搜索 / 筛选 chips / 从模板或空白新建 / 另存为模板
#   5) 编辑器打开期间不重绘根视图(丢数据 bug 修复)、R5 重算 accept_language
# 输出风格与 tools/console-smoke/export_package_smoke.py 一致:PASS / FAIL 逐条 +
# 汇总 `ASSERTIONS pass=N fail=M`;有失败时退出码 1。
set -uo pipefail

REPO="${REPO:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}"
OUT="${OUT:-/tmp/aurora-out}"
EVID="$OUT/console-ui-audit"
mkdir -p "$EVID" 2>/dev/null || true
ASSERTIONS_FILE="$EVID/assertions.txt"
: > "$ASSERTIONS_FILE" 2>/dev/null || true

pass=0
fail=0

emit() {
  echo "$1"
  printf '%s\n' "$1" >> "$ASSERTIONS_FILE" 2>/dev/null || true
}
ok() { pass=$((pass + 1)); emit "PASS $1"; }
bad() { fail=$((fail + 1)); emit "FAIL $1 :: $2"; }

require_file() {
  local label="$1" file="$2"
  if [ -f "$REPO/$file" ]; then ok "$label"; else bad "$label" "missing file $file"; fi
}

# require_anchors <label> <file> <literal> [<literal> ...]
require_anchors() {
  local label="$1" file="$2"
  shift 2
  if [ ! -f "$REPO/$file" ]; then bad "$label" "missing file $file"; return; fi
  local missing="" a
  for a in "$@"; do
    if ! grep -Fq -- "$a" "$REPO/$file"; then missing="$missing [$a]"; fi
  done
  if [ -z "$missing" ]; then ok "$label"; else bad "$label" "missing$missing in $file"; fi
}

# require_regex <label> <file> <extended-regex>
require_regex() {
  local label="$1" file="$2" re="$3"
  if [ -f "$REPO/$file" ] && grep -Eq -- "$re" "$REPO/$file"; then
    ok "$label"
  else
    bad "$label" "missing /$re/ in $file"
  fi
}

F_SPECS="console-java/AuroraFieldSpecs.java"
F_ENV_JAVA="console-java/AuroraEnvSwitches.java"
F_ENV_KT="console/app/src/main/java/com/aurora/console/env/EnvSwitches.kt"
F_EDITOR="console-java/AuroraEnvEditor.java"
F_KERNELS="kernel/patches/0099-aurora-kernel-locale-calendar.patch"
F_KERNEL100="kernel/patches/0100-aurora-kernel-locale-numbering-system.patch"
F_KERNEL101="kernel/patches/0101-aurora-kernel-locale-hour-cycle.patch"
F_KERNEL102="kernel/patches/0102-aurora-kernel-fonts-profile.patch"
F_KERNEL103="kernel/patches/0103-aurora-kernel-webgl-params.patch"
F_ACT="console-java/AuroraConsoleActivity.java"
F_STORE="console-java/AuroraProfileStore.java"
F_VALID="console-java/AuroraConsistencyValidator.java"
F_GN="scripts/gn_gen.sh"
F_FIELDCHECK="tools/console-smoke/FieldSpecCheck.java"

emit "== Console UI audit asserts (repo=$REPO) =="

# ---------------------------------------------------------------- 源码存在
require_file "sources: AuroraFieldSpecs.java" "$F_SPECS"
require_file "sources: AuroraEnvEditor.java" "$F_EDITOR"
require_file "sources: AuroraConsoleActivity.java" "$F_ACT"
require_file "sources: AuroraProfileStore.java" "$F_STORE"
require_file "sources: AuroraConsistencyValidator.java" "$F_VALID"
require_file "sources: FieldSpecCheck.java" "$F_FIELDCHECK"

# ---------------------------------------------------------------- 字段注册表
require_anchors "registry: sections()/allSpecs()/specByPath()/supportNote()" "$F_SPECS" \
  'static List<Section> sections()' \
  'static List<Spec> allSpecs()' \
  'static Spec specByPath(String path)' \
  'static String supportNote(Spec s)' \
  'static String deriveAcceptLanguage('

# 现有 test-android.yml 151 条断言依赖的锚点文案必须保持逐字不变。
require_anchors "registry: 151 条冒烟依赖的锚点文案未漂移" "$F_SPECS" \
  'DESC_NAME = "环境名称";' \
  'DESC_SCREEN_WIDTH = "屏幕宽度";' \
  'DESC_SAVE = "保存环境";' \
  'DESC_CANCEL = "取消编辑";' \
  'DESC_VALIDATION = "一致性检查";' \
  'LABEL_CANVAS = "Canvas 2D 噪声";' \
  'DESC_CANVAS = "Canvas 噪声";'

require_anchors "editor: 视图由注册表 sections() 驱动生成" "$F_EDITOR" \
  'for (AuroraFieldSpecs.Section section : AuroraFieldSpecs.sections())' \
  'for (AuroraFieldSpecs.Spec spec : section.specs)'

# ---------------------------------------------------------------- badge / 恢复 / 重置
require_anchors "editor: 覆盖 / 模板默认 badge" "$F_EDITOR" \
  'ui.badge.setText(overridden ? "已覆盖" : "模板默认")' \
  '"字段状态 " + spec.desc + (overridden ? " 已覆盖" : " 模板默认")'

require_anchors "editor: 顶部覆盖统计(模板 + 已覆盖 N 项)" "$F_EDITOR" \
  'mCoveredView.setContentDescription("覆盖统计")' \
  '"模板：" + tpl + " · 已覆盖 " + n + " 项"'

require_anchors "editor: 单字段恢复默认" "$F_EDITOR" \
  'miniButton("恢复默认", "恢复默认 " + spec.desc)' \
  'restore.setOnClickListener(v -> restoreField(ui))' \
  'private void restoreField(FieldUi ui)'

require_anchors "editor: 整页重置为模板(跳过未生效字段)" "$F_EDITOR" \
  'neutralButton("重置为模板", "重置为模板")' \
  'reset.setOnClickListener(v -> resetToTemplate())' \
  'private void resetToTemplate()'

require_anchors "editor: 语言列表显示值 JSONArray→逗号拼接(displayValue)" "$F_EDITOR" \
  'if (v instanceof JSONArray)' \
  "if (sb.length() > 0) sb.append(',');" \
  'String item = arr.optString(i, "").trim();'

require_anchors "editor: 覆盖判定默认值按展示串比较(与输入框回读一致)" "$F_EDITOR" \
  'ui.spec, displayValue(ui.spec, defaultValue(ui.spec)));'

require_anchors "registry: 布尔覆盖判定同时识别 Boolean 与展示串 true/false" "$F_SPECS" \
  'if (spec.kind == Kind.BOOL) return String.valueOf(Boolean.parseBoolean(String.valueOf(value)));'

# ---------------------------------------------------------------- 只读 / 灰显
require_anchors "registry: accept_language 为 DERIVED 只读派生" "$F_SPECS" \
  'derived("persona.accept_language",' \
  'enum Kind { TEXT, INT, DECIMAL, RADIO, BOOL, DERIVED, STORED }'

require_anchors "editor: accept_language 只读框 + 实时重算" "$F_EDITOR" \
  'private void addDerivedField(LinearLayout root, FieldUi ui)' \
  'private void updateDerived()' \
  'String derived = AuroraFieldSpecs.deriveAcceptLanguage(langs);' \
  'acc.valueView.setText(derived.isEmpty() ? "（语言列表为空）" : derived);'

require_anchors "registry/editor: color_depth 为可编辑 radioInt(0098)" "$F_SPECS" \
  'radioInt("persona.screen.color_depth",'
require_anchors "editor: Integer radio 落盘为 JSON 整数(0098)" "$F_EDITOR" \
  'if (spec.input == AuroraFieldSpecs.Input.INTEGER) {' \
  'AuroraFieldSpecs.putPath(profile, path, parseInt(spec.desc, value));'
require_anchors "registry/editor: calendar 为可编辑 KERNEL radio(0099)" "$F_SPECS" \
  'radio("persona.locale.calendar", "日历系统 locale.calendar", "日历系统",'
require_anchors "kernel switch: JS 默认 locale 加 -u-ca- 扩展(0099)" "$F_KERNELS" \
  '-ca-' \
  'kFingerprintLocaleCalendar'
require_anchors "registry/editor: numbering_system 为可编辑 KERNEL radio(0100)" "$F_SPECS" \
  'radio("persona.locale.numbering_system", "数字系统 locale.numbering_system",'
require_anchors "kernel switch: JS 默认 locale 加 -u-nu- 扩展(0100)" "$F_KERNEL100" \
  '-nu-' \
  'kFingerprintLocaleNumberingSystem'
require_anchors "registry/editor: hour_cycle 为可编辑 KERNEL radio(0101)" "$F_SPECS" \
  'radio("persona.locale.hour_cycle", "小时制", "小时制", new String[] {"h23", "h12"},'
require_anchors "kernel switch: JS 默认 locale 加 -u-hc- 扩展(0101)" "$F_KERNEL101" \
  '-hc-' \
  'kFingerprintLocaleHourCycle'
require_anchors "registry/editor: fonts.profile 为可编辑 KERNEL 文本(0102)" "$F_SPECS" \
  'text("persona.fonts.profile", "字体配置 fonts.profile", "字体配置",' \
  '0102 已生效:Console 下发 --fingerprint-fonts-profile' \
  '未识别取值回落旧的平台过滤'
require_anchors "kernel switch: fonts.profile 选字体集(0102)" "$F_KERNEL102" \
  'kFingerprintFontsProfile' \
  'GetFingerprintFontProfile' \
  'IsSamsungVendorFontFamily'
require_anchors "console: Java/Kotlin 恒下发 --fingerprint-fonts-profile 并校验格式(0102)" "$F_ENV_JAVA" \
  '--fingerprint-fonts-profile=' \
  'static String fontsProfileOf(JSONObject fonts)'
require_anchors "console(kotlin): fonts.profile 映射开关(0102)" "$F_ENV_KT" \
  '--fingerprint-fonts-profile=' \
  'fun fontProfileOf(raw: String): String'
require_anchors "registry/editor: webgl spoof_params 为可编辑 KERNEL 布尔(0103)" "$F_SPECS" \
  'bool("noise.webgl.spoof_params",' \
  '--fingerprint-webgl-params'
require_anchors "kernel switch: --fingerprint-webgl-params 合成池外 getParameter(0103)" "$F_KERNEL103" \
  'kFingerprintWebglParams' \
  'SpoofWebGLParameter' \
  'TryGetWebGLParamsInteger' \
  'WebGLFingerprintContext'
require_anchors "editor: DERIVED/STORED 不走可编辑控件" "$F_EDITOR" \
  '&& spec.kind != AuroraFieldSpecs.Kind.STORED' \
  '&& spec.kind != AuroraFieldSpecs.Kind.DERIVED' \
  'private TextView readOnlyValueView(AuroraFieldSpecs.Spec spec, String value)'

require_anchors "registry: 未生效字段原因文案(NO_KERNEL/ENUM_ONLY/STORED_ONLY)" "$F_SPECS" \
  '未生效（已禁用）：内核当前版本无该实现/参数，仅保留原值以兼容旧配置。' \
  '仅枚举：内核按 seed 从静态池选取，此项仅用于记录/展示，不参与实际渲染。' \
  '仅记录：内核当前版本未消费该字段，修改不会改变实际指纹，仅保留原值以兼容旧配置。'

require_anchors "editor: 未生效字段灰显并挂原因说明" "$F_EDITOR" \
  'String note = AuroraFieldSpecs.supportNote(spec);' \
  'if (spec.support != AuroraFieldSpecs.Support.KERNEL) color = DISABLED_TEXT;' \
  'box.setEnabled(editable);'

require_anchors "registry: 媒体设备仅枚举/不注入假设备说明" "$F_SPECS" \
  '仅枚举，虚拟流属 M2' \
  '不会注入假设备'

# ---------------------------------------------------------------- 列表: 搜索 / 筛选
require_anchors "list: 搜索框与匹配维度提示" "$F_ACT" \
  'search.setHint("搜索环境（名称 / ID / 系统 / 机型 / 时区）");' \
  'search.setContentDescription("搜索环境");'

require_anchors "list: 筛选 chips(全部/手机/平板/桌面/运行中)" "$F_ACT" \
  '{"all", "全部"}' \
  '{"phone", "手机"}' \
  '{"tablet", "平板"}' \
  '{"desktop", "桌面"}' \
  '{"running", "运行中"}' \
  'chip.setContentDescription("筛选 " + filters[i][1]);'

require_anchors "list: 无匹配空态文案" "$F_ACT" \
  '没有匹配的环境，试试清空搜索或切回「全部」。' \
  'empty.setContentDescription("无匹配环境");'

# ---------------------------------------------------------------- 新建: 模板 / 空白
require_anchors "list: ＋ 新建环境入口" "$F_ACT" \
  'primaryButton("＋ 新建环境")'

require_anchors "new: 从模板或空白新建入口" "$F_ACT" \
  'templateBtn.setText("从模板或空白新建…");' \
  '.setTitle("从模板新建环境")'

require_anchors "new: 空白起点(手机骨架/噪声全关/媒体归零/直连)" "$F_ACT" \
  '空白（无指纹噪声）' \
  '已创建空白起点环境'

require_anchors "new: 自定义模板选项与会话" "$F_ACT" \
  '自定义模板：" + tplName' \
  '已从自定义模板创建环境'

# ---------------------------------------------------------------- 另存为模板
require_anchors "editor: 另存为模板按钮与入口" "$F_EDITOR" \
  'neutralButton("另存为模板", "另存为模板")'
require_anchors "list: 另存为模板对话框" "$F_ACT" \
  '.setTitle("另存为模板")' \
  '把当前表单内容保存为自定义模板（不含环境 ID / 名称 / 槽位等实例字段）。' \
  '.setPositiveButton("保存模板", null)' \
  'nameInput.setHint("模板名称（同名覆盖）");' \
  '"已保存模板：" + tplName'

require_anchors "store: 自定义模板读写(templates.json)" "$F_STORE" \
  'File customTemplatesFile()' \
  '"templates.json"' \
  'synchronized JSONArray customTemplates()' \
  'synchronized String saveCustomTemplate(String rawName, String persona, JSONObject profile)' \
  'synchronized String createFromTemplate('

require_anchors "list/editor: 另存为模板走 collect -> Store.saveCustomTemplate" "$F_ACT" \
  'mStore.saveCustomTemplate(tplName, persona, collected)'

# ---------------------------------------------------------------- 丢数据修复
require_anchors "fix: 编辑器打开期间不重绘根视图" "$F_ACT" \
  'private void renderUnlessEditing(String reason)' \
  'if (mEditing != null) {' \
  'Log.i(TAG, "render skipped: editor active envId=" + mEditing.rec.envId' \
  'renderUnlessEditing("launch-request")' \
  'renderUnlessEditing("launch-ready")' \
  'renderUnlessEditing("launch-failed")' \
  'renderUnlessEditing("launch-timeout")'

# 列表状态轮询也只在没有打开编辑器时刷新。
require_regex "fix: 状态轮询在编辑器打开时跳过刷新" "$F_ACT" \
  'if \(mEditing == null\) \{'

# ---------------------------------------------------------------- R5 重算 accept_language
require_anchors "validator: R5 语言对齐后按 0027 重算 accept_language" "$F_VALID" \
  'putQuiet(persona, "accept_language",' \
  'AuroraFieldSpecs.deriveAcceptLanguage(fixedLangs));'

# ---------------------------------------------------------------- 构建接线
require_anchors "build: gn_gen.sh 白名单包含 AuroraFieldSpecs.java" "$F_GN" \
  'AuroraFieldSpecs.java'

# ---------------------------------------------------------------- 汇总
emit "ASSERTIONS pass=$pass fail=$fail"
if [ "$fail" != "0" ]; then
  emit "CONSOLE UI AUDIT RESULT: FAILED ($fail assertion(s) failed)"
  exit 1
fi
emit "CONSOLE UI AUDIT RESULT: ALL ASSERTIONS PASSED (pass=$pass)"
exit 0

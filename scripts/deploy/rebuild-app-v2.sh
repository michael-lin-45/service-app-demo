#!/usr/bin/env bash
# /opt/bank/rebuild-app-v2.sh — 只重编译**主应用**并替换 jar + 重启 bank-app
#
# ── 为什么需要 v2（v1 = /opt/bank/rebuild-app.sh 的缺陷）─────────────────────
#   pom 把构建输出改到 tmp/test/maven-targets/<module>/target-<时间戳>/，
#   而 v1 用 `ls -dt "$SRC"/target*/mobile-ai-demo-*.jar` ⇒ 只会命中 0914 遗留的
#   **旧布局**目录，于是把一个新构建**静默降级**成陈旧 jar。redeploy.sh v3.2 的
#   注释里已记录同款事故：「0915 实测：把 12:06 的新 app jar 降级成 0914 的旧 jar」。
#   v1 的兜底 `find "$SRC" -maxdepth 2` 也够不到真实输出路径（depth=4）⇒ 兜底同样失效。
#   ⇒ v2 采用与 redeploy.sh v3.2 **逐字相同**的 find_jar()：只在真实输出根按 mtime
#     取最新；找不到就大声告警并退回全树搜索，**绝不静默用旧构建**。
#   另：v2 在换 jar 前后都打 sha256，若新旧一致会 WARN（防"改了没生效"被静默吞掉）。
#
# ── 与 redeploy.sh 的分工 ──────────────────────────────────────────────────
#   redeploy.sh = 全套（git pull + build app + build obs + schema 迁移 + restart）。
#   v2          = **只改主应用**（如 application.yml 的模型名/开关）时用：
#                 不构建 obs、不动 obs jar、**不跑 schema 迁移** ⇒ 避免为一行配置
#                 触发 obs-backend 停服 + 435MB 库备份 + 迁移这类重动作。
#
# 用法: sudo bash /opt/bank/rebuild-app-v2.sh [--no-restart]
set -euo pipefail
SRC=/opt/bank/src/mobile-ai-bank-demo
A=/opt/bank/app/mobile-ai-demo.jar
SKIP="-Dmaven.test.skip=true"
DO_RESTART=1
[ "${1:-}" = "--no-restart" ] && DO_RESTART=0

[ -f /root/.m2/settings.xml ] || { mkdir -p /root/.m2; cp -f /home/appuser/.m2/settings.xml /root/.m2/settings.xml; }

# ── 与 redeploy.sh v3.2 同款（勿"优化"成 ls -dt target*/）──────────────────
find_jar() {   # $1 = find 的 -name 模式；stdout = 最新 jar 路径（可能为空）
  local out
  out=$(find "$SRC/tmp/test/maven-targets" -type f -name "$1" ! -name '*.original' \
             -printf '%T@\t%p\n' 2>/dev/null | sort -rn | head -1 | cut -f2-)
  if [ -z "$out" ]; then
    echo "  WARN 在 $SRC/tmp/test/maven-targets 未找到 $1，退回全树搜索（可能命中旧布局残留！）" >&2
    out=$(find "$SRC" -type f -name "$1" ! -name '*.original' \
               -printf '%T@\t%p\n' 2>/dev/null | sort -rn | head -1 | cut -f2-)
  fi
  printf '%s' "$out"
}

echo "=== [1/6] 构建前事实（可追溯） ==="
cd "$SRC"
git log -1 --format='  HEAD = %h %ad %s' --date=iso
echo "  git status 非空行数 = $(git status --porcelain | wc -l)"
echo "  --- 源码 application.yml 的 model 行 ---"
grep -nE '^\s*model:' src/main/resources/application.yml | sed 's/^/    /'
OLDSUM="<无 jar>"
[ -f "$A" ] && { echo "  --- 现存 jar ---"; ls -l --time-style=full-iso "$A"; \
                 OLDSUM=$(sha256sum "$A" | cut -c1-16); echo "  旧 jar sha256(16) = $OLDSUM"; }

echo "=== [2/6] 源码树属主修正（mvn 需写 target*） ==="
chown -R root:root "$SRC" 2>/dev/null || true

echo "=== [3/6] 依赖模块 install（仅当存在） ==="
if [ -d "$SRC/mobile-bank-memory-starter" ]; then
  cd "$SRC/mobile-bank-memory-starter"; mvn $SKIP install
else
  echo "  <无 mobile-bank-memory-starter，跳过>"
fi

echo "=== [4/6] 构建主应用 ==="
cd "$SRC"; mvn $SKIP clean package
J=$(find_jar 'mobile-ai-demo-*.jar')
[ -n "$J" ] || { echo "ERR: app jar missing（真实输出根与全树都没找到）"; exit 3; }
echo "  新构建产物 = $J"
ls -l --time-style=full-iso "$J"
NEWSUM=$(sha256sum "$J" | cut -c1-16)
echo "  新 jar sha256(16) = $NEWSUM"
if [ "$NEWSUM" = "$OLDSUM" ]; then
  echo "  ★ WARN 新旧 jar 内容完全相同 —— 源码改动可能没进构建，务必核对！"
fi
# 反陈旧闸门：产物 mtime 必须晚于源码 application.yml 的 mtime
if [ "$J" -ot "$SRC/src/main/resources/application.yml" ]; then
  echo "  ★ ERR 构建产物比 application.yml 还旧 ⇒ 用的是陈旧构建，拒绝部署"; exit 4
fi

echo "=== [4.5/6] 脚本根目录 + 技能目录 + 风险库就位（jar 旁必须有 scripts/ 与 skills/） ==="
# 为什么要在产物目录建软链（0916）：
#   `ScriptProcessSupport.resolveProjectRoot()` 的第三优先级是「jar 所在目录及其祖先」，
#   而云端 systemd 是 WorkingDirectory=/opt/bank/app ⇒ jar 就在 /opt/bank/app，
#   但源码树与产物目录分离（scripts/ 只在 $SRC 下）⇒ 不建软链就解析不到。
#   指向 src 树而非拷一份：`git pull` 后脚本自动最新，避免"两份脚本漂移"。
#   `resolveUnderScripts()` 的逃逸检查仍会通过 —— scripts 根与 resolved 文件的
#   `toRealPath()` 都落在同一个真实目录下（已核对该实现）。
#
# 为什么 skills/ 同样要软链（0916 实测，与 scripts 同源的第二个受害者）：
#   以下 4 处都拿**裸相对路径**去解析（相对 JVM 的 user.dir，云端 = /opt/bank/app）：
#     1) WealthRecommendGraphConfig.SKILL_PATH = "skills/wealth/domain/wealth-recommend/SKILL.md"
#        （→ SkillParamParser.parse(Path.of(SKILL_PATH))，失败即 paramDefs 为空）
#     2) WealthPurchaseGraphConfig.SKILLS_DIRECTORY = "skills/wealth/FUND_PURCHASE"
#        （→ ReactAgent .projectSkillsDirectory(...)）
#     3) application.yml:392  directory: skills/bill
#     4) application.yml:438  directory: skills/wealth/domain
#   缺软链的实测后果（修复前 14 次启动）：`SkillParamParser Failed to read` ×14、
#   `[WealthRecommendGraph] No params parsed from SKILL.md!` ×14、`Loaded N param defs` **0 次**
#   ⇒ 理财推荐无法按 SKILL.md 追问 riskLevel/investGoal（功能静默残废，不报错）。
#   补链后：`Loaded 2 param defs from SKILL.md: [riskLevel, investGoal]`，链路实测通过。
#   注：本次未改 Java/yml（保持最小改动面），软链一处即覆盖上述 4 个使用点。
APP_DIR=$(dirname "$A")
SRC_SCRIPTS="$SRC/scripts"
SRC_SKILLS="$SRC/skills"
if [ -d "$SRC_SCRIPTS" ]; then
  if [ -L "$APP_DIR/scripts" ]; then
    echo "  已存在软链：$APP_DIR/scripts -> $(readlink "$APP_DIR/scripts")"
  elif [ -d "$APP_DIR/scripts" ]; then
    echo "  WARN $APP_DIR/scripts 是实体目录（非软链）——保留不动，但脚本可能不是最新"
  else
    ln -s "$SRC_SCRIPTS" "$APP_DIR/scripts"
    echo "  已创建软链：$APP_DIR/scripts -> $SRC_SCRIPTS"
  fi
  if [ -f "$APP_DIR/scripts/wealth/FUND_PURCHASE/fund_purchase.py" ]; then
    echo "  OK fund_purchase.py 可达"
  else
    echo "  ★ ERR fund_purchase.py 不可达 ⇒ 理财购买/风险评估仍会失败"
  fi
else
  echo "  ★ WARN 源码树缺少 $SRC_SCRIPTS（预期之外，请检查 git pull）"
fi
# ── skills/ 软链（同上理由；上面注释里的 4 个裸相对路径使用点共用）──────
if [ -d "$SRC_SKILLS" ]; then
  if [ -L "$APP_DIR/skills" ]; then
    echo "  已存在软链：$APP_DIR/skills -> $(readlink "$APP_DIR/skills")"
  elif [ -d "$APP_DIR/skills" ]; then
    echo "  WARN $APP_DIR/skills 是实体目录（非软链）——保留不动，但技能内容可能不是最新"
  else
    ln -s "$SRC_SKILLS" "$APP_DIR/skills"
    echo "  已创建软链：$APP_DIR/skills -> $SRC_SKILLS"
  fi
  # 两个代表性 SKILL.md：理财推荐的参数定义源 + 理财购买的子技能
  for probe in "wealth/domain/wealth-recommend/SKILL.md" "wealth/FUND_PURCHASE/assembly/SKILL.md"; do
    if [ -f "$APP_DIR/skills/$probe" ]; then
      echo "  OK skills/$probe 可达"
    else
      echo "  ★ ERR skills/$probe 不可达 ⇒ 理财推荐参数解析/理财购买子技能可能失效"
    fi
  done
else
  echo "  ★ WARN 源码树缺少 $SRC_SKILLS（预期之外，请检查 git pull）"
fi
# Python 解释器（`resolvePythonInterpreter()` 按 python3 → python 取第一个可用者）
echo "  解释器候选：python3=$(command -v python3 || echo '缺')  python=$(command -v python || echo '缺')"
# 风险库：缺表与缺文件在 SQLite 下都表现为 "no such table"，所以两者都查
RISK_DB="$APP_DIR/scripts/wealth/db/customer_risk.db"
if [ -s "$RISK_DB" ]; then
  echo "  风险库 $RISK_DB = $(stat -c%s "$RISK_DB") B"
  python3 - "$RISK_DB" <<'PYEOF' || echo "  ★ WARN 风险库自检失败"
import sqlite3, sys
conn = sqlite3.connect(sys.argv[1])
tables = {r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
need = {"customer", "customer_risk_assessment", "fund_product", "suitability_rule"}
missing = sorted(need - tables)
if missing:
    print("  ★ ERR 风险库缺表: %s" % missing)
    sys.exit(1)
cust = conn.execute("SELECT COUNT(*) FROM customer").fetchone()[0]
fund = conn.execute("SELECT COUNT(*) FROM fund_product").fetchone()[0]
print("  OK 风险库自检通过：customer=%d fund_product=%d" % (cust, fund))
PYEOF
else
  echo "  ★ ERR 风险库缺失或 0 字节：$RISK_DB"
  echo "        （SQLite 会把它当空库 ⇒ 脚本报 no such table: customer，而不是 no such file）"
fi
# 风险库是「种子 + 运行时会被改写」：入库只为让云端第一次拿到数据，但脚本会写它
# （UPDATE customer_risk_assessment …）。不告诉 git 忽略本地改动的话，**下一次
# `git pull` 会以 "Your local changes … would be overwritten" 直接失败**，
# 在 redeploy.sh 里表现为「部署莫名失败」。故标记 skip-worktree（仅影响状态跟踪，
# 不改变文件内容；日后若要主动更新该库，先 `git update-index --no-skip-worktree`）。
if git -C "$SRC" ls-files --error-unmatch scripts/wealth/db/customer_risk.db >/dev/null 2>&1; then
  if git -C "$SRC" update-index --skip-worktree scripts/wealth/db/customer_risk.db 2>/dev/null; then
    echo "  已标记 skip-worktree: scripts/wealth/db/customer_risk.db"
  fi
fi

echo "=== [5/6] 换 jar ==="
cp -f "$A" "$A.bak-prev" 2>/dev/null || true
cp "$J" "$A"
chown appuser:appuser "$A"
ls -l --time-style=full-iso "$A"
echo "  落位后 sha256(16) = $(sha256sum "$A" | cut -c1-16)  （须等于 $NEWSUM）"

if [ "$DO_RESTART" = 1 ]; then
  echo "=== [6/6] 重启 bank-app + 强就绪判据 ==="
  systemctl restart bank-app
  ok=0
  for i in $(seq 1 40); do
    sleep 3
    code=$(curl -s --noproxy '*' -o /dev/null -w '%{http_code}' \
                http://127.0.0.1:8080/actuator/health || true)
    if [ "${code:-000}" = 200 ]; then echo "  第 $((i*3))s：/actuator/health=200"; ok=1; break; fi
  done
  if [ "$ok" != 1 ]; then
    echo "ERR: 120s 内未就绪"; systemctl status bank-app --no-pager | tail -25; exit 5
  fi
  # ★ 禁用单次 200 判定（应用崩溃前有 ~16s 的假 200 窗口）⇒ 再等 20s 二次确认
  sleep 20
  echo "  MainPID=$(systemctl show -p MainPID --value bank-app)  NRestarts=$(systemctl show -p NRestarts --value bank-app)"
  code2=$(curl -s --noproxy '*' -o /dev/null -w '%{http_code}' http://127.0.0.1:8080/actuator/health || true)
  echo "  20s 二次确认：is-active=$(systemctl is-active bank-app)  health=${code2:-000}"
  echo "  --- [ModelConfig] 实际生效值（铁证）---"
  grep -oE '\[ModelConfig\] [a-zA-Z]+: baseUrl=[^,]+, model=[^ ]+' /opt/bank/logs/bank-app.log \
    | sed -E 's/\[ModelConfig\] ([a-zA-Z]+): baseUrl=([^,]+), model=(.*)/    \1 = \3/' | tail -14
fi
echo REBUILD_APP_V2_OK

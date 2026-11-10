# P06 · Core 源码锁（consumer 补丁 `0.1.17-obs-bank-consumer-1`）

- 交付方：外包 P06 施工侧
- 日期：2026-11-08
- 性质：**补充说明文档**。用于补齐「冻结 SDK consumer 补丁的完整源码锁」；不修改任何已冻结件，不重跑构建，不改产品代码。
- 关联：`docs/tests/observability/evidence/p06d-review-package-20261106/P06-RESIDUAL-LIST.md`（P06 残留清单）

## 0. 不追认声明（先读）

1. **本文档不是对已冻结 release 的追认**。`tmp/test/releases/jiuwen-p06d-1106-20261106-052500/manifest.json` 已于 2026-11-06 10:53:09 冻结（13,526 B，`sha256=BD161DF93EC1101F4A47CA17B017322B215A0C77B402B016048F626AC7914CC5`，`mtime`/`ctime` 均为 `2026-11-06 10:53:09.688`）。本文档写作前后两次核对，该文件 sha256、字节数、mtime **三项完全一致**，一个字节都没有改它，也没有在任何副本上回填 Core 坐标。
2. 该冻结 manifest 只登记 `ext/` 内嵌件，不含 Core 坐标与哈希 —— 这是**已知缺项**，按「一候选一 release ID、事后不得追认」处理为**留给下一版 release 登记**，不在本候选上补写。
3. 因此本锁的效力范围是：**说明 `0.1.17-obs-bank-consumer-1` 这一坐标从哪来、能不能重建、哈希是什么**；它不改变 P06 已冻结制品的身份。

## 1. 对象

| 项 | 值 |
|---|---|
| 坐标 | `com.openjiuwen:agent-core-java:0.1.17-obs-bank-consumer-1` |
| 引用位置（本树） | [workflow-bank/pom.xml](file:///d:/GitHub/worktrees/mobile-ai-bank-demo-observation-1102/demo/mobile-bank-jiuwen-java/adapter/workflow-bank/pom.xml#L30-L34) |
| 产物 | `agent-core-java-0.1.17-obs-bank-consumer-1.jar` |
| 字节数 | 5,737,646 B |
| SHA-256 | `8B3028F01C1141EE33445DF460B136D35EABE20587C2EB113E210CCF3577F390` |
| 补丁形态 | **不是 patch 文件**（闭包仓 `git ls-files '*.patch' '*.diff'` = 0），是一棵独立检出的源码树 + 分支提交 |

> 注意：主线此前称的「Core SHA `8b3028f0…f390`」是**这个 jar 的 SHA-256**，不是 commit SHA；对应 commit 见 §2。

## 2. 源码位置、分支与基线

| 项 | 值 |
|---|---|
| 源码树（本机） | `D:\GitHub\closures\bank-result-consumer-1019\core` |
| 是否在本工作树内 | **否**。本工作树只有 pom 引用与坐标清单，无 Core 源码 |
| 仓远端 | `origin = D:/GitHub/closures/core-tool-result-1019/core`（本地路径远端，非 HTTP） |
| 分支 | `line/bank-result-consumer-1019` |
| 模块 | `core/core`（`pom.xml` 路径 `core\core\pom.xml`） |
| **HEAD（补丁终点）** | `ac36747815034ea49af25e66f4887544a9be3696`（2026-10-22，`feat(observability): expose the invocation scope of an execution ordinal`） |
| **基线（补丁起点）** | `308d7bbfc2b2f8365e4dd47d8694c8c34fb18c31`（2026-09-23，`!362 merge 930_fix into 930`） |
| `sourceVersion` | `0.1.16`（基线登记见 [Jiuwen-Java高码16案连续执行总控-1020.md](file:///d:/GitHub/worktrees/mobile-ai-bank-demo-observation-1102/docs/plans/Jiuwen-Java高码16案连续执行总控-1020.md#L45)） |
| 基线可达性 | `git merge-base --is-ancestor 308d7bb… HEAD` → 退出码 `0`（基线是 HEAD 的祖先） |
| 工作树状态 | clean（`git status --porcelain` 计数 `0`） |

**基线不是上游 tip，重建时不要 checkout 上游分支**：`origin/dev-jiuwen` 指向 `f9fc26896046bbc9a8fb3e033202af574550e18b`（2026-09-29，`feat(observability): tracerotel handler 会话 alias 双写与语义归一`）。两者在 `5901ce0ed5c30892c1679f3c8d7111ef238835c7` 处**分叉**，互不为祖先（`git merge-base --is-ancestor 308d7bb… origin/dev-jiuwen` 退出码 `1`）：`308d7bb` 的第一父是 `828bcc8a`（`!364 merge 930 into 930`，930 线），`f9fc2689` 的第一父是 `20c93ef6`（`!369 merge develop into develop`，develop 线）；`308d7bb..f9fc2689` 仅 1 笔。重建必须从 `308d7bb` 起。

## 3. `base..HEAD` 29 笔提交（取自 `git log --shortstat`，非手抄）

命令：`git log --reverse --date=short --format='@@%H|%ad|%s' --shortstat 308d7bbfc2b2f8365e4dd47d8694c8c34fb18c31..HEAD`

| # | 短号 | 日期 | 标题 | 文件数 | +/− |
|---|---|---|---|---|---|
| 1 | `39011634` | 2026-10-20 | test(observability): add Task1 RED for structured tool result evidence | 1 | +326 / −0 |
| 2 | `e019928b` | 2026-10-20 | feat(observability): capture structured tool result evidence (Task1 GREEN) | 5 | +279 / −41 |
| 3 | `afd7c061` | 2026-10-20 | test(observability): add Task2 RED for ReAct carrier preservation | 1 | +322 / −0 |
| 4 | `11f4f1ce` | 2026-10-20 | feat(observability): attach tool result evidence to ReAct results (Task2 GREEN) | 4 | +186 / −2 |
| 5 | `bbda7554` | 2026-10-20 | test(observability): add Task3 RED for DeepAgent and task-loop carrier preservation | 1 | +328 / −0 |
| 6 | `3172033c` | 2026-10-20 | feat(observability): preserve tool result evidence across DeepAgent and task-loop copies (Task3 GREEN) | 8 | +69 / −18 |
| 7 | `caf0dd17` | 2026-10-20 | test(observability): add Task4 RED dependency resolution contract | 1 | +191 / −0 |
| 8 | `6ec5439c` | 2026-10-20 | build(observability): publish Core as 0.1.17-obs-tool-result-1 | 1 | +1 / −1 |
| 9 | `5caec55e` | 2026-10-20 | test(observability): align test names with kept-carrier assertions | 1 | +3 / −3 |
| 10 | `0d87f067` | 2026-10-20 | test(observability): pin cross-batch tool evidence loss (RED) | 2 | +538 / −0 |
| 11 | `74d46eee` | 2026-10-20 | fix(observability): allocate invocation-scoped execution ordinal for tool evidence | 5 | +95 / −17 |
| 12 | `9e97d9a8` | 2026-10-20 | fix(observability): restore evidence getter ignore and separate frame index | 3 | +41 / −10 |
| 13 | `7f23290f` | 2026-10-21 | test(observability): add real serialization canary and frame semantics check | 1 | +271 / −0 |
| 14 | `145ac616` | 2026-10-21 | build(observability): switch to consumer coordinate 0.1.17-obs-bank-consumer-1 | 1 | +1 / −1 |
| 15 | `09813651` | 2026-10-21 | feat(tracerotel): resolve native span terminal state before export | 5 | +246 / −1 |
| 16 | `f722370d` | 2026-10-21 | feat(singleagent): expose the real tool execution ordinal to rails | 2 | +28 / −0 |
| 17 | `dd842995` | 2026-10-21 | test(tracerotel): verify terminal decisions reach the real exporter | 1 | +126 / −0 |
| 18 | `b3ff44e2` | 2026-10-21 | feat(tracerotel): mark the span when a tool really fails | 4 | +60 / −0 |
| 19 | `e3a65497` | 2026-10-21 | fix(singleagent): publish the execution ordinal on the streaming path too | 1 | +2 / −0 |
| 20 | `82e005e7` | 2026-10-22 | feat(singleagent): expose the rail retry attempt | 1 | +8 / −0 |
| 21 | `98f193e5` | 2026-10-22 | fix(tracerotel): keep the original rail constructor a no-op | 1 | +18 / −1 |
| 22 | `1448de5e` | 2026-10-22 | feat(singleagent): allocate a fresh execution ordinal per real body run | 1 | +12 / −4 |
| 23 | `fbcaa4fd` | 2026-10-22 | test(tracerotel): drive the business-terminal rule through the real production chain | 1 | +234 / −0 |
| 24 | `ea101f43` | 2026-10-22 | docs(singleagent): record why the preallocated ordinal cannot be reused yet | 1 | +9 / −4 |
| 25 | `41c2ee1a` | 2026-10-22 | fix(singleagent): first attempt reuses the prepared ordinal instead of reallocating | 2 | +16 / −5 |
| 26 | `fc91cbc5` | 2026-10-22 | fix(singleagent): decide the retry identity before BEFORE_TOOL_CALL fires | 1 | +13 / −19 |
| 27 | `743fcf6c` | 2026-10-22 | fix(singleagent): resolve each attempt's identity before BEFORE_TOOL_CALL | 3 | +58 / −6 |
| 28 | `76b10914` | 2026-10-22 | fix(observability): keep one execution identity per tool attempt | 4 | +361 / −89 |
| 29 | `ac367478` | 2026-10-22 | feat(observability): expose the invocation scope of an execution ordinal | 1 | +19 / −0 |

合计：**29 笔**；逐笔文件数相加 = 64 次触及（含同一文件多次），`git diff --stat base..HEAD` 的净变化为 **32 files changed, 3732 insertions(+), 93 deletions(-)**。

## 4. 产物与三处落地（均已实测同 hash）

| # | 路径 | 字节 | 修改时间 | SHA-256 |
|---|---|---|---|---|
| 1 | `D:\GitHub\closures\bank-result-consumer-1019\repository\com\openjiuwen\agent-core-java\0.1.17-obs-bank-consumer-1\agent-core-java-0.1.17-obs-bank-consumer-1.jar` | 5,737,646 | 2026-10-22 16:57:08 | `8B3028F0…77F390` |
| 2 | `D:\GitHub\closures\r37-observation-1102-cache\repository\com\openjiuwen\agent-core-java\0.1.17-obs-bank-consumer-1\…jar` | 5,737,646 | 2026-10-22 16:57 | 同上 |
| 3 | `D:\GitHub\closures\j141-1105\repository\com\openjiuwen\agent-core-java\0.1.17-obs-bank-consumer-1\…jar` | 5,737,646 | 2026-11-04 01:07 | 同上 |

其中 #1 是**安装源**：同目录 `maven-metadata-local.xml` 的 `<release>0.1.17-obs-bank-consumer-1</release>`，`_remote.repositories` 记为本地安装（`group:artifact:pom>=` / `…:jar>=`），说明它是 `mvn install` 写进来的，不是从远端 deploy 下来的。#2/#3 是其他闭包批次的缓存副本，hash 与 #1 一致。

P06 侧消费方式：`test/observability/build_release.ps1` 从冻结 balance jar 抽 `BOOT-INF/lib`，**不重打 Core**；即该改正是随预构建 jar 带入候选的，本线构建期不再施加任何 patch。

## 5. 复现步骤（别人照着做）

### 5.1 前置

- JDK 17（与冻结候选一致：`C:\Program Files\Eclipse Adoptium\jdk-17.0.19.10-hotspot`）
- Apache Maven 3.9.16（`D:\Program Files\apache-maven-3.9.16\bin\mvn.cmd`）
- 能访问 `D:\GitHub\closures\bank-result-consumer-1019`（源码树）与 `D:\GitHub\closures\core-tool-result-1019\core`（上游本地远端）

### 5.2 取源码

```powershell
git -C D:\GitHub\closures\bank-result-consumer-1019\core fetch origin
git -C D:\GitHub\closures\bank-result-consumer-1019\core checkout line/bank-result-consumer-1019
# 断言：HEAD 必须是 ac36747815034ea49af25e66f4887544a9be3696，且 308d7bb… 是其祖先
git -C D:\GitHub\closures\bank-result-consumer-1019\core rev-parse HEAD
git -C D:\GitHub\closures\bank-result-consumer-1019\core merge-base --is-ancestor 308d7bbfc2b2f8365e4dd47d8694c8c34fb18c31 HEAD; $LASTEXITCODE   # 期望 0
```

### 5.3 构建并安装（**原始命令行逐字取自安装日志首行**）

原始命令（`D:\GitHub\closures\bank-result-consumer-1019\evidence\install-core3.log` 第 1 行 `CMD`，`BUILD SUCCESS`、`Total time: 09:55 min`、`Finished at: 2026-10-22T16:57:09+08:00`）：

```powershell
D:\Program Files\apache-maven-3.9.16\bin\mvn.cmd -f D:\GitHub\closures\bank-result-consumer-1019\core/core/pom.xml -Dmaven.repo.local=D:\GitHub\closures\bank-result-consumer-1019\repository -o -DskipTests install
```

三个参数都不能省：
- `-f core/core/pom.xml`：只打 `agent-core-java` 模块；
- `-Dmaven.repo.local=D:\GitHub\closures\bank-result-consumer-1019\repository`：装进**闭包私有仓**，不装 `~/.m2`（见 §6）；
- `-o`：离线解析，依赖只从该私有仓取。

### 5.4 校验产物

```powershell
$jar='D:\GitHub\closures\bank-result-consumer-1019\repository\com\openjiuwen\agent-core-java\0.1.17-obs-bank-consumer-1\agent-core-java-0.1.17-obs-bank-consumer-1.jar'
(Get-Item $jar).Length                                   # 期望 5737646
(Get-FileHash $jar -Algorithm SHA256).Hash               # 期望 8B3028F01C1141EE33445DF460B136D35EABE20587C2EB113E210CCF3577F390
```

**未证**：重打后是否 byte-identical（jar 内含时间戳，本次未重跑）。当前以三处现存同 hash 制品为准；若重打不一致，需按 §8 记入新锁版本，不得覆盖本锁。

## 6. `~/.m2` 状态与离线解析约束（已实测）

| 事实 | 证据 |
|---|---|
| 该版本只发布到**本地 file 仓**，从未发布到任何远端 | 私有仓只有 `maven-metadata-local.xml`（本地 install 产物），无 `maven-metadata.xml`（远端 deploy 产物）；Central 侧解析失败 |
| `~/.m2` 里只有 POM，没有 JAR | `…\.m2\repository\com\openjiuwen\agent-core-java\0.1.17-obs-bank-consumer-1\` 下 `…pom` 17,669 B（2026-11-06 11:22:56，sha `380129E0…21B4F3`，与私有仓 POM 字节一致），**无 jar** |
| m2 从未成功拿到 jar | `_remote.repositories` 只有 `…pom>closure-file=` 一行，**无 jar 行**；`…jar.lastUpdated`（2026-11-07 02:07:34）只记 `repo.maven.apache.org` 一次 NotFound（`.error=` 空），没有任何 file 仓请求记录 |
| `~/.m2/settings.xml` 不存在 | `Test-Path C:\Users\Administrator\.m2\settings.xml` = `False`，因此默认仓库只有 Central，不会自动去闭包 file 仓 |
| 用现有 m2 **离线解析不可行** | jar 不在 m2、也无 settings 指向 file 仓；必须显式 `-Dmaven.repo.local=D:\GitHub\closures\bank-result-consumer-1019\repository`（或 `r37-observation-1102-cache\repository`、`j141-1105\repository`，三者 jar 同 hash） |

「11-06 11:22 那次为什么只取了 POM」：**未证**（闭包 `evidence\` 无该时刻日志）。可确证的只有：那次解析对 jar 未向 file 仓发起过请求。

## 7. 自查命令（复核本锁用）

```powershell
$c='D:\GitHub\closures\bank-result-consumer-1019\core'
git -C $c rev-parse HEAD                                          # ac367478…
git -C $c log -1 --date=short --format='%H|%ad|%s' 308d7bbfc2b2f8365e4dd47d8694c8c34fb18c31
git -C $c rev-list --count 308d7bbfc2b2f8365e4dd47d8694c8c34fb18c31..HEAD    # 29
git -C $c diff --stat 308d7bbfc2b2f8365e4dd47d8694c8c34fb18c31..HEAD | Select-Object -Last 1   # 32 files, +3732 −93
git -C $c status --porcelain                                      # 空
```

## 8. 未覆盖 / 待办

| # | 项 | 状态 | 下一步 |
|---|---|---|---|
| 1 | 冻结 release manifest 登记 Core 坐标与 SHA | **未登记**（按纪律不追认） | **下一版 release** 在 manifest 中新增 `core` 条目（坐标 + 5,737,646 B + `8B3028F0…77F390` + 本锁路径） |
| 2 | 重建后是否 byte-identical | `NOT_RUN` | 需重打时另出一份结果，追加而非覆盖 |
| 3 | 闭包仓是否长期可访问 | 未评估 | 若闭包目录被清理，本锁的复现链断裂，应先归档 jar 或源码树 |
| 4 | 补丁以「提交」而非 patch 表达 | 现状 | 如需交付 diff，可由 `git format-patch 308d7bb..ac367478` 生成（本次未生成，避免与「不得追认」混淆） |

# 历史全局规则快照（不生效）

仅供迁移比对；无条件的旧验证顺序已由2026-11-05.r1取代，不作为当前任务指令。

<!-- pwsh7-coreutils-20261104 -->
## Windows 终端约定：PowerShell 7 + Microsoft.Coreutils（2026-11-04 更新）

适用本机、Windows Agent 沙箱和 CI；开工前完成环境来源与行为核验，再跑项目命令。U1~U8 取代上一版环境模板，已正确的转发与来源规则继续保留。

- Shell、脚本、示例及执行工具入口一律显式选 pwsh 7 / pwsh.exe，禁止默认 powershell.exe 5.1。默认文本/文件/管道命令为 ls cat grep wc sort uniq head tail cut tr xargs find ll；检索优先 rg / rg --files。禁用 findstr / comp。不默认 Get-ChildItem / Get-Content；确需对象管道、元数据、安全文件操作或兼容例外，明确说明原因。
- 只用 winget Microsoft.Coreutils；未经用户当次明确单独要求，不用 WSL / Git Bash / Cygwin / Scoop 版 coreutils。缺包时严格先 Microsoft.PowerShell 后 Microsoft.Coreutils：winget install --id Microsoft.PowerShell -e --accept-source-agreements --accept-package-agreements；winget install --id Microsoft.Coreutils -e --accept-source-agreements --accept-package-agreements。已装跳过安装但不跳来源和行为核验，不为对齐无故升级；无人值守补 --disable-interactivity。
- 来源核验：pwsh -NoProfile -Command '$PSVersionTable.PSVersion.ToString()'；where.exe pwsh / ls.exe / sort.exe / find.exe（逐条执行）。pwsh 第一条应是 Program Files/PowerShell/7；三个工具的第一条应是 Program Files/coreutils/bin，尤其 sort/find 不得落到 System32。错误先修 PATH，不能只凭 winget 退出码签收。
- profile 使用运行中 pwsh 的 $PROFILE，不拼接或猜 Documents 路径；UTF-8 保存。设置 $PSNativeCommandArgumentPassing='Standard' 和三项 UTF-8（Console InputEncoding、OutputEncoding、$OutputEncoding）；断言 coreutils/bin/ls.exe 存在并将该 bin 前置进程 PATH。Get-Alias -Scope Global 判断后 Remove-Alias -Scope Global -Force -ErrorAction Stop。所有 12 个包装函数为 global Function；有 $MyInvocation.ExpectingInput 时转发 $input | 对应.exe @args，否则直接调用 exe。保留 ll（ls.exe -l）和用户 prompt。
- Agent 工具可能以 -NoProfile 启动；需要 coreutils 语义时每次命令开头先 . $PROFILE 6>$null，并确认 (Get-Command ls).CommandType 为 Function。或显式包一层正常加载 profile 的 pwsh -Command；不能假定上一工具调用的会话状态仍有效。仅版本/来源诊断或初始化引导允许有意使用不加载 profile 的入口。复杂命令沿用 Here-string/.ps1，解释器用 pwsh。
- 保存后 . $PROFILE；新开 pwsh 会话验 ls --version、ll、grep --version、cat --help | head -5；检查 ls 的 CommandType=Function、sort 的 Definition 含 $MyInvocation.ExpectingInput；精确管道样例：$d = "b`na`nb`n"; $d | sort | uniq | wc -l，期望 3。新沙箱安装后必须做来源核验与本行为验收。
- 无 winget、无权限或平台不兼容时据实报告阻塞及已尝试路径，明确未对齐；不得宣称完成或私换工具链。Constant 别名强删失败时报告冲突名，保留 profile，使用已核来源的 xxx.exe 或调整 PATH；冲突未解决不得签收环境已对齐。不支持的命令须说明并给备选。
- 可复用入口：C:/Users/Administrator/.codex/tools/pwsh-coreutils/Initialize-PwshCoreutils.ps1；相邻 Microsoft.Coreutils.profile.ps1 为完整 profile，Validate-PwshCoreutils.ps1 执行来源及新会话行为验收。规则在全局及各项目 AGENTS.md 生效；记忆更新只提交便笺，不手改自动维护索引。
<!-- /pwsh7-coreutils-20261104 -->

<!-- context7 -->
Use the `ctx7` CLI to fetch current documentation whenever the user asks about a library, framework, SDK, API, CLI tool, or cloud service -- even well-known ones like React, Next.js, Prisma, Express, Tailwind, Django, or Spring Boot. This includes API syntax, configuration, version migration, library-specific debugging, setup instructions, and CLI tool usage. Use even when you think you know the answer -- your training data may not reflect recent changes. Prefer this over web search for library docs.

Do not use for: refactoring, writing scripts from scratch, debugging business logic, code review, or general programming concepts.

## Steps

1. Resolve library: `npx ctx7@latest library <name> "<user's question>"` — use the official library name with proper punctuation (e.g., "Next.js" not "nextjs", "Customer.io" not "customerio", "Three.js" not "threejs")
2. Pick the best match (ID format: `/org/project`) by: exact name match, description relevance, code snippet count, source reputation (High/Medium preferred), and benchmark score (higher is better). If results don't look right, try alternate names or queries (e.g., "next.js" not "nextjs", or rephrase the question)
3. Fetch docs: `npx ctx7@latest docs <libraryId> "<user's question>"`
4. Answer using the fetched documentation

You MUST call `library` first to get a valid ID unless the user provides one directly in `/org/project` format. Use the user's full question as the query -- specific and detailed queries return better results than vague single words. Do not run more than 3 commands per question. Do not include sensitive information (API keys, passwords, credentials) in queries.

For version-specific docs, use `/org/project/version` from the `library` output (e.g., `/vercel/next.js/v14.3.0`).

If a command fails with a quota error, inform the user and suggest `npx ctx7@latest login` or setting `CONTEXT7_API_KEY` env var for higher limits. Do not silently fall back to training data.
Run Context7 CLI requests outside Codex's default sandbox. If a Context7 CLI command fails with DNS or network errors such as ENOTFOUND, host resolution failures, or fetch failed, rerun it outside the sandbox instead of retrying inside the sandbox.
<!-- context7 -->


<!-- shell-escaping-spec -->
## Shell / PowerShell 引号与转义规范(全局)

> 本规范适用于所有通过 shell_command 执行的命令。PowerShell 和 Shell 的引号/转义规则与普通编程语言差异极大,反复导致语法错误。遵守以下规则可避免。

### 核心原则

**铁律:不要在 shell_command 内联代码中使用引号嵌套、美元符号插值、花括号、正则、JSON 片段。一律用 Here-string 管道方式执行。**

### 出错模式与正确写法

#### 模式 A:美元符号变量插值 + 引号嵌套(PowerShell ForEach-Object)

错误(内联双引号冲突,报 Expected comma got ident):

    Select-String -Path file.txt -Pattern "foo" | ForEach-Object { "$($_.LineNumber): $($_.Line.Trim())" }

正确写法 1(单引号 + -f 格式化):

    Select-String -Path file.txt -Pattern "foo" | ForEach-Object { '{0}: {1}' -f $_.LineNumber, $_.Line.Trim() }

正确写法 2(Here-string 管道,首选):

    @'
    Select-String -Path file.txt -Pattern "foo" | ForEach-Object { "$($_.LineNumber): $($_.Line.Trim())" }
'@ | pwsh -Command -

#### 模式 B:路径含空格 + Start-Process 参数

错误(反引号转义引号,-WindowStyle 被错误包进 ArgumentList):

    Start-Process $exe -ArgumentList "--config=反引号引号$(Join-Path $path config.yaml)反引号引号 -WindowStyle Normal -PassThru"

正确(参数分离,先用变量算路径):

    $cfg = Join-Path $path "config.yaml"
    Start-Process $exe -ArgumentList "--config=$cfg" -WindowStyle Hidden -PassThru

#### 模式 C:node -e / python -c 里的引号

错误(PowerShell 把内层双引号当作字符串结束):

    node -e "console.log(d.includes(双引号root双引号))"

正确(Here-string 管道,完全绕开引号问题):

    @'
    const http = require("http");
    http.get("http://127.0.0.1:13000/", { timeout: 5000 }, (res) => {
      let d = "";
      res.on("data", (c) => (d += c));
      res.on("end", () => console.log("root div: " + d.includes('id="root"')));
    }).on("error", (e) => console.log("ERR " + e.message));
'@ | node -

#### 模式 D:JavaScript 正则字面量误用

错误(/sessions/ 是正则字面量,不是字符串,导致模块解析失败):

    api.get(/sessions/)

正确(引号包裹 + 拼接):

    api.get('/sessions/' + id)

更好(模板字符串):

    api.get(反引号/sessions/美元{id}反引号)

### 通用解决方案:Here-string + 管道(首选)

当命令包含任何引号嵌套、美元符号、$()、花括号、正则、JSON 片段时,一律用 Here-string 写成脚本块,通过管道传入解释器。

PowerShell Here-string 两种形式:
- @'...'@  单引号版,不插值(默认首选,美元符号和双引号都原样保留)
- @"..."@  双引号版,会插值(仅在需要变量插值时用)

结束标记必须独占行首,前面不能有空格。

执行复杂 PowerShell:

    @'
    Get-Content $file | Where-Object { $_ -match "pattern" }
'@ | pwsh -Command -

执行复杂 Node.js:

    @'
    const http = require("http");
    http.get("http://127.0.0.1:19090/api/v1/overview", (res) => {
      let d = ""; res.on("data", c => d += c);
      res.on("end", () => console.log(d));
    });
'@ | node -

执行复杂 Python:

    @'
    import json, urllib.request
    data = json.load(urllib.request.urlopen("http://127.0.0.1:19090/api/v1/overview"))
    print(json.dumps(data, indent=2, ensure_ascii=False))
'@ | python -

### 命令复杂度分级

| 复杂度 | 推荐方式 |
|-------|----------|
| 简单命令(无引号/无美元符号) | 直接内联 |
| 含变量但无嵌套引号 | 双引号 + $var |
| 含 $_ 或 $() | Here-string 管道 |
| 含引号嵌套或 JSON | Here-string 管道 |
| 多行脚本 | 写入 .ps1 文件再执行 |

### 用 Node REPL 写文件(绕开 PowerShell 引号问题的终极方案)

当需要写入含特殊字符的文件内容时,优先用 Node REPL 的 fs.writeFileSync,完全绕开 Shell 引号:

    const fs = await import('fs');
    fs.writeFileSync(path, content, 'utf8');

### 禁止事项

- 禁止在 shell_command 里用 node -e 执行含双引号/美元符号的 JS 代码
- 禁止在 PowerShell 里用 bash heredoc 语法(<<'EOF',PowerShell 不支持)
- 禁止用 Test-NetConnection 做端口检测(默认超时 15-30 秒,会触发 agent 超时)
- 禁止用反引号转义引号来传递含空格的路径(用变量先算好路径)
<!-- shell-escaping-spec -->


<!-- execution-evidence-efficiency-20261101 -->
## 修复效率与验收证据（主人授权，2026-11-01）

- 每个独立施工单元先钉目标/来源/可失败判据、直接回归、准出与停止点；已批准方案不重复请示，新大选型才对齐。记忆/交接的现场状态必须重核，不凭旧PID或旧PASS操作资源。
- 测试按目标→相关模块/合同→稳定后的最终同源fresh→规定原生逐级扩大。纯文档/覆盖补强不默认跑全项目或重建全栈；重复/扩大要说明真实源/依赖/配置变化、失败、未排除风险或既定门。不能因此省必要签收回归，失败Full不拼旧Full加新定向绿。
- Fixture只注故障、独立计数和读原件；不能由测试先HOLD/return、伪造幂等或mock业务决定来证明生产已保护。覆盖补门首跑绿合法，不为制造RED乱改生产。
- checkpoint pending不是执行claim，落盘CAS单胜不等于副作用一次，包装器入口不是实际body；恢复关联真实身份，未知副作用按合同待裁决，不承诺任意外部exactly-once。
- 源码/组件/artifact/运行/原生/正式案分层；HTTP200、端口OPEN、DOM、日志为零、总数相同或一次重跑不能跨层证明。源/依赖/制品/配置/实际进程与输入要绑定，不能改旧manifest凑校验。
- 报告分生产修复、测试/证据补强、正式案净变化；FAIL/NOT_RUN/SKIP和缺来源分开。测试执行次数、工作流数不是bug数，撤签不继续累计关闭；局部账本不推全项目完成度。
- 已闭子门核适用性后复用；新辅助门说明原准出/真实风险，非阻断Minor固定排队，不无限打断主线；安全、错误签收和原必要门仍须修/验。
- 各阶段记录实际起止/回执秒数，墙钟不冒CPU/计费，无记录间隔不猜原因。相同命令错误连续两次先核入口/路径/签名/编码；Windows明确UTF-8、长参数用已验证文件入口，保真实exit而非只看尾行。
- 检索先摘要/断点后定点，限制大文件输出；交接保留源、原件、命令/exit、未完成和唯一下一步，避免压缩/换Agent后整段重复。
- 并行隔离文件/分支、缓存/输出及资源所有权；worktree不隔离DB/端口/共享仓/全局配置。不能回退他人改动、kill未知PID或自动合并；秘密不写报告/记忆。
- 共享平台、框架适配、业务协议、模型/环境分别归因，无同版本证据不推责框架。只把稳定经验写持久记忆，项目数字附日期/范围并指回权威文档；按记忆系统要求仅提交更新便笺，不直接改自动维护索引。
<!-- /execution-evidence-efficiency-20261101 -->

<!-- skill-routing-on-demand-20261104 -->
## Skill 选择与按需工作流

- Superpowers 仅在用户明确要求使用 Superpowers、点名其中具体 skill 或以 $ 引用时启用。普通问答、新对话、代码修改、报错、审查及提交本身不自动触发 Superpowers。
- 显式选中一个 Superpowers skill 时，只执行本次要求的阶段；其引用的其他流程按任务需要取用，不自动扩展成设计、计划、TDD、并行 Agent、审查的全套流程。用户明确要求完整流程时才采用完整流程。此偏好也适用于插件更新后的版本。
- 同一任务选择一个适合交付物的主 skill；文件扩展名、泛化关键词或工具调用次数不构成同时加载多个重叠工作流的理由。
- Office 默认使用对应的内置文档、表格或演示文稿工作流。officecli 仅在用户指定或当前任务已有 officecli 流程时选用；PDF 使用内置 pdf:pdf，保留本地旧版供回退。
- Marp、React/Vite 幻灯片、SVG-first PPT、模板保真和花叔Design 仅在用户要求相应技术、模板或设计探索时使用；通用 PPT 请求不同时启动多套制作流程。
- planning-with-files 用于用户要求持久文件计划或续作已有文件计划；不因任务超过若干次工具调用而自动建计划文件。
<!-- /skill-routing-on-demand-20261104 -->

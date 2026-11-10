<!-- managed-rules: 2026-11-05.r2; source-sha256: 8d56f9345aaaeeb6af088c554cb8e355be79886b9206d5c07980d7d4c377857b; generator: 2.0
units: 03-terminal.md, 04-context7.md, 02-report.md, 09-efficiency.md, 08-skill-routing.md
Edit source units and regenerate. A path reference is a read instruction, not an automatic include. -->

# 个人缺省与项目边界

- 用户当前明确授权优先；已有批准不重复请示，规则不增加服务、数据或发布权限。
- 有项目AGENTS.md正文时，使用其通用协作、分档入口和过渡条款，不再读取个人同题00/15/13；无项目入口且需要判断工作边界、验证范围或接续任务时，按需读C:/Users/Administrator/.codex/rules-src/00-core.md、C:/Users/Administrator/.codex/rules-src/15-common-entry.md和C:/Users/Administrator/.codex/rules-src/13-transition.md。
- Windows按03核入口；复杂命令先按03再读C:/Users/Administrator/.codex/rules-src/05-shell-escaping.md；技术文档查C:/Users/Administrator/.codex/rules-src/04-context7.md；报告结论读C:/Users/Administrator/.codex/rules-src/02-report.md。本会话已有正文不重复读取。

<!-- pwsh7-coreutils-20261104 -->
# 03 Windows 终端约定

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

## 与复杂命令规则的顺序

- 先完成本节的pwsh7入口选择、来源核验与按需profile加载，再按C:/Users/Administrator/.codex/rules-src/05-shell-escaping.md组织复杂命令。环境已经核验且未变时，不重复完整验收。
- 命令含嵌套引号、复杂变量插值、正则、JSON或跨行脚本时，必须先读取05；最小底线是用单引号Here-string或脚本文件交给已选入口。Here-string内如需Coreutils，首行加载运行中pwsh的$PROFILE，不为了传脚本而加-NoProfile。
<!-- /pwsh7-coreutils-20261104 -->

<!-- context7 -->
# 04 文档查询能力与工具映射

按文档任务触发；本节描述能力，不假定每个Agent都有同名CLI、MCP或沙箱。Skill选择另以C:/Users/Administrator/.codex/rules-src/08-skill-routing.md为唯一正文，不在此重复。

1. 询问库、框架、SDK、API、CLI或云服务的语法、配置、版本迁移、专属调试和安装时，查询当前、匹配版本的官方文档；通用编程、业务逻辑审查与不涉及API事实的重构不强制文档查询。
2. 有Context7能力时先解析库标识，再获取文档；用户直接提供有效/org/project或版本化标识时可省解析。
3. 选择标识时按名称、问题相关性、片段覆盖、来源信誉和版本匹配；无匹配时换查询，不猜ID。
4. 用具体问题取文档；版本要求优先使用返回的版本化标识，答案关联本次实际取得的官方内容。
5. 每个问题最多三次Context7调用，查询不得含凭据、个人信息或私有代码；不要为回答问题默认安装或升级全局CLI。
6. 配额、认证、网络或工具缺失时明确说明具体限制。可用官方页面检索作为公开说明的替代；不能静默用训练记忆冒充已查文档。只有当前执行环境允许时才调整网络或执行入口，不把某个产品的沙箱绕过指令推广给其他工具。
7. 工具实现以本会话实际可见能力为准；配置存在不等于连接成功。没有文档获取能力时标明未核验，继续不依赖该事实的工作。

| Agent | 首选实现 | 无对应实现时 |
|---|---|---|
| Codex | 当前会话的文档工具；已配置Context7 CLI时用已核来源的本机入口，必要时按既有配置的临时运行方式调用 | 说明缺失，检索官方页面；不为一次查询升级全局工具 |
| Trae | 本机已连接的Context7 MCP，按实际工具签名解析和取文档 | 不运行其他Agent专属CLI或沙箱指令；说明缺失并查官方页面 |
| Cursor | 已连接的文档MCP或原生官方文档检索 | 说明缺失，查官方页面 |
| WorkBuddy | 本会话可用的文档连接器、MCP或已配置CLI | 说明缺失，查官方页面 |
| Qoder | 本会话可用的文档MCP或已配置CLI | 说明缺失，查官方页面 |

映射是选择顺序，不是五款工具的连接/加载实测。具体命令按本机配置和工具帮助核验，不将同一命令硬编码给所有载体。
<!-- /context7 -->

<!-- execution-evidence-efficiency-20261101 -->
# 02 报告与证据真实性

- 报告保留实际命令、退出状态、被测对象与结论范围；未跑写NOT_RUN，缺来源、失败与阻塞分开。
- PASS、FAIL、NOT_RUN、SKIP、BLOCKED、WAITING_SOURCE等状态按原合同保留；SKIP写条件，撤回签收扣回。
- 源码、组件、制品、实际运行、原生验收、正式案按适用层分开。HTTP 200、DOM出现、端口开放、总数相等或日志为零均不能独自跨层证明。
- 失败或中止的Full不能与旧Full或新定向绿拼成整案通过。执行次数、工作流数、缺陷数、完成度各用自己的分母。
- 日常任务报告写改动、验证结果、未覆盖范围；专项项目明确要求的验收模板仅在该专项使用，不推广成全局固定三栏。
- 记录确实采集的耗时；墙钟不冒充CPU或计费，未记录间隔不猜原因。

# 09 执行效率与特殊证据语义

分档及复用以01-tier.md为准；报告、状态与耗时真实性以02-report.md为准；授权、并行资源与自动记忆边界以00-core.md为准。以下仅保留这些单元未展开的条款。

- 检索先摘要与相关节，再用rg定位；交接保留已做/未做、源与原件、真实命令和退出状态及唯一下一步，不因压缩或换Agent整段重做。
- 同类命令错误连续两次先核入口、路径、签名与编码，停止机械试引号；Windows中文和长参数用已验证的UTF-8文件入口，保真实退出状态。
- 共享平台、框架适配、业务协议、模型与环境分别归因，没有同版本证据不推责框架；PID、端口与账本数字是带日期的快照，接续必须重核。
- 生产保护行为：fixture只注入故障、独立计数与读原件，不能先HOLD/return、mock业务决定或伪造幂等回执后声称生产已修；覆盖补门首跑绿合法，不为制造RED改生产。
- 幂等恢复：checkpoint pending不是执行claim；CAS单胜不等于body/副作用一次，包装器入口不是原body。恢复关联session/op/attempt/owner与真实执行身份，未知副作用按合同待裁决，不承诺任意外部exactly-once。
- 持久记忆只写稳定经验；项目数字注明日期、范围并指向权威文档，不把现场快照固化成永久事实。更新走所在工具的支持接口，不手改自动索引。
<!-- /execution-evidence-efficiency-20261101 -->

<!-- skill-routing-on-demand-20261104 -->
# 08 Skill 按需选择

## Skill 选择与按需工作流

- Superpowers 仅在用户明确要求使用 Superpowers、点名其中具体 skill 或以 $ 引用时启用。普通问答、新对话、代码修改、报错、审查及提交本身不自动触发 Superpowers。
- 显式选中一个 Superpowers skill 时，只执行本次要求的阶段；其引用的其他流程按任务需要取用，不自动扩展成设计、计划、TDD、并行 Agent、审查的全套流程。用户明确要求完整流程时才采用完整流程。此偏好也适用于插件更新后的版本。
- 同一任务选择一个适合交付物的主 skill；文件扩展名、泛化关键词或工具调用次数不构成同时加载多个重叠工作流的理由。
- Office 默认使用对应的内置文档、表格或演示文稿工作流。officecli 仅在用户指定或当前任务已有 officecli 流程时选用；PDF 使用内置 pdf:pdf，保留本地旧版供回退。
- Marp、React/Vite 幻灯片、SVG-first PPT、模板保真和花叔Design 仅在用户要求相应技术、模板或设计探索时使用；通用 PPT 请求不同时启动多套制作流程。
- planning-with-files 用于用户要求持久文件计划或续作已有文件计划；不因任务超过若干次工具调用而自动建计划文件。
<!-- /skill-routing-on-demand-20261104 -->

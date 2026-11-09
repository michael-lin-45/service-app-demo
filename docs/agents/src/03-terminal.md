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

- 先完成本节的pwsh7入口选择、来源核验与按需profile加载，再按docs/agents/src/05-shell-escaping.md组织复杂命令。环境已经核验且未变时，不重复完整验收。
- 命令含嵌套引号、复杂变量插值、正则、JSON或跨行脚本时，必须先读取05；最小底线是用单引号Here-string或脚本文件交给已选入口。Here-string内如需Coreutils，首行加载运行中pwsh的$PROFILE，不为了传脚本而加-NoProfile。

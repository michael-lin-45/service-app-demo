# PowerShell 复杂命令

- 嵌套引号、正则、JSON 和多行代码用单引号 Here-string 或 UTF-8 脚本。避免内联复杂的 node -e、python -c 和 Bash heredoc。
- 含空格路径先存变量，按目标程序逐项传参。后台进程默认隐藏窗口。探端口用短超时。
- 同类错误连续两次先查入口、路径、参数和编码。更多示例见 docs/agents/references/shell-escaping.md。

# 05 Shell与PowerShell引号规范

按需加载，不常驻。
触发条件：命令含引号嵌套、复杂变量插值、花括号代码、正则、JSON或跨行脚本。
前置：03已完成入口选择与环境就绪；若未完成，先读docs/agents/src/03-terminal.md。

1. 复杂代码不要塞入执行工具的内联命令入口；使用单引号Here-string传给解释器，或保存脚本文件后执行。简单且无歧义的pwsh表达式不机械套多层转发。
2. 模式A：PowerShell变量、子表达式或ForEach-Object与嵌套引号混用时，用Here-string/脚本，或采用无歧义的格式化表达式，不反复补转义。
3. 模式B：路径有空格时先计算路径变量，再分别传进程参数；进程控制参数放在进程API本身，不能混入子进程参数字符串；后台进程默认隐藏窗口。
4. 模式C：Node/Python的复杂代码不用内联-e/-c，改为Here-string输入或.mjs/.py文件；避免外层PowerShell改写引号与美元符号。
5. 模式D：JavaScript字符串路径必须带字符串引号，不写成正则字面量；需要拼接或模板时在JS文件/REPL内完成。
6. Here-string默认用不插值的单引号形式，结束标记独占行首；需要插值才用双引号形式。传入选定的pwsh入口时，若需Coreutils，在脚本块首行加载其$PROFILE。
7. 复杂度分级：简单命令直接执行；复杂插值、嵌套引号、JSON用Here-string；多行或长参数用已验证脚本/参数文件，不以工具参数名代替Shell语法。
8. 写特殊字符文本优先用Node REPL文件API或受控文件工具；JSON.stringify不是Shell转义。Windows中文脚本/参数明确UTF-8。
9. 禁止在执行工具的命令入口中内联复杂node -e代码，尤其包含引号或美元符号的JS。
10. 禁止在PowerShell里使用bash heredoc语法。
11. 不用Test-NetConnection探端口，使用已验证的短超时方法。
12. 禁止用反引号转义引号拼接含空格路径；先算路径并按目标程序规则传参。

完整例子见docs/agents/references/shell-escaping.md；旧例子不改变03要求的入口/profile顺序。

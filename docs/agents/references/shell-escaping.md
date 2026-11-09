## Shell / PowerShell 引号与转义规范(全局)

> 本规范适用于所有通过 执行工具的命令入口 执行的命令。PowerShell 和 Shell 的引号/转义规则与普通编程语言差异极大,反复导致语法错误。遵守以下规则可避免。

### 核心原则

**铁律:不要在 执行工具的命令入口 内联代码中使用引号嵌套、美元符号插值、花括号、正则、JSON 片段。一律用 Here-string 管道方式执行。**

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

- 禁止在 执行工具的命令入口 里用 node -e 执行含双引号/美元符号的 JS 代码
- 禁止在 PowerShell 里用 bash heredoc 语法(<<'EOF',PowerShell 不支持)
- 禁止用 Test-NetConnection 做端口检测(默认超时 15-30 秒,会触发 agent 超时)
- 禁止用反引号转义引号来传递含空格的路径(用变量先算好路径)

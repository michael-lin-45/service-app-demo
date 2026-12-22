# PowerShell 7 参数示例

路径含空格时逐项传参。

```powershell
$scriptPath = Join-Path $PWD 'tools with spaces/check.py'
python -X utf8 $scriptPath
```

单引号 Here-string 保留引号和美元符号。结束标记从行首开始。

```powershell
@'
import json
print(json.dumps({"price": "$5"}))
'@ | python -X utf8 -
```

较长的代码保存为 UTF-8 脚本，按需用 `pwsh -File` 或对应解释器执行。

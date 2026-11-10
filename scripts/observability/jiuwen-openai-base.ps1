<#
  openjiuwen 与 Spring AI 的 base-url 语义差异（2026-11-05 反编译 + 实跑实测）：

  - openjiuwen 侧：`OpenAiCompatibleModelClient.normalizedApiBase()` 只做
    `apiBase.strip().replaceAll("/+$", "")`，请求地址 = 归一化结果 + `"/chat/completions"`，
    **不会补 `/v1`**。因此注入 `bank.demo.llm.api-base` / `fast.intent.demo.llm.api-base`
    的值必须自带 `/v1`，否则请求打到 `<host>/chat/completions` 实测 404 NOT_FOUND。
  - Spring AI 侧：`models.*.base-url` 反过来**不能**带 `/v1`（客户端自己会拼
    `/v1/chat/completions`，带了就成双 `/v1`）。

  本函数只在 openjiuwen 注入点调用（不要拿去改 Spring 侧配置），且幂等：
  已带 `/v1` 不再重复追加。
#>
function Add-JiuwenV1Segment([string]$ApiBase) {
  $trimmed = ($ApiBase.Trim()).TrimEnd('/')
  if ($trimmed -match '/v1$') { return $trimmed }
  return "$trimmed/v1"
}

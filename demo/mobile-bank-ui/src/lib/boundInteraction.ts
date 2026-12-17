/**
 * 受信卡片交互上报（`OBS_INTERACTION_BINDING_V1`）。
 *
 * 与 `track.ts` 的匿名 `business-events`（202 诊断）**刻意分开**：
 * - 匿名通道不携带任何可信身份，不能给漏斗补步；
 * - 绑定通道只发 `{binding, action}`，身份全部由后端 HMAC 载荷决定。
 *
 * 因此这里不生成、不解析、不改写 token，也不猜 cardId —— 没有绑定就什么都不发，
 * 卡片照常展示（缺步在平台上显示为缺源，而不是伪 0 转化）。
 */

const OBS_BASE: string = import.meta.env.VITE_OBS_BASE || '/obs-api'

/** 平台既有的绑定接收端点（默认关闭，开关与密钥由平台侧配置）。 */
export const BOUND_INTERACTION_ENDPOINT = `${OBS_BASE}/api/v1/ingest/bound-business-events`

/** 合同只允许两个动作；不扩词表。 */
export type BoundAction = 'shown' | 'clicked'

const TOKEN_PREFIX = 'OBS_INTERACTION_BINDING_V1.'

/** 同一绑定同一动作在本页生命周期内只发一次（服务端仍然是幂等的）。 */
const sent = new Set<string>()

/** 测试用：清空去重状态。 */
export function resetBoundInteractionForTest(): void {
  sent.clear()
}

/**
 * 上报一次卡片交互。**永不抛出、永不阻塞 UI**：上报失败只影响漏斗证据，
 * 不能影响用户办理业务。
 */
export function postBoundInteraction(binding: string | undefined | null, action: BoundAction): void {
  if (!binding || !binding.startsWith(TOKEN_PREFIX)) return
  const key = `${binding}\u0000${action}`
  if (sent.has(key)) return
  sent.add(key)
  try {
    void fetch(BOUND_INTERACTION_ENDPOINT, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ binding, action }),
      keepalive: true,
      redirect: 'error',
    })
      .then((response) => {
        // 5xx 不是已送达。占着去重键会让这次曝光永久漏报；4xx 是平台已经拒绝的载荷，不重放。
        if (response && typeof response.status === 'number' && response.status >= 500) {
          sent.delete(key)
        }
      })
      .catch(() => {
        // 传输失败允许后续重试；服务端按 nonce+action 去重，不会重复计数。
        sent.delete(key)
      })
  } catch {
    sent.delete(key)
  }
}

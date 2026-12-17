// intent -> 中文名 + 图标 + 配色的映射
// 没匹配上的走默认值

export interface IntentMeta {
  label: string
  icon: string
  color: string // tailwind 颜色 class
  bg: string
}

const FALLBACK: IntentMeta = {
  label: '未识别',
  icon: '🤖',
  color: 'text-gray-600',
  bg: 'bg-gray-100',
}

const MAP: Record<string, IntentMeta> = {
  // 理财相关
  WEALTH_INTERPRET: { label: '理财解读', icon: '📊', color: 'text-blue-600', bg: 'bg-blue-50' },
  WEALTH_RECOMMEND: { label: '理财推荐', icon: '💎', color: 'text-purple-600', bg: 'bg-purple-50' },
  WEALTH_INQUIRY: { label: '理财咨询', icon: '💬', color: 'text-blue-600', bg: 'bg-blue-50' },
  // 转账
  TRANSFER: { label: '转账', icon: '💸', color: 'text-green-600', bg: 'bg-green-50' },
  TRANSFER_CONFIRM: { label: '转账确认', icon: '✓', color: 'text-green-600', bg: 'bg-green-50' },
  // 账户
  ACCOUNT_INQUIRY: { label: '账户查询', icon: '🏦', color: 'text-orange-600', bg: 'bg-orange-50' },
  BALANCE_INQUIRY: { label: '余额查询', icon: '💰', color: 'text-orange-600', bg: 'bg-orange-50' },
  // 风控
  RISK_ASSESS: { label: '风险评估', icon: '⚠️', color: 'text-red-600', bg: 'bg-red-50' },
  RISK_WARNING: { label: '风险提示', icon: '🛡', color: 'text-red-600', bg: 'bg-red-50' },
  // 闲聊
  CHITCHAT: { label: '闲聊', icon: '💭', color: 'text-gray-600', bg: 'bg-gray-100' },
  GREETING: { label: '问候', icon: '👋', color: 'text-gray-600', bg: 'bg-gray-100' },
}

export function getIntentMeta(intent?: string): IntentMeta {
  if (!intent) return FALLBACK
  return MAP[intent] ?? { ...FALLBACK, label: intent }
}

/**
 * 从 INTERRUPTED 的 question 文本中解析可选项
 * 例：
 *   "请问您的投资期限大概是多久？(短期/中期/长期)" -> ["短期", "中期", "长期"]
 *   "您是（A）个人（B）企业？" -> ["个人", "企业"]
 *   "请输入金额" -> []
 */
export function parseOptionsFromQuestion(question: string): string[] {
  if (!question) return []
  // 1. 尝试匹配 (...) / （...） 里的 / 分隔选项
  const bracket = question.match(/[（(]([^）)]+)[）)]/)
  if (bracket) {
    const inner = bracket[1]
    // 形如 "短期/中期/长期" 或 "A/B/C"
    if (/[\/／|｜,，、]/.test(inner)) {
      return inner
        .split(/[\/／|｜,，、]/)
        .map((s) => s.replace(/^[A-Za-z0-9]\s*[\.、:：]\s*/, '').trim()) // 去 "A. " 前缀
        .filter(Boolean)
    }
  }
  // 2. 尝试匹配 "A. xxx B. xxx" 形式
  const letterPattern = question.match(/([A-Z])[\.、:：]\s*([^\s]+(?:\s+[A-Z][\.、:：])?)/g)
  if (letterPattern && letterPattern.length >= 2) {
    return letterPattern
      .map((s) => s.replace(/^[A-Z][\.、:：]\s*/, '').trim())
      .filter(Boolean)
  }
  return []
}

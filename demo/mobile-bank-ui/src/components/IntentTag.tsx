import { useI18n } from '../lib/i18n'
import { getIntentMeta } from '../lib/intent'

const englishLabels: Record<string, string> = {
  "理财解读": "Wealth explanation",
  "理财推荐": "Wealth recommendation",
  "理财咨询": "Wealth advice",
  "转账": "Transfer",
  "转账确认": "Transfer confirmation",
  "账户查询": "Account inquiry",
  "余额查询": "Balance inquiry",
  "风险评估": "Risk assessment",
  "风险提示": "Risk notice",
  "闲聊": "Chat",
  "问候": "Greeting",
  "未识别": "Unknown"
}

interface IntentTagProps {
  intent?: string
  size?: 'sm' | 'md'
  className?: string
}

/** intent 标签 - 鸿蒙风格圆角 chip */
export function IntentTag({ intent, size = 'sm', className = '' }: IntentTagProps) {
  const { locale } = useI18n()
  const meta = getIntentMeta(intent)
  const label = locale === 'en-US' && Object.prototype.hasOwnProperty.call(englishLabels, meta.label) ? englishLabels[meta.label] : meta.label
  const sizeClass = size === 'sm' ? 'text-[14px] px-2 py-0.5 gap-1' : 'text-base px-2.5 py-1 gap-1.5'

  return (
    <span
      className={`inline-flex items-center rounded-pill font-medium ${meta.bg} ${meta.color} ${sizeClass} ${className}`}
    >
      <span>{meta.icon}</span>
      <span>{label}</span>
      {intent && meta.label === '未识别' && (
        <span className="font-mono opacity-70 ml-0.5">{intent}</span>
      )}
    </span>
  )
}

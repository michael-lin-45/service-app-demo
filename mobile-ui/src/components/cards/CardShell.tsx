import type { ReactNode } from 'react'
import { RISK_BADGE_CLASS, riskBadgeText, riskMeta } from '../../data/productMeta'

/**
 * 卡片外壳 —— 统一 STYLE B 的卡片观感：大圆角、白底、分层阴影。
 *
 * 所有富卡片都套这一层，保证圆角/阴影/内边距只有一处定义，
 * 后续换风格只需改这里。
 */
export function CardShell({
  children,
  className = '',
  padded = true,
  delay = 0,
}: {
  children: ReactNode
  className?: string
  padded?: boolean
  /** 入场动画错峰（毫秒），让多张卡片依次浮现而不是齐刷刷出现 */
  delay?: number
}) {
  return (
    <div
      className={`card-enter bg-surface rounded-card shadow-card-hover overflow-hidden ${
        padded ? 'p-3.5' : ''
      } ${className}`}
      style={delay ? { animationDelay: `${delay}ms` } : undefined}
    >
      {children}
    </div>
  )
}

/** 卡片头部：图标 + 标题 + 右侧插槽 */
export function CardHead({
  icon,
  title,
  subtitle,
  badge,
  accent = 'grad-brand',
  right,
}: {
  icon?: string
  title: ReactNode
  subtitle?: ReactNode
  badge?: ReactNode
  accent?: string
  right?: ReactNode
}) {
  return (
    <div className="flex items-start gap-2.5">
      {icon !== undefined && (
        <div
          className={`w-7 h-7 rounded-[10px] ${accent} text-white flex items-center justify-center text-[16px] font-bold flex-shrink-0 shadow-sm`}
        >
          {icon}
        </div>
      )}
      <div className="flex-1 min-w-0">
        <div className="text-[17.5px] font-bold text-ink leading-snug tracking-tight">{title}</div>
        {subtitle && <div className="text-[14.5px] text-ink-3 mt-0.5 leading-snug">{subtitle}</div>}
      </div>
      {badge}
      {right}
    </div>
  )
}

/** 风险等级徽章 —— 配色由 riskMeta 的 tone 决定，文案由 riskBadgeText 统一（可单测） */
export function RiskBadge({ label, level }: { label?: string; level?: string }) {
  if (!label && !level) return null
  const meta = riskMeta(label ?? level)
  return (
    <span
      className={`text-[13.5px] font-bold px-1.5 py-1 rounded-md whitespace-nowrap flex-shrink-0 ${
        RISK_BADGE_CLASS[meta.tone]
      }`}
    >
      {riskBadgeText(label, level)}
    </span>
  )
}

/** 小圆角标签（底层资产、赛道等） */
export function Chip({ children, tone = 'neutral' }: { children: ReactNode; tone?: 'neutral' | 'brand' | 'warm' }) {
  const cls =
    tone === 'brand'
      ? 'bg-brand-tint text-brand-dark'
      : tone === 'warm'
        ? 'bg-warm-tint text-warm-dark'
        : 'bg-canvas text-ink-2'
  return <span className={`text-[13.5px] px-1.5 py-1 rounded-[5px] ${cls}`}>{children}</span>
}

/** 主按钮：暖色渐变药丸（B 风格的核心行动点） */
export function PrimaryButton({
  children,
  onClick,
  disabled,
  full,
  className = '',
}: {
  children: ReactNode
  onClick?: () => void
  disabled?: boolean
  full?: boolean
  className?: string
}) {
  return (
    <button
      type="button"
      onClick={onClick}
      disabled={disabled}
      className={`grad-warm text-white text-[15.5px] font-bold rounded-pill px-4 py-2 shadow-warm transition-transform active:scale-95 disabled:opacity-40 disabled:shadow-none ${
        full ? 'w-full' : ''
      } ${className}`}
    >
      {children}
    </button>
  )
}

/** 次按钮：白底描边 / 纯白浮起 */
export function GhostButton({
  children,
  onClick,
  disabled,
  full,
  className = '',
}: {
  children: ReactNode
  onClick?: () => void
  disabled?: boolean
  full?: boolean
  className?: string
}) {
  return (
    <button
      type="button"
      onClick={onClick}
      disabled={disabled}
      className={`bg-surface text-brand text-[15.5px] font-semibold rounded-pill px-4 py-2 shadow-card transition-transform active:scale-95 disabled:opacity-40 ${
        full ? 'w-full' : ''
      } ${className}`}
    >
      {children}
    </button>
  )
}

/** 品牌主按钮（蓝底渐变） */
export function BrandButton({
  children,
  onClick,
  disabled,
  className = '',
}: {
  children: ReactNode
  onClick?: () => void
  disabled?: boolean
  className?: string
}) {
  return (
    <button
      type="button"
      onClick={onClick}
      disabled={disabled}
      className={`grad-brand text-white text-[15.5px] font-bold rounded-pill px-4 py-2 shadow-brand transition-transform active:scale-95 disabled:opacity-40 ${className}`}
    >
      {children}
    </button>
  )
}

/** 指标格：大数字 + 小标签，等分带竖分隔 */
export function MetricStrip({
  metrics,
  tone = 'warm',
}: {
  metrics: Array<{ value: string; unit?: string; label: string }>
  tone?: 'warm' | 'ink' | 'brand'
}) {
  const valueCls =
    tone === 'warm' ? 'text-warm' : tone === 'brand' ? 'text-brand' : 'text-ink'
  return (
    <div className="flex mt-3">
      {metrics.map((m, i) => (
        <div key={m.label + i} className={i > 0 ? 'flex-1 pl-2.5 ml-2.5 border-l border-hair' : 'flex-1'}>
          {/* truncate：收益率正常是「3.5%」，但兜底被塞进整段文本时也不能撑破格子 */}
          <div className={`${valueCls} num text-[24px] font-extrabold leading-none tracking-tight truncate`}>
            {m.value}
            {m.unit && <span className="text-[15px] font-bold ml-px">{m.unit}</span>}
          </div>
          <div className="text-[13.5px] text-ink-3 mt-1.5 truncate">{m.label}</div>
        </div>
      ))}
    </div>
  )
}

/** 键值行（规格卡 / 账户分项） */
export function FieldRow({
  label,
  value,
  emphasize,
  hint,
  last,
}: {
  label: string
  value: ReactNode
  emphasize?: boolean
  hint?: string
  last?: boolean
}) {
  return (
    <div className={`flex items-start gap-3 py-2 ${last ? '' : 'border-b border-hair'}`}>
      <div className="text-[15px] text-ink-3 w-[68px] flex-shrink-0 pt-px">{label}</div>
      <div className="flex-1 min-w-0">
        <div
          className={`text-[16.5px] leading-snug ${
            emphasize ? 'font-bold text-warm num' : 'text-ink font-medium'
          }`}
        >
          {value}
        </div>
        {hint && <div className="text-[13.5px] text-ink-4 mt-0.5 truncate">{hint}</div>}
      </div>
    </div>
  )
}

/** 卡片底部的小字提示（风险提示、来源说明） */
export function CardFootnote({ children }: { children: ReactNode }) {
  return (
    <div className="mt-2.5 pt-2.5 border-t border-hair text-[13.5px] text-ink-4 leading-relaxed">
      {children}
    </div>
  )
}

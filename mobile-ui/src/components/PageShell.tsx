import type { ReactNode } from 'react'
import { CardShell } from './cards/CardShell'

/**
 * Tab 页统一骨架 —— STYLE B 的「渐变头图 + 悬浮内容面板」结构。
 *
 * ⚠️ 头图区域**刻意不画自己的渐变**：App 在手机屏幕最底层铺了一块 `grad-brand`
 * 背板，状态栏与各 Tab 的头部共享同一块渐变。任何一个头部再叠一层渐变都会
 * 出现拼接色缝（135° 渐变在两段上取色不同），所以头部必须保持透明。
 */
export function PageShell({ head, children }: { head: ReactNode; children: ReactNode }) {
  return (
    <div className="flex-1 flex flex-col overflow-hidden">
      {head}
      <div className="flex-1 overflow-y-auto harmony-scroll bg-canvas rounded-t-[22px] px-3 pt-3.5 pb-5 space-y-3">
        {children}
      </div>
    </div>
  )
}

/** 页头：白字标题 + 副标题，可选右侧插槽与额外内容（如资产大数字） */
export function PageHead({
  title,
  subtitle,
  right,
  children,
}: {
  title: string
  subtitle?: ReactNode
  right?: ReactNode
  children?: ReactNode
}) {
  return (
    <div className="relative flex-shrink-0 px-4 pt-1 pb-4">
      <div className="flex items-start gap-2">
        <div className="flex-1 min-w-0">
          <h1 className="text-[21px] font-bold text-white leading-tight tracking-tight">{title}</h1>
          {subtitle && <div className="text-[14.5px] text-white/70 mt-1">{subtitle}</div>}
        </div>
        {right}
      </div>
      {children}
    </div>
  )
}

/** 页头里的大金额 —— 头图上的视觉锚点 */
export function HeroAmount({
  label,
  value,
  unit = '元',
  meta,
}: {
  label: string
  value: string
  unit?: string
  meta?: ReactNode
}) {
  return (
    <div className="mt-4">
      <div className="text-[14.5px] text-white/75">{label}</div>
      <div className="num text-[33px] font-extrabold text-white leading-none tracking-tight mt-1.5">
        {unit === '元' ? <span className="text-[19px] font-bold mr-1 opacity-90">¥</span> : <span className="text-[19px] font-bold mr-1 opacity-90">CNY</span>}
        {value}
        {unit === '元' ? <span className="text-[15px] font-semibold ml-1.5 opacity-70">{unit}</span> : null}
      </div>
      {meta && <div className="mt-2.5 flex items-center gap-3.5 text-[14.5px] text-white/80">{meta}</div>}
    </div>
  )
}

/** 头图上的小徽章（VIP 等级、卡种等） */
export function HeadBadge({ children }: { children: ReactNode }) {
  return (
    <span className="text-[13.5px] font-bold text-white bg-white/20 px-2 py-1 rounded-md whitespace-nowrap flex-shrink-0">
      {children}
    </span>
  )
}

/** 内容区分组：小标题 + 内容，整组做错峰入场 */
export function Section({
  title,
  extra,
  children,
  delay = 0,
  className = '',
}: {
  title?: ReactNode
  extra?: ReactNode
  children: ReactNode
  /** 入场动画延迟（毫秒），让分组依次浮现 */
  delay?: number
  className?: string
}) {
  return (
    <section className={`card-enter ${className}`} style={{ animationDelay: `${delay}ms` }}>
      {title && (
        <div className="flex items-baseline justify-between px-1 mb-2">
          <h2 className="text-[16.5px] font-bold text-ink tracking-tight">{title}</h2>
          {extra && <span className="text-[14.5px] text-ink-3">{extra}</span>}
        </div>
      )}
      {children}
    </section>
  )
}

// ============================================================
// 磁贴配色
// ============================================================

export type TileTone = 'brand' | 'warm' | 'mint' | 'violet' | 'coral'

const TILE_TONE: Record<TileTone, string> = {
  brand: 'bg-brand-tint text-brand-dark',
  warm: 'bg-warm-tint text-warm-dark',
  mint: 'bg-mint-tint text-mint-dark',
  violet: 'bg-violet-tint text-violet-dark',
  coral: 'bg-coral-tint text-coral-dark',
}

/** 供需要自定义版式的页面复用同一套磁贴配色（避免各页自己写一遍三元表达式） */
export function tileToneClass(tone: TileTone = 'brand'): string {
  return TILE_TONE[tone]
}

// ============================================================
// 四宫格快捷入口
// ============================================================

export interface ActionItem {
  /** 磁贴里的单字，比 emoji 更克制、也更像银行 App */
  char: string
  label: string
  /** 点击后发给 AI 的原文 */
  send: string
  tone?: TileTone
}

export function ActionGrid({
  items,
  onPick,
  disabled,
}: {
  items: ActionItem[]
  onPick: (text: string) => void
  disabled?: boolean
}) {
  return (
    <CardShell padded={false}>
      <div className="grid grid-cols-4">
        {items.map((it) => (
          <button
            key={it.label}
            type="button"
            disabled={disabled}
            onClick={() => onPick(it.send)}
            className="flex flex-col items-center gap-1.5 py-3.5 transition-colors active:bg-canvas disabled:opacity-40"
          >
            <span
              className={`w-10 h-10 rounded-[14px] flex items-center justify-center text-[20px] font-bold ${
                TILE_TONE[it.tone ?? 'brand']
              }`}
            >
              {it.char}
            </span>
            <span className="text-[14.5px] font-medium text-ink-2">{it.label}</span>
          </button>
        ))}
      </div>
    </CardShell>
  )
}

// ============================================================
// AI 入口条 —— 引导用户把问题交给对话
// ============================================================

export function AiEntryBar({
  title,
  subtitle,
  send,
  onPick,
  disabled,
}: {
  title: string
  subtitle: string
  send: string
  onPick: (text: string) => void
  disabled?: boolean
}) {
  return (
    <button
      type="button"
      disabled={disabled}
      onClick={() => onPick(send)}
      className="w-full p-3 bg-gradient-to-r from-brand-tint to-violet-tint border border-brand/20 rounded-card flex items-center gap-3 text-left shadow-card transition-all active:scale-[0.99] disabled:opacity-50"
    >
      <span className="w-9 h-9 rounded-[12px] grad-brand text-white flex items-center justify-center text-[19px] flex-shrink-0 shadow-brand">
        ✦
      </span>
      <span className="flex-1 min-w-0">
        <span className="block text-[16.5px] font-bold text-ink leading-snug">{title}</span>
        <span className="block text-[14.5px] text-ink-3 mt-0.5 truncate">{subtitle}</span>
      </span>
      <svg className="w-4 h-4 text-ink-4 flex-shrink-0" viewBox="0 0 20 20" fill="none">
        <path d="M7 5l5 5-5 5" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" />
      </svg>
    </button>
  )
}

// ============================================================
// 分组导航列表
// ============================================================

export interface NavItem {
  char: string
  label: string
  tone?: TileTone
  /** 右侧说明文字 */
  value?: string
  /** 右侧徽章（默认标记等） */
  badge?: ReactNode
  /** 副标题，展示在 label 下方 */
  hint?: string
  /** 点击后发给 AI 的原文；不传则该行是纯展示（渲染成 div，不做禁用态置灰） */
  send?: string
}

export function NavList({
  items,
  onPick,
  disabled,
}: {
  items: NavItem[]
  onPick?: (text: string) => void
  disabled?: boolean
}) {
  return (
    <CardShell padded={false}>
      {items.map((it, i) => {
        const clickable = Boolean(it.send && onPick)
        const inner = (
          <>
            <span
              className={`w-7 h-7 rounded-[10px] flex items-center justify-center text-[16px] font-bold flex-shrink-0 ${
                TILE_TONE[it.tone ?? 'brand']
              }`}
            >
              {it.char}
            </span>
            <span className="flex-1 min-w-0">
              <span className="block text-[16.5px] font-medium text-ink truncate">{it.label}</span>
              {it.hint && <span className="block text-[14px] text-ink-3 mt-0.5">{it.hint}</span>}
            </span>
            {it.badge}
            {it.value && <span className="num text-[16px] font-semibold text-ink flex-shrink-0">{it.value}</span>}
            {clickable && (
              <svg className="w-3.5 h-3.5 text-ink-4 flex-shrink-0" viewBox="0 0 20 20" fill="none">
                <path d="M7 5l5 5-5 5" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" />
              </svg>
            )}
          </>
        )
        const rowCls = `w-full flex items-center gap-3 px-3.5 py-3 text-left ${
          i > 0 ? 'border-t border-hair' : ''
        }`

        // 纯展示行用 div：按钮的 disabled 态会把内容置灰，让「只是没链接」显得像「不可用」
        return clickable ? (
          <button
            key={it.label}
            type="button"
            disabled={disabled}
            onClick={() => it.send && onPick?.(it.send)}
            className={`${rowCls} transition-colors active:bg-canvas disabled:opacity-60`}
          >
            {inner}
          </button>
        ) : (
          <div key={it.label} className={rowCls}>
            {inner}
          </div>
        )
      })}
    </CardShell>
  )
}

// ============================================================
// 提示词（点击直接发问）
// ============================================================

export function PromptGrid({
  prompts,
  onPick,
  disabled,
  columns = 2,
}: {
  prompts: Array<{ label: string; send: string }>
  onPick: (text: string) => void
  disabled?: boolean
  columns?: 2 | 3
}) {
  return (
    <div className={`grid gap-2 ${columns === 3 ? 'grid-cols-3' : 'grid-cols-2'}`}>
      {prompts.map((p) => (
        <button
          key={p.label}
          type="button"
          disabled={disabled}
          onClick={() => onPick(p.send)}
          className="px-3 py-2.5 bg-surface border border-hair rounded-[14px] text-[15.5px] font-medium text-ink-2 text-left shadow-card transition-all hover:border-brand hover:text-brand active:scale-[0.97] disabled:opacity-50"
        >
          {p.label}
        </button>
      ))}
    </div>
  )
}

// ============================================================
// 极细占比条（持仓分布用）
// ============================================================

const BAR_TONE: Record<TileTone, string> = {
  brand: 'bg-brand',
  warm: 'bg-warm',
  mint: 'bg-mint',
  violet: 'bg-violet',
  coral: 'bg-coral',
}

export function ShareBar({ share, tone = 'brand' }: { share: string; tone?: TileTone }) {
  return (
    <div className="w-full h-1.5 rounded-pill bg-canvas overflow-hidden">
      <div className={`h-full rounded-pill ${BAR_TONE[tone]}`} style={{ width: share }} />
    </div>
  )
}

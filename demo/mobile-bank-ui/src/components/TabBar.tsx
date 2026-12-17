import type { TabKey } from '../types/chat'
import { useI18n } from '../lib/i18n'
import type { MessageKey } from '../locales'

interface TabBarProps {
  active: TabKey
  onChange: (tab: TabKey) => void
  disabled?: boolean
}

/** 选中态用品牌蓝，未选中用 ink-3（与 SVG 里的硬编码色值保持一致） */
const ACTIVE = '#1677FF'
const INACTIVE = '#959CA8'

const TABS: Array<{ key: TabKey; labelKey: MessageKey; icon: (active: boolean) => JSX.Element }> = [
  {
    key: 'chat',
    labelKey: 'tab.chat',
    icon: (a) => (
      <svg viewBox="0 0 24 24" fill="none" className="w-[22px] h-[22px]">
        <path
          d="M21 11.5a8.38 8.38 0 0 1-.9 3.8 8.5 8.5 0 0 1-7.6 4.7 8.38 8.38 0 0 1-3.8-.9L3 21l1.9-5.7a8.38 8.38 0 0 1-.9-3.8 8.5 8.5 0 0 1 4.7-7.6 8.38 8.38 0 0 1 3.8-.9h.5a8.48 8.48 0 0 1 8 8v.5z"
          stroke={a ? ACTIVE : INACTIVE}
          strokeWidth="2"
          strokeLinecap="round"
          strokeLinejoin="round"
          fill={a ? ACTIVE : 'none'}
          fillOpacity={a ? 0.12 : 0}
        />
      </svg>
    ),
  },
  {
    key: 'transfer',
    labelKey: 'tab.transfer',
    icon: (a) => (
      <svg viewBox="0 0 24 24" fill="none" className="w-[22px] h-[22px]">
        <path
          d="M17 1l4 4-4 4M3 11V9a4 4 0 0 1 4-4h14M7 23l-4-4 4-4m14-2v2a4 4 0 0 1-4 4H3"
          stroke={a ? ACTIVE : INACTIVE}
          strokeWidth="2"
          strokeLinecap="round"
          strokeLinejoin="round"
        />
      </svg>
    ),
  },
  {
    key: 'wealth',
    labelKey: 'tab.wealth',
    icon: (a) => (
      <svg viewBox="0 0 24 24" fill="none" className="w-[22px] h-[22px]">
        <path
          d="M12 2L2 7l10 5 10-5-10-5zM2 17l10 5 10-5M2 12l10 5 10-5"
          stroke={a ? ACTIVE : INACTIVE}
          strokeWidth="2"
          strokeLinecap="round"
          strokeLinejoin="round"
        />
      </svg>
    ),
  },
  {
    key: 'account',
    labelKey: 'tab.account',
    icon: (a) => (
      <svg viewBox="0 0 24 24" fill="none" className="w-[22px] h-[22px]">
        <path
          d="M20 21v-2a4 4 0 0 0-4-4H8a4 4 0 0 0-4 4v2"
          stroke={a ? ACTIVE : INACTIVE}
          strokeWidth="2"
          strokeLinecap="round"
          strokeLinejoin="round"
        />
        <circle
          cx="12"
          cy="7"
          r="4"
          stroke={a ? ACTIVE : INACTIVE}
          strokeWidth="2"
          fill={a ? ACTIVE : 'none'}
          fillOpacity={a ? 0.12 : 0}
        />
      </svg>
    ),
  },
]

/**
 * 底部 Tab 栏 —— STYLE B 的玻璃底栏：浅色半透明 + 上边界分隔线 + 选中项品牌蓝胶囊。
 */
export function TabBar({ active, onChange, disabled }: TabBarProps) {
  const { t } = useI18n()
  return (
    <div className="relative flex-shrink-0 bg-surface/95 glass border-t border-hair z-30">
      <div className="flex items-center justify-around px-1.5 pt-1.5 pb-4">
        {TABS.map((tab) => {
          const isActive = active === tab.key
          return (
            <button
              key={tab.key}
              type="button"
              onClick={() => !disabled && onChange(tab.key)}
              disabled={disabled}
              className={`flex flex-col items-center gap-1 px-3.5 py-1.5 rounded-[16px] transition-all ${
                isActive ? 'bg-brand-tint' : 'active:bg-canvas'
              } ${disabled ? 'opacity-50 cursor-not-allowed' : ''}`}
            >
              {tab.icon(isActive)}
              <span
                className={`text-[14px] leading-none ${
                  isActive ? 'text-brand font-bold' : 'text-ink-3 font-medium'
                }`}
              >
                {t(tab.labelKey)}
              </span>
            </button>
          )
        })}
      </div>
      {/* Home Indicator */}
      <div className="absolute bottom-1 left-1/2 -translate-x-1/2 w-32 h-1 rounded-pill bg-ink/20" />
    </div>
  )
}

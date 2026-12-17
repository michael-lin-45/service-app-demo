import { useEffect, useId, useRef, useState } from 'react'
import { useI18n } from '../lib/i18n'
import type { AppLocale } from '../lib/locale'

interface StatusBarProps {
  onSessionClick: () => void
  sessionId: string
  systemKey?: string | null
}

/**
 * 顶部状态栏
 *
 * 视觉约定：**所有 Tab 的头部都是品牌渐变**（见 App 顶层的 `grad-brand` 背板），
 * 所以这里一律用白字白图标、背景透明，与下面的头图连成一片。
 *
 * 高度取 44 → 48px 并把内容**贴底对齐**（`items-end`），一来真实机型的状态栏
 * 文字就压在顶部摄像头下方，二来给中间的挖孔摄像头留出净空 —— 否则居中胶囊
 * 会和 `PhoneFrame` 的挖孔圆点重叠。
 */
export function StatusBar({ onSessionClick, sessionId, systemKey }: StatusBarProps) {
  const { locale, setLocale, t } = useI18n()
  const [open, setOpen] = useState(false)
  const triggerRef = useRef<HTMLButtonElement>(null)
  const menuRef = useRef<HTMLDivElement>(null)
  const languageRegionRef = useRef<HTMLDivElement>(null)
  const menuId = useId()
  const [time, setTime] = useState(() => formatTime(new Date()))

  useEffect(() => {
    const id = setInterval(() => setTime(formatTime(new Date())), 30_000)
    return () => clearInterval(id)
  }, [])

  useEffect(() => {
    if (!open) return
    menuRef.current?.querySelector<HTMLButtonElement>('[aria-checked="true"]')?.focus()
    const dismiss = (event: PointerEvent) => {
      if (event.target instanceof Node && !languageRegionRef.current?.contains(event.target)) setOpen(false)
    }
    document.addEventListener('pointerdown', dismiss)
    return () => document.removeEventListener('pointerdown', dismiss)
  }, [open])

  const closeAndFocus = () => {
    setOpen(false)
    triggerRef.current?.focus()
  }

  return (
    <>
    <div className="relative h-12 flex-shrink-0 flex items-end justify-between px-5 pb-1 pt-2 text-white no-select z-40">
      {/* 左侧时间 */}
      <div className="w-14 num text-[17px] font-semibold tracking-tight leading-none pb-0.5">
        {time}
      </div>

      {/* 中间胶囊 —— session 入口（居中且贴底，挖孔摄像头在它正上方，互不遮挡） */}
      <button
        type="button"
        onClick={onSessionClick}
        className="absolute left-1/2 bottom-1 -translate-x-1/2 group"
        style={{ maxWidth: 'calc(100% - 240px)' }}
        title={t('session.current', { id: sessionId })}
      >
        <div className="flex items-center gap-1.5 px-2.5 py-1 rounded-pill bg-white/[0.18] transition-colors group-hover:bg-white/25 group-active:bg-white/30">
          <span className="w-1.5 h-1.5 rounded-full bg-mint-light animate-pulse flex-shrink-0" />
          <span className="min-w-0 max-w-[104px] truncate text-[14px] font-mono text-white/90">
            {sessionId}
          </span>
          <svg className="w-2.5 h-2.5 text-white/70 flex-shrink-0" viewBox="0 0 12 12" fill="none">
            <path
              d="M3 5L6 8L9 5"
              stroke="currentColor"
              strokeWidth="1.6"
              strokeLinecap="round"
              strokeLinejoin="round"
            />
          </svg>
        </div>
      </button>

      {/* 右侧图标：语言 + 信号 + WiFi + 电池。语言按钮不替换电量图标。 */}
      <div ref={languageRegionRef} className="relative z-10 flex items-end justify-end gap-1.5 pb-0.5">
        <button
          ref={triggerRef}
          type="button"
          aria-label={t('locale.switch')}
          aria-expanded={open}
          aria-haspopup="menu"
          aria-controls={open ? menuId : undefined}
          className="w-4 h-4 mb-px text-white/90"
          onClick={() => setOpen((value) => !value)}
          onKeyDown={(event) => {
            if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
              event.preventDefault()
              setOpen(true)
            }
          }}
        >
          <svg viewBox="0 0 16 16" fill="none" className="w-4 h-4">
            <circle cx="8" cy="8" r="6.2" stroke="currentColor" strokeWidth="1.3" />
            <path d="M2 8h12M8 2c1.8 1.8 1.8 10.2 0 12M8 2c-1.8 1.8-1.8 10.2 0 12" stroke="currentColor" strokeWidth="1.2" />
          </svg>
        </button>
        {open && (
          <div ref={menuRef} id={menuId} role="menu" aria-label={t('locale.switch')}
            className="absolute right-3 top-11 z-50 w-36 rounded-2xl bg-white text-ink shadow-lg p-1"
            onKeyDown={(event) => {
              if (event.key === 'Escape') {
                event.preventDefault()
                event.stopPropagation()
                closeAndFocus()
              } else if (event.key === 'Tab') {
                setOpen(false)
              } else if (['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(event.key)) {
                event.preventDefault()
                const items = Array.from(menuRef.current?.querySelectorAll<HTMLButtonElement>('[role="menuitemradio"]') ?? [])
                const current = items.indexOf(document.activeElement as HTMLButtonElement)
                const next = event.key === 'Home' ? 0 : event.key === 'End' ? items.length - 1
                  : (current + (event.key === 'ArrowDown' ? 1 : -1) + items.length) % items.length
                items[next]?.focus()
              }
            }}>
            {(['zh-CN', 'en-US'] as AppLocale[]).map((item) => (
              <button
                key={item}
                type="button"
                role="menuitemradio"
                aria-checked={locale === item}
                tabIndex={-1}
                className="flex w-full items-center justify-between rounded-xl px-3 py-2 text-left text-[14px]"
                onClick={() => {
                  setLocale(item)
                  closeAndFocus()
                }}
              >
                <span>{item === 'zh-CN' ? t('locale.zh') : t('locale.en')}</span>
                {locale === item ? <span aria-hidden="true">✓</span> : null}
              </button>
            ))}
          </div>
        )}
        {/* 信号 */}
        <div className="flex items-end gap-[2px]">
          <div className="w-[3px] h-1.5 bg-white/90 rounded-[1px]" />
          <div className="w-[3px] h-2.5 bg-white/90 rounded-[1px]" />
          <div className="w-[3px] h-3.5 bg-white/90 rounded-[1px]" />
          <div className="w-[3px] h-4 bg-white/90 rounded-[1px]" />
        </div>
        {/* WiFi */}
        <svg className="w-3.5 h-3.5 text-white/90" viewBox="0 0 14 14" fill="currentColor">
          <path d="M7 11.5a1 1 0 100-2 1 1 0 000 2zM3.5 8.5a5 5 0 017 0l-.7.7a4 4 0 00-5.6 0l-.7-.7zM1 6a8.5 8.5 0 0112 0l-.7.7a7.5 7.5 0 00-10.6 0L1 6z" />
        </svg>
        {/* 电池 */}
        <div className="flex items-center">
          <div className="relative w-6 h-3 border border-white/75 rounded-[3px] p-[1.5px]">
            <div className="h-full bg-white rounded-[1px]" style={{ width: '75%' }} />
          </div>
          <div className="w-0.5 h-1.5 bg-white/70 rounded-r-sm ml-[1px]" />
        </div>
      </div>
    </div>
    <div className="relative z-40 flex-shrink-0 flex justify-center px-4 pb-1 text-white/90">
      <span role="status" aria-label={t('runtime.systemLabel')} data-testid="runtime-system-badge"
        className="max-w-full truncate rounded-pill bg-white/10 px-2 py-0.5 text-[13px] font-mono"
        title={systemKey || t('runtime.unconfirmed')}>
        {systemKey || t('runtime.unconfirmed')}
      </span>
    </div>
    </>
  )
}

function formatTime(d: Date): string {
  return `${d.getHours().toString().padStart(2, '0')}:${d.getMinutes().toString().padStart(2, '0')}`
}

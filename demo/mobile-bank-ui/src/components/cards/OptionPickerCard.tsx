import { useState, type FormEvent } from 'react'
import type { CustomInputConfig, OptionItem } from '../../types/chat'
import { CardShell } from './CardShell'
import { useI18n } from '../../lib/i18n'

interface OptionPickerCardProps {
  title?: string
  subtitle?: string
  options: OptionItem[]
  customInput?: CustomInputConfig
  /** 点击选项后发往后端的文本 */
  onAnswer?: (value: string, label?: string) => void
  /** 高亮当前已选 */
  selected?: string
  disabled?: boolean
  footnote?: string
}

/**
 * 枚举选择卡片 —— 把纯文字追问变成「可点选的卡片」。
 *
 * 后端真实提问文案（`WealthPurchaseGraphConfig.formatAccountChoiceQuestion`）：
 * ```
 * 请选择扣款账户：
 * 1. 尾号****1234 储蓄卡
 * 2. 尾号****5678 理财户
 * ```
 * 渲染后每项带图标、可用余额、默认标记，点一下就选定。
 *
 * 回传策略：发**完整 label 原文**（而非序号）。原因：
 *  - 后端 `matchAccountFromList` 先按 last4 匹配，完整 label 必定包含 last4；
 *  - 同时用户消息会作为气泡出现在对话流里，发「尾号****1234 储蓄卡」比发「1」可读得多；
 *  - 完整文本也能让意图路由的 LLM 更稳地识别为「继续购买流程」。
 */
export function OptionPickerCard({
  title,
  subtitle,
  options,
  customInput,
  onAnswer,
  selected,
  disabled,
  footnote,
}: OptionPickerCardProps) {
  const { t } = useI18n()
  const [customValue, setCustomValue] = useState('')

  if (!options.length) return null

  const handleCustomSubmit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault()
    const value = customValue.trim()
    if (!value || disabled) return
    onAnswer?.(value)
    setCustomValue('')
  }

  return (
    <CardShell className="w-full">
      {/* ---------- 头部 ---------- */}
      <div className="flex items-center gap-2">
        <div className="w-6 h-6 rounded-full bg-brand-tint flex items-center justify-center flex-shrink-0">
          <svg viewBox="0 0 12 12" className="w-3 h-3 text-brand" fill="none">
            <path
              d="M2 6L5 9L10 3"
              stroke="currentColor"
              strokeWidth="2"
              strokeLinecap="round"
              strokeLinejoin="round"
            />
          </svg>
        </div>
        <div className="flex-1 min-w-0">
          <div className="text-[16.5px] font-bold text-ink leading-snug break-words">
            {title || t('question.choose')}
          </div>
          <div className="text-[13.5px] text-ink-3 mt-0.5">
            {subtitle || t('question.select')}
          </div>
        </div>
        <span className="text-[13.5px] text-ink-4 num flex-shrink-0">
          {selected ? t('question.selected') : t('question.count', { count: options.length })}
        </span>
      </div>

      {/* ---------- 选项列表 ---------- */}
      <div className="flex flex-col gap-2 mt-3">
        {options.map((opt, i) => {
          const value = opt.value ?? opt.label
          const isSelected = selected === value || selected === opt.label
          const isAmount = /^¥/.test(opt.label)
          return (
            <button
              key={`${opt.label}-${i}`}
              type="button"
              disabled={disabled}
              onClick={() => onAnswer?.(value, opt.label)}
              className={`card-enter w-full text-left rounded-[14px] px-3 py-2.5 flex items-center gap-2.5 transition-all ${
                isSelected
                  ? 'bg-brand-tint ring-2 ring-brand'
                  : disabled
                    ? // 已作答的历史卡片：只淡掉没选的，别让选中项也一起发灰
                      'bg-canvas opacity-60'
                    : 'bg-canvas hover:bg-brand-tint/60 hover:shadow-card active:scale-[0.98]'
              } ${isAmount ? 'justify-center' : ''}`}
              style={{ animationDelay: `${i * 45}ms` }}
            >
              {!isAmount && (
                <div
                  className={`w-8 h-8 rounded-[10px] flex items-center justify-center text-[16px] font-bold flex-shrink-0 ${
                    isSelected ? 'grad-brand text-white' : 'bg-surface text-brand shadow-card'
                  }`}
                >
                  {opt.icon ?? i + 1}
                </div>
              )}

              <div className={isAmount ? 'text-center' : 'flex-1 min-w-0'}>
                <div
                  className={`font-bold text-ink truncate ${
                    isAmount ? 'num text-[18px]' : 'text-[16.5px]'
                  }`}
                >
                  {opt.label}
                </div>
                {opt.sublabel && (
                  <div className="text-[13.5px] text-ink-3 mt-0.5 truncate num">{opt.sublabel}</div>
                )}
              </div>

              {opt.badge && (
                <span className="text-[13px] font-bold px-1.5 py-0.5 rounded-md bg-warm-tint text-warm-dark flex-shrink-0">
                  {opt.badge}
                </span>
              )}

              {!isAmount &&
                (isSelected && disabled ? (
                  // 已作答：把右侧箭头换成勾，明确「就是它」
                  <span className="w-4 h-4 rounded-full grad-brand text-white flex items-center justify-center flex-shrink-0">
                    <svg viewBox="0 0 12 12" className="w-2.5 h-2.5" fill="none">
                      <path
                        d="M2.5 6.2L4.8 8.5L9.5 3.5"
                        stroke="currentColor"
                        strokeWidth="1.8"
                        strokeLinecap="round"
                        strokeLinejoin="round"
                      />
                    </svg>
                  </span>
                ) : (
                  <svg
                    viewBox="0 0 20 20"
                    className={`w-4 h-4 flex-shrink-0 ${isSelected ? 'text-brand' : 'text-ink-4'}`}
                    fill="none"
                  >
                    <path
                      d="M7 5l5 5-5 5"
                      stroke="currentColor"
                      strokeWidth="2"
                      strokeLinecap="round"
                      strokeLinejoin="round"
                    />
                  </svg>
                ))}
            </button>
          )
        })}
      </div>

      {footnote && <div className="text-[13.5px] text-ink-4 mt-2.5 leading-relaxed">{footnote}</div>}

      {customInput && (
        <form onSubmit={handleCustomSubmit} className="mt-3 pt-3 border-t border-hair">
          <div className="text-[13.5px] text-ink-3 mb-1.5">
            {customInput.label || t('card.otherInput')}
          </div>
          <div className="flex items-center gap-2">
            <input
              type="text"
              value={customValue}
              onChange={(event) => setCustomValue(event.target.value)}
              placeholder={customInput.placeholder}
              aria-label={customInput.ariaLabel || customInput.placeholder}
              disabled={disabled}
              className="min-w-0 flex-1 px-3 py-2.5 bg-canvas rounded-[12px] text-[15.5px] text-ink placeholder:text-ink-4 outline-none focus:ring-2 focus:ring-brand/25 disabled:opacity-50"
            />
            <button
              type="submit"
              disabled={disabled || !customValue.trim()}
              className="px-3.5 py-2.5 text-[15px] text-white grad-brand rounded-[12px] font-semibold flex-shrink-0 transition-transform active:scale-95 disabled:opacity-35 disabled:shadow-none"
            >
              {customInput.submitLabel || t('card.submit')}
            </button>
          </div>
        </form>
      )}
    </CardShell>
  )
}

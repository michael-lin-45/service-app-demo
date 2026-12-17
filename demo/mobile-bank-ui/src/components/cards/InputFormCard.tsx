import { useState } from 'react'
import type { FormField } from '../../types/chat'
import { renderTemplate, sanitizeAmount } from '../../lib/formInput'
import { useI18n } from '../../lib/i18n'
import { CardShell } from './CardShell'

interface InputFormCardProps {
  title?: string
  subtitle?: string
  fields: FormField[]
  submitTemplate: string
  submitLabel?: string
  /** 提交时把渲染好的文本发给后端（走追问回答通道） */
  onSubmit?: (text: string) => void
  disabled?: boolean
  footnote?: string
}

/**
 * 表单卡 —— 给需要填写一个或多个值的追问用；金额字段可额外提供快捷回填。
 *
 * 首个场景是**转账金额**：转账仍可以输入凑份子 88、房租 3200、还钱 15000 等任意金额，
 * 同时给演示提供少量常用档位。点击档位只回填金额，不跳过选填的「备注（用途）」字段，
 * 后端 `TransferGraphConfig` 的提取器认 `purpose` 字段，就一起收在同一张卡里。
 *
 * 与 `OptionPickerCard` 的分工：**能穷举的用选项卡，不能穷举的用这张**。
 */
export function InputFormCard({
  title,
  subtitle,
  fields,
  submitTemplate,
  submitLabel,
  onSubmit,
  disabled,
  footnote,
}: InputFormCardProps) {
  const [values, setValues] = useState<Record<string, string>>({})
  const [submitted, setSubmitted] = useState(false)
  const { t } = useI18n()

  const locked = Boolean(disabled) || submitted
  // 只有必填项为空才拦住提交；备注这类选填项可以留空
  const missing = fields.some((f) => f.required !== false && !(values[f.key] ?? '').trim())
  const preview = renderTemplate(submitTemplate, values)

  const submit = () => {
    if (locked || missing) return
    setSubmitted(true)
    onSubmit?.(preview)
  }

  if (!fields.length) return null

  return (
    <CardShell className="w-full">
      {/* ---------- 头部 ---------- */}
      <div className="flex items-center gap-2">
        <div className="w-6 h-6 rounded-full bg-brand-tint flex items-center justify-center flex-shrink-0">
          <svg viewBox="0 0 12 12" className="w-3 h-3 text-brand" fill="none">
            <path
              d="M8.3 1.5l2.2 2.2-6.1 6.1-2.9.7.7-2.9 6.1-6.1z"
              stroke="currentColor"
              strokeWidth="1.4"
              strokeLinecap="round"
              strokeLinejoin="round"
            />
          </svg>
        </div>
        <div className="flex-1 min-w-0">
          <div className="text-[16.5px] font-bold text-ink leading-snug truncate">
            {title || t('form.fill')}
          </div>
          <div className="text-[13.5px] text-ink-3 mt-0.5">
            {subtitle || t('form.hint')}
          </div>
        </div>
        <span className="text-[13.5px] text-ink-4 flex-shrink-0">
          {submitted ? t('form.submitted') : t('form.fieldCount', { count: fields.length })}
        </span>
      </div>

      {/* ---------- 输入项 ---------- */}
      <div className="flex flex-col gap-2 mt-3">
        {fields.map((f, i) => (
          <div
            key={f.key}
            className={`card-enter bg-canvas rounded-[14px] px-3 py-2.5 transition-all ${
              locked ? 'opacity-60' : 'focus-within:ring-2 focus-within:ring-brand/25'
            }`}
            style={{ animationDelay: `${i * 45}ms` }}
          >
            <div className="flex items-center gap-2">
              <input
                value={values[f.key] ?? ''}
                onChange={(e) =>
                  setValues((prev) => ({
                    ...prev,
                    [f.key]: f.numeric ? sanitizeAmount(e.target.value) : e.target.value,
                  }))
                }
                placeholder={f.placeholder}
                disabled={locked}
                inputMode={f.numeric ? 'decimal' : 'text'}
                // 占位字用 ink-4（最浅一档）—— 是「提示」不是「内容」
                className="flex-1 min-w-0 bg-transparent text-[16.5px] font-medium text-ink placeholder:text-ink-4 placeholder:font-normal outline-none disabled:cursor-not-allowed"
              />
              {f.unit && <span className="text-[15px] font-semibold text-ink-3 flex-shrink-0">{f.unit}</span>}
            </div>
            {f.quickOptions?.length ? (
              <div className="flex flex-wrap gap-1.5 mt-2">
                {f.quickOptions.map((option) => {
                  const selected = values[f.key] === option.value
                  return (
                    <button
                      key={`${f.key}-${option.value}`}
                      type="button"
                      disabled={locked}
                      onClick={() =>
                        setValues((prev) => ({
                          ...prev,
                          [f.key]: option.value,
                        }))
                      }
                      className={`px-2.5 py-1 text-[13px] rounded-full border transition-colors disabled:cursor-not-allowed ${
                        selected
                          ? 'border-brand bg-brand-tint text-brand font-semibold'
                          : 'border-hair bg-white text-ink-2 hover:border-brand/50 hover:text-brand'
                      }`}
                    >
                      {option.label}
                    </button>
                  )
                })}
              </div>
            ) : null}
          </div>
        ))}
      </div>

      {/* ---------- 提交 ---------- */}
      <button
        type="button"
        onClick={submit}
        disabled={locked || missing}
        className="w-full mt-3 py-2.5 grad-brand text-white text-[16.5px] font-semibold rounded-[14px] shadow-brand transition-transform active:scale-[0.98] disabled:opacity-35 disabled:shadow-none"
      >
        {submitted ? t('form.submitted') : submitLabel || t('card.confirm')}
      </button>

      {footnote && <div className="text-[13.5px] text-ink-4 mt-2.5 leading-relaxed">{footnote}</div>}
    </CardShell>
  )
}

import type { AccountSummary } from '../../types/chat'
import { useI18n } from '../../lib/i18n'

interface AccountSummaryCardProps {
  title?: string
  account: AccountSummary
  onSend?: (text: string) => void
  actions?: Array<{ label: string; send?: string }>
  disabled?: boolean
}

const TONE_BAR: Record<string, string> = {
  brand: 'grad-brand',
  warm: 'grad-warm',
  violet: 'bg-violet',
  mint: 'grad-mint',
}

/**
 * 账户资产概览卡 —— 把「账户余额」纯文本流水账升级成可读版式。
 *
 * 数据全部来自后端文本（`lib/richParse.ts` 的 `parseAccountSummary`），
 * 这里只负责排版。2026-11-08 裁定后后端只产出「可用余额」，「总资产」段
 * 缺失时整段不渲染；占比条是本地计算的**派生比例**，不是后端提供的数字。
 */
export function AccountSummaryCard({
  title,
  account,
  onSend,
  actions,
  disabled,
}: AccountSummaryCardProps) {
  const { t } = useI18n()
  const isAccountBalance = !!account.available && !!(account.accountLabel || account.currency)
  const availableOnly = isAccountBalance && !account.total
  const balanceTitle = availableOnly ? t('page.availableFull') : t('card.accountBalance')
  const parseNum = (s?: string) => Number((s ?? '').replace(/[,，]/g, '')) || 0

  // 持仓占比：只用于画条，属展示层派生量
  const holdingTotal = (account.breakdowns ?? []).reduce((sum, b) => sum + parseNum(b.value), 0)
  const toneOrder = ['brand', 'warm', 'violet', 'mint'] as const

  return (
    <div className="w-full card-enter" data-card-type={isAccountBalance ? 'ACCOUNT_BALANCE' : undefined}>
      <div className="bg-surface rounded-card shadow-card-hover overflow-hidden">
        {/* ---------- 资产头图 ---------- */}
        <div className="grad-brand relative overflow-hidden px-4 pt-3.5 pb-4 text-white">
          {/* 装饰光斑 */}
          <div className="absolute -right-8 -top-12 w-32 h-32 rounded-full bg-white/10 pointer-events-none" />
          <div className="absolute -left-6 -bottom-14 w-24 h-24 rounded-full bg-white/[0.07] pointer-events-none" />

          <div className="relative">
            {account.accountLabel && (
              <div className="text-[13.5px] text-white/70 mb-1">{account.accountLabel}</div>
            )}
            {(availableOnly || account.total) && (
              <>
                <div className="text-[14px] text-white/70 tracking-wide">
                  {isAccountBalance ? balanceTitle : account.totalLabel ?? t('page.total')}
                </div>
                <div className="num text-[34px] font-extrabold leading-none tracking-tight mt-1.5">
                  {availableOnly ? account.available : account.total}
                  {isAccountBalance && account.currency && <span className="ml-2 text-[15px]">{account.currency}</span>}
                </div>
              </>
            )}

            {((!availableOnly && account.available) || account.frozen) && (
              <div className="flex gap-5 mt-3.5">
                {!availableOnly && account.available && (
                  <div>
                    <div className="text-[13.5px] text-white/65">
                      {account.availableLabel ?? t('card.availableNow')}
                    </div>
                    <div className="num text-[17px] font-bold mt-0.5">{account.available}</div>
                  </div>
                )}
                {account.frozen && (
                  <div>
                    <div className="text-[13.5px] text-white/65">{t('card.frozenNow')}</div>
                    <div className="num text-[17px] font-bold mt-0.5">{account.frozen}</div>
                  </div>
                )}
                {account.currency && (
                  <div>
                    <div className="text-[13.5px] text-white/65">币种</div>
                    <div className="num text-[17px] font-bold mt-0.5">{account.currency}</div>
                  </div>
                )}
              </div>
            )}
          </div>
        </div>

        {/* ---------- 持仓占比条 ---------- */}
        {account.breakdowns && account.breakdowns.length > 0 && (
          <div className="px-4 pt-3.5">
            <div className="flex items-baseline justify-between">
              <span className="text-[15.5px] font-bold text-ink">{t('card.mixTitle')}</span>
              <span className="text-[13.5px] text-ink-4 num">
                {t('card.sum', { amount: holdingTotal.toLocaleString('zh-CN', { maximumFractionDigits: 2 }) })}
              </span>
            </div>

            {/* 堆叠占比条 */}
            {holdingTotal > 0 && (
              <div className="flex h-1.5 rounded-pill overflow-hidden mt-2.5 gap-px">
                {account.breakdowns.map((b, i) => (
                  <div
                    key={b.label + i}
                    className={TONE_BAR[toneOrder[i % toneOrder.length]]}
                    style={{ width: `${Math.max(2, (parseNum(b.value) / holdingTotal) * 100)}%` }}
                  />
                ))}
              </div>
            )}

            {/* 明细行 */}
            <div className="mt-2.5">
              {account.breakdowns.map((b, i) => (
                <div
                  key={b.label + i}
                  className="flex items-center gap-2 py-2 border-b border-hair last:border-0"
                >
                  <span
                    className={`w-1.5 h-1.5 rounded-full flex-shrink-0 ${
                      TONE_BAR[toneOrder[i % toneOrder.length]]
                    }`}
                  />
                  <span className="text-[15.5px] text-ink font-medium flex-shrink-0">{b.label}</span>
                  {b.hint && (
                    <span className="text-[13.5px] text-ink-4 truncate flex-1 min-w-0">{b.hint}</span>
                  )}
                  <span className="num text-[16px] font-bold text-ink ml-auto flex-shrink-0">
                    {b.value}
                  </span>
                </div>
              ))}
            </div>
          </div>
        )}

        {/* ---------- 收支 ---------- */}
        {account.cashflow && account.cashflow.length > 0 && (
          <div className="px-4 pt-3.5">
            <div className="text-[15.5px] font-bold text-ink mb-2">{t('card.months', { count: account.cashflow.length })}</div>
            <div className="rounded-[12px] bg-canvas overflow-hidden">
              <div className="flex text-[13.5px] text-ink-3 px-2.5 py-1.5">
                <span className="flex-1">{t('card.month')}</span>
                <span className="w-[68px] text-right">{t('card.in')}</span>
                <span className="w-[68px] text-right">{t('card.out')}</span>
                <span className="w-[68px] text-right">{t('card.net')}</span>
              </div>
              {account.cashflow.map((c, i) => (
                <div
                  key={c.label + i}
                  className="flex items-center text-[14.5px] px-2.5 py-2 border-t border-hair"
                >
                  <span className="flex-1 text-ink-2 truncate">{c.label}</span>
                  <span className="w-[68px] text-right num text-mint-dark font-semibold">{c.income}</span>
                  <span className="w-[68px] text-right num text-coral font-semibold">{c.expense}</span>
                  <span
                    className={`w-[68px] text-right num font-bold ${
                      c.net.startsWith('-') ? 'text-coral' : 'text-ink'
                    }`}
                  >
                    {c.net.startsWith('-') ? '' : '+'}
                    {c.net}
                  </span>
                </div>
              ))}
            </div>
          </div>
        )}

        {/* ---------- KPI 胶囊 ---------- */}
        {account.kpis && account.kpis.length > 0 && (
          <div className="px-4 pt-3 flex flex-wrap gap-1.5">
            {account.kpis.map((k, i) => (
              <div
                key={k.label + i}
                className="flex items-baseline gap-1.5 bg-canvas rounded-pill px-2.5 py-1.5"
              >
                <span className="text-[13.5px] text-ink-3">{k.label}</span>
                <span
                  className={`num text-[15.5px] font-bold ${
                    k.tone === 'up' ? 'text-mint-dark' : k.tone === 'down' ? 'text-coral' : 'text-ink'
                  }`}
                >
                  {k.value}
                </span>
              </div>
            ))}
          </div>
        )}

        {/* ---------- 操作 ---------- */}
        {actions && actions.length > 0 && (
          <div className="flex gap-2 p-4 pt-3.5">
            {actions.map((a, i) => (
              <button
                key={a.label + i}
                type="button"
                disabled={disabled || !a.send}
                onClick={() => a.send && onSend?.(a.send)}
                className={
                  i === 0
                    ? 'grad-brand text-white text-[15.5px] font-bold rounded-pill py-2.5 flex-1 shadow-brand transition-transform active:scale-95 disabled:opacity-40'
                    : 'bg-canvas text-ink-2 text-[15.5px] font-semibold rounded-pill py-2.5 flex-1 transition-transform active:scale-95 disabled:opacity-40'
                }
              >
                {a.label}
              </button>
            ))}
          </div>
        )}
      </div>

      {title && <div className="text-[13.5px] text-ink-4 mt-1.5 px-1">{t('card.source')}</div>}
    </div>
  )
}

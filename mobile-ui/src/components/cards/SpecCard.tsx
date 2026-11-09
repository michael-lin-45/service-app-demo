import type { RichCard } from '../../types/chat'
import { CardShell, FieldRow, GhostButton, PrimaryButton, RiskBadge } from './CardShell'
import { riskMeta } from '../../data/productMeta'
import { ORDER_STATUS_LABELS } from '../../lib/richParse'
import { getActiveLocale } from '../../lib/locale'

const ENGLISH_ORDER_STATUS: Record<string, string> = {
  ACCEPTED: 'Accepted',
  PROCESSING: 'Processing',
  COMPLETED: 'Completed',
  FAILED: 'Failed',
  CANCELLED: 'Cancelled',
}

/** 需要高亮显示的字段（数值型结论优先；中英文判等，务必与 purchaseLabel 输出一致） */
const EMPHASIS_KEYS = [
  '年化收益率', '历史年化收益率', '综合评分', '净值', '购买金额',
  'Annualized Return', 'Historical Annualized Return', 'Overall Score', 'NAV', 'Amount',
]

/** 字段值的语义着色 */
function valueTone(label: string, value: string): 'up' | 'down' | 'warn' | 'plain' {
  if (/收益|净收入|收入|return|income|yield/i.test(label) && /[\d]/.test(value)) return 'up'
  if (/费率|支出|风险|fee|expense|risk/i.test(label)) return 'warn'
  return 'plain'
}

/**
 * 订单状态徽章 —— `订单状态` 字段不进气值表，而是渲染成一枚状态药丸。
 * 后端给的是英文枚举（ACCEPTED / PROCESSING / FAILED…），这里做一次中文化。
 */
function StatusBadge({ value }: { value: string }) {
  const key = value.trim().toUpperCase()
  const label = (getActiveLocale() === 'en-US' ? ENGLISH_ORDER_STATUS : ORDER_STATUS_LABELS)[key] ?? value
  const cls =
    key === 'FAILED' || key === 'CANCELLED'
      ? 'bg-coral-tint text-coral-dark'
      : key === 'ACCEPTED' || key === 'COMPLETED'
        ? 'bg-mint-tint text-mint-dark'
        : 'bg-brand-tint text-brand-dark'
  return (
    <span
      className={`text-[13.5px] font-bold px-1.5 py-1 rounded-md whitespace-nowrap flex-shrink-0 ${cls}`}
    >
      {label}
    </span>
  )
}

/**
 * 规格卡 —— 键值清单的结构化呈现。覆盖三类内容：
 *
 * 1. **产品解读**（`wealthInterpret()`）：
 *    ```
 *    【稳利宝稳健版】产品解读
 *    - 产品代码: WLB-WJ
 *    - 风险等级: R2(中低风险)
 *    ```
 * 2. **交易确认**（`buildConfirmationPrompt()`）—— 字段行没有列表符，
 *    带一个「确认无误，提交」按钮，把后端要的复述文本拼好挂上去。
 * 3. **交易回执**（`formatResultNode()`）—— 带订单状态徽章。
 *
 * 风险等级与订单状态这两个字段会从字段表里抽出来变成右侧徽章，其余逐行渲染。
 */
export function SpecCard({
  card,
  onSend,
  disabled,
}: {
  card: RichCard
  onSend?: (text: string) => void
  disabled?: boolean
}) {
  const fields = card.fields ?? []
  if (!fields.length) return null

  const en = getActiveLocale() === 'en-US'
  const riskField = fields.find((f) => f.label === '风险等级' || f.label === 'Risk')
  const statusField = fields.find((f) => f.label === '订单状态' || f.label === 'Status')
  // 已变成徽章的字段不再重复进字段表
  const displayFields = fields.filter((f) =>
    f.label !== '风险等级' && f.label !== 'Risk' && f.label !== '订单状态' && f.label !== 'Status')
  const isReceipt = card.title === '交易回执' || card.title === 'Transaction receipt'

  return (
    <CardShell className="w-full">
      {/* 头部 */}
      <div className="flex items-center gap-2.5">
        <div className="w-7 h-7 rounded-[10px] grad-brand text-white flex items-center justify-center text-[16px] font-bold flex-shrink-0">
          {isReceipt ? '🧾' : '📋'}
        </div>
        <div className="flex-1 min-w-0">
          <div className="text-[17px] font-bold text-ink leading-snug">{card.title ?? (en ? 'Details' : '详细信息')}</div>
          {/* 不加 truncate：确认卡的副标题是「请完整复述…」这类行动指引，截断会丢信息 */}
          <div className="text-[13.5px] text-ink-3 mt-0.5 leading-snug">
            {card.subtitle ?? (en ? `${fields.length} metrics` : `${fields.length} 项指标`)}
          </div>
        </div>
        {riskField && <RiskBadge label={riskField.value} />}
        {statusField && <StatusBadge value={statusField.value} />}
      </div>

      {/* 字段表 */}
      <div className="mt-2.5">
        {displayFields.map((f, i) => {
          const emphasize = EMPHASIS_KEYS.includes(f.label)
          const tone = valueTone(f.label, f.value)
          return (
            <FieldRow
              key={f.label + i}
              label={f.label}
              last={i === displayFields.length - 1}
              emphasize={emphasize}
              value={
                emphasize ? (
                  // 收益率这类结论值：把数字放大，单位缩小
                  <span className="num text-[19px] font-extrabold text-warm">
                    {f.value}
                  </span>
                ) : tone === 'up' ? (
                  <span className="num text-mint-dark font-semibold">{f.value}</span>
                ) : tone === 'warn' ? (
                  <span className="num text-ink-2">{f.value}</span>
                ) : (
                  <span>{f.value}</span>
                )
              }
            />
          )
        })}
      </div>

      {/* 动作区：确认卡的「确认无误，提交」这类一键操作 */}
      {!!card.actions?.length && (
        <div className="mt-3 flex gap-2">
          {card.actions.map((a, i) =>
            a.style === 'secondary' ? (
              <GhostButton
                key={a.label + i}
                full
                disabled={disabled || !a.send || !onSend}
                onClick={() => a.send && onSend?.(a.send)}
              >
                {a.label}
              </GhostButton>
            ) : (
              <PrimaryButton
                key={a.label + i}
                full
                disabled={disabled || !a.send || !onSend}
                onClick={() => a.send && onSend?.(a.send)}
              >
                {a.label}
              </PrimaryButton>
            )
          )}
        </div>
      )}

      {card.footnote && (
        <div className="mt-2.5 pt-2.5 border-t border-hair text-[13.5px] text-ink-4 leading-relaxed">
          {card.footnote}
        </div>
      )}
    </CardShell>
  )
}

/** 对比表 —— 多产品横向比较（后端 `portfolioCompare` 的 Markdown 表格也会走到这里） */
export function CompareCard({ card }: { card: RichCard }) {
  const headers = card.compareHeaders ?? []
  const rows = card.compareRows ?? []
  if (!headers.length || !rows.length) return null

  return (
    <CardShell className="w-full" padded={false}>
      <div className="px-3.5 pt-3.5 pb-1">
        <div className="text-[17px] font-bold text-ink">{card.title ?? (getActiveLocale() === 'en-US' ? 'Product comparison' : '产品对比')}</div>
        {card.subtitle && <div className="text-[13.5px] text-ink-3 mt-0.5">{card.subtitle}</div>}
      </div>
      <div className="overflow-x-auto harmony-scroll">
        <table className="w-full border-collapse text-[14.5px]">
          <thead>
            <tr>
              {headers.map((h, i) => (
                <th
                  key={h + i}
                  className={`text-left font-bold text-brand-dark bg-brand-tint px-3 py-2 whitespace-nowrap ${
                    i === 0 ? '' : 'text-center'
                  }`}
                >
                  {h}
                </th>
              ))}
            </tr>
          </thead>
          <tbody>
            {rows.map((r, ri) => (
              <tr key={r.label + ri} className="border-t border-hair">
                <td className="px-3 py-2 text-ink-3 whitespace-nowrap">{r.label}</td>
                {r.values.map((v, vi) => (
                  <td
                    key={vi}
                    className="px-3 py-2 text-center text-ink font-medium num whitespace-nowrap"
                  >
                    {v}
                  </td>
                ))}
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      {card.footnote && (
        <div className="px-3.5 pb-3.5 pt-2 text-[13.5px] text-ink-4 leading-relaxed">{card.footnote}</div>
      )}
    </CardShell>
  )
}

/** 给规格卡补上风险徽章用（导出以便单测断言） */
export { riskMeta }

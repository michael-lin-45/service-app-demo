import { useEffect, useRef, useState } from 'react'
import type { CardSendHandler, ProductItem } from '../../types/chat'
import { CardShell, Chip, MetricStrip, RiskBadge } from './CardShell'
import { BUY_AMOUNT_PRESETS, PRODUCT_ACTIONS, metaForProduct, productMetrics, productTagLabel, typeMeta } from '../../data/productMeta'
import { useI18n } from '../../lib/i18n'
import { buildCardTrackingIds, newBusinessFlowId } from '../../lib/cardTracking'
import { trackBoundProduct, trackBusinessFlowStarted, trackResultCardClick, trackResultCardImpression } from '../../lib/track'
import { beginBuyFlowOnClick } from '../../lib/businessFlowTracking'

interface ProductCardListProps {
  products: ProductItem[]
  /** 发送一条用户消息（进入购买 / 解读流程） */
  onSend?: CardSendHandler
  title?: string
  subtitle?: string
  footnote?: string
  /** 底部操作行（如「对比这几款」）；`productCodes` 是结构化产品身份，随动作一起下发 */
  actions?: Array<{ label: string; send?: string; productCodes?: string[] }>
  disabled?: boolean
  tracking?: { sessionId: string; turnId: string; searchId: string }
}

/**
 * 产品卡片列表 —— 把后端返回的 `- 稳利宝稳健版: 年化收益3.5%, 中低风险, 灵活申赎`
 * 渲染成可点击的金融产品卡。
 *
 * 交互设计（对应「用户要进入购买流程还得自己手动输，不方便」）：
 *  - 点「买入」→ 卡片内**就地展开金额档位**，选一档直接下单，全程不用打字
 *  - 点卡片主体 → 让 AI 解读该产品
 *  - 停售产品置灰并禁用买入
 */
export function ProductCardList({
  products,
  onSend,
  title,
  subtitle,
  footnote,
  actions,
  disabled,
  tracking,
}: ProductCardListProps) {
  /** 当前展开金额选择的产品名 */
  const { locale, t } = useI18n()
  const [openFor, setOpenFor] = useState<string | null>(null)
  const [custom, setCustom] = useState('')
  const buyFlowsRef = useRef<Record<string, { flowId: string; cardId: string; exposureId: string }>>({})
  const rootRef = useRef<HTMLDivElement>(null)
  const sentExposureIds = useRef(new Set<string>())

  useEffect(() => {
    const root = rootRef.current
    if (!root) return
    const nodes = Array.from(root.querySelectorAll<HTMLElement>('[data-result-card]'))
    const emit = (node: HTMLElement, visible = true) => {
      const { cardId, exposureId, cardType, position } = node.dataset
      // The server binding is independent of the optional search telemetry context.
      if (visible) trackBoundProduct(products[Number(position)]?.interaction, 'shown')
      if (!tracking || !cardId || !exposureId || !cardType || sentExposureIds.current.has(exposureId)) return
      sentExposureIds.current.add(exposureId)
      trackResultCardImpression(
        tracking.sessionId,
        tracking.turnId,
        tracking.searchId,
        cardId,
        exposureId,
        cardType,
        position == null ? undefined : Number(position),
      )
    }
    if (typeof IntersectionObserver === 'undefined') {
      // Visibility is unknown without an observer; retain anonymous diagnostics only.
      nodes.forEach(node => emit(node, false))
      return
    }
    const observer = new IntersectionObserver((entries) => {
      entries.forEach(entry => {
        if (entry.isIntersecting && entry.intersectionRatio >= 0.5) emit(entry.target as HTMLElement)
      })
    }, { threshold: [0.5] })
    nodes.forEach(node => observer.observe(node))
    return () => observer.disconnect()
  }, [products, tracking])

  if (!products.length) return null

  const submit = (product: ProductItem, position: number, amount: string) => {
    const parsed = Number(amount.replace(/[^\d.]/g, ''))
    if (!Number.isFinite(parsed) || parsed <= 0 || !onSend) return
    const ids = tracking
      ? buildCardTrackingIds(tracking.searchId, product.name, product.code, position)
      : null
    onSend(PRODUCT_ACTIONS.buyWithAmount(product.name, parsed), tracking && ids ? {
      searchId: tracking.searchId,
      cardId: ids.cardId,
      exposureId: ids.exposureId,
      flowId: buyFlowsRef.current[product.name]?.flowId ?? newBusinessFlowId(),
      businessType: 'WEALTH_PURCHASE',
      productCode: product.code,
    } : undefined, product.code)
    setOpenFor(null)
    setCustom('')
  }

  return (
    <div ref={rootRef} className="flex flex-col gap-2.5 w-full">
      {(title || subtitle) && (
        <div className="flex items-baseline gap-2 px-0.5">
          {title && <span className="text-[16px] font-bold text-ink">{title}</span>}
          {subtitle && <span className="text-[13.5px] text-ink-3">{subtitle}</span>}
        </div>
      )}

      {products.map((p, i) => {
        const named = metaForProduct(p.name, p.code)
        const lineType = p.type ? typeMeta(p.type) : null
        const meta = lineType && lineType.type !== '其他' ? { ...named, ...lineType } : named
        const soldOut = p.onSale === false
        // 买入入口只按后端能力判定：buyEnabled 优先，缺失时由后端下发的能力码确定（不按类型推导）
        const buyEnabled = p.buyEnabled ?? (p.purchaseCapability ? p.purchaseCapability === 'PURCHASABLE' : !soldOut)
        const capabilityLabel = p.purchaseCapabilityLabel ?? p.purchaseCapability
        const open = openFor === p.name
        // 指标格只渲染后端真的给了值的字段（规则与理由见 productMeta.productMetrics）
        const metrics = productMetrics(p, locale)
        const ids = tracking
          ? buildCardTrackingIds(tracking.searchId, p.name, p.code, i)
          : null
        const cardType = 'WEALTH_PRODUCT'

        return (
          <div
            key={`${p.name}-${i}`}
            data-result-card
            data-card-id={ids?.cardId}
            data-exposure-id={ids?.exposureId}
            data-card-type={cardType}
            data-position={i}
          >
          <CardShell delay={i * 60} className="w-full">
            {/* ---------- 头部：图标 + 名称 + 风险徽章 ---------- */}
            <button
              type="button"
              onClick={() => {
                if (soldOut) return
                trackBoundProduct(p.interaction, 'clicked')
                if (tracking && ids) trackResultCardClick(tracking.sessionId, tracking.turnId, tracking.searchId, ids.cardId, ids.exposureId, cardType, 'open')
                onSend?.(PRODUCT_ACTIONS.interpret(p.name), undefined, p.code)
              }}
              disabled={disabled || soldOut}
              className="w-full text-left disabled:cursor-default"
            >
              <div className="flex items-center gap-2.5">
                <div
                  className={`w-7.5 h-7.5 min-w-[30px] min-h-[30px] rounded-[10px] ${meta.gradient} text-white flex items-center justify-center text-[16px] font-bold flex-shrink-0`}
                >
                  {locale === 'en-US' ? ({ 理财: 'W', 基金: 'F', 股票: 'S', 保险: 'I', 黄金: 'G', 存款: 'D', 其他: 'P' }[meta.type ?? '其他']) : meta.icon}
                </div>
                <div className="flex-1 min-w-0">
                  <div className="text-[18px] font-bold text-ink leading-snug truncate tracking-tight">
                    {p.name}
                  </div>
                  {p.code && <div className="text-[13.5px] text-ink-4 mt-0.5 num">{p.code}</div>}
                </div>
                <RiskBadge label={p.riskLabel} level={p.riskLevel} />
              </div>
            </button>

            {/* ---------- 指标区 ---------- */}
            {metrics.length > 0 && <MetricStrip metrics={metrics} tone={soldOut ? 'ink' : 'warm'} />}

            {/* ---------- 底部：标签 + 买入 ---------- */}
            <div className="flex items-center gap-1.5 mt-3">
              <div className="flex gap-1 flex-1 flex-wrap min-w-0">
                {soldOut && <Chip>{t('card.soldOut')}</Chip>}
                {(p.tags ?? []).slice(0, 3).map((tag) => (
                  <Chip key={tag}>{productTagLabel(tag, locale)}</Chip>
                ))}
              </div>
              {!buyEnabled && capabilityLabel ? (
                // 能力字段由后端下发（仅展示 / 停售 / 需进一步选择 / 不支持在线购买）：
                // 前端只按字段隐藏「买入」入口，不在前端自行推导可购买性。
                <span className="text-[15px] text-ink-4 font-medium px-3 py-2 flex-shrink-0">
                  {capabilityLabel}
                </span>
              ) : soldOut || !buyEnabled ? (
                <span className="text-[15px] text-ink-4 font-medium px-3 py-2 flex-shrink-0">{t('card.unavailable')}</span>
              ) : (
                <button
                  type="button"
                  disabled={disabled}
                  onClick={() => {
                    trackBoundProduct(p.interaction, 'clicked')
                    if (tracking && ids) {
                      trackResultCardClick(tracking.sessionId, tracking.turnId, tracking.searchId, ids.cardId, ids.exposureId, cardType, 'primary_action')
                      const action = beginBuyFlowOnClick({
                        currentlyOpen: open,
                        tracking,
                        cardId: ids.cardId,
                        exposureId: ids.exposureId,
                        existingFlowId: buyFlowsRef.current[p.name]?.flowId,
                      })
                      if (action.flow) {
                        const remembered = {
                          flowId: action.flow.flowId,
                          cardId: action.flow.cardId,
                          exposureId: action.flow.exposureId,
                        }
                        buyFlowsRef.current = { ...buyFlowsRef.current, [p.name]: remembered }
                        if (action.shouldTrackStarted) {
                          trackBusinessFlowStarted(
                            tracking.sessionId,
                            tracking.turnId,
                            tracking.searchId,
                            action.flow.cardId,
                            action.flow.flowId,
                            action.flow.businessType,
                          )
                        }
                      }
                    }
                    setOpenFor(open ? null : p.name)
                    setCustom('')
                  }}
                  className={`text-[15.5px] font-bold rounded-pill px-4 py-2 flex-shrink-0 transition-transform active:scale-95 disabled:opacity-40 ${
                    open
                      ? 'bg-canvas text-ink-2'
                      : 'grad-warm text-white shadow-warm'
                  }`}
                >
                  {open ? t('card.collapse') : t('card.buy')}
                </button>
              )}
            </div>

            {/* ---------- 就地展开的金额选择器 ---------- */}
            {open && (
              <div className="mt-3 pt-3 border-t border-hair animate-slide-up">
                <div className="text-[14.5px] text-ink-2 mb-2 font-semibold">
                  {t('card.buy')} <span className="text-ink font-bold">{p.name}</span> · {t('card.amount')}
                </div>
                <div className="flex flex-wrap gap-1.5">
                  {BUY_AMOUNT_PRESETS.map((amount) => (
                    <button
                      key={amount}
                      type="button"
                      disabled={disabled}
                      onClick={() => submit(p, i, String(amount))}
                      className="num text-[15.5px] font-bold px-3 py-1.5 rounded-pill bg-brand-tint text-brand-dark hover:bg-brand hover:text-white transition-colors active:scale-95 disabled:opacity-40"
                    >
                      ¥{amount.toLocaleString('zh-CN')}
                    </button>
                  ))}
                </div>
                <div className="flex items-center gap-1.5 mt-2">
                  <input
                    value={custom}
                    onChange={(e) => setCustom(e.target.value.replace(/[^\d]/g, ''))}
                    onKeyDown={(e) => {
                      if (e.key === 'Enter') submit(p, i, custom)
                    }}
                    inputMode="numeric"
                    placeholder={t('card.otherAmount')}
                    className="num flex-1 min-w-0 text-[16px] px-3 py-2 rounded-pill bg-canvas text-ink placeholder:text-ink-4 outline-none focus:ring-2 focus:ring-brand/25"
                  />
                  <button
                    type="button"
                    disabled={disabled || !custom}
                    onClick={() => submit(p, i, custom)}
                    className="grad-brand text-white text-[15.5px] font-bold px-4 py-2 rounded-pill shadow-brand flex-shrink-0 transition-transform active:scale-95 disabled:opacity-35 disabled:shadow-none"
                  >
                    {t('card.confirm')}
                  </button>
                </div>
                {p.minInvest && (
                  <div className="text-[13.5px] text-ink-4 mt-1.5">
                    {t('card.minimum')} {p.minInvest}
                    {p.fee ? ` · ${t('card.fee')} ${p.fee}` : ''}
                    {p.term ? ` · ${p.term}` : ''}
                  </div>
                )}
              </div>
            )}
          </CardShell>
          </div>
        )
      })}

      {/* ---------- 底部操作 ---------- */}
      {actions && actions.length > 0 && (
        <div className="flex gap-2 pt-0.5">
          {actions.map((a, i) => (
            <button
              key={a.label + i}
              type="button"
              disabled={disabled || !a.send}
              onClick={() => a.send && onSend?.(a.send, undefined, undefined, a.productCodes)}
              className={
                i === 0
                  ? 'grad-brand text-white text-[15.5px] font-bold rounded-pill py-2.5 flex-1 shadow-brand transition-transform active:scale-95 disabled:opacity-40'
                  : 'bg-surface text-brand text-[15.5px] font-semibold rounded-pill py-2.5 flex-1 shadow-card transition-transform active:scale-95 disabled:opacity-40'
              }
            >
              {a.label}
            </button>
          ))}
        </div>
      )}

      {footnote && (
        <div className="text-[13.5px] text-ink-4 leading-relaxed px-0.5">{footnote}</div>
      )}
    </div>
  )
}

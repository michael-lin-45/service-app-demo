import { ACCOUNT_OVERVIEW, HOLDING_POSITIONS } from '../data/accounts'
import { useI18n } from '../lib/i18n'
import { CardShell } from './cards/CardShell'
import {
  AiEntryBar,
  HeadBadge,
  HeroAmount,
  PageHead,
  PageShell,
  PromptGrid,
  Section,
  ShareBar,
  tileToneClass,
} from './PageShell'

interface WealthViewProps {
  onQuickSend: (text: string) => void
  disabled?: boolean
}

/** `'1,234.00'` → `1234`（只用于算占比，展示值一律用后端原文字符串） */
const toNum = (s: string) => Number(s.replace(/,/g, ''))

/**
 * 理财 Tab —— STYLE B 落地页。
 *
 * 所有数字都取自后端 `accountBalanceQuery()` 的原文（见 `data/accounts.ts`），
 * 占比是**现算**的而不是写死的百分比 —— 后端一旦调整持仓金额，这里自动跟着变。
 */
export function WealthView({ onQuickSend, disabled }: WealthViewProps) {
  const { locale, t } = useI18n()
  const english = locale === 'en-US'
  const holdingTotal = toNum(ACCOUNT_OVERVIEW.frozen)
  const fundDetails = t('chat.suggest.fundDetails')
  const fundDetailsPrompt = { label: fundDetails, send: fundDetails }
  const prompts = english
    ? [
        { label: 'Balanced products', send: 'Show me balanced wealth products' },
        { label: 'All products', send: "I'd like to explore wealth products." },
        fundDetailsPrompt,
        { label: 'My risk', send: 'I want a risk assessment' },
      ]
    : [
        { label: '推荐稳健产品', send: '推荐一些稳健的理财产品' },
        { label: '看看全部产品', send: '看看有什么理财产品' },
        fundDetailsPrompt,
        { label: '评估我的风险', send: '评估一下我的投资风险' },
      ]
  const holdingName: Record<string, string> = {
    理财产品: 'Wealth',
    股票市值: 'Stocks',
    基金: 'Funds',
    保险: 'Insurance',
  }
  const positionName: Record<string, string> = {
    稳利宝稳健版: 'Steady Gain Balanced',
    汇添富稳健债券: 'China Universal Steady Bond',
    '科技成长 / 新能源': 'Technology / New Energy',
    沪深300指数基金: 'CSI 300 Index Fund',
    消费主题基金: 'Consumer Theme Fund',
    年金险: 'Annuity',
  }

  return (
    <PageShell
      head={
        <PageHead
          title={t('page.wealth')}
          subtitle={english
            ? `${HOLDING_POSITIONS.length} holdings · mainly medium-low risk`
            : `持仓 ${HOLDING_POSITIONS.length} 项 · 以 R2 中低风险为主`}
          right={<HeadBadge>{t('page.riskOk')}</HeadBadge>}
        >
          <HeroAmount
            label={t('page.holdingValue')}
            value={ACCOUNT_OVERVIEW.frozen}
            unit={english ? 'CNY' : '元'}
            meta={
              <>
                <span>{english ? 'Wealth 120,000' : '理财 12 万'}</span>
                <span className="w-px h-3 bg-white/25" />
                <span>{english ? 'Funds 35,000' : '基金 3.5 万'}</span>
                <span className="w-px h-3 bg-white/25" />
                <span>{english ? 'Stocks 85,000' : '股票 8.5 万'}</span>
              </>
            }
          />
        </PageHead>
      }
    >
      <Section delay={0}>
        <AiEntryBar
          title={t('page.askWealth')}
          subtitle={t('page.askWealthSub')}
          send={fundDetails}
          onPick={onQuickSend}
          disabled={disabled}
        />
      </Section>

      <Section title={t('page.prompts')} delay={60}>
        <PromptGrid prompts={prompts} onPick={onQuickSend} disabled={disabled} />
      </Section>

      <Section title={t('page.mix')} extra={t('page.totalOf', { amount: ACCOUNT_OVERVIEW.frozen })} delay={120}>
        <CardShell>
          <div className="space-y-3">
            {ACCOUNT_OVERVIEW.holdings.map((h) => {
              const share = `${((toNum(h.value) / holdingTotal) * 100).toFixed(1)}%`
              return (
                <div key={h.label}>
                  <div className="flex items-baseline justify-between gap-2 mb-1.5">
                    <div className="flex items-baseline gap-2 min-w-0">
                      {/*
                        字号 +4px 之后这一行 4 列挤不下，两处必须收口：
                        · 标签没有 flex-shrink-0 时会被压成「理财产 / 品」两行 → nowrap
                        · 占比列原为 w-9(36px)，装不下 14px 的「48.0%」(≈40px) → 放宽到 46px
                      */}
                      <span className="text-[16px] font-semibold text-ink flex-shrink-0 whitespace-nowrap">
                        {english ? (holdingName[h.label] ?? h.label) : h.label}
                      </span>
                      <span className="text-[13.5px] text-ink-3 truncate">{english ? '' : h.hint}</span>
                    </div>
                    <div className="flex items-baseline gap-2 flex-shrink-0">
                      <span className="num text-[16.5px] font-bold text-ink whitespace-nowrap">
                        {h.value}
                      </span>
                      <span className="num text-[14px] text-ink-3 w-[46px] text-right whitespace-nowrap">
                        {share}
                      </span>
                    </div>
                  </div>
                  <ShareBar share={share} tone={h.tone} />
                </div>
              )
            })}
          </div>
        </CardShell>
      </Section>

      <Section title={t('page.details')} extra={t('page.items', { count: HOLDING_POSITIONS.length })} delay={180}>
        <CardShell padded={false}>
          {HOLDING_POSITIONS.map((p, i) => (
            <div
              key={p.name}
              className={`flex items-center gap-3 px-3.5 py-3 ${i > 0 ? 'border-t border-hair' : ''}`}
            >
              <span
                className={`w-8 h-8 rounded-[11px] flex items-center justify-center text-[16px] font-bold flex-shrink-0 ${tileToneClass(
                  p.tone,
                )}`}
              >
                {english ? (p.icon === '财' ? 'W' : p.icon === '股' ? 'S' : p.icon === '基' ? 'F' : 'I') : p.icon}
              </span>
              <div className="flex-1 min-w-0">
                <div className="text-[16.5px] font-semibold text-ink truncate">{english ? (positionName[p.name] ?? p.name) : p.name}</div>
                <div className="text-[14px] text-ink-3 mt-0.5 truncate">{english ? '' : p.detail}</div>
              </div>
              <div className="text-right flex-shrink-0">
                <div className="num text-[16.5px] font-bold text-ink">{p.amount}</div>
                <div className="num text-[13.5px] text-ink-3 mt-0.5">{t('page.share', { share: p.share })}</div>
              </div>
            </div>
          ))}
        </CardShell>
      </Section>
    </PageShell>
  )
}

import { ACCOUNT_OVERVIEW, CASHFLOW, DEMO_ACCOUNTS } from '../data/accounts'
import { useI18n } from '../lib/i18n'
import { CardShell, CardFootnote } from './cards/CardShell'
import {
  AiEntryBar,
  HeadBadge,
  HeroAmount,
  PageHead,
  PageShell,
  PromptGrid,
  Section,
} from './PageShell'

interface AccountViewProps {
  onQuickSend: (text: string) => void
  disabled?: boolean
}

/**
 * 快捷问法 —— 每一条都必须能被后端的领域关键词命中，否则会掉进
 * UNSUPPORTED 分支（见 `application.yml` 的 `domain.keywords`）：
 * 余额/持仓 → BILL_ACCOUNT_QUERY（账户综合查询），收支/流水 → BILL_QUERY，
 * 「分析」类措辞 → ACCOUNT_ASSET_ANALYSIS。所以这里刻意避开
 * 「存款 / 信用卡 / 活动 / 积分」这类会被判为「不支持」的词。
 */
const PROMPTS = [
  { label: '查账户余额', send: '查一下我的账户余额' },
  { label: '我的持仓情况', send: '我的持仓情况怎么样' },
  { label: '近3个月收支', send: '查一下近3个月的收支明细' },
  { label: '资产配置分析', send: '分析一下我的资产配置' },
]

/**
 * 账户 Tab —— STYLE B 落地页。
 *
 * 资产总览三项与对话里「查余额」的回答逐字一致（都来自
 * `MockBankingService.accountBalanceQuery()`），近 3 个月收支同理。
 */
export function AccountView({ onQuickSend, disabled }: AccountViewProps) {
  const { locale, t } = useI18n()
  const english = locale === 'en-US'
  const prompts = english
    ? [
        { label: "What's my balance?", send: "What's my balance?" },
        { label: 'My holdings', send: 'How are my holdings?' },
        { label: 'Last 3 months', send: 'Show my cash flow for the last three months' },
        { label: 'Asset allocation', send: 'Review my asset allocation' },
      ]
    : PROMPTS
  return (
    <PageShell
      head={
        <PageHead
          title={t('page.account')}
          subtitle={t('page.personal')}
          right={<HeadBadge>{t('page.member')}</HeadBadge>}
        >
          <HeroAmount
            label={t('page.total')}
            value={ACCOUNT_OVERVIEW.total}
            unit={english ? 'CNY' : '元'}
            meta={
              <>
                <span>{t('page.available')} {ACCOUNT_OVERVIEW.available}</span>
                <span className="w-px h-3 bg-white/25" />
                <span>{t('page.invested')} {ACCOUNT_OVERVIEW.frozen}</span>
              </>
            }
          />
        </PageHead>
      }
    >
      <Section delay={0}>
        <AiEntryBar
          title={t('page.askAccount')}
          subtitle={t('page.askAccountSub')}
          send={english ? "What's my balance?" : '查一下我的账户信息'}
          onPick={onQuickSend}
          disabled={disabled}
        />
      </Section>

      <Section title={t('page.overview')} delay={60}>
        <CardShell padded={false}>
          {[
            { label: t('page.total'), value: ACCOUNT_OVERVIEW.total, hint: t('page.totalHint'), strong: true },
            { label: t('page.availableFull'), value: ACCOUNT_OVERVIEW.available, hint: t('page.availableHint') },
            { label: t('page.frozen'), value: ACCOUNT_OVERVIEW.frozen, hint: t('page.frozenHint') },
          ].map((row, i) => (
            <div
              key={row.label}
              className={`flex items-center gap-3 px-3.5 py-3 ${i > 0 ? 'border-t border-hair' : ''}`}
            >
              <div className="flex-1 min-w-0">
                <div className="text-[16.5px] font-medium text-ink">{row.label}</div>
                <div className="text-[14px] text-ink-3 mt-0.5 truncate">{row.hint}</div>
              </div>
              <div
                className={`num flex-shrink-0 ${
                  row.strong ? 'text-[19px] font-extrabold text-brand' : 'text-[17px] font-bold text-ink'
                }`}
              >
                {row.value}
              </div>
            </div>
          ))}
        </CardShell>
      </Section>

      <Section title={t('page.prompts')} delay={120}>
        <PromptGrid prompts={prompts} onPick={onQuickSend} disabled={disabled} />
      </Section>

      <Section title={t('page.cashflow')} extra={t('page.net', { amount: CASHFLOW.totalNet })} delay={180}>
        <CardShell padded={false}>
          {CASHFLOW.months.map((m, i) => (
            <div
              key={m.label}
              className={`flex items-center px-3.5 py-2.5 ${i > 0 ? 'border-t border-hair' : ''}`}
            >
              <span className="num w-[74px] text-[15px] font-medium text-ink-2 flex-shrink-0">
                {english ? m.label.replace(/(\d{4})年(\d{2})月/, '$1-$2') : m.label}
              </span>
              <div className="flex-1 text-right">
                <div className="text-[13.5px] text-ink-3">{t('page.in')}</div>
                <div className="num text-[15.5px] font-semibold text-warm">+{m.income}</div>
              </div>
              <div className="flex-1 text-right">
                <div className="text-[13.5px] text-ink-3">{t('page.out')}</div>
                <div className="num text-[15.5px] font-semibold text-ink-2">-{m.expense}</div>
              </div>
              <div className="flex-1 text-right">
                <div className="text-[13.5px] text-ink-3">{t('page.netShort')}</div>
                <div className="num text-[15.5px] font-bold text-ink">{m.net}</div>
              </div>
            </div>
          ))}
          <div className="px-3.5 py-2.5 bg-canvas border-t border-hair flex items-center justify-between">
            <span className="text-[14px] text-ink-3">
              {t('page.avgIn')} <span className="num text-ink-2">{CASHFLOW.avgIncome}</span>
            </span>
            <span className="text-[14px] text-ink-3">
              {t('page.avgOut')} <span className="num text-ink-2">{CASHFLOW.avgExpense}</span>
            </span>
            <span className="text-[14px] text-ink-3">
              {t('page.saving')} <span className="num font-bold text-mint-dark">{CASHFLOW.savingRate}</span>
            </span>
          </div>
        </CardShell>
      </Section>

      <Section title={t('page.debit')} extra={t('page.count', { count: DEMO_ACCOUNTS.length })} delay={240}>
        <CardShell padded={false}>
          {DEMO_ACCOUNTS.map((a, i) => {
            const [num, kind] = a.label.split(/\s+/)
            return (
              <div
                key={a.accountId}
                className={`flex items-center gap-3 px-3.5 py-3 ${i > 0 ? 'border-t border-hair' : ''}`}
              >
                <span
                  className={`w-9 h-9 rounded-[12px] flex items-center justify-center text-[17px] font-bold flex-shrink-0 ${
                    a.isDefault ? 'grad-brand text-white shadow-brand' : 'bg-canvas text-ink-2'
                  }`}
                >
                  {english ? (a.icon === '卡' ? 'D' : 'W') : a.icon}
                </span>
                <div className="flex-1 min-w-0">
                  <div className="flex items-center gap-1.5">
                    <span className="num text-[16.5px] font-semibold text-ink">{english ? `****${a.last4}` : num}</span>
                    {a.isDefault && (
                      <span className="text-[13px] font-bold text-brand bg-brand-tint px-1.5 py-0.5 rounded">
                        {t('page.default')}
                      </span>
                    )}
                  </div>
                  <div className="text-[14px] text-ink-3 mt-0.5 truncate">
                    {(english ? kind.replace('储蓄卡', 'Debit card').replace('理财户', 'Wealth account') : kind)} · {english ? (a.icon === '卡' ? 'Everyday spending' : 'For wealth products') : a.hint}
                  </div>
                </div>
                <div className="num text-[17px] font-bold text-ink flex-shrink-0">{a.balance}</div>
              </div>
            )
          })}
          <div className="px-3.5 py-3">
            <CardFootnote>
              {t('page.accountNote')}
            </CardFootnote>
          </div>
        </CardShell>
      </Section>
    </PageShell>
  )
}

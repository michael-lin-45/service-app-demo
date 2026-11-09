import { DEMO_ACCOUNTS } from '../data/accounts'
import { useI18n } from '../lib/i18n'
import { CardShell } from './cards/CardShell'
import {
  ActionGrid,
  AiEntryBar,
  HeadBadge,
  HeroAmount,
  PageHead,
  PageShell,
  Section,
} from './PageShell'

interface TransferViewProps {
  onQuickSend: (text: string) => void
  disabled?: boolean
}

const ACTIONS = [
  { char: '转', label: '我要转账', send: '我要转账', tone: 'brand' as const },
  { char: '友', label: '转给朋友', send: '我要转账给朋友', tone: 'warm' as const },
  { char: '记', label: '转账记录', send: '查看转账记录', tone: 'violet' as const },
  { char: '撤', label: '撤销转账', send: '撤销最近一笔转账', tone: 'mint' as const },
]

/** 静态展示用的最近转账流水（与对话内的转账流程无关） */
const RECENT = [
  { name: '张*', amount: '-200.00', meta: '微信好友 · 今天 14:23' },
  { name: '李**', amount: '-1,500.00', meta: '银行卡 · 昨天 09:11' },
  { name: '王*', amount: '-88.00', meta: '手机号 · 07-15' },
]

/**
 * 转账 Tab —— STYLE B 落地页。
 *
 * 页面本身不承载转账表单：真实流程全部交给对话（AI 会用卡片让你确认扣款账户、
 * 金额与收款人），所以这里只做「信息 + 入口」，避免出现一套假表单误导演示。
 */
export function TransferView({ onQuickSend, disabled }: TransferViewProps) {
  const { locale, t } = useI18n()
  const english = locale === 'en-US'
  const defaultAccount = DEMO_ACCOUNTS.find((a) => a.isDefault) ?? DEMO_ACCOUNTS[0]
  const actions = english
    ? [
        { char: 'T', label: 'Transfer', send: 'I want to transfer money', tone: 'brand' as const },
        { char: 'F', label: 'To a friend', send: 'I want to transfer money to a friend', tone: 'warm' as const },
        { char: 'H', label: 'History', send: 'Show my transfer history', tone: 'violet' as const },
        { char: 'C', label: 'Cancel', send: 'Cancel my latest transfer', tone: 'mint' as const },
      ]
    : ACTIONS
  const recent = english
    ? [
        { name: 'Z*', amount: '-200.00', meta: 'Today 14:23' },
        { name: 'L**', amount: '-1,500.00', meta: 'Yesterday 09:11' },
        { name: 'W*', amount: '-88.00', meta: 'Jul 15' },
      ]
    : RECENT

  return (
    <PageShell
      head={
        <PageHead title={t('page.transfer')} subtitle={t('page.transferSub')} right={<HeadBadge>{t('page.feeFree')}</HeadBadge>}>
          <HeroAmount
            label={`${t('page.from')} · ****${defaultAccount.last4}`}
            value={defaultAccount.balance}
            unit={english ? 'CNY' : '元'}
            meta={
              <>
                <span>{t('page.limit')}</span>
                <span className="w-px h-3 bg-white/25" />
                <span>{t('page.remaining')}</span>
              </>
            }
          />
        </PageHead>
      }
    >
      <Section delay={0}>
        <AiEntryBar
          title={t('page.askTransfer')}
          subtitle={t('page.askTransferSub')}
          send={english ? 'I want to transfer money' : '我要转账'}
          onPick={onQuickSend}
          disabled={disabled}
        />
      </Section>

      <Section title={t('page.actions')} delay={60}>
        <ActionGrid items={actions} onPick={onQuickSend} disabled={disabled} />
      </Section>

      <Section title={t('page.from')} extra={t('page.count', { count: DEMO_ACCOUNTS.length })} delay={120}>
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
          <div className="px-3.5 py-2 bg-canvas text-[13.5px] text-ink-3 leading-relaxed">
            {t('page.transferNote')}
          </div>
        </CardShell>
      </Section>

      <Section title={t('page.recent')} extra={t('page.viewAll')} delay={180}>
        <CardShell padded={false}>
          {recent.map((r, i) => (
            <div
              key={r.name}
              className={`flex items-center gap-3 px-3.5 py-3 ${i > 0 ? 'border-t border-hair' : ''}`}
            >
              <span className="w-8 h-8 rounded-full bg-canvas flex items-center justify-center text-[16px] font-bold text-ink-2 flex-shrink-0">
                {r.name.charAt(0)}
              </span>
              <div className="flex-1 min-w-0">
                <div className="text-[16.5px] font-medium text-ink">{r.name}</div>
                <div className="text-[14px] text-ink-3 mt-0.5">{r.meta}</div>
              </div>
              <div className="num text-[17px] font-bold text-ink flex-shrink-0">{r.amount}</div>
            </div>
          ))}
        </CardShell>
      </Section>
    </PageShell>
  )
}

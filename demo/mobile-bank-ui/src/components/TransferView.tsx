import { CardShell } from './cards/CardShell'
import { useI18n } from '../lib/i18n'
import {
  ActionGrid,
  AiEntryBar,
  HeadBadge,
  HeroAmount,
  PageHead,
  PageShell,
  Section,
} from './PageShell'

import { formatMoney, NOT_CONNECTED, type AccountDirectorySnapshot } from '../data/accounts'

interface TransferViewProps {
  onQuickSend: (text: string) => void
  disabled?: boolean
  directory: AccountDirectorySnapshot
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
export function TransferView({ onQuickSend, disabled, directory }: TransferViewProps) {
  const { locale, t } = useI18n()
  const en = locale === 'en-US'
  const text = (zh: string, english: string) => en ? english : zh
  const unavailable = text(NOT_CONNECTED, 'Unavailable')
  const actions = en ? [
    { ...ACTIONS[0], char: 'T', label: 'Transfer', send: 'I want to transfer money' },
    { ...ACTIONS[1], char: 'F', label: 'Send to a friend', send: 'Transfer money to a friend' },
    { ...ACTIONS[2], char: 'H', label: 'Transfer history', send: 'Show my transfer history' },
    { ...ACTIONS[3], char: 'C', label: 'Cancel a transfer', send: 'Cancel my most recent transfer' },
  ] : ACTIONS
  const recent = en ? RECENT.map((item, index) => ({
    ...item, name: ['Z*', 'L**', 'W*'][index], meta: ['Today 14:23', 'Yesterday 09:11', 'Jul 15'][index],
  })) : RECENT
  // 与账户 Tab / 对话选项卡共用同一份后端账户目录；接口不可达时显示「未接入」
  const contract = directory.status === 'ready' ? directory.data : undefined
  const accounts = contract?.accounts ?? []
  const defaultAccount = accounts.find((a) => a.isDefault) ?? accounts[0]

  return (
    <PageShell
      head={
        <PageHead title={t('page.transfer')} subtitle={t('page.transferSub')} right={<HeadBadge>{t('page.feeFree')}</HeadBadge>}>
          <HeroAmount
            label={text('默认转出账户可用余额', 'Default debit account available balance')}
            value={defaultAccount ? formatMoney(defaultAccount.availableBalance) : contract ? text('无可用账户', 'No available account') : unavailable}
            symbol={defaultAccount ? text('¥', defaultAccount.currency) : ''}
            unit={defaultAccount ? text('元', '') : ''}
            meta={
              <>
                <span>{defaultAccount ? defaultAccount.label : contract
                  ? text('当前客户无可用账户', 'No available accounts for this customer')
                  : text('账户列表未接入', 'Account directory unavailable')}</span>
                <span className="w-px h-3 bg-white/25" />
                <span>{t('page.limit')}</span>
              </>
            }
          />
        </PageHead>
      }
    >
      <Section delay={0}>
        <AiEntryBar
          title={t('page.askTransfer')}
          subtitle={text('说一句「转 500 给妈妈」就行', 'Try “Transfer 500 to Mom”')}
          send={actions[0].send}
          onPick={onQuickSend}
          disabled={disabled}
        />
      </Section>

      <Section title={t('page.actions')} delay={60}>
        <ActionGrid items={actions} onPick={onQuickSend} disabled={disabled} />
      </Section>

      <Section
        title={t('page.from')}
        extra={contract ? `${accounts.length} 个` : NOT_CONNECTED}
        delay={120}
      >
        <CardShell padded={false}>
          {accounts.length > 0 ? (
            accounts.map((a, i) => {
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
                    {a.type === 'DEBIT_CARD' ? '卡' : '财'}
                  </span>
                  <div className="flex-1 min-w-0">
                    <div className="flex items-center gap-1.5">
                      <span className="num text-[16.5px] font-semibold text-ink">{num}</span>
                      {a.isDefault && (
                        <span className="text-[13px] font-bold text-brand bg-brand-tint px-1.5 py-0.5 rounded">
                          {t('page.default')}
                        </span>
                      )}
                    </div>
                    <div className="text-[14px] text-ink-3 mt-0.5 truncate">
                      {kind} · {t('page.availableFull')} {text('¥', a.currency)}{formatMoney(a.availableBalance)}
                    </div>
                  </div>
                  <div className="num text-[17px] font-bold text-ink flex-shrink-0">
                    {formatMoney(a.availableBalance)}
                  </div>
                </div>
              )
            })
          ) : (
            <div className="px-3.5 py-3.5 text-[14px] text-ink-3 leading-relaxed">
              {directory.status === 'loading'
                ? text('账户列表加载中…', 'Loading accounts…')
                : directory.status === 'unavailable'
                  ? `账户列表不可用：${directory.reason}`
                  : text('当前客户无可用账户（后端返回空列表）。', 'The bank returned no available accounts.')}
            </div>
          )}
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

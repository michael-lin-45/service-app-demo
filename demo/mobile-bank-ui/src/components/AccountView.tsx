import { CardShell, CardFootnote } from './cards/CardShell'
import { useI18n } from '../lib/i18n'
import {
  AiEntryBar,
  HeadBadge,
  HeroAmount,
  PageHead,
  PageShell,
  PromptGrid,
  Section,
} from './PageShell'
import { accountScopeHint, formatMoney, NOT_CONNECTED, type AccountDirectorySnapshot } from '../data/accounts'

interface AccountViewProps {
  onQuickSend: (text: string) => void
  disabled?: boolean
  directory: AccountDirectorySnapshot
}

/**
 * 快捷问法 —— 文案写清范围：默认储蓄卡，不是「账户综合信息」。
 * 后端领域关键词命中「余额」→ BILL_ACCOUNT_QUERY，其余措辞保持原有路由不变。
 */
const PROMPTS = [
  { label: '查默认卡余额', send: '查一下我的默认储蓄卡可用余额' },
  { label: '我的持仓情况', send: '我的持仓情况怎么样' },
  { label: '近3个月收支', send: '查一下近3个月的收支明细' },
  { label: '资产配置分析', send: '分析一下我的资产配置' },
]

/**
 * 账户 Tab —— STYLE B 落地页。
 *
 * 账户口径（2026-11-08 裁定）：账户与可用余额认 DB `customer_account`（唯一真源）；
 * 前端不再保存金额、也不自行求和 —— 账户列表与「全部账户可用余额合计」都由
 * `GET /api/bank/accounts` 返回（合计由后端按当前客户与响应币种累加，列表可能含其它币种账户）。
 * 总资产 / 冻结 / 持仓无数据源时显示「未接入」，不使用 0 或 — 伪装成零。
 */
export function AccountView({ onQuickSend, disabled, directory }: AccountViewProps) {
  const { locale, t } = useI18n()
  const en = locale === 'en-US'
  const text = (zh: string, english: string) => en ? english : zh
  const unavailable = text(NOT_CONNECTED, 'Unavailable')
  const noAccount = text('无可用账户', 'No available account')
  const prompts = en ? [
    { label: 'Default card balance', send: 'What is the available balance on my default debit card?' },
    { label: 'My holdings', send: 'How are my holdings doing?' },
    { label: 'Three-month cash flow', send: 'Show my cash flow for the last three months' },
    { label: 'Asset allocation', send: 'Analyze my asset allocation' },
  ] : PROMPTS
  const contract = directory.status === 'ready' ? directory.data : undefined
  const defaultAccount = contract?.accounts.find((a) => a.isDefault) ?? contract?.accounts[0]
  const totalAvailable = contract ? formatMoney(contract.summary.availableTotal) : unavailable
  const defaultAvailable = defaultAccount
    ? formatMoney(defaultAccount.availableBalance)
    : contract
      ? noAccount
      : unavailable
  // v1 的 accountCount = 全部 ACTIVE 账户数，不等于合计纳入数；混币种时分开写，见 accountScopeHint。
  const hasMoney = Boolean(contract && defaultAccount)
  const scopeHint = contract
    ? (en ? 'Bank total includes accounts in ' + contract.currency : accountScopeHint(contract))
    : directory.status === 'loading'
      ? text('账户列表加载中…', 'Loading accounts…')
      : directory.status === 'unavailable'
        ? directory.reason
        : unavailable

  return (
    <PageShell
      head={
        <PageHead
          title={t('page.account')}
          subtitle={t('page.personal')}
          right={<HeadBadge>{t('page.member')}</HeadBadge>}
        >
          <HeroAmount
            label={text('默认储蓄卡可用余额', 'Default debit card available balance')}
            value={defaultAvailable}
            symbol={hasMoney ? text('¥', defaultAccount?.currency || '') : ''}
            unit={hasMoney ? text('元', '') : ''}
            meta={
              <>
                <span>{defaultAccount ? defaultAccount.label : contract ? noAccount : unavailable}</span>
                <span className="w-px h-3 bg-white/25" />
                <span>{text('全部账户合计', 'All accounts total')} {totalAvailable}</span>
              </>
            }
          />
        </PageHead>
      }
    >
      <Section delay={0}>
        <AiEntryBar
          title={t('page.askAccount')}
          subtitle={text('默认卡余额 · 持仓 · 收支 · 资产分析', 'Default card balance, holdings, cash flow, and allocation')}
          send={prompts[0].send}
          onPick={onQuickSend}
          disabled={disabled}
        />
      </Section>

      <Section title={t('page.overview')} delay={60}>
        <CardShell padded={false}>
          {[
            {
              label: text('全部账户可用余额合计', 'Total available balance'),
              value: totalAvailable,
              hint: scopeHint,
              strong: true,
            },
            {
              label: text('默认账户可用余额', 'Default account available balance'),
              value: defaultAvailable,
              hint: defaultAccount
                ? `${defaultAccount.label} · 仅该账户`
                : contract
                  ? text('当前客户无可用账户', 'No available accounts for this customer')
                  : text('账户列表未接入', 'Account directory unavailable'),
            },
            { label: t('page.total'), value: unavailable, hint: text('后端已裁定暂不展示', 'Total assets are unavailable') },
            { label: text('冻结 / 持仓', 'Frozen balances and holdings'), value: unavailable, hint: text('后端暂无冻结与持仓数据源', 'No connected source') },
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
          <div className="px-3.5 py-3 border-t border-hair">
            <CardFootnote>
              {text('合计来自后端 summary.availableTotal（按当前客户与响应币种累加，列表可能含其它币种账户），前端不自行求和；持仓、冻结与总资产无数据源，显示「未接入」，不以 0 或 — 伪装成零。',
                'The bank supplies the total for accounts in the response currency. Holdings, frozen balances, and total assets are unavailable.')}
            </CardFootnote>
          </div>
        </CardShell>
      </Section>

      <Section title={t('page.prompts')} delay={120}>
        <PromptGrid prompts={prompts} onPick={onQuickSend} disabled={disabled} />
      </Section>

      <Section title={t('page.cashflow')} extra={unavailable} delay={180}>
        <CardShell padded={false}>
          <div className="px-3.5 py-3.5 text-[14px] text-ink-3 leading-relaxed">
            {text('收支真源未接入，暂不展示收入、支出与结余。', 'Income, expenses, and net cash flow are unavailable.')}
          </div>
        </CardShell>
      </Section>

      <Section
        title={t('page.debit')}
        extra={contract ? `${contract.accounts.length} 个` : NOT_CONNECTED}
        delay={240}
      >
        <CardShell padded={false}>
          {contract && contract.accounts.length > 0 ? (
            contract.accounts.map((a, i) => {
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
                  : contract
                    ? `当前客户无可用账户（后端返回空列表，合计 ${formatMoney(contract.summary.availableTotal)}）。`
                    : unavailable}
            </div>
          )}
          <div className="px-3.5 py-2 bg-canvas text-[13.5px] text-ink-3 leading-relaxed">
            {text('转账与购买时 AI 会用卡片请你确认扣款账户，同一份账户列表来自后端。',
              'Confirm the debit account on the transfer or purchase card. Both use the bank account directory.')}
          </div>
        </CardShell>
      </Section>
    </PageShell>
  )
}

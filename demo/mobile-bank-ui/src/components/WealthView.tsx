import { CardShell } from './cards/CardShell'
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
import { NOT_CONNECTED } from '../data/accounts'

interface WealthViewProps {
  onQuickSend: (text: string) => void
  disabled?: boolean
}

/**
 * 理财 Tab —— STYLE B 落地页。
 *
 * 账户口径（2026-11-08 裁定）：后端暂无持仓表，持仓市值、占比与明细均无真值源，
 * 一律显示「未接入」；不使用本地演示金额，也不输出具体持仓名称。
 */
export function WealthView({ onQuickSend, disabled }: WealthViewProps) {
  const { locale, t } = useI18n()
  const en = locale === 'en-US'
  const text = (zh: string, english: string) => en ? english : zh
  const unavailable = text(NOT_CONNECTED, 'Unavailable')
  const fundDetails = t('chat.suggest.fundDetails')
  const fundDetailsPrompt = { label: fundDetails, send: fundDetails }
  const fixtureCatalog = import.meta.env.VITE_P10_FIXTURE_CATALOG === 'true'
  const prompts = en
    ? [
        { label: 'Balanced products', send: 'Show me balanced wealth products' },
        { label: 'All products', send: fixtureCatalog ? 'View all wealth products' : "I'd like to explore wealth products." },
        fundDetailsPrompt,
        { label: 'My returns', send: 'How have my wealth investments performed recently?' },
        { label: 'My risk', send: 'I want a risk assessment' },
      ]
    : [
        { label: '推荐稳健产品', send: '推荐一些稳健的理财产品' },
        { label: '看看全部产品', send: fixtureCatalog ? '查看全部理财产品' : '看看有什么理财产品' },
        fundDetailsPrompt,
        { label: '我的收益怎么样', send: '我最近的理财收益怎么样' },
        { label: '评估我的风险', send: '评估一下我的投资风险' },
      ]
  return (
    <PageShell
      head={
        <PageHead
          title={t('page.wealth')}
          subtitle={text('持仓数据以后端持仓表为准', 'Holdings use the bank’s holdings records')}
          right={<HeadBadge>{t('page.riskOk')}</HeadBadge>}
        >
          <HeroAmount
            label={t('page.holdingValue')}
            value={unavailable}
            symbol=""
            unit=""
            meta={
              <>
                <span>{text('后端暂无持仓表', 'Holdings data is unavailable')}</span>
              </>
            }
          />
        </PageHead>
      }
    >
      <Section delay={0}>
        <AiEntryBar
          title={text('让 AI 解读我的理财', 'Ask about my investments')}
          subtitle={text('收益分析 · 风险评估 · 优化建议', 'Returns, risk assessment, and suggestions')}
          send={text('解读一下我的理财收益', 'Explain my investment returns')}
          onPick={onQuickSend}
          disabled={disabled}
        />
      </Section>

      <Section title={t('page.prompts')} delay={60}>
        <PromptGrid prompts={prompts} onPick={onQuickSend} disabled={disabled} />
      </Section>

      <Section title={t('page.mix')} extra={unavailable} delay={120}>
        <CardShell>
          <div className="text-[14px] text-ink-3 leading-relaxed">
            {text('后端暂无持仓表，持仓市值、分类占比与明细暂不展示；接入持仓真源后再恢复。',
              'Holdings values, allocation, and details are unavailable from the bank.')}
          </div>
        </CardShell>
      </Section>
    </PageShell>
  )
}

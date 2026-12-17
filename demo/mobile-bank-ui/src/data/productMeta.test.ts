import { describe, expect, it } from 'vitest'
import { BUY_AMOUNT_PRESETS, productMetrics, riskBadgeText, typeMeta } from './productMeta'

describe('理财购买金额档位', () => {
  it('默认档位从稳利宝实际起购金额10000元开始', () => {
    expect(BUY_AMOUNT_PRESETS).toEqual([10000, 20000, 50000, 100000])
    expect(BUY_AMOUNT_PRESETS.every((amount) => amount >= 10000)).toBe(true)
  })
})

describe('产品卡指标格：只渲染后端真给了值的字段', () => {
  it('后端推荐行（有收益+期限、没有起购金额）→ 两格，不出现「—」', () => {
    const metrics = productMetrics({ yieldText: '3.5%', term: '灵活申赎', yieldLabel: '年化收益' })

    expect(metrics.map((m) => m.label)).toEqual(['年化收益', '投资期限'])
    expect(metrics[0]).toEqual({ value: '3.5', unit: '%', label: '年化收益' })
    // 后端 wealthFilter 的推荐行不含起购金额，绝不能凭空补一个数字或占位符
    expect(metrics.some((m) => m.label === '起购金额')).toBe(false)
    expect(metrics.some((m) => m.value === '—')).toBe(false)
  })

  it('解读程序里补全起购金额后 → 三格', () => {
    const metrics = productMetrics({
      yieldText: '3.5%',
      term: '灵活申赎',
      minInvest: '1万起',
      yieldLabel: '年化收益',
    })

    expect(metrics.map((m) => m.label)).toEqual(['年化收益', '投资期限', '起购金额'])
    expect(metrics[2]).toEqual({ value: '1万', unit: '起', label: '起购金额' })
  })

  it('只给期限时不会硬凑出收益格', () => {
    const metrics = productMetrics({ term: '锁定6个月' })
    expect(metrics).toEqual([{ value: '锁定6个月', label: '投资期限' }])
  })

  it('独立渲染净值并保留原精度', () => {
    expect(productMetrics({ nav: '1.0230' }, 'zh-CN')).toEqual([
      { value: '1.0230', label: '净值' },
    ])
    expect(productMetrics({ yieldText: '3.5%', nav: '1.0230' }, 'en-US')).toEqual([
      { value: '3.5', unit: '%', label: 'Annualized Return' },
      { value: '1.0230', label: 'NAV' },
    ])
  })

  it('区间/带说明的收益原样展示，而不是退化成「—」', () => {
    const metrics = productMetrics({ yieldText: '3.0%~4.5%', yieldLabel: '年化收益' })
    expect(metrics).toHaveLength(1)
    expect(metrics[0].value).toBe('3.0%~4.5%')
    expect(metrics[0].unit).toBeUndefined()
  })

  it('收益标签跟随后端措辞（年化股息 / 年化利率）', () => {
    expect(productMetrics({ yieldText: '4.5%', yieldLabel: '年化股息' })[0].label).toBe('年化股息')
    expect(productMetrics({ yieldText: '2.5%', yieldLabel: '年化利率' })[0].label).toBe('年化利率')
  })
})

describe('风险徽章文案：不能把等级拼两遍', () => {
  it('纯中文风险词 → 补等级前缀', () => {
    expect(riskBadgeText('中低风险')).toBe('R2 中低风险')
    expect(riskBadgeText('高风险')).toBe('R5 高风险')
    expect(riskBadgeText('极低风险')).toBe('R1 极低风险')
  })

  it('后端给裸等级（交易确认卡里就是 R1）→ 原样，不出现「R1 R1」', () => {
    expect(riskBadgeText('R1')).toBe('R1')
    expect(riskBadgeText('R5')).toBe('R5')
  })

  it('已含等级的写法（R2(中低风险)）→ 原样，不出现「R2 R2(中低风险)」', () => {
    expect(riskBadgeText('R2(中低风险)')).toBe('R2(中低风险)')
  })

  it('英文推荐行里的类型能落到对应图标', () => {
    expect(typeMeta('Wealth Product')).toMatchObject({ type: '理财', icon: '财' })
    expect(typeMeta('Fund')).toMatchObject({ type: '基金', icon: '基' })
    expect(typeMeta('Stock').type).toBe('股票')
    expect(typeMeta('Gold').type).toBe('黄金')
  })

  it('只给等级字段时按等级渲染', () => {
    expect(riskBadgeText(undefined, 'R3')).toBe('R3')
    // 产品卡是 label=中文 + level=R2 两个都传
    expect(riskBadgeText('中低风险', 'R2')).toBe('R2 中低风险')
  })
})

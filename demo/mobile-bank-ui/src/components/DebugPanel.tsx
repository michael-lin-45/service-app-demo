import { useState } from 'react'
import type { DebugTurn, TabKey } from '../types/chat'
import { getIntentMeta } from '../lib/intent'
import { useI18n } from '../lib/i18n'

interface DebugPanelProps {
  turns: DebugTurn[]
  sessionId: string
  onFlag: (turnId: string) => void
  onClear: () => void
  onSwitchTab: (tab: TabKey) => void
  isStreaming: boolean
}

export function DebugPanel({ turns, sessionId, onFlag, onClear, onSwitchTab, isStreaming }: DebugPanelProps) {
  const { t } = useI18n()
  const [collapsed, setCollapsed] = useState(false)
  const [expandedId, setExpandedId] = useState<string | null>(null)

  const exportLogs = () => {
    const data = JSON.stringify(
      { sessionId, exportedAt: new Date().toISOString(), turns },
      null,
      2,
    )
    const blob = new Blob([data], { type: 'application/json' })
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = `debug-${sessionId}-${Date.now()}.json`
    a.click()
    URL.revokeObjectURL(url)
  }

  return (
    <div className="h-full flex flex-col bg-white border-l border-harmony-border">
      {/* 头部 */}
      <div className="px-4 py-3 border-b border-harmony-border flex items-center gap-2">
        <div className="w-2 h-2 rounded-full bg-harmony-success animate-pulse" />
        <span className="text-sm font-semibold text-harmony-text">{t('debug.panel')}</span>
        <span className="text-[10px] text-harmony-text-tertiary font-mono ml-1">SID:{sessionId}</span>
        <div className="ml-auto flex items-center gap-1">
          <button
            onClick={() => setCollapsed(!collapsed)}
            className="px-2 py-1 text-[11px] text-harmony-text-secondary hover:bg-harmony-bg rounded transition-colors"
            title={collapsed ? t('debug.expand') : t('debug.collapse')}
          >
            {collapsed ? '▶' : '◀'}
          </button>
          <button
            onClick={exportLogs}
            className="px-2 py-1 text-[11px] text-harmony-primary hover:bg-harmony-primary/5 rounded transition-colors"
            title={t('debug.export')}
          >
            {t('debug.export')}
          </button>
          <button
            onClick={onClear}
            className="px-2 py-1 text-[11px] text-harmony-danger hover:bg-harmony-danger/5 rounded transition-colors"
            title={t('debug.clear')}
          >
            {t('debug.clear')}
          </button>
        </div>
      </div>

      {/* 调试 Tab 切换 */}
      <div className="px-4 py-2 border-b border-harmony-border flex items-center gap-1 bg-harmony-bg/50">
        <span className="text-[10px] text-harmony-text-tertiary">→</span>
        <span className="text-[10px] text-harmony-text-tertiary">{t('debug.switch')}</span>
        {(['chat', 'transfer', 'wealth', 'account'] as TabKey[]).map((t) => (
          <button
            key={t}
            onClick={() => onSwitchTab(t)}
            className="px-2 py-0.5 text-[10px] text-harmony-text-secondary hover:text-harmony-primary rounded transition-colors"
          >
            {t}
          </button>
        ))}
        {isStreaming && <span className="ml-auto text-[10px] text-harmony-warning">{t('debug.streaming')}</span>}
      </div>

      {/* 主体 */}
      {!collapsed && (
        <div className="flex-1 overflow-y-auto harmony-scroll">
          {turns.length === 0 ? (
            <div className="p-6 text-center text-xs text-harmony-text-tertiary">
              <div className="text-3xl mb-2">🔍</div>
              {t('debug.empty')}
              <div className="mt-2 text-[10px]">{t('debug.emptyHint')}</div>
            </div>
          ) : (
            <div className="p-3 space-y-2">
              {[...turns].reverse().map((turn, i) => (
                <TurnCard
                  key={turn.id}
                  turn={turn}
                  index={turns.length - i}
                  expanded={expandedId === turn.id}
                  onToggle={() => setExpandedId(expandedId === turn.id ? null : turn.id)}
                  onFlag={() => onFlag(turn.id)}
                />
              ))}
            </div>
          )}
        </div>
      )}
    </div>
  )
}

function TurnCard({
  turn,
  index,
  expanded,
  onToggle,
  onFlag,
}: {
  turn: DebugTurn
  index: number
  expanded: boolean
  onToggle: () => void
  onFlag: () => void
}) {
  const { t } = useI18n()
  const intentMeta = getIntentMeta(turn.intent)
  const statusColor: Record<string, string> = {
    streaming: 'text-harmony-warning',
    awaiting_user: 'text-harmony-accent',
    complete: 'text-harmony-success',
    error: 'text-harmony-danger',
    interrupted: 'text-harmony-text-tertiary',
  }
  const statusText: Record<string, string> = {
    streaming: t('debug.generating'),
    awaiting_user: t('debug.waiting'),
    complete: t('debug.done'),
    error: t('debug.failed'),
    interrupted: t('debug.stopped'),
  }
  const chunkCount = turn.events.filter((e) => e.event.type === 'CHUNK').length
  const completeCount = turn.events.filter((e) => e.event.type === 'COMPLETE').length
  const interruptedCount = turn.events.filter((e) => e.event.type === 'INTERRUPTED').length
  const duration = turn.endTime ? ((turn.endTime - turn.startTime) / 1000).toFixed(1) + 's' : '...'

  return (
    <div
      className={`bg-white border rounded-xl overflow-hidden transition-all ${
        turn.flagged ? 'border-harmony-danger border-2' : 'border-harmony-border'
      }`}
    >
      {/* 头部 */}
      <div className="px-3 py-2.5 cursor-pointer hover:bg-harmony-bg/50 transition-colors" onClick={onToggle}>
        <div className="flex items-center gap-2 mb-1.5">
          <span className="text-[10px] text-harmony-text-tertiary font-mono">#{index}</span>
          <span
            className={`text-[10px] px-1.5 py-0.5 rounded font-medium ${intentMeta.bg} ${intentMeta.color}`}
          >
            {intentMeta.icon} {turn.intent || '?'}
          </span>
          <span className={`text-[10px] font-medium ${statusColor[turn.status]}`}>● {statusText[turn.status]}</span>
          <span className="ml-auto text-[10px] text-harmony-text-tertiary font-mono">{duration}</span>
        </div>
        <div className="text-xs text-harmony-text line-clamp-2">
          <span className="text-harmony-text-tertiary">{t('debug.user')}</span>
          {turn.userMessage || t('debug.none')}
        </div>
        <div className="mt-1.5 flex items-center gap-2 text-[10px] text-harmony-text-tertiary">
          <span>CHUNK×{chunkCount}</span>
          <span>•</span>
          <span>COMPLETE×{completeCount}</span>
          {interruptedCount > 0 && (
            <>
              <span>•</span>
              <span className="text-harmony-accent">INTERRUPTED×{interruptedCount}</span>
            </>
          )}
          <span>•</span>
          <span>{t('debug.chars', { count: turn.finalContent.length })}</span>
        </div>
      </div>

      {/* 展开区 */}
      {expanded && (
        <div className="border-t border-harmony-border bg-harmony-bg/30 p-3 animate-fade-in">
          <div className="text-[10px] text-harmony-text-tertiary mb-2">{t('debug.events')}</div>
          <div className="space-y-1 mb-3 max-h-64 overflow-y-auto harmony-scroll">
            {turn.events.map((e, i) => {
              const evt = e.event
              let typeColor = 'text-harmony-text-tertiary'
              let typeBg = 'bg-gray-100'
              if (evt.type === 'CHUNK') {
                typeColor = 'text-gray-600'
                typeBg = 'bg-gray-100'
              } else if (evt.type === 'COMPLETE') {
                typeColor = 'text-harmony-success'
                typeBg = 'bg-green-50'
              } else if (evt.type === 'INTERRUPTED') {
                typeColor = 'text-harmony-accent'
                typeBg = 'bg-purple-50'
              }
              return (
                <div key={i} className="flex items-start gap-1.5 text-[10px] font-mono">
                  <span className="text-harmony-text-tertiary flex-shrink-0">
                    {new Date(e.ts).toLocaleTimeString('zh-CN', { hour12: false }).slice(0, 8)}
                  </span>
                  <span className={`${typeColor} ${typeBg} px-1.5 py-0.5 rounded font-sans font-medium flex-shrink-0`}>
                    {evt.type}
                  </span>
                  {evt.question && (
                    <span className="text-harmony-accent flex-shrink-0">Q: {evt.question}</span>
                  )}
                  {evt.content != null && (
                    <span className="text-harmony-text-secondary break-all">
                      {evt.content.length > 80 ? evt.content.slice(0, 80) + '...' : evt.content}
                    </span>
                  )}
                </div>
              )
            })}
          </div>

          {/* 累积内容 */}
          <div className="text-[10px] text-harmony-text-tertiary mb-1">{t('debug.final')}</div>
          <div className="text-[11px] text-harmony-text bg-white border border-harmony-border rounded p-2 max-h-40 overflow-y-auto harmony-scroll whitespace-pre-wrap break-all">
            {turn.finalContent || t('debug.emptyContent')}
          </div>

          {/* 操作 */}
          <div className="flex items-center gap-2 mt-2">
            <button
              onClick={onFlag}
              className={`text-[10px] px-2 py-1 rounded transition-colors ${
                turn.flagged
                  ? 'bg-harmony-danger text-white'
                  : 'text-harmony-danger border border-harmony-danger/30 hover:bg-harmony-danger/5'
              }`}
            >
              ⚠️ {turn.flagged ? t('debug.unflag') : t('debug.flag')}
            </button>
            <button
              onClick={() => {
                navigator.clipboard.writeText(JSON.stringify(turn, null, 2))
              }}
              className="text-[10px] px-2 py-1 text-harmony-primary border border-harmony-primary/30 rounded hover:bg-harmony-primary/5 transition-colors"
            >
              {t('debug.copy')}
            </button>
          </div>
        </div>
      )}
    </div>
  )
}

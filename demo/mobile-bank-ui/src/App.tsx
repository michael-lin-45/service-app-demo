import { useEffect, useRef, useState } from 'react'
import { PhoneFrame } from './components/PhoneFrame'
import { StatusBar } from './components/StatusBar'
import { TabBar } from './components/TabBar'
import { ChatView } from './components/ChatView'
import { TransferView } from './components/TransferView'
import { WealthView } from './components/WealthView'
import { AccountView } from './components/AccountView'
import { DebugPanel } from './components/DebugPanel'
import { SessionDialog } from './components/SessionDialog'
import { useChat } from './hooks/useChat'
import { useAccountDirectory } from './hooks/useAccounts'
import { useSession } from './hooks/useSession'
import { fetchRuntimeSystemKey } from './lib/api'
import { useI18n } from './lib/i18n'
import {
  startHeartbeat,
  trackClick,
  trackOnlineHeartbeat,
  trackPageView,
  trackSessionStart,
} from './lib/track'

/**
 * 手机外壳的设计尺寸。
 *
 * ⚠️ 改这里之前先看 `design/*.cjs`：那些截图脚本按 390×844 定位外壳
 * （现在优先认 `[data-phone]`，尺寸只作回退）。
 */
const PHONE_W = 390
const PHONE_H = 844

/**
 * 水平方向仍留白；**垂直方向不再预留**——外壳上下直接贴住视口边缘。
 *
 * 早期为了给顶部那组悬浮按钮（调试控制台 / 隐藏调试）留位置，垂直预留了 96px。
 * 但那些按钮本来就浮在外壳**左侧**的空白上，并不需要占垂直空间，
 * 预留的直接副作用是外壳明显变小（1440×900 的窗口里只有 ~0.85 倍）。
 */
const CHROME_W = 48

export default function App() {
  const { t } = useI18n()
  const { sessionId, setSessionId, resetSession } = useSession()
  const chat = useChat()
  // 账户目录全应用只取一次；Tab 页与对话中的账户选项卡共用这份后台数据
  const accountDirectory = useAccountDirectory()
  const [showSessionDialog, setShowSessionDialog] = useState(false)
  const [showDebugPanel, setShowDebugPanel] = useState(true)
  const [systemKey, setSystemKey] = useState<string | null>(null)

  useEffect(() => {
    const controller = new AbortController()
    const timeout = setTimeout(() => controller.abort(), 3000)
    void fetchRuntimeSystemKey(controller.signal).then((key) => {
      if (!controller.signal.aborted) setSystemKey(key)
    }).finally(() => clearTimeout(timeout))
    return () => { controller.abort(); clearTimeout(timeout) }
  }, [])

  /**
   * 让 390×844 的手机外壳**撑满视口高度**（上下贴边），窄窗口时再按宽度兜底。
   *
   * 两条历史教训都压在这几行里：
   *   1) 外壳曾写死尺寸、外层又是 `overflow-hidden`：窗口高度不足 892px 时，顶部
   *      （状态栏 + 品牌头图）与底部（TabBar）被直接裁掉，而且滚也滚不到；
   *   2) 缩放曾封顶为 1 且垂直预留 96px：窗口高度刚过 900 时外壳只有 ~0.85 倍，
   *      显得很小 —— 现在去掉垂直预留，也允许放大到 1 以上。
   *
   * 关于「放大到 1 以上会不会糊」：`transform: scale()` 是矢量重绘，文字与边框会
   * 按新的缩放比例重新栅格化，不会像位图那样变模糊；只是 1px 描边会被放大。
   *
   * 取 min(高度比, 宽度比)：高度决定「能多大」，宽度只在窄窗口时兜底。
   */
  const [phoneScale, setPhoneScale] = useState(1)

  useEffect(() => {
    const fit = () => {
      const availH = window.innerHeight
      const availW = window.innerWidth - CHROME_W
      setPhoneScale(Math.min(availH / PHONE_H, availW / PHONE_W))
    }
    fit()
    window.addEventListener('resize', fit)
    return () => window.removeEventListener('resize', fit)
  }, [])

  // ── 业务埋点（观测平台 business-events 通道）──
  const trackedSessionRef = useRef<string | null>(null)
  const trackedPageRef = useRef<string | null>(null)
  useEffect(() => {
    // Tab/页面 PV：activeTab 变化 + 首载
    const pageKey = `${sessionId}:${chat.activeTab}`
    if (trackedPageRef.current === pageKey) return
    trackedPageRef.current = pageKey
    void trackPageView(chat.activeTab, sessionId)
  }, [chat.activeTab, sessionId])

  useEffect(() => {
    if (!sessionId) return
    // 初始事件每个 session 只上报一次；定时器每次 effect 建立都要重建，
    // 从而兼容 React StrictMode 的 setup → cleanup → setup 周期。
    if (trackedSessionRef.current !== sessionId) {
      trackedSessionRef.current = sessionId
      trackSessionStart(sessionId)
      trackOnlineHeartbeat(sessionId)
    }
    return startHeartbeat(sessionId)
  }, [sessionId])

  const handleQuickSend = (businessType: string, text: string) => {
    trackClick(businessType, sessionId)
    chat.sendMessage(text, sessionId)
  }

  return (
    <div className="w-screen h-screen flex bg-gradient-to-br from-[#eef1f6] via-[#e6eaf1] to-[#dde2ea] overflow-hidden relative">
      {/*
        调试工具栏：**竖排**贴在左上角。
        手机外壳现在上下贴住视口（y 从 0 开始），横排工具栏会盖住状态栏。
        竖成窄列后整条都落在「外壳左侧的空白」里 —— 最窄的 1024 宽视口也放得下。
        data-debugbar：`tmp/check-phone-fill.cjs` 靠它量「有没有压住外壳」。
      */}
      <div data-debugbar className="absolute top-4 left-4 flex flex-col items-start gap-2 z-50">
        <div className="px-2.5 py-1.5 bg-surface rounded-pill shadow-card flex items-center gap-2 text-[11px] whitespace-nowrap">
          <span className="w-1.5 h-1.5 rounded-full bg-mint animate-pulse" />
          <span className="text-ink-2 font-medium">{t('debug.console')}</span>
        </div>
        <button
          onClick={() => setShowDebugPanel(!showDebugPanel)}
          className={`px-2.5 py-1.5 rounded-pill shadow-card text-[11px] font-semibold whitespace-nowrap transition-all active:scale-95 ${
            showDebugPanel ? 'grad-brand text-white shadow-brand' : 'bg-surface text-ink-2 hover:text-brand'
          }`}
        >
          {showDebugPanel ? t('debug.hide') : t('debug.show')}
        </button>
      </div>

      {/* 主工作区 —— 垂直方向不留内边距，手机外壳上下贴住视口 */}
      <div className="flex-1 flex items-center justify-center px-4 gap-5">
        {/*
          手机外壳：外层按**缩放后**的尺寸占位（撑住 flex 布局，避免居中错位），
          内层保持 390×844 的真实尺寸并整体 transform —— 这样外壳内部的一切
          布局、字号仍是设计稿的样子，只是被等比缩小。
        */}
        <div
          className="flex-shrink-0"
          style={{ width: PHONE_W * phoneScale, height: PHONE_H * phoneScale }}
        >
          <div
            style={{
              width: PHONE_W,
              height: PHONE_H,
              transform: `scale(${phoneScale})`,
              transformOrigin: 'top left',
            }}
          >
            <PhoneFrame>
            {/*
              品牌渐变背板 —— 全屏只此一处渐变。
              状态栏与各 Tab 的头部都浮在它上面（透明背景），因此无论切到哪个 Tab
              顶部都连成一片，不会出现 135° 渐变在两段上取色不同造成的拼接色缝。
            */}
            <div className="absolute top-0 inset-x-0 h-[240px] grad-brand z-0 overflow-hidden pointer-events-none">
              <div className="absolute -left-10 -top-12 w-44 h-44 rounded-full bg-white/[0.12]" />
              <div className="absolute -right-8 top-4 w-32 h-32 rounded-full bg-white/[0.09]" />
              <div className="absolute left-[38%] -top-24 w-52 h-52 rounded-full bg-white/[0.05]" />
            </div>

            <StatusBar onSessionClick={() => setShowSessionDialog(true)} sessionId={sessionId} systemKey={systemKey} />

            <div className="relative z-10 flex-1 flex flex-col overflow-hidden min-h-0">
              {chat.activeTab === 'chat' && (
                <ChatView
                  messages={chat.messages}
                  sessionId={sessionId}
                  isStreaming={chat.isStreaming}
                  onSend={(t, flow, code, codes) => chat.sendMessage(t, sessionId, flow, code ?? flow?.productCode, codes)}
                  onSuggestion={(text, selection) => chat.sendMessage(text, sessionId, undefined, undefined, undefined, selection)}
                  onAnswer={(value, label) => chat.answerQuestion(value, sessionId, label)}
                  onAbort={chat.abort}
                  onFlag={chat.flagMessage}
                  onFeedback={(messageId, rating) => chat.submitFeedback(sessionId, messageId, rating)}
                  /*
                   * 回到首页 = 清空本会话 + 换一个全新 sessionId。
                   *
                   * 只清 UI 是不够的：后端按 sessionId 维护上下文，不换的话用户
                   * 「回到首页」后再提问，会接着上一段流程回答（例如继续追问金额），
                   * 看起来像没清干净。useSession 早就备好了 resetSession，这里接上。
                   */
                  onHome={() => {
                    chat.reset()
                    resetSession()
                  }}
                />
              )}
              {chat.activeTab === 'transfer' && (
                <TransferView
                  onQuickSend={(t) => handleQuickSend('transfer', t)}
                  disabled={chat.isStreaming}
                  directory={accountDirectory}
                />
              )}
              {chat.activeTab === 'wealth' && (
                <WealthView
                  onQuickSend={(t) => handleQuickSend('wealth', t)}
                  disabled={chat.isStreaming}
                />
              )}
              {chat.activeTab === 'account' && (
                <AccountView
                  onQuickSend={(t) => handleQuickSend('account', t)}
                  disabled={chat.isStreaming}
                  directory={accountDirectory}
                />
              )}
            </div>

            <TabBar active={chat.activeTab} onChange={chat.setActiveTab} />
            {/* sessionId 弹窗 - 渲染在手机屏幕内 */}
            <SessionDialog
              open={showSessionDialog}
              currentSessionId={sessionId}
              onClose={() => setShowSessionDialog(false)}
              onConfirm={(id) => {
                chat.reset()
                setSessionId(id)
                setShowSessionDialog(false)
              }}
            />
            </PhoneFrame>
          </div>
        </div>

        {/* 调试侧边栏 —— 与手机外壳同高，两头都不会超出视口 */}
        {showDebugPanel && (
          <div
            className="flex-shrink-0 bg-surface rounded-2xl shadow-card overflow-hidden"
            style={{ width: 420, height: PHONE_H * phoneScale }}
          >
            <DebugPanel
              turns={chat.turns}
              sessionId={sessionId}
              onFlag={chat.flagTurn}
              onClear={chat.reset}
              onSwitchTab={chat.setActiveTab}
              isStreaming={chat.isStreaming}
            />
          </div>
        )}
      </div>
    </div>
  )
}

// 后端 SSE 接口 - 从环境变量读取，默认 '/api/bank/chat'
// 在 .env 中配置 VITE_API_PATH
export const API_BASE = import.meta.env.VITE_API_PATH || '/api/bank/chat'

// 账户列表接口 —— 两栈共用的唯一规范路径，**不从聊天端点推导**。
// jiuwen 栈的聊天端点是 /api/jiuwen/workflow-bank/chat，若按同源推导会得出
// /api/jiuwen/workflow-bank/accounts，等于同一契约出现两条路径。
// 切换引擎只改代理目标（VITE_BACKEND_HOST / VITE_BACKEND_PORT），本路径不变。
export const ACCOUNTS_PATH = '/api/bank/accounts'

// 打字机速度（毫秒/字）
export const TYPING_SPEED_MS = 30

// 长内容折叠阈值
export const LONG_CONTENT_THRESHOLD = 2000

// SSE 结束标记正则
export const DONE_PATTERN = /^\[\s*DONE\s*\]$/

// 调试侧边栏宽度
export const DEBUG_PANEL_WIDTH = 420

// 本地存储 key
export const STORAGE_KEYS = {
  SESSION_ID: 'mb_session_id',
  TYPING_SPEED: 'mb_typing_speed',
  DEBUG_LOGS: 'mb_debug_logs',
} as const

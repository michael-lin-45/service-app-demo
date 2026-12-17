// ========== 后端协议类型 ==========

/** SSE 事件 type 字段 */
export type StreamType =
  | 'CHUNK'
  | 'COMPLETE'
  | 'INTERRUPTED'
  | 'DISAMBIGUATION'
  | 'ERROR'
  | 'THINK'

/** 单个 SSE 事件 */
export interface BankEvent {
  type: StreamType
  intent?: string
  content?: string
  /** INTERRUPTED 类型专属：后端要展示给用户的问题 */
  question?: string
  /** DISAMBIGUATION 类型专属候选意图 */
  candidateIntents?: string[]
  /** ERROR 类型专属安全错误文案 */
  errorMessage?: string
  /** Server-declared terminal business outcome for BUS-002/003. */
  outcome?: 'completed' | 'fallback' | 'chitchat' | 'error' | 'cancelled'
  /** 受控的兜底/错误原因，用于 QLT-027，禁止从展示文案反推。 */
  outcomeReason?: 'DEPENDENCY_UNAVAILABLE' | 'OUT_OF_SCOPE' | 'UNABLE_TO_ANSWER' | 'UPSTREAM_ERROR' | 'REROUTE_EXHAUSTED'
  /** 业务流终态，仅在后端明确返回成功结果时存在。 */
  businessType?: string
  /**
   * 业务码。成功侧固定为 `SUCCESS` / `ACCEPTED`；失败侧**透传上游真实业务码**，
   * 例如运行时的 `REMOTE_UNAVAILABLE` / `REMOTE_TIMEOUT` / `REMOTE_RATE_LIMITED` /
   * `REMOTE_OVERLOADED` / `REMOTE_BUSINESS_FAILURE` / `REMOTE_PROTOCOL_ERROR`，
   * 或上游业务码如 `BANK_UNAVAILABLE`。
   *
   * gateway 是唯一的校验点：只有匹配 `^[A-Z][A-Z0-9_]{0,63}$` 的值才下发，
   * 其余一律降级为 `null`（字段本身仍存在）。因此这里**不设闭合枚举** ——
   * 前端再维护一份白名单，只会在新增码时出现“运行时能跑、类型报错”的假冲突。
   */
  businessResultCode?: string | null
  /** 这一段是否临时结束（INTERRUPTED=true 等用户回答；COMPLETE+streamingComplete=true 整轮结束） */
  terminal?: boolean
  /** 流式是否已完成（COMPLETE 时常为 true） */
  streamingComplete?: boolean
  /**
   * 可选的结构化卡片 —— 协议扩展（向后兼容）。
   *
   * 后端当前只下发纯文本，前端靠 `lib/richParse.ts` 从文本里解析出卡片。
   * 一旦后端愿意直接给结构（例如在 StreamChunk 里挂一个 cards 数组），
   * 这里会优先采用，解析层自动让位。两侧可独立演进，不需要同时上线。
   */
  cards?: RichCard[]
  /** P05 身份键：由服务端在 SSE 事件上写入；缺省即服务端没有该键，前端不得补占位。 */
  session_id?: string
  /** 服务端签发的轮次；缺失时只能按本地 locatorId 定位，不能当可信 turn。 */
  turn_id?: string
  request_id?: string
  trace_id?: string
  attempt_id?: string
  trace_sampled?: boolean
  event_seq?: number
}

/** SSE 流结束标记 [DONE] */
export const DONE_MARKER = '[DONE]'

// ========== 富卡片模型 ==========

/**
 * 卡片种类。前端渲染层按此分发。
 * - `option`  ：枚举选择（转账/购买的扣款账户、投资期限、风险偏好…）
 * - `products`：金融产品列表（推荐 / 筛选结果）
 * - `spec`    ：键值规格卡（产品解读、风险评估结果）
 * - `account` ：账户资产概览（余额查询）
 * - `compare` ：多产品横向对比表
 */
export type CardKind = 'option' | 'products' | 'spec' | 'account' | 'compare' | 'form'

/** 卡片上的一个可点操作 */
export interface CardAction {
  label: string
  /** 点击后作为用户消息发往后端的文本。缺省表示纯展示。 */
  send?: string
  /** 视觉权重 */
  style?: 'primary' | 'secondary' | 'danger'
  /**
   * 结构化产品身份：稳定代码列表（不参与翻译），随动作一起发往后端。
   * 与可读文本 `send` 并存；后端实际消费代码，不靠模型从句子中再抽取。
   */
  productCodes?: string[]
}

/**
 * 表单卡里的一行输入（form 卡）。
 *
 * 用于表单里的一个输入项。金额类输入可以同时声明少量快捷档位，
 * 点击快捷档位只回填输入框，仍保留自定义输入能力。
 */
export interface FormField {
  /** 模板里的占位符名，如 `amount` */
  key: string
  /** 输入框里的灰色提示字 */
  placeholder: string
  /** 金额类输入：限定字符集 + 调起数字键盘 + 右侧带单位 */
  numeric?: boolean
  /** 输入框右侧单位，如「元」 */
  unit?: string
  /** 是否必填（缺省视为必填）。选填项为空时，模板里的对应段会被整段丢弃。 */
  required?: boolean
  /** 可选的快捷值；点击后回填该字段，不直接提交整张表单。 */
  quickOptions?: Array<{ label: string; value: string }>
}

/** 枚举选择项（option 卡） */
export interface OptionItem {
  /** 序号，后端 `matchAccountFromList` / `matchFundFromCandidates` 都接受序号 */
  index: number
  /** 主标题，如「尾号****1234 储蓄卡」 */
  label: string
  /** 副标题，如「可用余额 ¥85,300.50」 */
  sublabel?: string
  /** 右侧角标，如「默认」 */
  badge?: string
  /** 图标字符（单字或 emoji） */
  icon?: string
  /** 回填给后端的完整文本。缺省用 label。 */
  value?: string
}

/** 选项卡底部的自由输入配置（例如自定义收款人姓名或购买金额）。 */
export interface CustomInputConfig {
  placeholder: string
  submitLabel?: string
  label?: string
  ariaLabel?: string
}

/** 金融产品（products 卡 / compare 卡） */
export interface ProductItem {
  name: string
  /** Opaque server-issued V2 binding for this product exposure. */
  interaction?: string
  /** 产品代码（基金为 6 位代码） */
  code?: string
  /** 理财 / 基金 / 股票 / 保险 / 黄金 */
  type?: string
  /** R1–R5 */
  riskLevel?: string
  /** 低风险 / 中低风险 / … */
  riskLabel?: string
  /** 收益率数字文本，如 `3.50%` */
  yieldText?: string
  /** 收益率口径，如 `近7日年化` */
  yieldLabel?: string
  /** 来源提供的基金净值文本，保留原精度。 */
  nav?: string
  term?: string
  minInvest?: string
  /** 币种，如 `CNY`（来自后端产品行标准段，双栈同一套） */
  currency?: string
  fee?: string
  /** 底层资产标签 */
  tags?: string[]
  /** 是否在售（停售产品置灰） */
  onSale?: boolean
  /**
   * 后端下发的购买能力码（与 Jiuwen 词表一致，不翻译）：
   * `PURCHASABLE` / `DISPLAY_ONLY` / `OFF_SALE` / `NEED_CHOICE` / `NOT_SUPPORTED_ONLINE`。
   */
  purchaseCapability?: string
  /** 能力码对应的本地化文案（后端下发，仅展示）。 */
  purchaseCapabilityLabel?: string
  /** 是否显示「买入」入口（由后端能力判定；前端不得按类型推导）。 */
  buyEnabled?: boolean
}

/** 账户资产概览（account 卡） */
export interface AccountSummary {
  total?: string
  totalLabel?: string
  available?: string
  /** 可用余额的范围标签，如「默认储蓄卡可用余额」 —— 避免被读成全部账户 */
  availableLabel?: string
  /** 账户行原文，如 `尾号****1234 储蓄卡`（来自后端「- 账户：」行） */
  accountLabel?: string
  /** 币种，如 `CNY`（来自后端「- 币种：」行） */
  currency?: string
  frozen?: string
  /** 分项持仓，如 `[{ label: '理财产品', value: '120,000.00' }]` */
  breakdowns?: Array<{ label: string; value: string; hint?: string }>
  /** 近 N 月收支 */
  cashflow?: Array<{ label: string; income: string; expense: string; net: string }>
  kpis?: Array<{ label: string; value: string; tone?: 'up' | 'down' | 'flat' }>
}

/** 结构化卡片 */
export interface RichCard {
  kind: CardKind
  /**
   * 后端签发的 opaque 绑定（`OBS_INTERACTION_BINDING_V1.…`）。
   *
   * 只用于把这张卡的 shown/clicked 回传平台：前端**不解析、不校验、不改写**它，
   * 也不据此推断身份（身份全在签名载荷里）。缺省表示这张卡没有受信来源 ——
   * 照常展示，但不上报，平台上表现为缺步而不是伪 0 转化。
   */
  interaction?: string
  title?: string
  subtitle?: string
  /** 底部提示语（如风险提示） */
  footnote?: string
  options?: OptionItem[]
  customInput?: CustomInputConfig
  products?: ProductItem[]
  account?: AccountSummary
  /** spec 卡的字段 */
  fields?: Array<{ label: string; value: string }>
  /** compare 卡的表头与数据行 */
  compareHeaders?: string[]
  compareRows?: Array<{ label: string; values: string[] }>
  actions?: CardAction[]
  /** form 卡的输入项 */
  formFields?: FormField[]
  /**
   * 提交模板 —— `{key}` 替换成输入值；
   * `[ ... ]` 包裹的**可选段**，只要段内有一个占位为空就整段丢弃。
   *
   * 例：`转账{amount}元[，备注：{purpose}]`
   *  - 只填金额 → `转账500元`
   *  - 带备注   → `转账500元，备注：房租`
   */
  submitTemplate?: string
  /** 提交按钮文案，缺省「确认」 */
  submitLabel?: string
  /**
   * 该卡已把「追问原文」完整承载（确认卡把追问里的每一项都搬进了字段表）。
   * `QuestionCard` 据此不再在卡片上方重复展示问题原文，避免同一份内容出现两次。
   */
  absorbsQuestion?: boolean
  /** 来源：`parsed` = 前端从文本解析，`server` = 后端直接下发 */
  source?: 'parsed' | 'server'
  /** 该卡是否仍未落定（流式中间态），用于渲染骨架 */
  pending?: boolean
}

// ========== 业务模型 ==========

/** 调试侧边栏的一轮 AI 响应 */
export interface DebugTurn {
  /** 唯一 id */
  id: string
  /** 用户消息（如果有） */
  userMessage?: string
  /** AI 响应的所有原始事件（按时间顺序） */
  events: RawEventEntry[]
  /** 累积的 content（用于显示在调试侧边栏） */
  finalContent: string
  /** 最终 intent（取最后一个事件的 intent） */
  intent: string
  /** 流结束时间 */
  startTime: number
  endTime?: number
  /** 是否被手动标 ⚠️ */
  flagged?: boolean
  /** 状态 */
  status: 'streaming' | 'awaiting_user' | 'complete' | 'error' | 'interrupted'
}

/** 调试侧边栏里的一条原始事件 */
export interface RawEventEntry {
  /** 时间戳 */
  ts: number
  /** 事件对象 */
  event: BankEvent
  /** 是否 DONE 标记 */
  isDone: boolean
}

/** 聊天消息（气泡用） */
export interface ChatMessage {
  id: string
  /** Stable client turn/answer identity shared with feedback and presentation facts. */
  turnId?: string
  /** P05 服务端签发的 turn；仅它可写进 data-turn-id，缺失表示只有 locator 定位。 */
  serverTurnId?: string
  /** P05 服务端身份键（缺省即缺省，不补占位）。 */
  requestId?: string
  traceId?: string
  attemptId?: string
  role: 'user' | 'ai' | 'system'
  /** 气泡内显示的纯文本/Markdown 源 */
  content: string
  /** 后端 intent */
  intent?: string
  /** type 字段 */
  type?: StreamType
  /** 状态 */
  status: 'pending' | 'streaming' | 'complete' | 'error' | 'awaiting_user'
  /** INTERRUPTED 时的 question */
  question?: string
  /** INTERRUPTED 时解析出的可选项 */
  options?: string[]
  /**
   * 用户对该追问的回答。
   *
   * 答完后**不清掉追问卡**：status 仍是 `awaiting_user`，卡片留在原位并把所选
   * 选项高亮、其余禁用，这样回看对话能看到「当时问了什么、选了什么」。
   * 早期实现是答完就把 status 改成 complete，卡片会当场消失、只剩一句「已完成」。
   */
  answered?: string
  /** 后端直接下发的结构化卡片（协议扩展；缺省时由 richParse 从 content 解析） */
  cards?: RichCard[]
  /** 手动标 ⚠️ */
  flagged?: boolean
  /** 按 messageId 的点赞/点踩（映射 satisfaction API） */
  feedback?: 'up' | 'down'
  /** THINK 类型：大模型思考过程的累积内容（小字灰色显示） */
  thinking?: string
  /** THINK 阶段是否已结束（terminal=true 时标记） */
  thinkingComplete?: boolean
  /** 创建时间 */
  ts: number
}

/** 搜索结果卡片触发的业务办理链路上下文。 */
export interface CardFlowContext {
  /** 推荐轮（展示产品卡的那一轮）的 turnId；发起/成交事件必须回挂到这一轮，平台漏斗按它去重。 */
  turnId?: string
  searchId: string
  cardId: string
  exposureId: string
  flowId: string
  businessType: string
  productCode?: string
}

export type CardSendHandler = (
  text: string,
  flow?: CardFlowContext,
  productCode?: string,
  productCodes?: string[],
) => void

/** Tab 类型 */
export type TabKey = 'chat' | 'transfer' | 'wealth' | 'account'

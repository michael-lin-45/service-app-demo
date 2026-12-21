# AI 手机银行 · 模拟客户端

鸿蒙 Mate70 风格的纯前端手机壳。它不包含银行业务、数据库或可观测后端，只做两件事：把输入用 SSE 发给已经跑起来的银行接口，并把返回的事件流、卡片和调试日志画出来。

浏览器只访问本机 Vite（默认 `5173`）。业务请求和观测埋点都由开发服务器转发，页面本身不直连 `8080` 或 `9090`。

## 克隆之后要准备什么

Git 里没有 `node_modules\`、`dist\`、`.env`，也没有下面三份 `*.local`。这些都要在本机补上。仓库里没有 jar，也没有数据库。

### 1. 工具

- Node.js 18 或更新版本（Vite 5）
- npm（锁文件是 `package-lock.json`，用 `npm ci`）

### 2. 安装依赖

在本仓的 `demo/mobile-bank-ui` 目录执行以下命令。

```powershell
npm ci
```

### 3. 默认后端：Spring 手机银行 Agent

先让银行对话服务听在本机 `8080`。配套的可观测后端听在本机 `9090`。那两个进程都不在本仓库里，由手机银行后端仓库的 `observability\scripts\restart-observability-stack.ps1` 拉起。模型密钥、接入令牌和 H2 库也在那个仓库准备，不在这里。

然后复制模板：

```powershell
Copy-Item .env.example .env
npm run dev
```

`.env.example` 的内容是：

```env
VITE_BACKEND_HOST=127.0.0.1
VITE_BACKEND_PORT=8080
VITE_API_PATH=/api/bank/chat
```

浏览器打开 <http://127.0.0.1:5173/> 。改完 `.env` 必须重启 `npm run dev`，Vite 只在启动时读环境文件。

`.env` 已被忽略，不要把本机改动提交上去。

### 4. 换到 Jiuwen 网关

高码载体前面还有一层事件网关，端口约定是：

| Vite 模式 | 本机文件（不入库） | 网关端口 | 通常接到 |
|---|---|---|---|
| `balance` | `.env.balance.local` | `18300` | 余额 |
| `transfer` | `.env.transfer.local` | `18301` | 转账 |
| `entry` | `.env.entry.local` | `18302` | 入口 |

这三份文件名以 `.local` 结尾，克隆不会带过来。需要哪条路，就在仓库根建对应文件，内容只有这三行（以余额为例，另两份只改端口）：

```env
VITE_BACKEND_HOST=127.0.0.1
VITE_BACKEND_PORT=18300
VITE_API_PATH=/api/bank/chat
```

启动时带上模式名。模式文件会盖过 `.env` 里的 `8080`：

```powershell
npm run dev -- --mode balance
```

把 `balance` 换成 `transfer` 或 `entry` 即切换网关。网关进程本身要用后端仓库里的 `gateway.py` 另起，本仓库只负责把 `/api` 转到上表那个端口。

## 请求怎么走

| 浏览器看到的路径 | 开发服务器转发到 | 谁决定目标 |
|---|---|---|
| `/api/...`（默认 `/api/bank/chat`） | `VITE_BACKEND_HOST:VITE_BACKEND_PORT` | `.env`，或 `--mode` 对应的 `.env.<模式>.local` |
| `/obs-api/...` | 本机 `9090`，并去掉 `/obs-api` 前缀 | 写死在 `vite.config.ts`。改 `.env` 不会改这条 |

埋点失败不影响对话。`9090` 没起来时，聊天仍可以走，业务事件送不出去。

观测平台若校验页面来源，登记的是 Vite 页面来源（`http://127.0.0.1:5173`），不是银行后端的地址。

## 页面上能改的

每次打开或刷新都会新生成一个 `s` 开头的会话号，并写入 `localStorage` 的 `mb_session_id`。刷新不会沿用上一轮。点击状态栏上的会话胶囊可以改成指定值；清空后确认会再生成一个新号。

底部四个 Tab 是对话、转账、理财、账户。右侧调试面板可以看事件流，并导出 JSON。

## 接口

```http
POST /api/bank/chat?sessionId={sessionId}
Content-Type: application/json
Accept: text/event-stream

{ "message": "用户输入", "userId": "..." }
```

`userId` 由页面在本次加载时生成。同一页面里保持不变，刷新后换一个。

事件 `type` 有 `CHUNK`、`THINK`、`COMPLETE`、`INTERRUPTED`、`DISAMBIGUATION`、`ERROR`。流结束可以是 `data: [DONE]`、单独一行 `[DONE]`，或带缩进的 `[DONE]`。

`cards` 存在时按结构渲染（`option`、`products`、`spec`、`account`、`compare`、`form`）。没有 `cards` 时才从正文解析。状态栏上的系统名来自把路径里的 `/chat` 换成 `/runtime-info` 的只读请求；这个请求失败不影响输入。

## 其它命令

```powershell
npm test          # vitest
npm run lint      # 只做 tsc，不改文件
npm run build     # 产出 dist/
```

`dist\` 不入库。打包后的页面仍然请求相对路径 `/api` 和 `/obs-api`，本身不带开发服务器那层代理。日常联调使用 `npm run dev`。

## 目录

```
src/
├── App.tsx                 外壳、缩放、埋点生命周期
├── config.ts               API 路径和本地存储键
├── vite-env.d.ts           VITE_* 类型
├── types/chat.ts           事件和卡片协议
├── lib/api.ts              SSE 客户端
├── lib/track.ts            业务事件，发往 /obs-api
├── hooks/useChat.ts        一轮对话的状态
└── components/             手机壳、四个 Tab、卡片、调试面板
vite.config.ts              5173，以及 /api、/obs-api 两个代理
.env.example                唯一入库的环境模板
```

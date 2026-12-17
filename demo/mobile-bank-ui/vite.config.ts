import { defineConfig, loadEnv } from 'vite'
import react from '@vitejs/plugin-react'

// https://vitejs.dev/config/
export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), '')
  const backendHost = env.VITE_BACKEND_HOST || '127.0.0.1'
  const backendPort = env.VITE_BACKEND_PORT || '8080'
  const apiPath = env.VITE_API_PATH || '/api/bank/chat'
  // 观测平台地址：默认仍是 9090（既有约定），但允许按环境覆盖。
  // 不覆盖时行为与改造前逐字相同；覆盖后可以在自有端口起一套平台做验收，
  // 而不是只能连本机 9090——该端口常被其它工作树的后端占用，硬编码会迫使
  // 验收去写别人的库。
  const obsTarget = env.VITE_OBS_TARGET || 'http://127.0.0.1:9090'

  // 从 API_PATH 提取代理前缀（如 /api）
  const proxyPrefix = '/' + apiPath.split('/').filter(Boolean)[0]

  return {
    // 支持单端口子路径部署（如 VITE_BASE=/spring/ 或 VITE_BASE=/jiuwen/），未设置时保持 '/'。
    base: env.VITE_BASE || '/',
    plugins: [react()],
    server: {
      port: 5173,
      host: true,
      proxy: {
        [proxyPrefix]: {
          target: `http://${backendHost}:${backendPort}`,
          changeOrigin: true,
        },
        // 20260828: 业务埋点同源代理 → 观测平台 9090（rewrite 去掉 /obs-api 前缀）
        // 20261017 更正：changeOrigin 只重写 Host，**不重写 Origin**。浏览器对非 GET 的 fetch
        // 一律附带自身 Origin（http://127.0.0.1:5173），该头被原样转发后，观测平台的来源
        // 守卫在到达 permitAll 之前就返回 403「Invalid CORS request」——原注释写的
        // 「规避 CORS」是错的，实测见 mobile-ai-bank-demo《阶段② 实跑记录-1016》§13 与
        // test/observability/fe_ingest_origin_probe.py。浏览器侧这仍是同源请求，
        // 真正的跨源部署应由平台侧 app.cors.allowed-origins 登记页面来源，
        // 而不是在这里放宽守卫。
        '/obs-api': {
          target: obsTarget,
          changeOrigin: true,
          rewrite: (p: string) => p.replace(/^\/obs-api/, ''),
          configure: (proxy) => {
            proxy.on('proxyReq', (proxyReq) => {
              // 去掉页面来源头，让代理转出的请求与本机机器请求同形（探针腿②实测 202）。
              proxyReq.removeHeader('origin')
            })
          },
        },
      },
    },
  }
})

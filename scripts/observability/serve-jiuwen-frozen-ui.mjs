/** Local native-acceptance hosting for frozen UI assets; no source config, env files or rebuild. */
import { resolve } from 'node:path';
import { stat } from 'node:fs/promises';
import { pathToFileURL } from 'node:url';

const bankChatPath = '/api/bank/chat';
const workflowChatPath = '/api/jiuwen/workflow-bank/chat';

export async function serveFrozenUi({ root, viteModule, role, port, gateway = 'http://127.0.0.1:18310',
    observability = 'http://127.0.0.1:9090', bankChatTarget = bankChatPath }) {
  if (!['mobile', 'observability'].includes(role) || !Number.isInteger(port) || port < 0 || port > 65535) {
    throw new Error('FROZEN_UI_CONFIGURATION');
  }
  if (bankChatTarget !== bankChatPath && (role !== 'mobile' || bankChatTarget !== workflowChatPath)) {
    throw new Error('FROZEN_UI_CHAT_TARGET_CONFIGURATION');
  }
  for (const origin of [gateway, observability]) {
    const uri = new URL(origin);
    if (uri.protocol !== 'http:' || uri.hostname !== '127.0.0.1' || uri.username || uri.password
        || uri.pathname !== '/' || uri.search || uri.hash) throw new Error('FROZEN_UI_PROXY_CONFIGURATION');
  }
  root = resolve(root);
  if (!(await stat(resolve(root, 'index.html'))).isFile()) throw new Error('FROZEN_UI_ASSETS_REQUIRED');
  const { preview } = await import(pathToFileURL(resolve(viteModule)).href);
  const proxy = role === 'mobile' ? {
    '/api': { target: gateway, changeOrigin: true,
      rewrite: (path) => path.replace(/^\/api\/bank\/chat(?=\?|$)/, bankChatTarget) },
    '/obs-api': { target: observability, changeOrigin: true,
      rewrite: (path) => path.replace(/^\/obs-api/, ''),
      configure: (instance) => instance.on('proxyReq', (request) => request.removeHeader('origin')) },
  } : {
    '/api': { target: observability, changeOrigin: true },
    '/health': { target: observability, changeOrigin: true },
  };
  return preview({ root, configFile: false, envFile: false, base: '/', logLevel: 'error', clearScreen: false,
    build: { outDir: root }, preview: { host: '127.0.0.1', port, strictPort: true, open: false, proxy } });
}

export function parseFrozenUiArguments(args) {
  const flags = Object.create(null);
  const required = ['--root', '--vite-module', '--role', '--port'];
  const allowed = new Set([...required, '--gateway', '--observability', '--bank-chat-target']);
  for (let i = 0; i < args.length; i += 2) {
    const key = args[i];
    if (!allowed.has(key) || flags[key] !== undefined || !args[i + 1]) throw new Error('FROZEN_UI_ARGUMENTS');
    flags[key] = args[i + 1];
  }
  if (required.some((key) => !flags[key]) || !/^[1-9][0-9]{0,4}$/.test(flags['--port'])
      || Number(flags['--port']) > 65535) throw new Error('FROZEN_UI_ARGUMENTS');
  return { root: flags['--root'], viteModule: flags['--vite-module'], role: flags['--role'], port: Number(flags['--port']),
    ...(flags['--gateway'] ? { gateway: flags['--gateway'] } : {}),
    ...(flags['--observability'] ? { observability: flags['--observability'] } : {}),
    ...(flags['--bank-chat-target'] ? { bankChatTarget: flags['--bank-chat-target'] } : {}) };
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  try {
    const server = await serveFrozenUi(parseFrozenUiArguments(process.argv.slice(2)));
    let closing = false;
    const close = async () => { if (!closing) { closing = true; await server.close(); } };
    process.once('SIGINT', close);
    process.once('SIGTERM', close);
    console.log('FROZEN_UI_READY');
  } catch {
    console.error('FROZEN_UI_START_FAILED');
    process.exitCode = 1;
  }
}

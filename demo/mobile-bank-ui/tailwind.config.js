/** @type {import('tailwindcss').Config} */

// ============================================================
// 设计 token — STYLE B「支付宝式卡片流」
//
// 设计原则：
//   1. 大圆角（14 / 18 / 22 / pill）承担「卡片流」的骨架
//   2. 渐变只出现在「品牌头图」与「资产/收益数字」上，不滥用
//   3. 功能色分区：蓝=主流程 / 橙=收益与买入 / 绿=正向状态 / 红=风险
//   4. 文字用 ink 四级灰阶，避免纯黑与纯灰堆砌
//
// 兼容策略：harmony-* 是既有组件（DebugPanel / SessionDialog）在用的旧 token，
// 这里把取值整体刷到新色板上，使暂未改造的组件自动获得一致观感；
// 新代码一律使用下方语义化 token（brand / warm / mint / ink / canvas / hair）。
// ============================================================

export default {
  content: [
    "./index.html",
    "./src/**/*.{js,ts,jsx,tsx}",
  ],
  theme: {
    extend: {
      colors: {
        // ---------- 语义化 token（新代码用这套） ----------
        brand: {
          DEFAULT: '#1677FF',
          light: '#4E8DFF',
          dark: '#0E5FD8',
          deep: '#0B4FB0',
          tint: '#EEF4FF',
        },
        warm: {
          DEFAULT: '#FF7A00',
          light: '#FF9A3D',
          dark: '#E56A00',
          tint: '#FFF4E8',
        },
        mint: {
          DEFAULT: '#00B578',
          light: '#3DD39B',
          dark: '#009464',
          tint: '#E8FAF3',
        },
        violet: {
          DEFAULT: '#7B61FF',
          light: '#9B87FF',
          dark: '#5B41DF',
          tint: '#F2EFFF',
        },
        coral: {
          DEFAULT: '#FA5151',
          light: '#FF7A7A',
          dark: '#D93B3B',
          tint: '#FFF0F0',
        },
        ink: {
          DEFAULT: '#14181F',
          2: '#5A6472',
          3: '#959CA8',
          4: '#C2C8D2',
        },
        canvas: '#F4F5F7',
        surface: '#FFFFFF',
        hair: '#EDEFF3',

        // ---------- 旧 token（保留 key，取值刷到新色板） ----------
        harmony: {
          primary: '#1677FF',
          'primary-light': '#4E8DFF',
          'primary-dark': '#0E5FD8',
          accent: '#7B61FF',
          bg: '#F4F5F7',
          'bg-card': '#FFFFFF',
          'bg-elevated': '#FAFBFC',
          text: '#14181F',
          'text-secondary': '#5A6472',
          'text-tertiary': '#959CA8',
          border: '#EDEFF3',
          success: '#00B578',
          warning: '#FF7A00',
          danger: '#FA5151',
          'ai-bubble': '#FFFFFF',
          'user-bubble': '#1677FF',
        },
      },
      fontFamily: {
        sans: ['"HarmonyOS Sans SC"', '"PingFang SC"', '"Microsoft YaHei"', 'system-ui', 'sans-serif'],
        mono: ['"JetBrains Mono"', '"Cascadia Code"', 'Consolas', 'monospace'],
      },
      boxShadow: {
        // 手机外壳
        'phone': '0 30px 60px -20px rgba(15, 23, 42, 0.28), 0 18px 36px -18px rgba(15, 23, 42, 0.32)',
        // 卡片三级：静置 / 悬停 / 浮起
        'card': '0 2px 10px rgba(20, 40, 80, 0.06)',
        'card-hover': '0 6px 20px -6px rgba(20, 40, 80, 0.16), 0 1px 3px rgba(20, 40, 80, 0.05)',
        'card-float': '0 8px 26px -8px rgba(20, 40, 80, 0.2), 0 2px 6px rgba(20, 40, 80, 0.06)',
        // 品牌发光（主按钮 / 用户气泡）
        'brand': '0 4px 14px -2px rgba(22, 119, 255, 0.36)',
        'warm': '0 4px 14px -2px rgba(255, 122, 0, 0.42)',
        'mint': '0 4px 14px -2px rgba(0, 181, 120, 0.36)',
      },
      borderRadius: {
        'phone': '42px',
        'screen': '32px',
        'pill': '9999px',
        'card': '18px',
      },
      animation: {
        'fade-in': 'fadeIn 0.22s ease-out',
        'slide-up': 'slideUp 0.3s cubic-bezier(0.22, 1, 0.36, 1)',
        'scale-in': 'scaleIn 0.26s cubic-bezier(0.22, 1, 0.36, 1)',
        'pulse-dot': 'pulseDot 0.9s ease-in-out infinite',
        'bounce-dot': 'bounceDot 0.9s ease-in-out infinite',
        'wave-dot': 'waveDot 1.2s ease-in-out infinite',
        'shimmer': 'shimmer 2s linear infinite',
        'text-flow': 'textFlow 2.4s ease-in-out infinite',
      },
      keyframes: {
        fadeIn: {
          '0%': { opacity: '0' },
          '100%': { opacity: '1' },
        },
        slideUp: {
          '0%': { opacity: '0', transform: 'translateY(10px)' },
          '100%': { opacity: '1', transform: 'translateY(0)' },
        },
        // 卡片逐个入场 —— 比统一 slideUp 更有「流」的节奏感
        scaleIn: {
          '0%': { opacity: '0', transform: 'translateY(6px) scale(0.98)' },
          '100%': { opacity: '1', transform: 'translateY(0) scale(1)' },
        },
        pulseDot: {
          '0%, 100%': { opacity: '0.25', transform: 'scale(0.7)' },
          '50%': { opacity: '1', transform: 'scale(1.25)' },
        },
        bounceDot: {
          '0%, 100%': { transform: 'translateY(0) scale(0.85)', opacity: '0.4' },
          '50%': { transform: 'translateY(-4px) scale(1.15)', opacity: '1' },
        },
        waveDot: {
          '0%, 100%': { transform: 'translateX(0) scale(0.8)', opacity: '0.4' },
          '25%': { transform: 'translateX(-2px) scale(1)', opacity: '0.8' },
          '50%': { transform: 'translateX(0) scale(1.2)', opacity: '1' },
          '75%': { transform: 'translateX(2px) scale(1)', opacity: '0.8' },
        },
        shimmer: {
          '0%': { backgroundPosition: '-200% 0' },
          '100%': { backgroundPosition: '200% 0' },
        },
        textFlow: {
          '0%, 100%': { backgroundPosition: '0% 50%' },
          '50%': { backgroundPosition: '100% 50%' },
        },
        caret: {
          '0%, 50%': { opacity: '1' },
          '51%, 100%': { opacity: '0' },
        },
      },
    },
  },
  plugins: [],
}

import type { ReactNode } from 'react'

interface PhoneFrameProps {
  children: ReactNode
}

/**
 * 华为 Mate70 风格手机外壳
 *  - 大圆角边框
 *  - 居中挖孔前摄
 *  - 侧边电源/音量键
 *  - 浅色金属边框
 */
export function PhoneFrame({ children }: PhoneFrameProps) {
  return (
    // data-phone：`design/*.cjs` 的截图脚本靠它定位外壳。
    // 外壳会被父级按视口等比缩放，rect 不再恒为 390×844，所以不能靠尺寸找。
    <div className="relative" data-phone style={{ width: 390, height: 844 }}>
      {/* 外壳阴影 */}
      <div
        className="absolute inset-0 rounded-phone bg-gradient-to-br from-zinc-800 to-zinc-900 shadow-phone"
        style={{ padding: 12 }}
      >
        {/* 边框 */}
        <div className="relative w-full h-full rounded-phone bg-zinc-800" style={{ padding: 2 }}>
          {/* 屏幕 */}
          <div className="relative w-full h-full rounded-screen bg-canvas overflow-hidden">
            {/* 屏幕内容 */}
            <div className="absolute inset-0 flex flex-col">{children}</div>

            {/* 顶部刘海/挖孔区域 */}
            <div className="absolute top-2 left-1/2 -translate-x-1/2 z-50 pointer-events-none">
              {/* 挖孔摄像头 */}
              <div className="w-3 h-3 rounded-full bg-black shadow-inner relative">
                <div className="absolute inset-0.5 rounded-full bg-gradient-to-br from-zinc-700 to-black" />
                <div className="absolute top-0.5 left-0.5 w-1 h-1 rounded-full bg-blue-900/40" />
              </div>
            </div>
          </div>
        </div>
      </div>

      {/* 侧边音量键 */}
      <div className="absolute -left-1 top-32 w-1 h-10 rounded-l bg-zinc-700" />
      <div className="absolute -left-1 top-48 w-1 h-16 rounded-l bg-zinc-700" />
      {/* 电源键 */}
      <div className="absolute -right-1 top-40 w-1 h-20 rounded-r bg-zinc-700" />
    </div>
  )
}

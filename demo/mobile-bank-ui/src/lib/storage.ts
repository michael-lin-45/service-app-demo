// 简单的 localStorage 包装，自动 JSON 序列化 + 容错
export const storage = {
  get<T>(key: string, fallback: T): T {
    try {
      const v = localStorage.getItem(key)
      if (v == null) return fallback
      return JSON.parse(v) as T
    } catch {
      return fallback
    }
  },
  set(key: string, value: unknown): void {
    try {
      localStorage.setItem(key, JSON.stringify(value))
    } catch {
      // 容量满 / 隐私模式，忽略
    }
  },
  remove(key: string): void {
    try {
      localStorage.removeItem(key)
    } catch {
      // 忽略
    }
  },
}

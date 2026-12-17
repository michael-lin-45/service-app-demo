import { useEffect, useState } from 'react'
import { fetchAccountList, setAccountDirectory } from '../lib/accountsApi'
import type { AccountDirectorySnapshot } from '../data/accounts'

/**
 * 账户目录加载 —— 全应用只取一次，Tab 页与对话选项卡共用。
 *
 * 接口失败（503 / 400 / 超时 / 契约不符）时进入 `unavailable` 并携带明确原因，
 * 页面显示「未接入」，不使用任何本地金额兜底。
 */
export function useAccountDirectory(): AccountDirectorySnapshot {
  const [snapshot, setSnapshot] = useState<AccountDirectorySnapshot>({ status: 'loading' })

  useEffect(() => {
    let alive = true
    const controller = new AbortController()

    fetchAccountList(controller.signal).then((outcome) => {
      if (outcome.status === 'ready') {
        setAccountDirectory(outcome.data.accounts)
      } else {
        setAccountDirectory([])
      }
      if (!alive) return
      setSnapshot(
        outcome.status === 'ready'
          ? { status: 'ready', data: outcome.data }
          : { status: 'unavailable', reason: outcome.reason },
      )
    })

    return () => {
      alive = false
      controller.abort()
    }
  }, [])

  return snapshot
}

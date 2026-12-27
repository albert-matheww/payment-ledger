import { useCallback, useEffect, useRef, useState } from 'react'

/**
 * Loads now, then again every 1.5 seconds while the tab is visible, so that
 * webhooks and the sweeper show up without reloading the page.
 */
export function usePoll<T>(load: () => Promise<T>, onError: (error: unknown) => void) {
  const [data, setData] = useState<T | null>(null)
  const latest = useRef({ load, onError })
  latest.current = { load, onError }
  const wanted = useRef(0)

  const refresh = useCallback(async () => {
    const turn = ++wanted.current
    try {
      const next = await latest.current.load()
      // An answer that was overtaken by a newer request is out of date.
      if (turn === wanted.current) setData(next)
    } catch (error) {
      latest.current.onError(error)
    }
  }, [])

  useEffect(() => {
    let stopped = false
    let timer: number
    async function tick() {
      if (!document.hidden) await refresh()
      if (!stopped) timer = window.setTimeout(tick, 1500)
    }
    tick()
    return () => {
      stopped = true
      window.clearTimeout(timer)
    }
  }, [refresh])

  return [data, refresh] as const
}

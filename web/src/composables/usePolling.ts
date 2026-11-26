import { onMounted, onUnmounted } from 'vue'

export interface PollingOptions {
  /** 正常轮询间隔，默认 3000ms */
  interval?: number
  /** 首次触发延迟，默认等于 interval */
  delay?: number
  /** 失败退避上限，默认 15s */
  maxBackoff?: number
}

export function usePolling(task: () => unknown | Promise<unknown>, options: PollingOptions = {}) {
  const interval = options.interval ?? 3000
  const maxBackoff = options.maxBackoff ?? 15000
  let timer: ReturnType<typeof setTimeout> | undefined
  let stopped = false
  let running = false
  let failures = 0

  const schedule = (delay: number) => {
    if (stopped) return
    if (timer) clearTimeout(timer)
    timer = setTimeout(run, delay)
  }

  const run = async () => {
    if (stopped || running) return
    if (document.visibilityState === 'hidden') {
      schedule(interval)
      return
    }
    running = true
    try {
      await task()
      failures = 0
      running = false
      schedule(interval)
    } catch {
      failures += 1
      running = false
      schedule(Math.min(interval * 2 ** failures, maxBackoff))
    }
  }

  const onVisibilityChange = () => {
    if (document.visibilityState === 'visible' && !stopped) {
      if (timer) clearTimeout(timer)
      void run()
    }
  }

  onMounted(() => {
    document.addEventListener('visibilitychange', onVisibilityChange)
    schedule(options.delay ?? interval)
  })

  onUnmounted(() => {
    stopped = true
    if (timer) clearTimeout(timer)
    document.removeEventListener('visibilitychange', onVisibilityChange)
  })

  return {
    refresh: () => void run(),
    stop: () => {
      stopped = true
      if (timer) clearTimeout(timer)
    },
  }
}
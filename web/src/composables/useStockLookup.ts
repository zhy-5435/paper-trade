import { computed, ref } from 'vue'
import * as stockApi from '@/api/stock'
import type { Stock } from '@/types/api'

export function useStockLookup() {
  const stocks = ref<Stock[]>([])
  const stockMap = computed<Record<string, Stock>>(() =>
    Object.fromEntries(stocks.value.map((s) => [s.stockCode, s])),
  )

  function stockName(code: string): string {
    return stockMap.value[code]?.stockName ?? code
  }

  async function fetchStocks(silent = false): Promise<Stock[]> {
    const page = await stockApi.listStocks(
      { page: 1, size: 200 },
      silent ? { silent: true } : undefined,
    )
    stocks.value = page.records
    return page.records
  }

  return { stocks, stockMap, stockName, fetchStocks }
}

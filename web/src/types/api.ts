export type Amount = string | number

export interface ApiResult<T> {
  code: number
  message: string
  data: T
}

export interface PageResult<T> {
  records: T[]
  total: number
  page: number
  size: number
}

export interface LoginPayload {
  username: string
  password: string
}

export interface LoginResponse {
  token: string
  userId: number
  username: string
  role: number
  nickname: string | null
}

export interface RegisterPayload {
  username: string
  password: string
  nickname?: string
  phone?: string
  email?: string
}

export interface RegisterResponse {
  userId: number
  username: string
}

export interface Profile {
  userId: number
  username: string
  nickname: string | null
  phone: string | null
  email: string | null
  role: number
  createTime: string
}

export interface UpdateProfilePayload {
  nickname?: string
  phone?: string
  email?: string
}

export interface AccountSummary {
  accountNo: string
  currency: string
  balance: Amount
  frozenAmount: Amount
  availableAmount: Amount
  totalAsset: Amount
  status: number
}

export interface FundFlow {
  flowNo: string
  requestId: string | null
  flowType: number
  changeBalance: Amount
  changeFrozen: Amount
  balanceBefore: Amount
  balanceAfter: Amount
  frozenBefore: Amount
  frozenAfter: Amount
  bizType: number
  bizNo: string | null
  remark: string | null
  createTime: string
}

export interface Stock {
  stockCode: string
  stockName: string
  market: number
  boardType: number
  issuePrice: Amount
  priceLimitRatio: Amount
  lotSize: number
  status: number
  listDate: string | null
}

export interface Quote {
  stockCode: string
  tradeDate: string
  preClosePrice: Amount
  openPrice: Amount | null
  latestPrice: Amount
  highPrice: Amount | null
  lowPrice: Amount | null
  limitUpPrice: Amount
  limitDownPrice: Amount
  totalVolume: number
  totalAmount: Amount
  changeRatio: Amount
  quoteTime: string
}

export interface Position {
  stockCode: string
  totalQty: number
  frozenQty: number
  todayBuyQty: number
  availableQty: number
  costAmount: Amount
  avgCostPrice: Amount
  latestPrice: Amount
  marketValue: Amount
  floatingPnl: Amount
  pnlRatio: Amount
}

export interface Order {
  orderNo: string
  stockCode: string
  direction: number
  orderType: number
  entrustPrice: Amount
  entrustQty: number
  matchedQty: number
  matchedAmount: Amount
  frozenAmount: Amount
  frozenQty: number
  feeAmount: Amount
  status: number
  tradeDate: string
  expireTime: string | null
  rejectReason: string | null
  createTime: string
}

export interface Deal {
  dealNo: string
  stockCode: string
  direction: number
  orderNo: string
  dealPrice: Amount
  dealQty: number
  dealAmount: Amount
  dealSeq: number
  dealTime: string
}

export interface PositionFlow {
  flowNo: string
  stockCode: string
  changeType: number
  changeQty: number
  changeFrozen: number
  dealPrice: Amount | null
  totalQtyBefore: number
  totalQtyAfter: number
  frozenQtyBefore: number
  frozenQtyAfter: number
  costBefore: Amount
  costAfter: Amount
  bizNo: string | null
  createTime: string
}

export interface MoneyPayload {
  requestId: string
  amount: string | number
}

export interface CreateOrderPayload {
  requestId: string
  stockCode: string
  direction: number
  price: string | number
  quantity: number
}

export interface OrderQueryParams {
  page: number
  size: number
  status?: number
  startTime?: string
  endTime?: string
}

export interface DealQueryParams {
  page: number
  size: number
  stockCode?: string
}

export interface FundFlowQueryParams {
  page: number
  size: number
  flowType?: number
}

export interface PositionFlowQueryParams {
  page: number
  size: number
  stockCode?: string
}

export interface CreateStockPayload {
  stockCode: string
  stockName: string
  market: number
  boardType: number
  issuePrice: string | number
  priceLimitRatio: string | number
  lotSize?: number
  listDate?: string | null
}

export interface UpdateStockPayload {
  stockCode: string
  stockName?: string
  market?: number
  boardType?: number
  priceLimitRatio?: string | number
  lotSize?: number
  listDate?: string | null
}

export interface SettlementResult {
  expiredOrders: number
  cutQuotes: number
  clearedPositions: number
  closeDate: string
  nextDate: string
}
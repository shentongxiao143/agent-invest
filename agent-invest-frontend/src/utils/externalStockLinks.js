/**
 * 个股外部行情页链接生成
 *
 * 交易所识别与后端 StockCodeNormalizer 对齐：
 *   6  -> 上海 (SH)
 *   0/3 -> 深圳 (SZ)
 *   8/4 -> 北京 (BJ)
 *   HK -> 港股（雪球代码为 5 位数字，如 00700）
 *   US -> 美股（雪球代码为 ticker，如 AAPL / BRK.B）
 * 雪球个股页 URL 形如 https://xueqiu.com/S/SH601318 ，需大写交易所前缀。
 */

const PATTERN_TS_CODE = /^(\d{6})\.(SH|SZ|BJ)$/i
const PATTERN_HK_PREFIX = /^HK(\d{1,5})$/
const PATTERN_HK_SUFFIX = /^(\d{1,5})\.HK$/
const PATTERN_US_PREFIX = /^US([A-Z][A-Z0-9.\-]{0,14})$/
const PATTERN_US_SUFFIX = /^([A-Z][A-Z0-9.\-]{0,14})\.US$/
const PATTERN_US_TICKER = /^[A-Z][A-Z0-9.\-]{0,14}$/

const padHkDigits = (digits) => digits.padStart(5, '0')

const resolveExchangePrefix = (digits) => {
  if (!/^\d{6}$/.test(digits)) return null
  const head = digits.charAt(0)
  if (head === '6') return 'SH'
  if (head === '0' || head === '3') return 'SZ'
  if (head === '8' || head === '4') return 'BJ'
  return null
}

/**
 * 把任意常见格式的股票代码转成雪球需要的大写前缀代码（如 SH601318）。
 * 无法识别交易所时返回 null。
 *
 * @param {string} stockCode 原始代码，如 601318 / 000001 / 600519.SH / sh600519
 * @returns {string|null} 如 SH601318
 */
export const resolveXueqiuSymbol = (stockCode) => {
  if (!stockCode) return null
  const raw = String(stockCode).trim().toUpperCase()
  if (!raw) return null

  // 已带前缀：SH600519 / SZ000001 / BJ430047
  const prefixed = raw.match(/^(SH|SZ|BJ)(\d{6})$/)
  if (prefixed) return `${prefixed[1]}${prefixed[2]}`

  // tushare 格式：600519.SH
  const tsMatch = raw.match(PATTERN_TS_CODE)
  if (tsMatch) return `${tsMatch[2]}${tsMatch[1]}`

  // 港股：hk00700 / hk700 / 00700.HK -> 00700
  const hkPrefix = raw.match(PATTERN_HK_PREFIX)
  if (hkPrefix) return padHkDigits(hkPrefix[1])
  const hkSuffix = raw.match(PATTERN_HK_SUFFIX)
  if (hkSuffix) return padHkDigits(hkSuffix[1])

  // 美股：usaapl / AAPL.US / BRK.B -> AAPL / BRK.B
  const usPrefix = raw.match(PATTERN_US_PREFIX)
  if (usPrefix) return usPrefix[1]
  const usSuffix = raw.match(PATTERN_US_SUFFIX)
  if (usSuffix) return usSuffix[1]
  if (PATTERN_US_TICKER.test(raw)) return raw

  // 纯 6 位数字：按首位推断交易所
  const prefix = resolveExchangePrefix(raw)
  return prefix ? `${prefix}${raw}` : null
}

/**
 * 生成雪球个股页 URL。无法识别交易所时返回 null（调用方可据此隐藏链接）。
 *
 * @param {string} stockCode 原始代码
 * @returns {string|null} 如 https://xueqiu.com/S/SH601318
 */
export const buildXueqiuUrl = (stockCode) => {
  const symbol = resolveXueqiuSymbol(stockCode)
  return symbol ? `https://xueqiu.com/S/${symbol}` : null
}

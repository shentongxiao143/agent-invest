import assert from 'node:assert/strict'
import test from 'node:test'

import { resolveXueqiuSymbol, buildXueqiuUrl } from '../src/utils/externalStockLinks.js'

test('resolveXueqiuSymbol: 6 位数字按首位识别交易所', () => {
  assert.equal(resolveXueqiuSymbol('601318'), 'SH601318')
  assert.equal(resolveXueqiuSymbol('000001'), 'SZ000001')
  assert.equal(resolveXueqiuSymbol('300750'), 'SZ300750')
  assert.equal(resolveXueqiuSymbol('830799'), 'BJ830799')
})

test('resolveXueqiuSymbol: 已带前缀（任意大小写）归一为大写', () => {
  assert.equal(resolveXueqiuSymbol('sh600519'), 'SH600519')
  assert.equal(resolveXueqiuSymbol('SZ000001'), 'SZ000001')
})

test('resolveXueqiuSymbol: tushare 格式 600519.SH', () => {
  assert.equal(resolveXueqiuSymbol('600519.SH'), 'SH600519')
  assert.equal(resolveXueqiuSymbol('000001.SZ'), 'SZ000001')
})

test('resolveXueqiuSymbol: 无法识别时返回 null', () => {
  assert.equal(resolveXueqiuSymbol(''), null)
  assert.equal(resolveXueqiuSymbol(null), null)
  assert.equal(resolveXueqiuSymbol('12345'), null)
})

test('resolveXueqiuSymbol: 港股代码转为雪球 5 位数字代码', () => {
  assert.equal(resolveXueqiuSymbol('hk00700'), '00700')
  assert.equal(resolveXueqiuSymbol('HK700'), '00700')
  assert.equal(resolveXueqiuSymbol('00700.HK'), '00700')
  assert.equal(resolveXueqiuSymbol('09988.HK'), '09988')
})

test('resolveXueqiuSymbol: 美股代码转为雪球 ticker', () => {
  assert.equal(resolveXueqiuSymbol('usaapl'), 'AAPL')
  assert.equal(resolveXueqiuSymbol('usBRK.B'), 'BRK.B')
  assert.equal(resolveXueqiuSymbol('AAPL.US'), 'AAPL')
  assert.equal(resolveXueqiuSymbol('BRK.B'), 'BRK.B')
  assert.equal(resolveXueqiuSymbol('NVDA'), 'NVDA')
})

test('buildXueqiuUrl: 拼接雪球个股页 URL', () => {
  assert.equal(buildXueqiuUrl('601318'), 'https://xueqiu.com/S/SH601318')
  assert.equal(buildXueqiuUrl('000001'), 'https://xueqiu.com/S/SZ000001')
  assert.equal(buildXueqiuUrl('hk00700'), 'https://xueqiu.com/S/00700')
  assert.equal(buildXueqiuUrl('usaapl'), 'https://xueqiu.com/S/AAPL')
})

test('buildXueqiuUrl: 无法识别时返回 null', () => {
  assert.equal(buildXueqiuUrl(''), null)
  assert.equal(buildXueqiuUrl('不合法'), null)
})

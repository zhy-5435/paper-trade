<script setup lang="ts">
import { Connection, Timer, TrendCharts, Wallet } from '@element-plus/icons-vue'

const brandTicker = [
  { code: '600000', name: '浦发银行', price: '10.10', ratio: '+1.00%', up: true },
  { code: '000001', name: '平安银行', price: '11.88', ratio: '-0.67%', up: false },
  { code: '300059', name: '东方财富', price: '15.60', ratio: '+3.31%', up: true },
]
</script>

<template>
  <section class="brand">
    <div class="brand-grid" />
    <div class="brand-glow brand-glow-a" />
    <div class="brand-glow brand-glow-b" />

    <div class="brand-top">
      <span class="brand-logo">
        <svg viewBox="0 0 32 32" aria-hidden="true">
          <path d="M8 21.5V17h3v4.5zm6.5 0V11h3v10.5zm6.5 0V14h3v7.5z" fill="currentColor" />
          <path d="M7 24h18" stroke="currentColor" stroke-width="2" stroke-linecap="round" opacity=".65" />
        </svg>
      </span>
      <div class="brand-word">
        <strong>StockSim</strong>
        <span>PAPER TRADE</span>
      </div>
    </div>

    <div class="brand-copy">
      <span class="live-pill"><i /> 演示环境 · 3s 轮询模式</span>
      <h1>股票模拟交易与清算系统</h1>
      <div class="feature-row">
        <div class="feature">
          <span class="feature-icon"><el-icon><Connection /></el-icon></span>
          <div><strong>撮合闭环</strong><small>双向挂单 · 成交回报</small></div>
        </div>
        <div class="feature">
          <span class="feature-icon"><el-icon><Wallet /></el-icon></span>
          <div><strong>资金与持仓</strong><small>冻结解冻 · 浮盈联动</small></div>
        </div>
        <div class="feature">
          <span class="feature-icon"><el-icon><Timer /></el-icon></span>
          <div><strong>日终清算</strong><small>过期撤单 · 推进交易日</small></div>
        </div>
      </div>
    </div>

    <div class="ticker-card">
      <div class="ticker-head">
        <span><el-icon><TrendCharts /></el-icon> 模拟行情预览</span>
        <span class="live-dot">LIVE</span>
      </div>
      <div v-for="row in brandTicker" :key="row.code" class="ticker-row">
        <div class="ticker-name">
          <strong>{{ row.name }}</strong>
          <small>{{ row.code }}</small>
        </div>
        <span class="ticker-price num">{{ row.price }}</span>
        <span class="ticker-ratio num" :class="row.up ? 'profit' : 'loss'">{{ row.ratio }}</span>
      </div>
      <div class="ticker-foot">行情每 3 秒自动刷新 · 数据仅用于演示</div>
    </div>

    <div class="brand-foot">Spring Boot · MySQL · Redis · RocketMQ</div>
  </section>
</template>

<style scoped>
.brand {
  position: relative;
  overflow: hidden;
  display: flex;
  flex-direction: column;
  padding: 40px 56px 32px;
  border-right: 1px solid var(--border-light);
}

.brand-grid {
  position: absolute;
  inset: 0;
  background-image: linear-gradient(rgba(105, 177, 255, 0.07) 1px, transparent 1px),
    linear-gradient(90deg, rgba(105, 177, 255, 0.07) 1px, transparent 1px);
  background-size: 42px 42px;
  mask-image: radial-gradient(circle at 30% 28%, #000 0%, transparent 72%);
  pointer-events: none;
}

.brand-glow {
  position: absolute;
  border-radius: 50%;
  filter: blur(8px);
  pointer-events: none;
}

.brand-glow-a {
  width: 420px;
  height: 420px;
  right: -40px;
  top: -150px;
  background: radial-gradient(circle, rgba(105, 177, 255, 0.24), transparent 68%);
}

.brand-glow-b {
  width: 340px;
  height: 340px;
  left: -120px;
  bottom: -160px;
  background: radial-gradient(circle, rgba(105, 177, 255, 0.18), transparent 70%);
}

.brand-top,
.brand-copy,
.ticker-card,
.brand-foot {
  position: relative;
  z-index: 1;
}

.brand-top {
  display: flex;
  align-items: center;
  gap: 12px;
}

.brand-logo {
  display: grid;
  place-items: center;
  width: 42px;
  height: 42px;
  border-radius: 12px;
  background: linear-gradient(135deg, #69b1ff, #4096ff);
  color: #fff;
  box-shadow: 0 8px 18px rgba(64, 150, 255, 0.28);
}

.brand-logo svg {
  width: 24px;
  height: 24px;
}

.brand-word {
  display: flex;
  flex-direction: column;
  line-height: 1.2;
}

.brand-word strong {
  font-size: 17px;
  letter-spacing: -0.2px;
}

.brand-word span {
  margin-top: 3px;
  font-size: 9px;
  font-weight: 600;
  letter-spacing: 0.22em;
  color: var(--text-placeholder);
}

.brand-copy {
  margin-top: 64px;
  max-width: 610px;
}

.live-pill {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  height: 28px;
  padding: 0 12px;
  border: 1px solid #cfe6ff;
  border-radius: 999px;
  background: rgba(255, 255, 255, 0.72);
  color: var(--color-primary-dark);
  font-size: 12px;
  font-weight: 500;
  backdrop-filter: blur(6px);
}

.live-pill i {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--color-success);
  box-shadow: 0 0 0 4px rgba(0, 180, 42, 0.12);
}

.brand-copy h1 {
  margin-top: 22px;
  font-size: clamp(30px, 3vw, 42px);
  line-height: 1.32;
  letter-spacing: -0.8px;
  font-weight: 680;
}

.brand-copy > p {
  margin-top: 16px;
  max-width: 520px;
  color: var(--text-second);
  font-size: 14px;
  line-height: 1.85;
}

.feature-row {
  display: flex;
  flex-wrap: wrap;
  gap: 26px;
  margin-top: 30px;
}

.feature {
  display: flex;
  align-items: center;
  gap: 10px;
}

.feature-icon {
  display: grid;
  place-items: center;
  width: 34px;
  height: 34px;
  border-radius: 9px;
  background: #fff;
  border: 1px solid #d9eaff;
  color: var(--color-primary-dark);
  font-size: 16px;
}

.feature strong {
  display: block;
  font-size: 13px;
  font-weight: 600;
}

.feature small {
  display: block;
  margin-top: 2px;
  color: var(--text-placeholder);
  font-size: 11px;
}

.ticker-card {
  width: min(400px, 100%);
  margin-top: 32px;
  padding: 12px 14px 9px;
  border: 1px solid rgba(220, 223, 230, 0.9);
  border-radius: 12px;
  background: rgba(255, 255, 255, 0.82);
  box-shadow: 0 12px 28px rgba(29, 33, 41, 0.06);
  backdrop-filter: blur(10px);
}

.ticker-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding-bottom: 7px;
  border-bottom: 1px solid var(--border-light);
  color: var(--text-second);
  font-size: 12px;
  font-weight: 500;
}

.ticker-head > span:first-child {
  display: flex;
  align-items: center;
  gap: 6px;
}

.live-dot {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 10px;
  font-weight: 650;
  letter-spacing: 0.1em;
  color: var(--color-success);
}

.live-dot::before {
  content: '';
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: currentColor;
}

.ticker-row {
  display: grid;
  grid-template-columns: 1fr 72px 80px;
  align-items: center;
  gap: 8px;
  padding: 6px 0;
  border-bottom: 1px dashed var(--border-light);
}

.ticker-name strong {
  display: block;
  font-size: 12px;
  font-weight: 550;
  line-height: 1.3;
}

.ticker-name small {
  color: var(--text-placeholder);
  font-size: 10px;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
}

.ticker-price {
  text-align: right;
  font-size: 13px;
  font-weight: 600;
}

.ticker-ratio {
  text-align: right;
  font-size: 12px;
  font-weight: 600;
}

.ticker-foot {
  padding-top: 7px;
  color: var(--text-placeholder);
  font-size: 10px;
}

.brand-foot {
  margin-top: 14px;
  color: #a4adba;
  font-size: 10px;
  letter-spacing: 0.12em;
  text-transform: uppercase;
}

@media (max-width: 1080px) {
  .brand {
    display: none;
  }
}
</style>

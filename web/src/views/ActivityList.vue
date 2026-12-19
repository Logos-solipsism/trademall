<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { request } from '../api'
import ProductGlyph from '../components/ProductGlyph.vue'
import {
  fen2yuan,
  parseTime,
  formatHMS,
  activityPhase,
  stockPercent,
  PHASE_TEXT,
  PHASE_BADGE
} from '../utils'

const router = useRouter()

const list = ref([])
const keyword = ref('')
const appliedKeyword = ref('')
const loading = ref(false)
const error = ref('')

// 每秒刷新一次，用于卡片上的倒计时
const now = ref(Date.now())
let timer = null

async function load() {
  loading.value = true
  error.value = ''
  const query = keyword.value
  try {
    const data = await request('/activity/list', { query: { keyword: query } })
    appliedKeyword.value = query
    list.value = data || []
  } catch (e) {
    error.value = e.message
    list.value = []
  } finally {
    loading.value = false
  }
}

function reset() {
  keyword.value = ''
  load()
}

onMounted(function () {
  load()
  timer = setInterval(function () {
    now.value = Date.now()
  }, 1000)
})

onUnmounted(function () {
  if (timer) {
    clearInterval(timer)
  }
})

function phaseOf(activity) {
  if (activity.status === 0) {
    return 'ENDED'
  }
  return activityPhase(activity, now.value)
}

function phaseText(activity) {
  if (activity.status === 0) {
    return '已下线'
  }
  if (activity.remainingStock <= 0 && phaseOf(activity) === 'RUNNING') {
    return '已抢光'
  }
  return PHASE_TEXT[phaseOf(activity)]
}

function phaseBadge(activity) {
  if (activity.status === 0 || (activity.remainingStock <= 0 && phaseOf(activity) === 'RUNNING')) {
    return 'badge-gray'
  }
  return PHASE_BADGE[phaseOf(activity)]
}

function countdownText(activity) {
  const phase = phaseOf(activity)
  if (phase === 'NOT_START') {
    return '距开始 ' + formatHMS(parseTime(activity.startTime) - now.value)
  }
  if (phase === 'RUNNING') {
    return '距结束 ' + formatHMS(parseTime(activity.endTime) - now.value)
  }
  return '本场已结束'
}

function percentOf(activity) {
  return stockPercent(activity.remainingStock, activity.totalStock)
}

const featured = computed(() => {
  if (loading.value || error.value || appliedKeyword.value) return null
  return list.value.find(item => item.remainingStock > 0 && phaseOf(item) === 'RUNNING') || null
})
const browseItems = computed(() => featured.value
  ? list.value.filter(item => item.id !== featured.value.id)
  : list.value)

function goDetail(activity) {
  router.push('/activity/' + activity.id)
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">抢购专区</h1>
        <p class="page-sub">限时秒杀，每人限购，售完即止</p>
      </div>
    </div>

    <section v-if="featured" class="deal-hero" aria-labelledby="featured-title">
      <div class="deal-copy">
        <span class="deal-live">主推活动 · 抢购中</span>
        <h2 id="featured-title">{{ featured.productTitle || featured.title }}</h2>
        <p class="deal-meta">限购 {{ featured.limitPerUser }} 件 · 剩余 {{ featured.remainingStock }} 件</p>
        <div class="deal-prices">
          <strong>¥{{ fen2yuan(featured.flashPrice) }}</strong>
          <del v-if="featured.originPrice > featured.flashPrice">¥{{ fen2yuan(featured.originPrice) }}</del>
        </div>
        <div class="deal-actions">
          <router-link class="deal-cta" :to="'/activity/' + featured.id">查看抢购 <span aria-hidden="true">→</span></router-link>
          <span class="deal-clock">{{ countdownText(featured) }}</span>
        </div>
      </div>
      <div class="deal-art" aria-hidden="true">
        <div class="deal-disc"><ProductGlyph :title="featured.productTitle || featured.title" :size="140" /></div>
        <span class="deal-index">TRADEMALL / FLASH DEALS</span>
      </div>
    </section>

    <h2 v-if="featured && browseItems.length" class="browse-title">更多活动</h2>
    <div class="toolbar">
      <input
        v-model.trim="keyword"
        class="input"
        type="text"
        placeholder="搜索活动或商品名称"
        @keyup.enter="load"
      />
      <button class="btn btn-primary" type="button" :disabled="loading" @click="load">搜索</button>
      <button class="btn" type="button" :disabled="loading" @click="reset">重置</button>
      <span class="fs-13 text-3 toolbar-count">共 {{ list.length }} 场活动</span>
    </div>

    <div v-if="error" class="alert alert-error">{{ error }}</div>

    <div v-if="loading && list.length === 0" class="loading-line">
      <span class="spinner spinner-dark"></span> 正在加载活动…
    </div>

    <div v-else-if="list.length === 0" class="card">
      <div class="empty">
        <span class="empty-icon">🔍</span>
        没有找到相关活动，换个关键词试试
      </div>
    </div>

    <div v-else-if="browseItems.length" class="grid-activities">
      <article
        v-for="item in browseItems"
        :key="item.id"
        class="card activity-card"
        :class="{ 'is-ended': phaseOf(item) === 'ENDED' }"
        @click="goDetail(item)"
      >
        <div class="cover" :style="{ backgroundColor: item.coverColor || '#4f7cff' }">
          <ProductGlyph :title="item.productTitle" :size="56" />
        </div>

        <div class="card-pad">
          <h3 class="activity-name">{{ item.title }}</h3>

          <div class="price-row">
            <span class="price price-md" :class="{ 'price-accent': phaseOf(item) === 'RUNNING' }">
              <span class="price-symbol">￥</span>{{ fen2yuan(item.flashPrice) }}
            </span>
            <span class="price-origin">￥{{ fen2yuan(item.originPrice) }}</span>
          </div>

          <div>
            <div class="stock-line">
              <span>剩余库存</span>
              <span>
                <b :class="item.remainingStock <= 0 ? 'text-3' : ''">{{ item.remainingStock }}</b>
                / {{ item.totalStock }}
              </span>
            </div>
            <div class="progress">
              <div
                class="progress-bar"
                :class="{ low: percentOf(item) <= 20 }"
                :style="{ width: percentOf(item) + '%' }"
              ></div>
            </div>
          </div>

          <div class="card-foot">
            <span class="countdown" :class="{ urgent: phaseOf(item) === 'RUNNING' }">{{ countdownText(item) }}</span>
            <span class="badge" :class="phaseBadge(item)">{{ phaseText(item) }}</span>
          </div>
        </div>
      </article>
    </div>
  </div>
</template>
<style scoped>
.deal-hero { display: grid; grid-template-columns: 1.16fr 1fr; background: #191b42; color: #fff9ed; border-radius: 22px; margin-bottom: 36px; overflow: hidden; }
.deal-copy { padding: clamp(26px, 5vw, 64px); align-self: center; }
.deal-live { display: inline-block; background: #343762; border: 1px solid #686d9d; border-radius: 100px; padding: 4px 12px; color: #ffe2d7; font-size: 13px; }
.deal-copy h2 { margin-top: 18px; font-size: clamp(31px, 4.4vw, 56px); line-height: 1.1; letter-spacing: -.045em; font-weight: 750; overflow-wrap: anywhere; }
.deal-meta { margin-top: 14px; color: #cacde5; }
.deal-prices { display: flex; align-items: baseline; flex-wrap: wrap; gap: 12px; margin-top: 20px; }
.deal-prices strong { color: #ffae96; font-size: clamp(27px, 4vw, 46px); line-height: 1.1; font-variant-numeric: tabular-nums; }
.deal-prices del { color: #c5c8e1; }
.deal-actions { display: flex; align-items: center; gap: 16px; flex-wrap: wrap; margin-top: 24px; }
.deal-cta { display: inline-flex; align-items: center; gap: 12px; background: #fff1df; color: #222142; border-radius: 9px; padding: 10px 16px; font-weight: 700; }
.deal-cta:hover { background: #ffdac7; }
.deal-clock { color: #ffd0bf; font-variant-numeric: tabular-nums; }
.deal-art { position: relative; min-height: 245px; display: grid; place-items: center; overflow: hidden; background: radial-gradient(ellipse at 50% 55%, #6765a7, #30355f 55%, #24264b 76%); }
.deal-disc { display: grid; place-items: center; width: min(62%, 285px); aspect-ratio: 1; color: #fff0e0; border: 1px solid #c7b8e0; border-radius: 50%; background: radial-gradient(circle at 35% 25%, #7772b2, #3f427a 69%, #2d315e); box-shadow: 0 0 0 20px #b8b8ef20, 0 0 0 48px #b8b8ef14, 0 24px 68px #17183790; }
.deal-disc :deep(svg) { width: 55%; height: auto; }
.deal-index { position: absolute; inset: auto 18px 14px auto; color: #dddcef; font-size: 10px; letter-spacing: .16em; }
.browse-title { margin-bottom: 14px; font-size: 21px; }
@media (max-width: 650px) { .deal-hero { grid-template-columns: 1fr; } .deal-art { min-height: 198px; } .deal-disc { width: 135px; } }
</style>

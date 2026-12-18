<script setup>
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import { request } from '../api'
import ProductGlyph from '../components/ProductGlyph.vue'
import { fen2yuan } from '../utils'

const router = useRouter()

// 搜索结果只有 id / title / minPrice / skuCount / score（后端 Hit 没有封面色），
// 因此缩略图按 id 稳定地派生一个低饱和底色，让同一件商品每次搜到的颜色一致。
const THUMB_COLORS = ['#c9d4e6', '#d8cfe6', '#c6dbd8', '#ecd9c4', '#e4cdd5', '#cfdcc4']

function thumbColor(id) {
  const n = Number(id) || 0
  return THUMB_COLORS[Math.abs(n) % THUMB_COLORS.length]
}

const keyword = ref('')
const loading = ref(false)
const error = ref('')
const results = ref([])
// 只有「发出去并且成功拿到数组」之后才允许谈空结果：
// 首次进页面（没搜过）和请求失败都不该被渲染成「没有找到」。
const searched = ref(false)

const canSearch = computed(function () {
  return !loading.value && keyword.value.trim().length > 0
})

async function search() {
  if (loading.value) {
    return
  }
  const q = keyword.value.trim()
  if (!q) {
    return
  }
  loading.value = true
  error.value = ''
  // 重新搜索时先清掉上一次的结论，避免新请求失败后旧结果还挂在屏幕上
  results.value = []
  searched.value = false
  try {
    const data = await request('/ai/search', {
      method: 'POST',
      body: { query: q, topK: 10 }
    })
    results.value = data || []
    searched.value = true
  } catch (e) {
    // 含 HTTP 429 限流与 code=503（后端 200 但 ok=false）。
    // 服务故障必须走这条分支，绝不能被渲染成「没有找到」。
    error.value = e.message
  } finally {
    loading.value = false
  }
}

function openProduct(item) {
  router.push('/product/' + item.id)
}

function priceText(item) {
  if (item.minPrice === null || item.minPrice === undefined) {
    return ''
  }
  return fen2yuan(item.minPrice)
}

function hasPrice(item) {
  return item.minPrice !== null && item.minPrice !== undefined
}

// skuCount 为 0 时 minPrice 必然是 null，两种情况一起挡：不能显示「￥0.00」
function onSale(item) {
  return hasPrice(item) && Number(item.skuCount) > 0
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">AI 搜索</h1>
        <p class="page-sub">用一句话描述你想买的东西，AI 帮你从全站商品里找</p>
      </div>
    </div>

    <div class="card">
      <div class="card-pad">
        <div class="as-search-bar">
          <input
            v-model="keyword"
            class="input as-search-input"
            type="text"
            maxlength="200"
            placeholder="试试：能给手机充电的 / 冬天穿的外套"
            @keyup.enter="search"
          />
          <button class="btn btn-primary" type="button" :disabled="!canSearch" @click="search">
            {{ loading ? '搜索中…' : '搜索' }}
          </button>
        </div>
        <p class="as-hint">回车也能搜索，最多返回 10 条结果</p>
      </div>
    </div>

    <div class="card">
      <div class="card-head">
        <span>搜索结果</span>
        <span v-if="searched" class="fs-13 text-3">共 {{ results.length }} 条</span>
      </div>
      <div class="card-pad">
        <div v-if="loading" class="loading-line">
          <span class="spinner spinner-dark"></span> 正在搜索…
        </div>

        <div v-else-if="error" class="alert alert-error">{{ error }}</div>

        <div v-else-if="searched && results.length === 0" class="empty">
          <span class="empty-icon">🔍</span>
          没有找到匹配的商品，换个说法试试
        </div>

        <div v-else-if="!searched" class="empty">
          <span class="empty-icon">💬</span>
          输入一句话开始搜索，比如「能给手机充电的」
        </div>

        <template v-else>
          <div
            v-for="item in results"
            :key="item.id"
            class="as-row"
            role="button"
            tabindex="0"
            @click="openProduct(item)"
            @keyup.enter="openProduct(item)"
          >
            <span class="as-thumb" :style="{ backgroundColor: thumbColor(item.id) }" aria-hidden="true">
              <ProductGlyph :title="item.title" :size="22" />
            </span>
            <div class="as-row-main">
              <div class="as-row-title">{{ item.title }}</div>
              <div class="as-row-meta">
                <span v-if="Number(item.skuCount) > 0">可选规格 {{ item.skuCount }} 种</span>
                <span v-else>该商品下暂无在售规格</span>
              </div>
            </div>
            <div class="as-row-side">
              <span v-if="onSale(item)" class="price">
                <span class="price-symbol">￥</span>{{ priceText(item) }}
              </span>
              <span v-else class="badge badge-gray">暂无规格</span>
              <button class="btn btn-sm" type="button" @click.stop="openProduct(item)">
                查看商品
              </button>
            </div>
          </div>
        </template>
      </div>
    </div>
  </div>
</template>

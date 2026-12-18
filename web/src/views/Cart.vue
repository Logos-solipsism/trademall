<script setup>
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { request, refreshCartCount } from '../api'
import ProductGlyph from '../components/ProductGlyph.vue'
import { fen2yuan, clampQuantity } from '../utils'

const router = useRouter()

const lines = ref([])
const loading = ref(false)
const busySkuId = ref(null)
const clearing = ref(false)
const error = ref('')
const tip = ref('')

const selectedLines = computed(function () {
  return lines.value.filter(function (line) {
    return line.selected === 1
  })
})

const selectedCount = computed(function () {
  let sum = 0
  selectedLines.value.forEach(function (line) {
    sum += Number(line.quantity) || 0
  })
  return sum
})

const selectedAmount = computed(function () {
  let sum = 0
  selectedLines.value.forEach(function (line) {
    sum += (Number(line.price) || 0) * (Number(line.quantity) || 0)
  })
  return sum
})

// 有任意一行不可买时结算不该给出乐观预期，这里只做提示，判定仍以每行的 skuAvailable 为准
const hasUnavailable = computed(function () {
  return selectedLines.value.some(function (line) {
    return !line.skuAvailable
  })
})

async function load() {
  loading.value = true
  error.value = ''
  try {
    const data = await request('/cart')
    lines.value = data || []
  } catch (e) {
    error.value = e.message
    lines.value = []
  } finally {
    loading.value = false
  }
}

/** 所有写操作成功后都重新拉一次列表：价格与库存是服务端实时值，本地推算会和服务端对不上 */
async function refreshAfterWrite() {
  await load()
  refreshCartCount()
}

onMounted(function () {
  load()
})

function coverColorOf(line) {
  return line.coverColor || '#4f7cff'
}

function specOf(line) {
  return line.specDesc || line.skuCode || '-'
}

async function toggleSelected(line) {
  if (busySkuId.value) {
    return
  }
  error.value = ''
  tip.value = ''
  busySkuId.value = line.skuId
  const next = line.selected === 1 ? 0 : 1
  try {
    await request('/cart/' + line.skuId + '/selected', {
      method: 'PUT',
      body: { selected: next }
    })
    line.selected = next
    await refreshAfterWrite()
  } catch (e) {
    error.value = e.message
    await load()
  } finally {
    busySkuId.value = null
  }
}

/** 数量夹紧后仍然越界就提示，不改用户看到的数字之外的东西 */
async function changeQuantity(line, nextValue) {
  if (busySkuId.value) {
    return
  }
  const result = clampQuantity(nextValue, line.stock)
  if (result.value !== Number(nextValue)) {
    tip.value = '数量需在 1~' + Math.min(Number(line.stock) || 0, 99) + ' 之间'
  }
  if (result.value === Number(line.quantity)) {
    return
  }
  error.value = ''
  busySkuId.value = line.skuId
  try {
    await request('/cart/' + line.skuId, {
      method: 'PUT',
      body: { quantity: result.value }
    })
    await refreshAfterWrite()
  } catch (e) {
    error.value = e.message
    await load()
  } finally {
    busySkuId.value = null
  }
}

function stepQuantity(line, delta) {
  changeQuantity(line, (Number(line.quantity) || 0) + delta)
}

async function removeLine(line) {
  if (busySkuId.value) {
    return
  }
  error.value = ''
  tip.value = ''
  busySkuId.value = line.skuId
  try {
    await request('/cart/' + line.skuId, { method: 'DELETE' })
    tip.value = '已从购物车移除「' + line.productTitle + '」'
    await refreshAfterWrite()
  } catch (e) {
    error.value = e.message
    await load()
  } finally {
    busySkuId.value = null
  }
}

async function clearAll() {
  if (clearing.value || lines.value.length === 0) {
    return
  }
  error.value = ''
  tip.value = ''
  clearing.value = true
  try {
    await request('/cart', { method: 'DELETE' })
    tip.value = '购物车已清空'
    await refreshAfterWrite()
  } catch (e) {
    error.value = e.message
    await load()
  } finally {
    clearing.value = false
  }
}

function goProduct(line) {
  if (line.productId) {
    router.push('/product/' + line.productId)
  }
}

/** 结算页自己会再读一次勾选行：这里只负责跳转，不把本地快照递过去，避免两处金额口径 */
function goCheckout() {
  if (selectedLines.value.length === 0) {
    return
  }
  router.push('/checkout')
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">购物车</h1>
        <p class="page-sub">
          共 {{ lines.length }} 个规格，已勾选 {{ selectedLines.length }} 个规格 / {{ selectedCount }} 件
        </p>
      </div>
      <div class="flex gap-8">
        <button class="btn" type="button" :disabled="loading" @click="load">
          {{ loading ? '刷新中…' : '刷新' }}
        </button>
        <button
          class="btn btn-danger"
          type="button"
          :disabled="clearing || lines.length === 0"
          @click="clearAll"
        >
          {{ clearing ? '清空中…' : '清空购物车' }}
        </button>
      </div>
    </div>

    <div v-if="error" class="alert alert-error">{{ error }}</div>
    <div v-if="tip" class="alert alert-ok">{{ tip }}</div>

    <div v-if="loading && lines.length === 0" class="loading-line">
      <span class="spinner spinner-dark"></span> 正在加载购物车…
    </div>

    <div v-else-if="lines.length === 0" class="card">
      <div class="empty">
        <span class="empty-icon">🛒</span>
        购物车还是空的，去商品页挑几件吧
        <div class="mt-12">
          <button class="btn btn-primary btn-sm" type="button" @click="router.push('/products')">
            去逛商品
          </button>
        </div>
      </div>
    </div>

    <div v-else class="card">
      <div
        v-for="line in lines"
        :key="line.skuId"
        class="ct-item"
        :class="{ off: !line.skuAvailable }"
      >
        <input
          type="checkbox"
          :checked="line.selected === 1"
          :disabled="busySkuId === line.skuId"
          @change="toggleSelected(line)"
        />

        <div
          class="cover ct-cover"
          :style="{ backgroundColor: coverColorOf(line) }"
          @click="goProduct(line)"
        >
          <ProductGlyph :title="line.productTitle" :size="22" />
        </div>

        <div class="ct-main">
          <div class="ct-title">{{ line.productTitle }}</div>
          <div class="flex items-center gap-8 mt-8">
            <span class="badge badge-gray">{{ specOf(line) }}</span>
            <span class="fs-12 text-3 mono">{{ line.skuCode }}</span>
          </div>
          <div class="flex items-center gap-8 mt-8">
            <span v-if="!line.skuAvailable" class="badge badge-red">不可购买</span>
            <span v-else class="badge badge-green">有货</span>
            <span class="fs-12 text-3">库存 {{ line.stock }} 件</span>
          </div>
        </div>

        <div class="ct-side">
          <span class="price price-md">
            <span class="price-symbol">￥</span>{{ fen2yuan(line.price) }}
          </span>

          <div class="pd-qty">
            <button
              class="btn btn-sm"
              type="button"
              :disabled="busySkuId === line.skuId || line.quantity <= 1"
              @click="stepQuantity(line, -1)"
            >-</button>
            <input
              class="ct-qty-input"
              type="number"
              min="1"
              max="99"
              :value="line.quantity"
              :disabled="busySkuId === line.skuId"
              @change="changeQuantity(line, $event.target.value)"
            />
            <button
              class="btn btn-sm"
              type="button"
              :disabled="busySkuId === line.skuId || line.quantity >= Math.min(Number(line.stock) || 0, 99)"
              @click="stepQuantity(line, 1)"
            >+</button>
          </div>

          <button
            class="btn btn-ghost"
            type="button"
            :disabled="busySkuId === line.skuId"
            @click="removeLine(line)"
          >删除</button>
        </div>
      </div>

      <div class="ct-foot">
        <span class="fs-13 text-2">
          已选 {{ selectedCount }} 件
          <template v-if="hasUnavailable">
            ，其中含不可购买商品，结算前请先移除
          </template>
        </span>
        <div class="flex items-center gap-12">
          <span class="fs-13 text-2">
            合计：<span class="price price-md"><span class="price-symbol">￥</span>{{ fen2yuan(selectedAmount) }}</span>
          </span>
          <button
            class="btn btn-primary btn-lg"
            type="button"
            :disabled="selectedLines.length === 0 || loading"
            :title="selectedLines.length === 0 ? '请先勾选要结算的商品' : ''"
            @click="goCheckout"
          >{{ selectedLines.length === 0 ? '去结算（请先勾选）' : '去结算' }}</button>
        </div>
      </div>
    </div>
  </div>
</template>
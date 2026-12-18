<script setup>
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { request, refreshCartCount } from '../api'
import ProductGlyph from '../components/ProductGlyph.vue'
import { fen2yuan, clampQuantity } from '../utils'

const route = useRoute()
const router = useRouter()

const product = ref(null)
const skus = ref([])
const selectedSkuId = ref(null)
const quantity = ref(1)
const loading = ref(false)
const adding = ref(false)
const error = ref('')
const tip = ref('')

const productId = route.params.id

const selectedSku = computed(function () {
  return skus.value.filter(function (s) {
    return s.id === selectedSkuId.value
  })[0] || null
})

// 可买与否只认后端字段：stock、status 是后端算出来的，前端不另立一套规则
const currentStock = computed(function () {
  return selectedSku.value ? Number(selectedSku.value.stock) || 0 : 0
})

const canBuy = computed(function () {
  return !!selectedSku.value && selectedSku.value.status === 1 && currentStock.value > 0
})

const totalFen = computed(function () {
  return selectedSku.value ? (Number(selectedSku.value.price) || 0) * quantity.value : 0
})

async function load() {
  loading.value = true
  error.value = ''
  try {
    // 两个接口互不依赖，一起发；任一失败都要把后端原文显示出来
    const results = await Promise.all([
      request('/product/' + productId),
      request('/product/' + productId + '/skus')
    ])
    product.value = results[0] || null
    skus.value = results[1] || []
    selectDefaultSku()
  } catch (e) {
    error.value = e.message
    product.value = null
    skus.value = []
  } finally {
    loading.value = false
  }
}

/** 默认选第一个有货的规格：全部无货时选第一个，让用户至少能看到价格 */
function selectDefaultSku() {
  const inStock = skus.value.filter(function (s) {
    return (Number(s.stock) || 0) > 0
  })
  const first = inStock.length > 0 ? inStock[0] : skus.value[0]
  selectedSkuId.value = first ? first.id : null
  quantity.value = 1
}

function chooseSku(sku) {
  selectedSkuId.value = sku.id
  // 换规格时数量可能超过新规格库存，直接夹回 1 而不是保留一个买不了的值
  quantity.value = 1
  tip.value = ''
  error.value = ''
}

/** 加/减按钮：越界时给一行提示，不静默把数字改掉 */
function stepQuantity(delta) {
  const next = quantity.value + delta
  const result = clampQuantity(next, currentStock.value)
  quantity.value = result.value
  if (result.clamped) {
    tip.value = '数量需在 1~' + Math.min(currentStock.value, 99) + ' 之间'
  } else {
    tip.value = ''
  }
}

/** 手输数量：输入框允许中间态，失焦时才夹紧并提示 */
function onQuantityInput() {
  const result = clampQuantity(quantity.value, currentStock.value)
  quantity.value = result.value
  tip.value = result.clamped ? '数量需在 1~' + Math.min(currentStock.value, 99) + ' 之间' : ''
}

onMounted(function () {
  load()
})

async function addToCart() {
  if (!selectedSku.value || adding.value) {
    return
  }
  error.value = ''
  tip.value = ''
  adding.value = true
  try {
    await request('/cart', {
      method: 'POST',
      body: { skuId: selectedSku.value.id, quantity: quantity.value }
    })
    tip.value = '已加入购物车：' + (selectedSku.value.specDesc || selectedSku.value.skuCode)
    refreshCartCount()
  } catch (e) {
    error.value = e.message
  } finally {
    adding.value = false
  }
}

function goCart() {
  router.push('/cart')
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">商品详情</h1>
        <p class="page-sub">选择规格后加入购物车，价格与库存均为实时数据</p>
      </div>
      <button class="btn" type="button" @click="goCart">去购物车</button>
    </div>

    <div v-if="error" class="alert alert-error">{{ error }}</div>
    <div v-if="tip" class="alert alert-ok">{{ tip }}</div>

    <div v-if="loading && !product" class="loading-line">
      <span class="spinner spinner-dark"></span> 正在加载商品…
    </div>

    <div v-else-if="!product" class="card">
      <div class="empty">
        <span class="empty-icon">🔍</span>
        商品不存在或已下架
      </div>
    </div>

    <div v-else class="detail-grid">
      <div class="card">
        <div class="cover detail-cover" :style="{ backgroundColor: product.coverColor || '#4f7cff' }">
          <ProductGlyph :title="product.title" :size="96" />
        </div>
        <div class="card-pad">
          <div class="info-list">
            <span class="info-item"><em>商品编号</em><b class="mono">{{ product.id }}</b></span>
            <span class="info-item"><em>在售规格</em><b>{{ skus.length }} 种</b></span>
          </div>
        </div>
      </div>

      <div class="card card-pad">
        <h2 class="page-title">{{ product.title }}</h2>
        <p class="page-sub">{{ product.description || '暂无描述' }}</p>

        <div class="buy-panel">
          <div class="buy-price">
            <span class="price price-lg">
              <span class="price-symbol">￥</span>{{ fen2yuan(selectedSku ? selectedSku.price : product.originPrice) }}
            </span>
            <span class="fs-13 text-3">商品原价 ￥{{ fen2yuan(product.originPrice) }}</span>
          </div>

          <div class="section-title">选择规格</div>
          <div v-if="skus.length === 0" class="alert alert-info mb-12">
            该商品暂无可售规格
          </div>
          <div v-else class="pd-sku-list">
            <button
              v-for="sku in skus"
              :key="sku.id"
              class="pd-sku"
              :class="{ active: sku.id === selectedSkuId }"
              type="button"
              :disabled="(Number(sku.stock) || 0) <= 0"
              @click="chooseSku(sku)"
            >
              {{ sku.specDesc || sku.skuCode }}
              <span class="pd-sku-price">
                <template v-if="(Number(sku.stock) || 0) > 0">
                  ￥{{ fen2yuan(sku.price) }} · 库存 {{ sku.stock }}
                </template>
                <template v-else>已售罄</template>
              </span>
            </button>
          </div>

          <div class="section-title mt-16">购买数量</div>
          <div class="pd-qty">
            <button
              class="btn btn-sm"
              type="button"
              :disabled="!canBuy || quantity <= 1"
              @click="stepQuantity(-1)"
            >-</button>
            <input
              v-model.number="quantity"
              class="pd-qty-input"
              type="number"
              min="1"
              max="99"
              :disabled="!canBuy"
              @change="onQuantityInput"
            />
            <button
              class="btn btn-sm"
              type="button"
              :disabled="!canBuy || quantity >= Math.min(currentStock, 99)"
              @click="stepQuantity(1)"
            >+</button>
            <span class="fs-12 text-3">
              <template v-if="canBuy">库存 {{ currentStock }} 件，单次最多 {{ Math.min(currentStock, 99) }} 件</template>
              <template v-else>所选规格暂无库存</template>
            </span>
          </div>

          <div class="flex between items-center mt-16">
            <span class="fs-13 text-2">
              合计：<span class="price price-md"><span class="price-symbol">￥</span>{{ fen2yuan(totalFen) }}</span>
            </span>
            <button
              class="btn btn-primary btn-lg"
              type="button"
              :disabled="!canBuy || adding"
              @click="addToCart"
            >
              {{ adding ? '加入中…' : canBuy ? '加入购物车' : '暂时无法购买' }}
            </button>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>
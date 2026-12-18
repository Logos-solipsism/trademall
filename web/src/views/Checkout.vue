<script setup>
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { request, refreshCartCount } from '../api'
import ProductGlyph from '../components/ProductGlyph.vue'
import { fen2yuan } from '../utils'

const router = useRouter()

const lines = ref([])
const addresses = ref([])
const addressId = ref(null)
const loading = ref(false)
const submitting = ref(false)
const error = ref('')
const tip = ref('')

// 只认 selected === 1：这是服务端下单选行的唯一依据，前端照着同一条件展示才不会和实际下单内容错位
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

const totalAmount = computed(function () {
  let sum = 0
  selectedLines.value.forEach(function (line) {
    sum += (Number(line.price) || 0) * (Number(line.quantity) || 0)
  })
  return sum
})

const currentAddress = computed(function () {
  const id = addressId.value
  if (id === null || id === undefined) {
    return null
  }
  return (
    addresses.value.find(function (a) {
      return a.id === id
    }) || null
  )
})

function fullAddress(address) {
  if (!address) {
    return ''
  }
  return [address.province, address.city, address.district, address.detail]
    .filter(function (part) {
      return part
    })
    .join(' ')
}

async function loadCart() {
  const data = await request('/cart')
  lines.value = data || []
}

async function loadAddresses() {
  const data = await request('/address')
  addresses.value = data || []
  // 默认地址优先；一个默认都没有时选第一条，让用户少点一次
  const picked = addresses.value.find(function (a) {
    return a.isDefault === 1
  })
  if (picked) {
    addressId.value = picked.id
  } else if (addresses.value.length > 0) {
    addressId.value = addresses.value[0].id
  } else {
    addressId.value = null
  }
}

async function load() {
  loading.value = true
  error.value = ''
  try {
    // 两个接口互不依赖，并发取缩短等待；任一失败都会走 catch 展示后端原文
    await Promise.all([loadCart(), loadAddresses()])
  } catch (e) {
    error.value = e.message
    lines.value = []
  } finally {
    loading.value = false
  }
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

async function submit() {
  if (submitting.value) {
    return
  }
  error.value = ''
  tip.value = ''
  // 没有勾选行时后端只会回一句 400，前端先拦下来并说清怎么改，也不发这次请求
  if (selectedLines.value.length === 0) {
    error.value = '购物车里没有勾选要结算的商品，请回购物车勾选后再来'
    return
  }
  if (addressId.value === null || addressId.value === undefined) {
    error.value = '请选择收货地址'
    return
  }
  submitting.value = true
  try {
    const order = await request('/order/trade', {
      method: 'POST',
      body: { addressId: addressId.value }
    })
    // 后端会把本次结算的购物车行删掉，角标必须重算，否则导航上还挂着已经下单的件数
    refreshCartCount()
    tip.value = '下单成功，订单号 ' + (order && order.orderNo ? order.orderNo : '-')
    router.push({ path: '/orders', query: { tab: 'trade' } })
  } catch (e) {
    error.value = e.message
    // 库存 / 上架状态可能在结算瞬间变化，重新拉一次让用户看到真实可结算内容
    load()
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">结算</h1>
        <p class="page-sub">
          已勾选 {{ selectedLines.length }} 个规格 / {{ selectedCount }} 件，应付 ￥{{ fen2yuan(totalAmount) }}
        </p>
      </div>
      <button class="btn" type="button" :disabled="loading" @click="load">
        {{ loading ? '刷新中…' : '刷新' }}
      </button>
    </div>

    <div v-if="error" class="alert alert-error">{{ error }}</div>
    <div v-if="tip" class="alert alert-ok">{{ tip }}</div>

    <div v-if="loading && lines.length === 0" class="loading-line">
      <span class="spinner spinner-dark"></span> 正在加载结算信息…
    </div>

    <div v-else class="co-grid">
      <div>
        <div class="card">
          <div class="card-head">
            <span>收货地址</span>
            <router-link class="fs-13 link" to="/addresses">管理地址</router-link>
          </div>
          <div class="card-pad">
            <div v-if="addresses.length === 0" class="empty">
              <span class="empty-icon">📍</span>
              还没有收货地址，先添加一个才能下单
              <div class="mt-12">
                <router-link class="btn btn-primary btn-sm" to="/addresses">去添加地址</router-link>
              </div>
            </div>
            <label v-for="a in addresses" :key="a.id" class="co-addr">
              <input v-model="addressId" type="radio" :value="a.id" />
              <div class="co-addr-main">
                <div class="co-addr-title">
                  {{ a.receiverName }}
                  <span class="fs-13 text-2 mono">{{ a.receiverPhone }}</span>
                  <span v-if="a.isDefault === 1" class="badge badge-blue">默认</span>
                </div>
                <div class="co-addr-sub">{{ fullAddress(a) }}</div>
              </div>
            </label>
          </div>
        </div>

        <div class="card">
          <div class="card-head">
            <span>本次结算商品</span>
            <span class="fs-13 text-3">共 {{ selectedLines.length }} 个规格</span>
          </div>
          <div class="card-pad">
            <div v-if="selectedLines.length === 0" class="empty">
              <span class="empty-icon">🛒</span>
              购物车里没有勾选的商品
              <div class="mt-12">
                <router-link class="btn btn-primary btn-sm" to="/cart">回购物车勾选</router-link>
              </div>
            </div>
            <div v-for="line in selectedLines" :key="line.skuId" class="co-line">
              <div class="cover co-cover" :style="{ backgroundColor: coverColorOf(line) }">
                <ProductGlyph :title="line.productTitle" :size="22" />
              </div>
              <div class="co-line-main">
                <div class="co-line-title">{{ line.productTitle }}</div>
                <div class="flex items-center gap-8 mt-8">
                  <span class="badge badge-gray">{{ specOf(line) }}</span>
                  <span class="fs-12 text-3">× {{ line.quantity }}</span>
                </div>
              </div>
              <div class="co-line-side">
                <span class="price price-md">
                  <span class="price-symbol">￥</span>{{ fen2yuan((Number(line.price) || 0) * (Number(line.quantity) || 0)) }}
                </span>
                <div class="fs-12 text-3">单价 ￥{{ fen2yuan(line.price) }}</div>
              </div>
            </div>
          </div>
        </div>
      </div>

      <div class="card card-pad">
        <h3 class="section-title">订单汇总</h3>
        <div class="co-sum">
          <span>商品件数</span>
          <span>{{ selectedCount }} 件</span>
        </div>
        <div class="co-sum">
          <span>商品金额</span>
          <span>￥{{ fen2yuan(totalAmount) }}</span>
        </div>
        <div class="co-sum">
          <span>运费</span>
          <span>￥0.00</span>
        </div>
        <div class="co-sum co-sum-total">
          <span>应付</span>
          <span class="price price-lg"><span class="price-symbol">￥</span>{{ fen2yuan(totalAmount) }}</span>
        </div>

        <div class="mt-16">
          <div class="form-tip mb-12">
            收货人：{{ currentAddress ? currentAddress.receiverName : '未选择地址' }}
          </div>
          <button
            class="btn btn-primary btn-block"
            type="button"
            :disabled="submitting || selectedLines.length === 0"
            @click="submit"
          >
            {{ submitting ? '提交中…' : '提交订单' }}
          </button>
          <p v-if="selectedLines.length === 0" class="form-tip mt-8">
            先去购物车勾选要结算的商品
          </p>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup>
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { request } from '../api'
import ProductGlyph from '../components/ProductGlyph.vue'
import { fen2yuan } from '../utils'

const router = useRouter()

const list = ref([])
const loading = ref(false)
const error = ref('')

async function load() {
  loading.value = true
  error.value = ''
  try {
    const data = await request('/product/list')
    list.value = data || []
  } catch (e) {
    error.value = e.message
    list.value = []
  } finally {
    loading.value = false
  }
}

onMounted(function () {
  load()
})

function goDetail(item) {
  router.push('/product/' + item.id)
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">商品</h1>
        <p class="page-sub">共 {{ list.length }} 件在售商品，点开可选规格加入购物车</p>
      </div>
      <button class="btn" type="button" :disabled="loading" @click="load">
        {{ loading ? '刷新中…' : '刷新商品' }}
      </button>
    </div>

    <div v-if="error" class="alert alert-error">{{ error }}</div>

    <div v-if="loading && list.length === 0" class="loading-line">
      <span class="spinner spinner-dark"></span> 正在加载商品…
    </div>

    <div v-else-if="list.length === 0" class="card">
      <div class="empty">
        <span class="empty-icon">🛍️</span>
        暂无在售商品，等商家上架后再来看看
      </div>
    </div>

    <div v-else class="grid-activities">
      <article
        v-for="item in list"
        :key="item.id"
        class="card activity-card"
        @click="goDetail(item)"
      >
        <div class="cover" :style="{ backgroundColor: item.coverColor || '#4f7cff' }">
          <ProductGlyph :title="item.title" :size="56" />
        </div>

        <div class="card-pad">
          <h3 class="activity-name">{{ item.title }}</h3>
          <p class="pl-desc">{{ item.description || '暂无描述' }}</p>

          <div class="pl-price-row">
            <span class="price price-md">
              <span class="price-symbol">￥</span>{{ fen2yuan(item.originPrice) }}
            </span>
          </div>

          <div class="card-foot">
            <span class="fs-13 text-3">选择规格后加入购物车</span>
            <span class="link">选购 →</span>
          </div>
        </div>
      </article>
    </div>
  </div>
</template>

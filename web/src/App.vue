<script setup>
import { computed, onMounted, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  currentToken,
  currentUser,
  clearAuth,
  cartSelectedCount,
  cartTotalCount,
  refreshCartCount
} from './api'
import { roleText } from './utils'

const route = useRoute()
const router = useRouter()

// 未登录（或停留在登录页）时不显示顶部导航
const showNav = computed(function () {
  return !!currentToken.value && route.name !== 'login'
})

const isMerchant = computed(function () {
  return !!currentUser.value && currentUser.value.role === 'MERCHANT'
})

// 角标优先显示已勾选件数：用户关心的是「结算这几件」，全不勾时才退回总件数
const cartBadge = computed(function () {
  return cartSelectedCount.value > 0 ? cartSelectedCount.value : cartTotalCount.value
})

onMounted(function () {
  refreshCartCount()
})

// 每次切页都刷一次：在详情页加购、在购物车页改动都发生在别的页面里
watch(function () {
  return route.fullPath
}, function () {
  if (currentToken.value) {
    refreshCartCount()
  }
})

function logout() {
  clearAuth()
  router.replace('/login')
}
</script>

<template>
  <div class="app">
    <header v-if="showNav" class="topbar">
      <div class="topbar-inner">
        <router-link class="logo" to="/activities">
          TradeMall<span class="logo-sub">限时抢购</span>
        </router-link>

        <nav class="nav">
          <router-link to="/activities">抢购专区</router-link>
          <router-link to="/products">商品</router-link>
          <router-link to="/cart">
            购物车<span v-if="cartBadge > 0" class="ct-nav-badge">{{ cartBadge }}</span>
          </router-link>
          <router-link to="/orders">我的订单</router-link>
          <router-link to="/addresses">收货地址</router-link>
          <router-link to="/ai/search">AI 搜索</router-link>
          <router-link to="/ai/chat">AI 导购</router-link>
          <router-link v-if="isMerchant" to="/merchant">商家后台</router-link>
        </nav>

        <div class="topbar-user">
          <span class="name">{{ currentUser ? currentUser.nickname : '未登录' }}</span>
          <span class="role-chip">{{ currentUser ? roleText(currentUser.role) : '' }}</span>
          <button class="btn btn-sm" type="button" @click="logout">退出登录</button>
        </div>
      </div>
    </header>

    <main>
      <router-view />
    </main>
  </div>
</template>

<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { request, streamOrderStatus } from '../../api'
import { fen2yuan, tradeStatusText, tradeStatusBadge } from '../../utils'

const orders = ref([])
const loading = ref(false)
const error = ref('')
const tip = ref('')
const busyNo = ref('')

// 明细按订单号缓存，展开过再收起不会重复打接口；订单状态一变就丢掉，避免展示旧数据
const detailMap = ref({})
const openNo = ref('')
const detailLoading = ref(false)

// 申请退款用行内表单：不用 window.prompt，理由需要长度校验和错误提示
const afterSaleNo = ref('')
const afterSaleReason = ref('')

const REASON_MAX = 200

const pendingCount = computed(function () {
  return orders.value.filter(function (o) {
    return o.status === 'PENDING_PAY'
  }).length
})

async function load() {
  loading.value = true
  error.value = ''
  try {
    const data = await request('/order/trade/mine')
    orders.value = data || []
  } catch (e) {
    error.value = e.message
    orders.value = []
  } finally {
    loading.value = false
  }
}

// 实时推送：页面开着的时候，商家发货 / 退款审批这类"不是我操作"的状态变化不该等用户手动刷新。
// 连接的生命周期绑定在页面组件上——离开页面就 abort，服务端的 emitter 随之注销，
// 否则每进一次订单页就多一条不会被回收的长连接。
const streamAbort = ref(null)
const liveTip = ref('')

function startOrderStream() {
  const controller = new AbortController()
  streamAbort.value = controller
  streamOrderStatus(
    {
      onEvent: function (frame) {
        if (frame.type === 'connected') {
          liveTip.value = '状态推送已连接'
          return
        }
        if (frame.type !== 'order_status') {
          return
        }
        applyStatusPush(frame.orderNo, frame.status)
      }
    },
    { signal: controller.signal }
  ).catch(function () {
    // 推送断了不影响页面：列表照常能刷新，用户不会因为一条断掉的长连接看到报错
    liveTip.value = '状态推送已断开，可手动刷新'
  })
}

/** 把推送来的状态就地合并进列表，并把该单的明细缓存丢掉（明细里也有状态字段） */
function applyStatusPush(orderNo, status) {
  let changed = false
  const next = orders.value.map(function (order) {
    if (order.orderNo !== orderNo || order.status === status) {
      return order
    }
    changed = true
    return { ...order, status: status }
  })
  if (!changed) {
    return
  }
  orders.value = next
  const cache = { ...detailMap.value }
  delete cache[orderNo]
  detailMap.value = cache
  liveTip.value = '订单 ' + orderNo + ' 状态已更新：' + tradeStatusText(status)
}

onMounted(function () {
  load()
  startOrderStream()
})

onUnmounted(function () {
  if (streamAbort.value) {
    streamAbort.value.abort()
    streamAbort.value = null
  }
})

async function openDetail(order) {
  const orderNo = order.orderNo
  if (openNo.value === orderNo) {
    openNo.value = ''
    return
  }
  openNo.value = orderNo
  if (detailMap.value[orderNo]) {
    return
  }
  detailLoading.value = true
  error.value = ''
  try {
    // 列表接口只回汇总字段，商品明细和收货信息必须单独取一次
    const detail = await request('/order/trade/' + orderNo)
    detailMap.value = { ...detailMap.value, [orderNo]: detail }
  } catch (e) {
    error.value = e.message
    openNo.value = ''
  } finally {
    detailLoading.value = false
  }
}

/** 动作会改状态，重拉列表拿到服务端真实状态；同时清掉该单明细缓存 */
function refreshOne(orderNo) {
  const next = { ...detailMap.value }
  delete next[orderNo]
  detailMap.value = next
  load()
}

async function pay(order) {
  if (busyNo.value) {
    return
  }
  error.value = ''
  tip.value = ''
  busyNo.value = order.orderNo
  try {
    const data = await request('/order/trade/' + order.orderNo + '/pay', { method: 'POST' })
    tip.value = '订单 ' + order.orderNo + ' ' + (data && data.message ? data.message : '支付成功')
    refreshOne(order.orderNo)
  } catch (e) {
    error.value = e.message
    // 订单可能已被超时关闭，刷新让用户看到真实状态
    load()
  } finally {
    busyNo.value = ''
  }
}

async function cancel(order) {
  if (busyNo.value) {
    return
  }
  if (!window.confirm('确认取消订单 ' + order.orderNo + '？取消后不可恢复')) {
    return
  }
  error.value = ''
  tip.value = ''
  busyNo.value = order.orderNo
  try {
    await request('/order/trade/' + order.orderNo + '/cancel', { method: 'POST' })
    tip.value = '订单 ' + order.orderNo + ' 已取消'
    refreshOne(order.orderNo)
  } catch (e) {
    error.value = e.message
    load()
  } finally {
    busyNo.value = ''
  }
}

async function confirmReceipt(order) {
  if (busyNo.value) {
    return
  }
  if (!window.confirm('确认已收到订单 ' + order.orderNo + ' 的商品？')) {
    return
  }
  error.value = ''
  tip.value = ''
  busyNo.value = order.orderNo
  try {
    await request('/order/trade/' + order.orderNo + '/confirm', { method: 'POST' })
    tip.value = '订单 ' + order.orderNo + ' 已确认收货'
    refreshOne(order.orderNo)
  } catch (e) {
    error.value = e.message
    load()
  } finally {
    busyNo.value = ''
  }
}

function startAfterSale(order) {
  afterSaleNo.value = order.orderNo
  afterSaleReason.value = ''
}

async function submitAfterSale(order) {
  if (busyNo.value) {
    return
  }
  const reason = afterSaleReason.value.trim()
  if (!reason) {
    error.value = '请填写退款理由'
    return
  }
  if (reason.length > REASON_MAX) {
    error.value = '退款理由不能超过 ' + REASON_MAX + ' 个字'
    return
  }
  error.value = ''
  tip.value = ''
  busyNo.value = order.orderNo
  try {
    await request('/order/trade/' + order.orderNo + '/after-sale', {
      method: 'POST',
      body: { reason: reason }
    })
    tip.value = '订单 ' + order.orderNo + ' 已提交退款申请'
    afterSaleNo.value = ''
    afterSaleReason.value = ''
    refreshOne(order.orderNo)
  } catch (e) {
    error.value = e.message
  } finally {
    busyNo.value = ''
  }
}

// 按钮由状态唯一决定，前端不猜后端会拒绝什么
function canPay(order) {
  return order.status === 'PENDING_PAY'
}

function canCancel(order) {
  return order.status === 'PENDING_PAY'
}

function canConfirm(order) {
  return order.status === 'SHIPPED'
}

function canAfterSale(order) {
  return order.status === 'PAID' || order.status === 'SHIPPED' || order.status === 'COMPLETED'
}

function detailOf(orderNo) {
  return detailMap.value[orderNo] || null
}

function fullAddress(order) {
  if (!order) {
    return ''
  }
  return [order.province, order.city, order.district, order.detail]
    .filter(function (part) {
      return part
    })
    .join(' ')
}
</script>

<template>
  <div>
    <div v-if="error" class="alert alert-error">{{ error }}</div>
    <div v-if="tip" class="alert alert-ok">{{ tip }}</div>

    <div class="page-head">
      <div>
        <p class="page-sub">
          共 {{ orders.length }} 笔普通订单，其中待支付 {{ pendingCount }} 笔
        </p>
        <p v-if="liveTip" class="page-sub">{{ liveTip }}</p>
      </div>
      <button class="btn" type="button" :disabled="loading" @click="load">
        {{ loading ? '刷新中…' : '刷新订单' }}
      </button>
    </div>

    <div v-if="loading && orders.length === 0" class="loading-line">
      <span class="spinner spinner-dark"></span> 正在加载普通订单…
    </div>

    <div v-else-if="orders.length === 0" class="card">
      <div class="empty">
        <span class="empty-icon">🧾</span>
        暂无普通订单，去购物车结算一单试试
      </div>
    </div>

    <div v-else class="card">
      <div v-for="order in orders" :key="order.orderNo" class="to-item">
        <div class="to-row">
          <div class="to-main">
            <div class="to-title">
              订单号 <span class="mono">{{ order.orderNo }}</span>
            </div>
            <div class="to-meta">
              <span>下单时间：{{ order.createTime || '-' }}</span>
              <span>收货人：{{ order.receiverName || '-' }}</span>
              <span v-if="order.payDeadline && order.status === 'PENDING_PAY'">
                支付截止：{{ order.payDeadline }}
              </span>
            </div>
          </div>

          <div class="to-side">
            <span class="badge" :class="tradeStatusBadge(order.status)">{{ tradeStatusText(order.status) }}</span>
            <span class="price price-md">
              <span class="price-symbol">￥</span>{{ fen2yuan(order.payAmount) }}
            </span>
          </div>
        </div>

        <div class="to-acts">
          <button class="btn btn-sm" type="button" @click="openDetail(order)">
            {{ openNo === order.orderNo ? '收起明细' : '查看明细' }}
          </button>
          <button
            v-if="canPay(order)"
            class="btn btn-primary btn-sm"
            type="button"
            :disabled="busyNo === order.orderNo"
            @click="pay(order)"
          >
            {{ busyNo === order.orderNo ? '支付中…' : '支付' }}
          </button>
          <button
            v-if="canCancel(order)"
            class="btn btn-sm"
            type="button"
            :disabled="busyNo === order.orderNo"
            @click="cancel(order)"
          >
            取消订单
          </button>
          <button
            v-if="canConfirm(order)"
            class="btn btn-primary btn-sm"
            type="button"
            :disabled="busyNo === order.orderNo"
            @click="confirmReceipt(order)"
          >
            确认收货
          </button>
          <button
            v-if="canAfterSale(order)"
            class="btn btn-sm"
            type="button"
            :disabled="busyNo === order.orderNo"
            @click="startAfterSale(order)"
          >
            申请退款
          </button>
        </div>

        <div v-if="afterSaleNo === order.orderNo" class="to-reason">
          <textarea
            v-model="afterSaleReason"
            class="textarea"
            rows="3"
            :maxlength="REASON_MAX"
            placeholder="请说明退款理由（必填，200 字以内）"
          ></textarea>
          <div class="flex items-center gap-8 mt-8">
            <button
              class="btn btn-danger btn-sm"
              type="button"
              :disabled="busyNo === order.orderNo"
              @click="submitAfterSale(order)"
            >
              提交退款申请
            </button>
            <button class="btn btn-sm" type="button" @click="afterSaleNo = ''">取消</button>
          </div>
        </div>

        <div v-if="openNo === order.orderNo" class="to-detail">
          <div v-if="detailLoading && !detailOf(order.orderNo)" class="loading-line">
            <span class="spinner spinner-dark"></span> 正在加载订单明细…
          </div>
          <template v-else-if="detailOf(order.orderNo)">
            <div class="to-block">
              <div class="to-block-title">收货信息</div>
              <div class="to-info">
                {{ detailOf(order.orderNo).receiverName }}
                <span class="mono">{{ detailOf(order.orderNo).receiverPhone }}</span>
              </div>
              <div class="to-info text-2">{{ fullAddress(detailOf(order.orderNo)) }}</div>
            </div>

            <div class="to-block">
              <div class="to-block-title">商品明细</div>
              <div
                v-for="item in detailOf(order.orderNo).items || []"
                :key="item.skuId"
                class="to-item-line"
              >
                <span class="to-item-name">
                  {{ item.specDesc || item.skuCode }}
                  <span class="badge badge-gray">{{ item.skuCode }}</span>
                </span>
                <span class="fs-13 text-2">￥{{ fen2yuan(item.price) }} × {{ item.quantity }}</span>
                <span class="mono">￥{{ fen2yuan(item.itemAmount) }}</span>
              </div>
            </div>

            <div class="to-block">
              <div class="to-block-title">时间线</div>
              <div class="to-info">下单时间：{{ detailOf(order.orderNo).createTime || '-' }}</div>
              <div v-if="detailOf(order.orderNo).payTime" class="to-info">
                支付时间：{{ detailOf(order.orderNo).payTime }}
              </div>
              <div v-if="detailOf(order.orderNo).shipTime" class="to-info">
                发货时间：{{ detailOf(order.orderNo).shipTime }}
              </div>
              <div v-if="detailOf(order.orderNo).finishTime" class="to-info">
                完成时间：{{ detailOf(order.orderNo).finishTime }}
              </div>
              <div v-if="detailOf(order.orderNo).cancelTime" class="to-info">
                关闭时间：{{ detailOf(order.orderNo).cancelTime }}
                <span v-if="detailOf(order.orderNo).cancelReason" class="text-3">
                  （{{ detailOf(order.orderNo).cancelReason }}）
                </span>
              </div>
              <div v-if="detailOf(order.orderNo).payDeadline" class="to-info text-3">
                支付截止：{{ detailOf(order.orderNo).payDeadline }}
              </div>
              <div v-if="detailOf(order.orderNo).payTradeNo" class="to-info text-3">
                交易流水：<span class="mono">{{ detailOf(order.orderNo).payTradeNo }}</span>
              </div>
            </div>

            <div class="to-block">
              <div class="to-block-title">金额</div>
              <div class="to-info">商品金额：￥{{ fen2yuan(detailOf(order.orderNo).totalAmount) }}</div>
              <div class="to-info">应付金额：￥{{ fen2yuan(detailOf(order.orderNo).payAmount) }}</div>
            </div>
          </template>
        </div>
      </div>
    </div>
  </div>
</template>

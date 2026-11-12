<script setup>
import { computed, onMounted, reactive, ref } from 'vue'
import { request } from '../api'

const list = ref([])
const loading = ref(false)
const error = ref('')
const tip = ref('')
const saving = ref(false)
const busyId = ref(null)

// 表单与列表同屏：新增/编辑都往这个 reactive 里填，编辑时带上 id 决定 PUT 还是 POST
const form = reactive({
  id: null,
  receiverName: '',
  receiverPhone: '',
  province: '',
  city: '',
  district: '',
  detail: '',
  setDefault: false
})

const editing = computed(function () {
  return form.id !== null && form.id !== undefined
})

const PHONE_RE = /^1[3-9]\d{9}$/

function resetForm() {
  form.id = null
  form.receiverName = ''
  form.receiverPhone = ''
  form.province = ''
  form.city = ''
  form.district = ''
  form.detail = ''
  form.setDefault = false
}

async function load() {
  loading.value = true
  error.value = ''
  try {
    const data = await request('/address')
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

function edit(item) {
  error.value = ''
  tip.value = ''
  form.id = item.id
  form.receiverName = item.receiverName || ''
  form.receiverPhone = item.receiverPhone || ''
  form.province = item.province || ''
  form.city = item.city || ''
  form.district = item.district || ''
  form.detail = item.detail || ''
  // 后端 update 会把 setDefault 原样落库（false 即取消默认），所以编辑时按当前值预填，避免误取消
  form.setDefault = item.isDefault === 1
}

async function save() {
  if (saving.value) {
    return
  }
  error.value = ''
  tip.value = ''
  if (!form.receiverName.trim()) {
    error.value = '请填写收货人姓名'
    return
  }
  if (!PHONE_RE.test(form.receiverPhone.trim())) {
    error.value = '手机号格式不对，请填 11 位大陆手机号'
    return
  }
  if (!form.detail.trim()) {
    error.value = '请填写详细地址'
    return
  }
  const body = {
    receiverName: form.receiverName.trim(),
    receiverPhone: form.receiverPhone.trim(),
    province: form.province.trim(),
    city: form.city.trim(),
    district: form.district.trim(),
    detail: form.detail.trim(),
    setDefault: form.setDefault
  }
  saving.value = true
  try {
    if (editing.value) {
      await request('/address/' + form.id, { method: 'PUT', body: body })
      tip.value = '地址已更新'
    } else {
      await request('/address', { method: 'POST', body: body })
      tip.value = '地址已新增'
    }
    resetForm()
    load()
  } catch (e) {
    error.value = e.message
  } finally {
    saving.value = false
  }
}

async function remove(item) {
  if (busyId.value) {
    return
  }
  if (!window.confirm('确认删除收货人「' + item.receiverName + '」的地址？')) {
    return
  }
  error.value = ''
  tip.value = ''
  busyId.value = item.id
  try {
    await request('/address/' + item.id, { method: 'DELETE' })
    tip.value = '地址已删除'
    // 正在编辑的正是被删的那条，表单要退回新增态，否则下次提交会打到已删除的 id
    if (form.id === item.id) {
      resetForm()
    }
    load()
  } catch (e) {
    error.value = e.message
  } finally {
    busyId.value = null
  }
}

async function setDefault(item) {
  if (busyId.value) {
    return
  }
  error.value = ''
  tip.value = ''
  busyId.value = item.id
  try {
    await request('/address/' + item.id + '/default', { method: 'PUT' })
    tip.value = '已设为默认地址'
    load()
  } catch (e) {
    error.value = e.message
  } finally {
    busyId.value = null
  }
}

function fullAddress(item) {
  return [item.province, item.city, item.district, item.detail]
    .filter(function (part) {
      return part
    })
    .join(' ')
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">收货地址</h1>
        <p class="page-sub">共 {{ list.length }} 条地址，下单时可选其中一条</p>
      </div>
      <button class="btn" type="button" :disabled="loading" @click="load">
        {{ loading ? '刷新中…' : '刷新' }}
      </button>
    </div>

    <div v-if="error" class="alert alert-error">{{ error }}</div>
    <div v-if="tip" class="alert alert-ok">{{ tip }}</div>

    <div class="ad-grid">
      <div class="card">
        <div class="card-head">
          <span>地址列表</span>
          <span class="fs-13 text-3">默认地址会在结算时自动选中</span>
        </div>
        <div class="card-pad">
          <div v-if="loading && list.length === 0" class="loading-line">
            <span class="spinner spinner-dark"></span> 正在加载地址…
          </div>
          <div v-else-if="list.length === 0" class="empty">
            <span class="empty-icon">📍</span>
            还没有收货地址，先在右侧新增一条
          </div>
          <template v-else>
            <div v-for="item in list" :key="item.id" class="ad-item">
              <div class="ad-item-main">
                <div class="ad-item-title">
                  {{ item.receiverName }}
                  <span class="fs-13 text-2 mono">{{ item.receiverPhone }}</span>
                  <span v-if="item.isDefault === 1" class="badge badge-blue">默认</span>
                </div>
                <div class="ad-item-line">{{ fullAddress(item) }}</div>
              </div>
              <div class="ad-item-side">
                <button class="btn btn-sm" type="button" @click="edit(item)">编辑</button>
                <button
                  v-if="item.isDefault !== 1"
                  class="btn btn-sm"
                  type="button"
                  :disabled="busyId === item.id"
                  @click="setDefault(item)"
                >
                  设为默认
                </button>
                <button
                  class="btn btn-sm"
                  type="button"
                  :disabled="busyId === item.id"
                  @click="remove(item)"
                >
                  删除
                </button>
              </div>
            </div>
          </template>
        </div>
      </div>

      <div class="card">
        <div class="card-head">
          <span>{{ editing ? '编辑地址' : '新增地址' }}</span>
          <button v-if="editing" class="btn btn-ghost" type="button" @click="resetForm">
            取消编辑
          </button>
        </div>
        <div class="card-pad">
          <div class="field">
            <label>收货人</label>
            <input v-model="form.receiverName" class="input" type="text" placeholder="请输入收货人姓名" />
          </div>
          <div class="field">
            <label>手机号</label>
            <input v-model="form.receiverPhone" class="input" type="text" placeholder="11 位手机号" />
          </div>
          <div class="form-row">
            <div class="field">
              <label>省</label>
              <input v-model="form.province" class="input" type="text" placeholder="选填" />
            </div>
            <div class="field">
              <label>市</label>
              <input v-model="form.city" class="input" type="text" placeholder="选填" />
            </div>
            <div class="field">
              <label>区/县</label>
              <input v-model="form.district" class="input" type="text" placeholder="选填" />
            </div>
          </div>
          <div class="field">
            <label>详细地址</label>
            <textarea v-model="form.detail" class="textarea" rows="3" placeholder="街道、门牌号等"></textarea>
          </div>
          <label class="flex items-center gap-8 mb-12">
            <input v-model="form.setDefault" type="checkbox" />
            <span class="fs-13 text-2">设为默认地址</span>
          </label>
          <button class="btn btn-primary btn-block" type="button" :disabled="saving" @click="save">
            {{ saving ? '保存中…' : editing ? '保存修改' : '新增地址' }}
          </button>
          <p class="form-tip mt-8">省/市/区可以留空，收货人、手机号、详细地址必填</p>
        </div>
      </div>
    </div>
  </div>
</template>

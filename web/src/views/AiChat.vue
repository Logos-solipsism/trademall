<script setup>
import { nextTick, ref } from 'vue'
import { request } from '../api'

/**
 * 会话 id 由前端自己生成并保管：/api/ai/chat 的响应只有回答字符串，不会回传 session_id。
 * Python 侧拿到非空 session_id 就以它做记忆键，所以同一轮对话必须每次带同一个值。
 */
function newSessionId() {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  return 's-' + Date.now() + '-' + Math.random().toString(16).slice(2)
}

const sessionId = ref(newSessionId())
// { id, role: 'user' | 'assistant', text, time }
const messages = ref([])
const draft = ref('')
const sending = ref(false)
const error = ref('')
const listEl = ref(null)
let seq = 0

function nowText() {
  const d = new Date()
  const pad = function (n) {
    return n < 10 ? '0' + n : '' + n
  }
  return pad(d.getHours()) + ':' + pad(d.getMinutes())
}

async function scrollToBottom() {
  await nextTick()
  const el = listEl.value
  if (el) {
    el.scrollTop = el.scrollHeight
  }
}

function pushMessage(role, text) {
  seq += 1
  messages.value.push({ id: seq, role: role, text: text, time: nowText() })
  scrollToBottom()
}

async function send() {
  if (sending.value) {
    return
  }
  const text = draft.value.trim()
  if (!text) {
    return
  }
  error.value = ''
  draft.value = ''
  pushMessage('user', text)
  sending.value = true
  try {
    const answer = await request('/ai/chat', {
      method: 'POST',
      body: { message: text, sessionId: sessionId.value }
    })
    // 降级文案（「助手暂时不可用，请稍后再试。」）也是 code=0 的正常回答，按普通消息渲染，
    // 不弹错误 —— 用户看到的应当是一条能读的回复，不是一个报错框。
    pushMessage('assistant', answer === null || answer === undefined || answer === '' ? '助手暂时不可用，请稍后再试。' : String(answer))
  } catch (e) {
    // 走到这里才是真异常：429 限流、网络断开、401 等。必须显式提示，不能吞成一条普通回答。
    error.value = e.message
    scrollToBottom()
  } finally {
    sending.value = false
  }
}

function clearChat() {
  messages.value = []
  seq = 0
  draft.value = ''
  error.value = ''
  // 换一个新会话 id：后端上一段历史自然就接不上了，不需要调任何清理接口（后端也没有）
  sessionId.value = newSessionId()
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">AI 导购</h1>
        <p class="page-sub">聊聊你的需求，AI 帮你挑商品</p>
      </div>
      <button class="btn" type="button" :disabled="sending" @click="clearChat">清空对话</button>
    </div>

    <div class="card ac-card">
      <div ref="listEl" class="ac-list">
        <div v-if="messages.length === 0" class="empty">
          <span class="empty-icon">🛍️</span>
          说一句你想买什么，比如「推荐一双跑步鞋」
        </div>

        <div
          v-for="m in messages"
          :key="m.id"
          class="ac-line"
          :class="m.role === 'user' ? 'ac-line-user' : 'ac-line-bot'"
        >
          <div class="ac-bubble" :class="m.role === 'user' ? 'ac-bubble-user' : 'ac-bubble-bot'">
            {{ m.text }}
            <span class="ac-time">{{ m.time }}</span>
          </div>
        </div>

        <div v-if="sending" class="ac-line ac-line-bot">
          <div class="ac-bubble ac-bubble-bot ac-typing">
            <span class="spinner spinner-dark"></span> 正在思考…
          </div>
        </div>
      </div>

      <div class="ac-foot">
        <div v-if="error" class="alert alert-error ac-error">{{ error }}</div>
        <div class="ac-input-row">
          <textarea
            v-model="draft"
            class="textarea ac-input"
            rows="2"
            maxlength="2000"
            placeholder="说说你想要什么商品…（Enter 发送，Shift + Enter 换行）"
            @keydown.enter.exact.prevent="send"
          ></textarea>
          <button
            class="btn btn-primary ac-send"
            type="button"
            :disabled="sending || draft.trim().length === 0"
            @click="send"
          >
            {{ sending ? '发送中…' : '发送' }}
          </button>
        </div>
        <p class="fs-13 text-3 mt-8">单条最多 2000 字，每分钟最多 10 次提问</p>
      </div>
    </div>
  </div>
</template>

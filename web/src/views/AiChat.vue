<script setup>
import { nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { streamChat, reportImplicitFeedback, IMPLICIT_SIGNAL } from '../api'

/**
 * 会话 id：**首轮由前端生成**，之后以服务端在 done 帧里回的为准。
 *
 * Python 侧拿到非空 session_id 就以它做记忆键。同步路径（/api/ai/chat）只回回答字符串、
 * 不带 session_id，所以那边只能前端自持；流式路径的 done 帧会带回服务端实际用的那个，
 * 以它为准更稳——服务端若做了归一化（例如空串转 uuid），前端跟着走才不会错位。
 */
function newSessionId() {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  return 's-' + Date.now() + '-' + Math.random().toString(16).slice(2)
}

/* ================= 隐式反馈采集 ================= */

/**
 * 「快速关闭」的判定阈值：首字到达后 **8 秒**内就离开页面。
 *
 * 取值依据（不是拍脑袋）：
 * 1. 正常阅读下限。中文按 300~400 字/分钟的默读速度，一条导购回答通常 150~400 字，
 *    读完需要 25~80 秒；即使只扫一眼抓商品名，也要 5 秒以上。8 秒内离开，说明用户
 *    连「扫一眼」都没做完——答案根本没被消费。
 * 2. 必须包住首字的视觉确认时间。首字到达后，人眼认出「有字了」约需 0.2~0.5 秒，
 *    再判断「这答的不是我要的」通常要再花 2~3 秒。阈值低于 5 秒会把「点了发送又手滑
 *    关掉」这类误操作大量算成负反馈；8 秒把这段噪声留在了阈值之外。
 * 3. 与其他信号的边界不重叠。中断（信号②）针对「还在生成」，快速关闭针对「已经答完
 *    但没被读」。生成一条 300 字回答通常 10~20 秒，所以 8 秒既不会把大多数正常生成
 *    掐进这个桶，也明显短于「读完」的时间。
 * 4. 宁可漏报不要误报。这个信号要拿去捞问题样本，一旦误报多了，样本池就被
 *    「手滑关页面」污染，反而查不出真问题——所以取一个偏保守（偏短）的窗口。
 */
const QUICK_CLOSE_MS = 8000

/** 信号④判定用的字符级相似度阈值：低于它才算「大段改写」。见 looksLikeBigRewrite 的注释。 */
const REWRITE_SIMILARITY = 0.55

/**
 * 当前这一轮对话的采集上下文。**整个模块只有这一份**，因为用户看得见的回答也只有一个。
 *
 * 为什么不把它塞进 messages 里：消息是渲染数据，采集是旁路，两者的生命周期不同——
 * 回答渲染完就定稿了，而「用户 3 秒后关页面」这件事发生在渲染之后。混在一起会让
 * 响应式对象带着一堆不该被渲染的计时器字段到处跑。
 */
let currentTrace = null

function beginTrace() {
  return {
    /** 后端 TraceIdFilter 写在响应头上的 id；还没拿到时为空串 */
    traceId: '',
    sessionId: sessionId.value,
    startedAt: Date.now(),
    /** 首字到达时刻；0 表示一个字都没等到 */
    firstTokenAt: 0,
    /** 已生成字数 */
    chars: 0,
    /** 流是否已经正常走完（onDone / 流内 error 帧都算） */
    streamCompleted: false,
    /** 这轮已经落过账，防止同一轮重复上报 */
    reported: false,
    /** 中断时的细分原因 */
    interruptDetail: '',
    controller: null
  }
}

/**
 * 发一条信号。ctx 显式传入而不是读全局：被新消息顶掉的那一轮和正在跑的这一轮
 * 会同时存在，读全局必然把账记错人。
 *
 * 埋点自身的任何异常都在这里吞掉——埋点把聊天搞崩是最不该发生的事。
 */
function emitSignal(ctx, type, detail, extra) {
  try {
    if (ctx && ctx.reported) {
      return
    }
    if (ctx) {
      ctx.reported = true
    }
    const payload = {
      traceId: (extra && extra.traceId) || (ctx ? ctx.traceId : ''),
      sessionId: (ctx ? ctx.sessionId : sessionId.value) || sessionId.value,
      signalType: type,
      answerChars: ctx ? ctx.chars : 0,
      elapsedMs: ctx ? Date.now() - ctx.startedAt : 0,
      firstTokenMs: ctx && ctx.firstTokenAt ? ctx.firstTokenAt - ctx.startedAt : null,
      detail: detail
    }
    if (extra) {
      Object.keys(extra).forEach(function (k) {
        if (k !== 'traceId' && extra[k] !== undefined) {
          payload[k] = extra[k]
        }
      })
    }
    reportImplicitFeedback(payload)
  } catch (e) {
    // 埋点是旁路：这里抛异常只会让聊天崩掉，而那正是最不该发生的事
  }
}

/**
 * 掐断当前这一轮：先把信号记下来，再 abort fetch。
 *
 * 顺序不能反：abort 到 catch 之间是异步的，中间用户可能已经发了新消息、换了 session，
 * 等 catch 里再读上下文就算错账了。
 */
function interruptActive(detail) {
  const ctx = currentTrace
  if (!ctx || ctx.streamCompleted || ctx.reported) {
    return
  }
  ctx.interruptDetail = detail
  emitSignal(ctx, IMPLICIT_SIGNAL.INTERRUPTED, detail, null)
  if (ctx.controller) {
    ctx.controller.abort()
  }
}

/**
 * 页面被隐藏 / 卸载（关标签页、刷新、路由离开都走这里）。
 *
 * ②与③在「关页面」这个动作上会重叠，边界按**这轮回答有没有生成完**划开，一次只报一条：
 * - 流还没走完 -> ② 中断（detail=page_hide）：用户没等到答案，最可能是太慢；
 * - 流已经走完、且首字到关页面不足 {@link QUICK_CLOSE_MS} -> ③ 快速关闭：
 *   答案出得挺快，用户扫完立刻走，说明内容没用。
 * 两条都发会把「中断率」和「快速关闭率」同时抬高，看板上互相污染，反而看不出问题在哪。
 */
function onPageLeave() {
  const ctx = currentTrace
  if (!ctx || ctx.reported) {
    return
  }
  if (!ctx.streamCompleted) {
    ctx.interruptDetail = 'page_hide'
    interruptActive('page_hide')
    return
  }
  if (ctx.firstTokenAt && Date.now() - ctx.firstTokenAt < QUICK_CLOSE_MS) {
    emitSignal(ctx, IMPLICIT_SIGNAL.QUICK_CLOSE,
      'left_' + (Date.now() - ctx.firstTokenAt) + 'ms_after_first_token', null)
  }
}

onMounted(function () {
  window.addEventListener('pagehide', onPageLeave)
})

onBeforeUnmount(function () {
  window.removeEventListener('pagehide', onPageLeave)
  onPageLeave()
})

/**
 * 信号④「大段改写」：把 AI 回答复制出来、大改后再发。
 *
 * 判据（全部满足才算，宁可漏报）：
 * 1. 上一条回答**是用户从气泡里复制走的**（copy 事件的选区落在 assistant 气泡内）——
 *    仅凭「新消息和上一条 AI 回答不像」就下结论，会把「接着问下一个商品」也误判进去；
 * 2. 新消息和那段被复制的文本**改动很大**（字符级相似度 < 0.55）；
 * 3. 新消息本身不是个短指令（长度 >= 12），否则「好的」也会因为相似度低被判成大改。
 *
 * 相似度用字符二元组的 Dice 系数而不是最小编辑距离：后者 O(n*m)，2000 字的回答要算
 * 几百万次，在发送前同步跑会卡住输入框；Dice 是 O(n)，代价可以忽略，且对「改了几个词」
 * 这种局部改动不敏感——正是我们想忽略的那类改动。
 */
let lastCopiedText = ''

function looksLikeBigRewrite(source, next) {
  if (!source || !next) {
    return false
  }
  const a = source.replace(/\s+/g, '')
  const b = next.replace(/\s+/g, '')
  if (a.length < 40 || b.length < 12) {
    // 源太短谈不上「大段」；新消息太短更像一句指令而不是改写
    return false
  }
  return diceSimilarity(a, b) < REWRITE_SIMILARITY
}

/** 字符二元组的 Dice 系数：0 = 完全不同，1 = 一字不差。O(n)，不阻塞输入。 */
function diceSimilarity(a, b) {
  if (a === b) {
    return 1
  }
  if (a.length < 2 || b.length < 2) {
    return 0
  }
  const grams = new Map()
  for (let i = 0; i < a.length - 1; i++) {
    const g = a.slice(i, i + 2)
    grams.set(g, (grams.get(g) || 0) + 1)
  }
  let hit = 0
  for (let i = 0; i < b.length - 1; i++) {
    const g = b.slice(i, i + 2)
    const left = grams.get(g)
    if (left) {
      hit += 1
      grams.set(g, left - 1)
    }
  }
  return (2 * hit) / (a.length - 1 + b.length - 1)
}

/** 记录「用户从哪段回答里复制了内容」：只有落在 assistant 气泡内的选区才作数。 */
function onCopy() {
  try {
    const sel = window.getSelection && window.getSelection()
    if (!sel || sel.isCollapsed) {
      return
    }
    const text = String(sel.toString() || '').trim()
    if (!text) {
      return
    }
    const node = sel.anchorNode
    const el = node && (node.nodeType === 1 ? node : node.parentElement)
    const bubble = el && el.closest ? el.closest('.ac-bubble-bot') : null
    if (bubble) {
      lastCopiedText = text
    }
  } catch (e) {
    // 选区 API 在部分浏览器 / 隐私模式下会抛，忽略即可
  }
}

/* ================= 页面状态 ================= */

const sessionId = ref(newSessionId())
// { id, role: 'user' | 'assistant', text, time, streaming?, regenFrom?, traceId? }
const messages = ref([])
const draft = ref('')
const sending = ref(false)
const error = ref('')
const listEl = ref(null)
let seq = 0

// 空会话时给的起手句：有可点的例子，比一句灰色占位更容易让人开口
const suggestions = ['推荐一款降噪耳机', '200 元以内的桌面充电器', '适合小户型的扫地机器人']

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

function pushMessage(role, text, extra) {
  seq += 1
  const msg = { id: seq, role: role, text: text, time: nowText() }
  if (extra) {
    Object.keys(extra).forEach(function (k) {
      msg[k] = extra[k]
    })
  }
  messages.value.push(msg)
  scrollToBottom()
  return msg
}

/** 按 id 找消息：流式回调里不能依赖下标，重新生成会动数组 */
function findMessage(id) {
  return messages.value.find(function (x) {
    return x.id === id
  })
}

/**
 * 发一轮对话。
 *
 * @param {string} text 要发送的文本
 * @param {{regenFrom?: object}|null} [opts] regenFrom 非空表示对该条提问「重新生成」
 */
async function send(text, opts) {
  const options = opts || {}
  const content = String(text || '').trim()
  if (!content) {
    return
  }
  if (sending.value) {
    // 上一轮还在生成，用户又发了新消息：这就是信号②里「发新消息打断」最真实的形态。
    // 先给上一轮一个明确的结局（记信号 + abort），否则它会一直挂到超时。
    interruptActive('superseded_by_new_message')
  }

  error.value = ''
  let promptMessage
  if (options.regenFrom) {
    // 重新生成：就地替换那对消息，而不是再叠一条——同一条提问在历史里出现两次，
    // 后端记忆和用户的阅读都会被搅乱。
    promptMessage = options.regenFrom.prompt
    const idx = messages.value.indexOf(promptMessage)
    if (idx >= 0) {
      messages.value.splice(idx + 1)
    }
  } else {
    promptMessage = pushMessage('user', content)
    if (lastCopiedText && looksLikeBigRewrite(lastCopiedText, content)) {
      // ④ 最强负反馈：方向对了但内容不对，所以用户拿 AI 的稿子改了一遍再发
      emitSignal(null, IMPLICIT_SIGNAL.REWRITE, 'copy_then_rewrite', {
        answerChars: lastCopiedText.length,
        traceId: promptMessage.traceId || ''
      })
    }
    lastCopiedText = ''
  }

  // 先插一条空的 assistant 消息，之后每来一段 delta 就追加到它的 text 上。
  // 这样用户看到的是「一个字一个字冒出来」，而不是等全部生成完再整段出现。
  const bot = pushMessage('assistant', '', { streaming: true, regenFrom: promptMessage.id })

  // 本轮的采集上下文：每次请求一份，互不串味
  const ctx = beginTrace()
  currentTrace = ctx
  const controller = typeof AbortController === 'function' ? new AbortController() : null
  ctx.controller = controller

  sending.value = true
  // 记录是否已经收到过内容：收到过就说明这句回答是有效的，error 帧只追加提示、不覆盖正文
  let received = false

  function append(delta) {
    const m = findMessage(bot.id)
    if (m) {
      if (!ctx.firstTokenAt) {
        // 首字时刻是信号③的基准，也是「太慢」和「答得不好」的分界线，必须在这里打点
        ctx.firstTokenAt = Date.now()
      }
      m.text += delta
      ctx.chars += delta.length
      received = true
      scrollToBottom()
    }
  }

  function finish(note) {
    const m = findMessage(bot.id)
    if (m) {
      m.streaming = false
      if (note) {
        m.text += (m.text ? '\n\n' : '') + note
      }
      if (!m.text.trim()) {
        m.text = '助手暂时不可用，请稍后再试。'
      }
    }
  }

  try {
    await streamChat(content, sessionId.value, {
      onStart: function (traceId) {
        // 后端在响应头里回 traceId：它是这条信号能和 Java / Python 日志对上的唯一键
        ctx.traceId = traceId
        promptMessage.traceId = traceId
      },
      onDelta: append,
      onDone: function (sid, sources) {
        // 服务端实际用的 session_id 优先：后续轮次必须带同一个值，否则历史接不上
        if (sid) {
          sessionId.value = sid
        }
        // 引用挂在**这一条**回答上，不是全局：用户在同一个会话里问了好几个商品，
        // 把 sources 放成一个全局列表，会让第二条回答底下出现第一条的引用。
        const m = findMessage(bot.id)
        if (m) {
          m.sources = Array.isArray(sources) ? sources.filter(function (s) {
            return s && typeof s.productId === 'number'
          }) : []
        }
        finish('')
        // 只标「流走完了」，不标「这轮结束了」——用户可能接着在 8 秒内关页面，
        // 那正是信号③要抓的瞬间。
        ctx.streamCompleted = true
      },
      onError: function (msg) {
        // 流内报错：已经收到的部分保留，只在末尾补一句提示。
        // 这与 request() 抛异常的处理不同——那时还没有任何内容，弹报错框才合理。
        finish(received ? '（回答中断：' + msg + '）' : msg)
        // 服务端已经判定失败，用户没「打断」什么，不记中断信号
        ctx.streamCompleted = true
      }
    }, controller ? { signal: controller.signal } : {})
  } catch (e) {
    const aborted = !!(e && (e.name === 'AbortError' || e.name === 'TimeoutError'))
    if (aborted) {
      // 主动中断不是错误：不弹红条。已经吐出来的字保留；一个字都没有就给一句实话，
      // 而不是复用「助手暂时不可用」——那会把用户自己按的停止说成后端故障。
      // 「被新消息顶掉」不补提示：用户已经用下一条消息表达了他的判断，再插一句只是噪音。
      const superseded = ctx.interruptDetail === 'superseded_by_new_message'
      finish(received || superseded ? '' : '（已停止生成）')
      // 信号已在 interruptActive 里落账；这里再调一次是为了覆盖「浏览器自己 abort」
      // （例如页面卸载）这条没有经过 interruptActive 的路径。
      interruptActive('aborted')
    } else {
      // 走到这里才是真异常：429 限流、网络断开、401 等。必须显式提示，不能吞成普通回答。
      finish('')
      ctx.streamCompleted = true
      error.value = e.message
    }
    scrollToBottom()
  } finally {
    // 只有「当前这一轮」才有资格收尾：被新消息顶掉的那一轮也会走到 finally，
    // 若在这里无条件复位 sending，刚发出去的新一轮会被顺手标成「没在发」。
    if (currentTrace === ctx) {
      sending.value = false
    }
  }
}

/**
 * 把回答里的 **粗体** 切成段给模板渲染。
 * 只认成对的 **：配对不上（流式过程里刚吐出半个标记）就原样显示，不吞字。
 */
function splitBold(text) {
  const raw = String(text || '')
  const out = []
  const re = /\*\*([\s\S]+?)\*\*/g
  let last = 0
  let m
  while ((m = re.exec(raw))) {
    if (m.index > last) {
      out.push({ bold: false, text: raw.slice(last, m.index) })
    }
    out.push({ bold: true, text: m[1] })
    last = m.index + m[0].length
  }
  if (last < raw.length) {
    out.push({ bold: false, text: raw.slice(last) })
  }
  return out
}

/** 来源的展示文案：标题为空时退回「商品 #id」，而不是渲染成一个空白链接。 */
function sourceLabel(source) {
  const title = String(source.title || '').trim()
  return title || '商品 #' + source.productId
}

/** 输入框发送入口（Enter / 按钮） */
function sendDraft() {
  const text = draft.value
  draft.value = ''
  send(text, null)
}

/** 信号①：对同一条回答点「重新生成」——上一次那条回答等于白答了。 */
function regenerate(botMessage) {
  if (sending.value) {
    return
  }
  const prompt = messages.value.find(function (x) {
    return x.id === botMessage.regenFrom
  })
  if (!prompt) {
    return
  }
  emitSignal(null, IMPLICIT_SIGNAL.REGENERATED, 'regenerate_click', {
    answerChars: String(botMessage.text || '').length,
    traceId: prompt.traceId || ''
  })
  send(prompt.text, { regenFrom: { prompt: prompt } })
}

/** 信号②之一：用户点「停止」，主动掐断生成。 */
function stopGenerating() {
  interruptActive('user_stop')
}

function clearChat() {
  interruptActive('cleared')
  currentTrace = null
  messages.value = []
  seq = 0
  draft.value = ''
  error.value = ''
  lastCopiedText = ''
  // 换一个新会话 id：后端上一段历史自然就接不上了，不需要调任何清理接口（后端也没有）
  sessionId.value = newSessionId()
}
</script>

<template>
  <div class="page pilot-page">
    <div class="page-head">
      <div>
        <h1 class="page-title">AI 导购</h1>
        <p class="page-sub">聊聊你的需求，AI 帮你挑商品</p>
      </div>
      <button class="btn" type="button" :disabled="sending" @click="clearChat">清空对话</button>
    </div>

    <div class="card ac-card">
      <div ref="listEl" class="ac-list" @copy="onCopy">
        <div v-if="messages.length === 0" class="ac-welcome">
          <h2 class="ac-welcome-title">想买点什么？</h2>
          <p class="ac-welcome-sub">说出品类、预算或使用场景，我会先查在售商品再回答，给出的每一条都能点开核对。</p>
          <div class="ac-suggests">
            <button
              v-for="s in suggestions"
              :key="s"
              class="ac-suggest"
              type="button"
              @click="send(s, null)"
            >
              {{ s }}
            </button>
          </div>
        </div>

        <div
          v-for="m in messages"
          :key="m.id"
          class="ac-line"
          :class="m.role === 'user' ? 'ac-line-user' : 'ac-line-bot'"
        >
          <div class="ac-col">
            <div class="ac-bubble" :class="m.role === 'user' ? 'ac-bubble-user' : 'ac-bubble-bot'">
              <template v-for="(seg, i) in (m.role === 'assistant' ? splitBold(m.text) : [{ text: m.text, bold: false }])" :key="i">
                <b v-if="seg.bold">{{ seg.text }}</b>
                <template v-else>{{ seg.text }}</template>
              </template>
              <span v-if="m.streaming" class="ac-caret">▍</span>
            </div>

            <!-- 气泡下面的一行：来源胶囊 + 重新生成 + 时间。
                 原来这三样直接排在 .ac-line（flex 行）里，与气泡并排，被挤成竖排；
                 整体收进气泡下方的一条尾巴，时间也从气泡里挪出来（黑底上看不清）。 -->
            <div class="ac-under">
              <div class="ac-meta">
                <span class="ac-time">{{ m.time }}</span>
                <button
                  v-if="m.role === 'assistant' && !m.streaming && m.regenFrom"
                  class="ac-regen"
                  type="button"
                  :disabled="sending"
                  title="这条回答不满意？让 AI 重新答一次"
                  @click="regenerate(m)"
                >
                  重新生成
                </button>
              </div>
            </div>
          </div>
          <aside
            v-if="m.role === 'assistant' && !m.streaming && m.sources && m.sources.length"
            class="pilot-sources"
            aria-label="这条回答查到的商品"
          >
            <p class="pilot-kicker">商品依据</p>
            <p class="pilot-caption">工具查到的商品，是否推荐以回答为准。</p>
            <router-link v-for="s in m.sources" :key="s.productId" class="pilot-source" :to="'/product/' + s.productId">
              <span>{{ sourceLabel(s) }}</span><span aria-hidden="true">→</span>
            </router-link>
          </aside>
        </div>

        <!-- 不再有「正在思考…」占位：assistant 气泡从第一条 delta 就开始渲染，
             首字到达前它是空的（带一个光标），不会出现「先转圈再突然出字」的跳变 -->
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
            @keydown.enter.exact.prevent="sendDraft"
          ></textarea>
          <button
            v-if="sending"
            class="btn ac-send ac-stop"
            type="button"
            title="停止生成"
            @click="stopGenerating"
          >
            停止
          </button>
          <button
            v-else
            class="btn btn-primary ac-send"
            type="button"
            :disabled="draft.trim().length === 0"
            @click="sendDraft"
          >
            发送
          </button>
        </div>
        <p class="fs-13 text-3 mt-8">单条最多 2000 字，每分钟最多 10 次提问</p>
      </div>
    </div>
  </div>
</template>

<style scoped>
.pilot-page { max-width: 1180px; }
.pilot-page .ac-card { border-top: 3px solid #343762; }
.pilot-page .ac-line-bot { display: grid; grid-template-columns: minmax(0, 1fr); gap: 16px; align-items: start; }
.pilot-page .ac-line-bot:has(.pilot-sources) { grid-template-columns: minmax(0, 1fr) minmax(200px, 29%); }
.pilot-page .ac-line-bot .ac-col { max-width: none; }
.pilot-page .ac-bubble-bot { background: #f7f7fd; border: 1px solid #e0e2f2; }
.pilot-sources { min-width: 0; padding: 14px; border: 1px solid #eae1d8; background: #fffbf6; border-radius: 14px; }
.pilot-kicker { color: #38345e; font-size: 14px; font-weight: 750; }
.pilot-caption { color: #5d5867; font-size: 12px; margin: 4px 0 12px; }
.pilot-source { display: flex; align-items: center; justify-content: space-between; gap: 8px; padding: 9px 11px; margin-top: 7px; background: #fff; border: 1px solid #e2dce7; border-radius: 8px; color: #38345e; font-size: 13px; overflow-wrap: anywhere; }
.pilot-source:hover { background: #eeedfa; border-color: #a7a1c8; }
@media (max-width: 720px) { .pilot-page .ac-line-bot:has(.pilot-sources) { grid-template-columns: minmax(0, 1fr); } .pilot-page .ac-list { padding-inline: 12px; } }

/* 引用来源：样式从简——它只是答案的脚注，抢了正文的注意力就是喧宾夺主 */
.ac-sources {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin: 0;
  font-size: 12.5px;
}

.ac-sources-label {
  color: var(--ink-3);
}

.ac-source {
  padding: 1px 9px;
  border: 1px solid var(--line);
  border-radius: 999px;
  background: var(--surface);
  color: var(--ink-2);
  text-decoration: none;
  transition: border-color 0.15s, color 0.15s;
}

.ac-source:hover {
  border-color: var(--ink);
  color: var(--ink);
}
</style>

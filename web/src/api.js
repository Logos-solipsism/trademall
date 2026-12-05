/**
 * 统一请求封装
 * - 自动拼接 /api 前缀（开发环境由 Vite 代理到后端 18090）
 * - 自动携带 Authorization: Bearer <token>
 * - 自动 JSON 序列化 / 反序列化，成功时直接返回响应体里的 data
 * - HTTP 非 2xx 或 body.code !== 0 时抛出 Error（message 为后端原文）
 * - 401 清除本地登录态并跳转登录页；429（限流）同样抛出后端提示语
 */
import { ref } from 'vue'

const API_BASE = '/api'
const TOKEN_KEY = 'trademall_token'
const USER_KEY = 'trademall_user'

/** 当前登录用户（响应式，供导航栏等组件使用） */
export const currentUser = ref(readUser())
/** 当前 token（响应式） */
export const currentToken = ref(readToken())

function readToken() {
  try {
    return localStorage.getItem(TOKEN_KEY) || ''
  } catch (e) {
    return ''
  }
}

function readUser() {
  try {
    const raw = localStorage.getItem(USER_KEY)
    return raw ? JSON.parse(raw) : null
  } catch (e) {
    return null
  }
}

export function getToken() {
  return readToken()
}

export function getUser() {
  return readUser()
}

/** 登录成功后写入本地登录态 */
export function setAuth(token, user) {
  localStorage.setItem(TOKEN_KEY, token || '')
  localStorage.setItem(USER_KEY, JSON.stringify(user || null))
  currentToken.value = token || ''
  currentUser.value = user || null
}

/** 退出登录 / 登录失效时清除本地登录态 */
export function clearAuth() {
  localStorage.removeItem(TOKEN_KEY)
  localStorage.removeItem(USER_KEY)
  currentToken.value = ''
  currentUser.value = null
}

function makeError(message, status, code) {
  const err = new Error(message)
  err.status = status
  err.code = code
  return err
}

/**
 * 发起请求
 * @param {string} path   接口路径，如 '/activity/list'
 * @param {object} options { method, body, query }
 * @returns {Promise<any>} 响应体中的 data 字段
 */
export async function request(path, options = {}) {
  const method = options.method || 'GET'
  const query = options.query
  const body = options.body

  let url = API_BASE + path
  if (query) {
    const params = new URLSearchParams()
    Object.keys(query).forEach(function (key) {
      const value = query[key]
      if (value !== undefined && value !== null && value !== '') {
        params.append(key, value)
      }
    })
    const qs = params.toString()
    if (qs) {
      url += (url.indexOf('?') >= 0 ? '&' : '?') + qs
    }
  }

  const headers = { Accept: 'application/json' }
  const token = getToken()
  if (token) {
    headers.Authorization = 'Bearer ' + token
  }

  const init = { method: method, headers: headers }
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json'
    init.body = JSON.stringify(body)
  }

  let res
  try {
    res = await fetch(url, init)
  } catch (e) {
    throw makeError('网络异常，请确认后端服务（18090 端口）已启动', 0)
  }

  // 后端异常时可能返回空 body，这里做一次容错解析
  let payload = null
  const text = await res.text()
  if (text) {
    try {
      payload = JSON.parse(text)
    } catch (e) {
      payload = null
    }
  }

  // 未登录 / 登录过期：清掉本地 token 并回到登录页
  if (res.status === 401) {
    clearAuth()
    if (window.location.hash.indexOf('#/login') !== 0) {
      window.location.hash = '#/login'
    }
    throw makeError((payload && payload.message) || '登录已过期，请重新登录', 401)
  }

  // 限流（429）等非 2xx：直接把后端提示语抛给页面
  if (!res.ok) {
    const fallback =
      res.status >= 500 ? '服务暂时不可用，请稍后重试' : '请求失败（HTTP ' + res.status + '）'
    throw makeError(
      (payload && payload.message) || fallback,
      res.status,
      payload ? payload.code : undefined
    )
  }

  if (!payload) {
    return null
  }
  if (payload.code !== 0) {
    throw makeError(payload.message || '请求失败', res.status, payload.code)
  }
  return payload.data
}

/* ---------------- AI 对话流式（SSE over POST） ---------------- */

/**
 * 流式对话：把后端 SSE 的 delta 逐段交给 onDelta，结束时 onDone。
 *
 * **为什么不用 EventSource**：EventSource 只支持 GET，而 /api/ai/chat/stream 是 POST
 * （消息在 body 里，且要带 Authorization 头）。所以用 fetch + ReadableStream 自己解帧。
 *
 * **为什么要手动按 \n\n 切**：SSE 的帧分隔符是空行；fetch 的 chunk 边界与帧边界**无关**，
 * 一个 chunk 可能包含半帧、也可能包含两帧半。所以维护一个 buffer，只在凑满 \n\n 时切。
 * 这是 SSE 解析最容易写错的地方——不缓冲就会出现「JSON 解析失败 / 字符缺失」。
 *
 * **异常语义**：与 request() 一致——401 清登录态并跳登录页；429/5xx 抛出后端提示语。
 * 流内出现 error 帧时**不抛异常**，而是把文案交给 onError 并正常收尾：
 * 用户已经看到半截回答了，再弹一个报错框只会更混乱。
 *
 * @param {string} message
 * @param {string|null} sessionId
 * @param {{onDelta: (t:string)=>void, onDone: (sid:string, sources:Array)=>void,
 *          onError: (msg:string)=>void, onStart?: (traceId:string)=>void}} handlers
 *        onDone 的第二个参数是引用来源 [{productId, title, tool}]，由后端从**工具返回**提取，
 *        不是模型标注的——所以它不会出现"答案里编了个 id、来源里也跟着列出来"的情况。
 * @param {{signal?: AbortSignal}} [options] 中断支持：signal 一 abort，read() 立刻以 AbortError 拒绝
 */
export async function streamChat(message, sessionId, handlers, options = {}) {
  const token = getToken()
  const init = {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'text/event-stream',
      ...(token ? { Authorization: 'Bearer ' + token } : {})
    },
    body: JSON.stringify({ message: message, sessionId: sessionId })
  }
  if (options.signal) {
    init.signal = options.signal
  }

  let res
  try {
    res = await fetch(API_BASE + '/ai/chat/stream', init)
  } catch (e) {
    // 用户主动中断不是错误：原样抛出去，让调用方按 e.name === 'AbortError' 分流，
    // 不要在这里换成"网络异常"——那会把「我不想看了」记成「后端挂了」。
    throw e
  }

  if (res.status === 401) {
    clearAuth()
    if (window.location.hash.indexOf('#/login') !== 0) {
      window.location.hash = '#/login'
    }
    throw makeError('登录已过期，请重新登录', 401)
  }
  if (!res.ok) {
    const fallback = res.status >= 500 ? '服务暂时不可用，请稍后重试' : '请求失败（HTTP ' + res.status + '）'
    throw makeError(fallback, res.status)
  }
  if (!res.body) {
    throw makeError('当前浏览器不支持流式响应', 0)
  }

  // traceId 由后端 TraceIdFilter 写在响应头上，是这次对话在 Java/Python 两侧日志里的唯一串联键。
  // 隐式反馈必须带上它，否则一条"用户中途掐断"的样本永远对不上当时那一次请求。
  if (handlers.onStart) {
    try {
      handlers.onStart(res.headers.get('X-Trace-Id') || '')
    } catch (e) {
      // 埋点回调自己出错不能影响主链路
    }
  }

  const reader = res.body.getReader()
  const decoder = new TextDecoder('utf-8')
  let buffer = ''

  // 读到流结束；每凑满一个 \n\n 就解出一帧
  for (;;) {
    const { done, value } = await reader.read()
    if (done) {
      break
    }
    buffer += decoder.decode(value, { stream: true })

    let sep = buffer.indexOf('\n\n')
    while (sep >= 0) {
      const rawFrame = buffer.slice(0, sep)
      buffer = buffer.slice(sep + 2)
      handleFrame(rawFrame, handlers)
      sep = buffer.indexOf('\n\n')
    }
  }

  // 流尾可能还有一帧没带尾部空行（服务端提前 close）
  if (buffer.trim()) {
    handleFrame(buffer, handlers)
  }
}

/** 解析并分发一帧 SSE；不是 data: 行就忽略（注释帧 / 心跳）。 */
function handleFrame(rawFrame, handlers) {
  const lines = rawFrame.split('\n')
  for (const line of lines) {
    if (!line.startsWith('data:')) {
      continue
    }
    const data = line.slice(5).trim()
    if (!data) {
      continue
    }
    let frame
    try {
      frame = JSON.parse(data)
    } catch (e) {
      continue
    }
    if (frame.type === 'delta' && frame.text) {
      handlers.onDelta(frame.text)
    } else if (frame.type === 'done') {
      // sources 与 delta 帧无关，只在这一帧出现：缺失或形状不对都退回空数组，
      // 让「后端没给引用」和「这一轮真的一条来源都没有」在渲染层是同一条路径。
      handlers.onDone(frame.session_id || '', Array.isArray(frame.sources) ? frame.sources : [])
    } else if (frame.type === 'error') {
      handlers.onError(frame.message || '助手暂时不可用，请稍后再试。')
    }
  }
}
/* ---------------- AI 隐式反馈 ---------------- */

/** 信号类型：与 Java 侧 ImplicitFeedbackSignal.TYPES 一一对应，改一处必须改另一处。 */
export const IMPLICIT_SIGNAL = {
  /** ① 对同一条回答点「重新生成」 */
  REGENERATED: 'regenerated',
  /** ② 流式过程中被掐断（点停止 / 发新消息 / 关页面） */
  INTERRUPTED: 'interrupted',
  /** ③ 首字到达后 N 秒内离开页面 */
  QUICK_CLOSE: 'quick_close',
  /** ④ 把回答拷走大改后重发 */
  REWRITE: 'rewrite'
}

/**
 * 上报一条隐式反馈信号。
 *
 * **为什么不用 request()**：那个封装是给"用户看得见的业务请求"用的——会弹 401 跳登录页、
 * 会把后端报错抛给页面。埋点恰恰相反：它在用户关页面时也会触发，<b>任何失败都必须静默</b>，
 * 一次失败的埋点把用户踹到登录页，比不采集还糟。
 *
 * **为什么用 keepalive**：信号③④常常发生在 unload / 路由离开的瞬间，
 * 普通 fetch 会随页面一起被丢弃；keepalive 让浏览器把请求发完（body < 64KB，这里只有几百字节）。
 *
 * @param {{traceId:string, sessionId:string, signalType:string, answerChars?:number,
 *          elapsedMs?:number, firstTokenMs?:number, detail?:string}} signal
 * @returns {Promise<void>} 永远 resolve，调用方不需要 catch
 */
export function reportImplicitFeedback(signal) {
  const token = getToken()
  const body = JSON.stringify({
    traceId: signal.traceId || '',
    sessionId: signal.sessionId || '',
    signalType: signal.signalType,
    ts: Date.now(),
    answerChars: typeof signal.answerChars === 'number' ? signal.answerChars : null,
    elapsedMs: typeof signal.elapsedMs === 'number' ? signal.elapsedMs : null,
    firstTokenMs: typeof signal.firstTokenMs === 'number' ? signal.firstTokenMs : null,
    detail: signal.detail || ''
  })
  try {
    return fetch(API_BASE + '/ai/feedback/implicit', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...(token ? { Authorization: 'Bearer ' + token } : {})
      },
      body: body,
      // 关页面时也要把这条送出去；失败无所谓，不会有人等它的结果
      keepalive: true
    }).catch(function () {})
  } catch (e) {
    return Promise.resolve()
  }
}

/* ---------------- 购物车角标（P6-1a） ---------------- */

/** 已勾选件数 / 总件数：导航角标优先显示前者 */
export const cartSelectedCount = ref(0)
export const cartTotalCount = ref(0)

/**
 * 刷新导航角标。
 * 异常在这里被吞掉是有意的：角标只是导航装饰，取不到就清零；
 * 请求失败的真实提示由各页面自己 catch 后按后端原文展示，不在顶栏重复弹一次。
 */
export async function refreshCartCount() {
  if (!getToken()) {
    cartSelectedCount.value = 0
    cartTotalCount.value = 0
    return
  }
  try {
    const lines = await request('/cart')
    const rows = lines || []
    let selected = 0
    let total = 0
    rows.forEach(function (line) {
      const quantity = Number(line.quantity) || 0
      total += quantity
      if (line.selected === 1) {
        selected += quantity
      }
    })
    cartSelectedCount.value = selected
    cartTotalCount.value = total
  } catch (e) {
    cartSelectedCount.value = 0
    cartTotalCount.value = 0
  }
}

/* ---------------- 订单状态推送（SSE over GET） ---------------- */

/**
 * 订阅订单状态变更：服务端每变一次状态推一帧，onEvent 收到 {type, orderNo, status, ts}。
 *
 * **为什么不用 EventSource**（本项目唯一一次「有原生 API 却不用」）：
 * EventSource 的构造函数只有 URL，**没有任何办法带自定义请求头**；而本项目的鉴权是
 * `Authorization: Bearer <token>`（见 request() 与后端 AuthInterceptor）。
 * 把 token 塞进 query 会让令牌写进浏览器历史、代理日志和 Referer；换成 cookie 又要引入 CSRF 面。
 * 所以只能自己用 fetch 读流 —— 代价是手写解帧（下面复用与 streamChat 同一套 buffer 策略），
 * 收益是推送与其余接口走完全相同的鉴权方式，不为它开任何后门。
 * 另一个代价：浏览器原生的断线重连拿不到了，重连由调用方（页面）控制。
 *
 * **心跳怎么处理**：服务端每 25 秒推一帧 `:ping` 注释帧防代理掐连接。
 * 它没有 data: 行，handleOrderFrame 自然跳过 —— 这正是用注释帧而不是 data 帧的原因：
 * 前端不必为心跳写任何分支。
 *
 * @param {{onEvent: (frame:{type:string,orderNo?:string,status?:string,ts?:number})=>void,
 *          onOpen?: () => void}} handlers
 * @param {{signal?: AbortSignal}} [options] 离开页面时 abort，服务端那条连接会随之关闭
 * @returns {Promise<void>} 流正常结束（或被 abort）时 resolve；401 抛错并清登录态
 */
export async function streamOrderStatus(handlers, options = {}) {
  const token = getToken()
  if (!token) {
    // 没登录就不去建立长连接：否则后端每次都 401，控制台被刷满，服务端还要多一次拒绝
    return
  }
  const init = {
    method: 'GET',
    headers: {
      Accept: 'text/event-stream',
      Authorization: 'Bearer ' + token
    }
  }
  if (options.signal) {
    init.signal = options.signal
  }

  const res = await fetch(API_BASE + '/order/stream', init)

  // 与 request() 同一套异常语义：401 清登录态并回登录页
  if (res.status === 401) {
    clearAuth()
    if (window.location.hash.indexOf('#/login') !== 0) {
      window.location.hash = '#/login'
    }
    throw makeError('登录已过期，请重新登录', 401)
  }
  if (!res.ok) {
    throw makeError('订单推送连接失败（HTTP ' + res.status + '）', res.status)
  }
  if (!res.body) {
    throw makeError('当前浏览器不支持流式响应', 0)
  }
  if (handlers.onOpen) {
    handlers.onOpen()
  }

  const reader = res.body.getReader()
  const decoder = new TextDecoder('utf-8')
  let buffer = ''

  // 与 streamChat 同一套缓冲策略：fetch 的 chunk 边界与 SSE 的帧边界无关，
  // 一个 chunk 可能只有半帧，也可能有两帧半；只在凑满空行时才切
  for (;;) {
    const { done, value } = await reader.read()
    if (done) {
      break
    }
    buffer += decoder.decode(value, { stream: true })
    let sep = buffer.indexOf('\n\n')
    while (sep >= 0) {
      handleOrderFrame(buffer.slice(0, sep), handlers)
      buffer = buffer.slice(sep + 2)
      sep = buffer.indexOf('\n\n')
    }
  }
  if (buffer.trim()) {
    handleOrderFrame(buffer, handlers)
  }
}

/** 解析一帧订单推送；注释帧（心跳）没有 data: 行，会被自然跳过 */
function handleOrderFrame(rawFrame, handlers) {
  const lines = rawFrame.split('\n')
  for (const line of lines) {
    if (!line.startsWith('data:')) {
      continue
    }
    const data = line.slice(5).trim()
    if (!data) {
      continue
    }
    let frame
    try {
      frame = JSON.parse(data)
    } catch (e) {
      continue
    }
    if (handlers.onEvent) {
      handlers.onEvent(frame)
    }
  }
}


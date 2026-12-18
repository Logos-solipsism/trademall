<script setup>
import { computed } from 'vue'

/**
 * 商品品类图标：按标题关键词挑一个线性图标。
 * 后端商品没有图片字段（只有颜色），用纯色块当封面一眼像占位符、也分不出品类；
 * 这里按标题给每类商品配一个笔画图标，封面底色仍沿用商品色。
 */
const props = defineProps({
  title: { type: String, default: '' },
  size: { type: Number, default: 24 }
})

function kindOf(title) {
  const t = String(title || '')
  if (/耳机|耳麦|headphone/i.test(t)) return 'headphone'
  if (/键盘|keyboard/i.test(t)) return 'keyboard'
  if (/充电|插头|charger/i.test(t)) return 'charger'
  if (/扫地|机器人|吸尘|vacuum/i.test(t)) return 'robot'
  if (/扇|fan/i.test(t)) return 'fan'
  if (/饭煲|电饭|锅|cooker/i.test(t)) return 'cooker'
  return 'box'
}

const kind = computed(function () {
  return kindOf(props.title)
})
</script>

<template>
  <svg
    class="glyph"
    :width="size"
    :height="size"
    viewBox="0 0 24 24"
    fill="none"
    stroke="currentColor"
    stroke-width="1.5"
    stroke-linecap="round"
    stroke-linejoin="round"
    aria-hidden="true"
  >
    <template v-if="kind === 'headphone'">
      <path d="M4 14v-2a8 8 0 0 1 16 0v2" />
      <rect x="3" y="13" width="4" height="7" rx="2" />
      <rect x="17" y="13" width="4" height="7" rx="2" />
    </template>
    <template v-else-if="kind === 'keyboard'">
      <rect x="2" y="6" width="20" height="12" rx="2" />
      <path d="M6 10h.01M10 10h.01M14 10h.01M18 10h.01M7 14h10" />
    </template>
    <template v-else-if="kind === 'charger'">
      <path d="M9 3v4M15 3v4" />
      <path d="M6 7h12v4a6 6 0 0 1-12 0V7z" />
      <path d="M12 17v4" />
    </template>
    <template v-else-if="kind === 'robot'">
      <circle cx="12" cy="13" r="8" />
      <circle cx="12" cy="13" r="2" />
      <path d="M4.5 10.5h15" />
    </template>
    <template v-else-if="kind === 'fan'">
      <circle cx="12" cy="12" r="2" />
      <path d="M12 10c0-3.5 1.5-6 4.5-6 0 3.5-1.5 6-4.5 6z" />
      <path d="M14 12c3.5 0 6 1.5 6 4.5-3.5 0-6-1.5-6-4.5z" />
      <path d="M10 12c0 3.5-1.5 6-4.5 6 0-3.5 1.5-6 4.5-6z" />
    </template>
    <template v-else-if="kind === 'cooker'">
      <rect x="4" y="9" width="16" height="10" rx="3" />
      <path d="M4 13h16" />
      <path d="M9 6c0-1.5 1.3-2.5 3-2.5s3 1 3 2.5" />
    </template>
    <template v-else>
      <path d="M21 8l-9-5-9 5v8l9 5 9-5V8z" />
      <path d="M3 8l9 5 9-5" />
      <path d="M12 13v8" />
    </template>
  </svg>
</template>

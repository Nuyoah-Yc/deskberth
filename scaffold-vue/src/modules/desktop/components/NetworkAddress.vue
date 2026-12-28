<script setup lang="ts">
import Icon from '@/components/Icon.vue'
import { IconButton } from '@/components/ui'
import { pushToast } from '@/composables/toast'
import { copyText } from '@/utils/clipboard'
import type { DesktopNetwork } from '../api'
import { NETWORK_STATE } from '../utils/format'

/* 桌面在虚拟网络里的地址。桌面没有运行时也显示，地址不会变 */
const props = withDefaults(defineProps<{ ip: string; state?: DesktopNetwork['state']; label?: string }>(), { label: '虚拟网络' })

async function copy() {
  if (await copyText(props.ip)) pushToast('虚拟网络地址已复制')
  else pushToast('浏览器不允许复制，请手动选择', 'danger')
}
</script>

<template>
  <p class="desk-net">
    <Icon name="globe" :size="14" />
    <span>{{ label }}</span>
    <code>{{ ip }}</code>
    <IconButton name="copy" small label="复制虚拟网络地址" @click="copy" />
    <em v-if="state && state !== 'off'" :class="{ 'is-good': state === 'connected', 'is-bad': state === 'failed' }">{{ NETWORK_STATE[state] }}</em>
  </p>
</template>

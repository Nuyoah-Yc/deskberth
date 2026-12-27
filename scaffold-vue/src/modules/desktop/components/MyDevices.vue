<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import { Button, Field, IconButton, Tag, TextInput } from '@/components/ui'
import { FormDialog } from '@/components/business'
import { confirm } from '@/composables/confirm'
import { pushToast, toastError } from '@/composables/toast'
import type { DeviceRow } from '@/modules/network/api'
import { myDesktopApi, type DesktopDevices } from '../api'

/* 使用人批准要连接自己桌面的设备。申请加入的设备由 ZeroTier 控制器记录，没有推送，所以定时读取 */
const props = defineProps<{ desktopId: number }>()

const REFRESH = 10_000
const view = shallowRef<DesktopDevices | null>(null)
const problem = ref('')
const pending = computed(() => view.value?.devices.filter(item => !item.approved).length ?? 0)

let timer = 0
let closed = false
async function load() {
  try {
    const data = await myDesktopApi.devices(props.desktopId)
    if (closed) return
    view.value = data
    problem.value = ''
  } catch (error) {
    if (closed) return
    problem.value = error instanceof Error ? error.message : '设备读取失败'
  }
}
async function poll() {
  if (!document.hidden) await load()
  if (!closed) timer = window.setTimeout(poll, REFRESH)
}
onMounted(poll)
onBeforeUnmount(() => { closed = true; window.clearTimeout(timer) })

/* ── 批准和改名用同一个对话框 ── */
const editing = ref<DeviceRow | null>(null)
const open = ref(false)
const name = ref('')
const saving = ref(false)
const label = (row: DeviceRow) => row.name || row.id
function edit(row: DeviceRow) {
  editing.value = row
  name.value = row.name ?? ''
  open.value = true
}
async function submit() {
  const row = editing.value
  if (!row) return
  saving.value = true
  try {
    await myDesktopApi.saveDevice(props.desktopId, row.id, { name: name.value, ...(row.approved ? {} : { approved: true }) })
    pushToast(row.approved ? '名称已保存' : '设备已批准，稍等片刻就能连接')
    open.value = false
  } catch (error) {
    toastError(error, '保存失败')
  } finally {
    saving.value = false
  }
  await load()
}

async function change(row: DeviceRow, title: string, message: string, action: () => Promise<void>, done: string) {
  if (!await confirm({ title, message, confirmText: title.slice(0, 2), danger: true })) return
  try {
    await action()
    pushToast(done)
  } catch (error) {
    toastError(error, `${title}失败`)
  }
  await load()
}
const block = (row: DeviceRow) => change(row, '停用设备', `停用后「${label(row)}」不能再连接这台桌面，可以重新批准。`, () => myDesktopApi.saveDevice(props.desktopId, row.id, { approved: false }), '设备已停用')
const remove = (row: DeviceRow) => change(row, '移除设备', `确认移除「${label(row)}」吗？如果它没有退出网络，会重新出现在等待批准里。`, () => myDesktopApi.removeDevice(props.desktopId, row.id), '设备已移除')
</script>

<template>
  <div class="my-devices">
    <p class="my-devices-head">
      <strong>设备</strong>
      <Tag v-if="pending" tone="danger">{{ pending }} 台等待批准</Tag>
      <Button variant="text" size="sm" icon="refresh" @click="load">刷新</Button>
    </p>
    <p v-if="problem" class="desk-hint">{{ problem }}</p>
    <p v-else-if="view && !view.manageable" class="desk-hint">这个网络里还有别人的桌面，新设备由管理员批准。</p>
    <p v-else-if="view && !view.devices.length" class="desk-hint">还没有设备。在自己的设备上用上面的网络 ID 加入后，会出现在这里{{ view.approval ? '等你批准' : '' }}。</p>
    <ul v-else-if="view">
      <li v-for="row in view.devices" :key="row.id">
        <div>
          <span>{{ row.name || '未命名' }}</span> <Tag :tone="row.approved ? 'ok' : 'danger'" dot>{{ row.approved ? '已批准' : '等待批准' }}</Tag>
          <small>设备 ID {{ row.id }}{{ row.ip ? ` · ${row.ip}` : '' }}{{ row.online && row.source ? ` · 来自 ${row.source}` : '' }}</small>
        </div>
        <Button v-if="!row.approved" variant="primary" size="sm" icon="check" @click="edit(row)">批准</Button>
        <template v-else>
          <IconButton name="edit" small label="改名" @click="edit(row)" />
          <!-- 不需要批准的网络会马上重新放行，停用没有意义 -->
          <IconButton v-if="view.approval" name="ban" small label="停用" @click="block(row)" />
        </template>
        <IconButton name="trash" small danger label="移除" @click="remove(row)" />
      </li>
    </ul>

    <FormDialog
      :open="open"
      :title="editing?.approved ? '设备改名' : '批准设备'"
      :sub="editing?.approved ? undefined : '批准后，它能连接这台桌面的全部端口。请先核对设备 ID，和那台设备的 ZeroTier 里显示的一致才批准。'"
      :width="480"
      :saving="saving"
      :submit-text="editing?.approved ? '保存' : '批准'"
      @close="open = false"
      @submit="submit"
    >
      <Field label="设备 ID" span><TextInput :model-value="editing?.id ?? ''" disabled /></Field>
      <Field label="名称" span hint="方便以后辨认"><TextInput v-model="name" placeholder="如：我的手机" :maxlength="50" /></Field>
    </FormDialog>
  </div>
</template>

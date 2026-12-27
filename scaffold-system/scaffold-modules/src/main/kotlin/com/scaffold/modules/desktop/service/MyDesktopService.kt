package com.scaffold.modules.desktop.service

import com.scaffold.common.exception.BusinessException
import com.scaffold.framework.security.currentUsername
import com.scaffold.modules.desktop.domain.DesktopInstance
import com.scaffold.modules.desktop.domain.MyDesktopSnapshot
import com.scaffold.modules.desktop.domain.OperationKind
import com.scaffold.modules.desktop.domain.RuntimeSnapshot
import com.scaffold.modules.desktop.domain.myDesktop
import com.scaffold.modules.desktop.mapper.DesktopMapper
import com.scaffold.modules.network.domain.DesktopDevices
import com.scaffold.modules.network.domain.DeviceWriteRequest
import com.scaffold.modules.network.service.VirtualNetworkService
import org.springframework.stereotype.Service
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

/**
 * 「我的桌面」：使用人打开和启停分配给自己的桌面，批准要连接它的设备。
 * 是否可用只看有没有分配，与角色、菜单和数据权限无关；每次调用都重新核对，取消分配后立即失效。
 */
@Service
class MyDesktopService(
    private val mapper: DesktopMapper,
    private val monitor: DesktopMonitor,
    private val operator: DesktopOperator,
    private val desktops: DesktopService,
    private val networks: VirtualNetworkService,
) {

    fun snapshot(): MyDesktopSnapshot = viewFor(currentUsername(), monitor.snapshot())

    fun stream(): SseEmitter {
        val username = currentUsername()
        return monitor.stream { viewFor(username, it) }
    }

    private fun viewFor(username: String, snapshot: RuntimeSnapshot): MyDesktopSnapshot {
        val runtime = snapshot.instances.associateBy { it.id }
        return MyDesktopSnapshot(snapshot.engine.available, mapper.selectAssigned(username).map { myDesktop(it, runtime[it.id]) }, snapshot.at)
    }

    fun start(id: Long) = operator.start(requireAssigned(id))

    fun restart(id: Long) = operator.restart(requireAssigned(id))

    /** 停止会放弃正在进行的备份，那是管理员的操作，使用人不能打断。 */
    fun stop(id: Long) {
        val instance = requireAssigned(id)
        if (monitor.operationOf(id)?.kind == OperationKind.BACKUP) throw BusinessException("管理员正在备份这台桌面，请稍后再试")
        operator.stop(instance)
    }

    fun connection(id: Long): Map<String, Any?> = desktops.connectionOf(requireAssigned(id))

    fun screen(id: Long): ByteArray = desktops.screenOf(requireAssigned(id))

    // ── 虚拟网络里的设备 ──

    fun devices(id: Long): DesktopDevices = networks.devicesFor(networkOf(id), assignedIds())

    fun saveDevice(id: Long, device: String, request: DeviceWriteRequest) = networks.saveDeviceFor(networkOf(id), assignedIds(), device, request)

    fun removeDevice(id: Long, device: String) = networks.removeDeviceFor(networkOf(id), assignedIds(), device)

    private fun networkOf(id: Long): String = requireAssigned(id).networkId ?: throw BusinessException("这台桌面没有加入虚拟网络")

    private fun assignedIds(): Set<Long> = mapper.selectAssigned(currentUsername()).map { it.id }.toSet()

    /** 没有分配和不存在返回同一提示，不暴露桌面是否存在。 */
    private fun requireAssigned(id: Long): DesktopInstance {
        if (mapper.selectAssigned(currentUsername()).none { it.id == id }) throw BusinessException("桌面不存在，或没有分配给你")
        return mapper.selectById(id) ?: throw BusinessException("桌面不存在，或没有分配给你")
    }
}

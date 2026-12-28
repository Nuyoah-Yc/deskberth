package com.scaffold.modules.desktop.service

import com.scaffold.modules.desktop.domain.DesktopEndpoint
import com.scaffold.modules.desktop.domain.DesktopInstance
import com.scaffold.modules.desktop.engine.ContainerEngine
import com.scaffold.modules.desktop.engine.ContainerSnapshot
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component

/** 桌面网页在容器内监听的端口。 */
const val DESKTOP_HTTP = 3000
const val DESKTOP_HTTPS = 3001

/** 在本机打开桌面时用的主机名，浏览器总是把它指向本机。不能和网站用同一个，原因见 entry/nginx.conf。 */
const val DESKTOP_LOCAL_HOST = "desktop.localhost"

/**
 * 网站和全部桌面共用的入口，桌面自己不占用宿主机端口。对外开端口的是 `compose.admin.yaml` 里的 entry 服务，
 * 它把 `/<桌面标识>/` 交给 relay 服务；后端把 relay 接入每台桌面自己的网络，桌面之间仍然互不相通。
 * 这里管理的都是 relay。entry 不能接入桌面的网络，原因见 `entry/relay.conf`。
 */
@Component
class DesktopEntry(
    private val engine: ContainerEngine,
    private val specs: DesktopSpecs,
    @Value("\${scaffold.desktop.entry.id}") private val id: String,
    @Value("\${scaffold.desktop.entry.port}") private val port: Int,
) {

    /** 重建入口时可能短暂存在新旧两个容器。 */
    private fun containers(): List<ContainerSnapshot> = engine.list(mapOf(LABEL to id))

    /** 入口已经接入的网络；入口没有在运行时为空。 */
    fun networks(): Set<String> = containers().filter { it.running }.flatMap { it.networks }.toSet()

    /** 接入这些桌面的网络，已接入的跳过。入口不存在时什么也不做，等它启动后由定期检查补上。 */
    fun attach(instances: List<DesktopInstance>) {
        if (instances.isEmpty()) return
        val wanted = instances.map(specs::networkName)
        for (container in containers()) (wanted - container.networks).forEach { engine.connectNetwork(it, container.id) }
    }

    /** 离开桌面的网络，之后才能删除它。 */
    fun detach(instance: DesktopInstance) {
        val network = specs.networkName(instance)
        containers().filter { network in it.networks }.forEach { engine.disconnectNetwork(network, it.id) }
    }

    /** 桌面当前的访问地址。改用统一入口前创建、还没有重建的容器仍使用自己的端口。 */
    fun endpoint(instance: DesktopInstance, gateway: ContainerSnapshot?): DesktopEndpoint {
        val own = gateway?.ports?.get(DESKTOP_HTTP)
        if (own != null) {
            return DesktopEndpoint("/", "127.0.0.1", own.hostPort, gateway.ports[DESKTOP_HTTPS]?.hostPort.takeUnless { own.hostIp in LOOPBACK })
        }
        return DesktopEndpoint(specs.path(instance), DESKTOP_LOCAL_HOST, port, port)
    }

    companion object {
        private const val LABEL = "deskberth.entry"
        val LOOPBACK = setOf("127.0.0.1", "localhost", "::1")

        /** 是否由统一入口提供网页：这样的网关不映射端口。 */
        fun serves(gateway: ContainerSnapshot): Boolean = DESKTOP_HTTP !in gateway.ports
    }
}

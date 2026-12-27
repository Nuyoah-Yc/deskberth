package com.scaffold.modules.desktop.service

import com.scaffold.framework.param.ParamReader
import com.scaffold.modules.desktop.domain.DesktopContainers
import com.scaffold.modules.desktop.domain.DesktopInstance
import com.scaffold.modules.desktop.domain.networkDetached
import com.scaffold.modules.desktop.engine.ContainerEngine
import com.scaffold.modules.desktop.engine.ContainerSnapshot
import com.scaffold.modules.desktop.engine.EngineException
import com.scaffold.modules.network.domain.NetworkWriteRequest
import com.scaffold.modules.network.service.ControllerException
import com.scaffold.modules.network.service.VirtualNetworkService
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.time.Duration

const val PARAM_NETWORK_IMAGE = "desktop.image.network"

/** 与 `compose.admin.yaml` 里 zerotier 服务的镜像一致，启用过虚拟网络服务的电脑上不用再下载。 */
const val DEFAULT_NETWORK_IMAGE = "zyclonite/zerotier:router-1.16.2"

/**
 * 桌面加入虚拟网络。每台加入的桌面多一个容器，由它给桌面加上一块虚拟网卡，见 [DesktopSpecs.network]。
 * 网卡可以随时加上和去掉，所以加入、退出和更换网络都不用重启桌面。
 */
@Component
class DesktopNetwork(
    private val engine: ContainerEngine,
    private val specs: DesktopSpecs,
    private val params: ParamReader,
    private val networks: VirtualNetworkService,
) {

    private fun image(): String = params.text(PARAM_NETWORK_IMAGE)?.trim() ?: DEFAULT_NETWORK_IMAGE

    /** 登记到网络 [networkId] 并写入 [instance]，由调用方保存。第一次加入时生成设备 ID，之后一直不变。 */
    fun join(instance: DesktopInstance, networkId: String) {
        val identity = instance.networkIdentity ?: newIdentity()
        val member = identity.substringBefore(':')
        instance.networkIp = networks.register(networkId, member, instance.instanceName)
        instance.networkId = networkId
        instance.ownNetwork = false
        instance.networkMember = member
        instance.networkIdentity = identity
    }

    /** 新建一个和桌面同名的专属网络并加入。 */
    fun joinNew(instance: DesktopInstance) {
        val networkId = networks.create(NetworkWriteRequest(name = instance.instanceName))
        try {
            join(instance, networkId)
        } catch (ex: RuntimeException) {
            discard(networkId, instance.id)
            throw ex
        }
        instance.ownNetwork = true
    }

    /**
     * 从网络里移除桌面 [desktopId]；[own] 为 true 时网络是它专属的，没有别的桌面在用就一起删除。
     * 虚拟网络服务不可用时只记录日志，不能因此删不掉桌面；留下的设备和网络可以在「虚拟网络」里移除。
     */
    fun leave(desktopId: Long, networkId: String?, member: String?, own: Boolean) {
        if (networkId == null || member == null) return
        try {
            networks.unregister(networkId, member)
        } catch (ex: ControllerException) {
            log.warn("设备 {} 没有从虚拟网络 {} 移除：{}", member, networkId, ex.message)
            return
        }
        if (own) discard(networkId, desktopId)
    }

    private fun discard(networkId: String, desktopId: Long) {
        try {
            networks.removeUnused(networkId, desktopId)
        } catch (ex: ControllerException) {
            log.warn("专属的虚拟网络 {} 没有删除：{}", networkId, ex.message)
        }
    }

    /** 桌面改名后，专属网络跟着改名；管理员另外起过名字的保持不变。改不了不影响桌面。 */
    fun rename(instance: DesktopInstance, before: String) {
        val networkId = instance.networkId?.takeIf { instance.ownNetwork && instance.instanceName != before } ?: return
        try {
            networks.renameIfNamed(networkId, before, instance.instanceName)
        } catch (ex: ControllerException) {
            log.warn("专属的虚拟网络 {} 没有改名：{}", networkId, ex.message)
        }
    }

    private fun newIdentity(): String {
        val image = image()
        pullIfMissing(image)
        val id = engine.createHelper(image, listOf("zerotier-idtool", "generate", IDENTITY_FILE))
        try {
            val exit = engine.runHelper(id, Duration.ofSeconds(60))
            val identity = engine.readFile(id, IDENTITY_FILE)?.toString(Charsets.US_ASCII)?.trim().orEmpty()
            if (exit != 0 || !IDENTITY.matches(identity)) throw EngineException("没有生成虚拟网络的设备 ID，请检查参数 $PARAM_NETWORK_IMAGE")
            return identity
        } finally {
            engine.remove(id)
        }
    }

    private fun pullIfMissing(image: String) {
        if (engine.imageId(image) == null) engine.pull(image) {}
    }

    /** 实际的容器和配置是否不一致。只看正在运行的桌面，停止的等启动时再处理。 */
    fun outdated(instance: DesktopInstance, containers: DesktopContainers): Boolean {
        if (containers.desktop?.running != true || !managed(containers)) return false
        val current = containers.network
        if (instance.networkId == null) return current != null
        val gateway = containers.gateway ?: return false
        return current == null || !current.running || networkDetached(gateway, current) ||
            current.labels[LABEL_HASH] != specs.network(instance, image(), gateway.id).labels[LABEL_HASH]
    }

    /** 让容器与配置一致：该有的创建并启动，不该有的删除。 */
    fun sync(instance: DesktopInstance, containers: DesktopContainers) {
        val current = containers.network
        val gateway = containers.gateway
        // 接入后还没重建过的桌面不在自己的网络里，等重启后再加入
        if (instance.networkId == null || gateway == null || !managed(containers)) {
            current?.let(::remove)
            return
        }
        val image = image()
        val spec = specs.network(instance, image, gateway.id)
        if (current != null && current.labels[LABEL_HASH] == spec.labels[LABEL_HASH]) {
            // 网关重启后，它仍连着已经失效的旧网络
            if (current.running && networkDetached(gateway, current)) engine.stop(current.id, STOP_TIMEOUT)
            engine.start(current.id)
            return
        }
        pullIfMissing(image)
        current?.let(::remove)
        engine.start(engine.create(spec))
    }

    /** 先停止再删除：停止时它会撤销对桌面网络的改动。 */
    private fun remove(container: ContainerSnapshot) {
        if (container.running) engine.stop(container.id, STOP_TIMEOUT)
        engine.remove(container.id)
    }

    private fun managed(containers: DesktopContainers) = containers.gateway?.labels?.get(LABEL_ROLE) == ROLE_GATEWAY

    private companion object {
        val log = LoggerFactory.getLogger(DesktopNetwork::class.java)
        const val IDENTITY_FILE = "/tmp/identity.secret"
        val STOP_TIMEOUT: Duration = Duration.ofSeconds(5)

        /** 设备 ID、类型、公钥、私钥。 */
        val IDENTITY = Regex("[0-9a-f]{10}:0:[0-9a-f]{128}:[0-9a-f]{128}")
    }
}

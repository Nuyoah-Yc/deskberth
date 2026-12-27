package com.scaffold.modules.desktop

import com.github.dockerjava.api.DockerClient
import com.github.dockerjava.core.DefaultDockerClientConfig
import com.github.dockerjava.core.DockerClientImpl
import com.github.dockerjava.zerodep.ZerodepDockerHttpClient
import com.scaffold.modules.desktop.engine.DockerContainerEngine
import com.scaffold.modules.desktop.engine.NetworkSubnets
import com.scaffold.modules.network.domain.Subnet
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** 用真实的 Docker 验证桌面网络的网段。只创建几个随机命名、没有容器的网络，结束后删除。 */
class DesktopNetworkSubnetTest {

    // 两个后端各有各的锁，相当于正式环境和测试环境同时创建桌面
    private val engines = List(2) { DockerContainerEngine("") }
    private val docker: DockerClient = DefaultDockerClientConfig.createDefaultConfigBuilder().build().let {
        DockerClientImpl.getInstance(it, ZerodepDockerHttpClient.Builder().dockerHost(it.dockerHost).build())
    }
    private val prefix = "gctest-${System.nanoTime()}"
    private val names = List(6) { "$prefix-$it" }

    @AfterEach
    fun cleanUp() {
        names.forEach(engines.first()::removeNetwork)
        engines.forEach(DockerContainerEngine::destroy)
        docker.close()
    }

    private fun subnetOf(name: String): Subnet =
        checkNotNull(Subnet.parse(docker.inspectNetworkCmd().withNetworkId(name).exec().ipam.config.single().subnet))

    @Test
    fun networksCreatedAtTheSameTimeGetSeparateSubnets() {
        Executors.newVirtualThreadPerTaskExecutor().use { threads ->
            names.mapIndexed { index, name -> threads.submit(Callable { engines[index % 2].ensureNetwork(name, mapOf("gctest" to prefix)) }) }
                .forEach { it.get() }
        }
        val subnets = names.map(::subnetOf)

        assertThat(subnets).doesNotHaveDuplicates().allMatch { it.prefix == 28 && it.overlaps(NetworkSubnets.ALLOWED) }
        assertThat(docker.inspectNetworkCmd().withNetworkId(names.first()).exec().labels).containsEntry("gctest", prefix)
    }

    @Test
    fun existingNetworksAreKeptAndTheirSubnetsAreRefused() {
        val engine = engines.first()
        engine.ensureNetwork(names[0], emptyMap())
        val before = docker.inspectNetworkCmd().withNetworkId(names[0]).exec().id
        engine.ensureNetwork(names[0], emptyMap())

        assertThat(docker.inspectNetworkCmd().withNetworkId(names[0]).exec().id).isEqualTo(before)
        // Docker 拒绝重叠的网段时要能认出来，才会换一个重试
        assertThat(engine.createNetwork(names[1], emptyMap(), subnetOf(names[0]))).isFalse()
        engine.ensureNetwork(names[1], emptyMap())
        assertThat(subnetOf(names[1])).isNotEqualTo(subnetOf(names[0]))
    }
}

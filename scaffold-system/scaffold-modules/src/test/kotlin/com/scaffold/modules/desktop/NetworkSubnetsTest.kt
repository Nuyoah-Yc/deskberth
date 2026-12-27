package com.scaffold.modules.desktop

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.scaffold.modules.desktop.engine.EngineException
import com.scaffold.modules.desktop.engine.NetworkSubnets
import com.scaffold.modules.desktop.service.DesktopSpecs
import com.scaffold.modules.network.domain.Subnet
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class NetworkSubnetsTest {

    private fun subnets(vararg texts: String) = texts.map { checkNotNull(Subnet.parse(it)) }

    private fun pick(used: List<Subnet>) = NetworkSubnets.allocate({ used }) { true }.toString()

    /** 网段不在网关放行的范围内时，网页的回包会进 TUN，页面打不开。 */
    @Test
    fun gatewayAnswersTheEntryFromEveryDesktopSubnet() {
        val config = jacksonObjectMapper().readTree(DesktopSpecs().singBoxConfig(sampleInstance()))

        assertThat(config.at("/inbounds/0/route_exclude_address").map { it.asText() }).contains(NetworkSubnets.ALLOWED.toString())
    }

    @Test
    fun skipsSubnetsThatAreInUse() {
        // Docker 默认地址池用完时的样子
        val defaults = (17..31).flatMap { subnets("172.$it.0.0/16") } + subnets("192.168.0.0/20")

        assertThat(pick(defaults)).isEqualTo("172.16.128.0/28")
        assertThat(pick(defaults + subnets("172.16.128.0/28", "172.16.128.32/28"))).isEqualTo("172.16.128.16/28")
        // 已占用的网段比要分配的大或小都算重叠
        assertThat(pick(defaults + subnets("172.16.128.0/20", "172.16.144.9/32"))).isEqualTo("172.16.144.16/28")
    }

    @Test
    fun usesTheRestOfTheRangeOnceThePreferredPartIsFull() {
        assertThat(pick(subnets("172.16.128.0/17"))).isEqualTo("172.16.0.0/28")
        assertThat(pick(subnets("172.16.0.0/16", "172.17.0.0/16"))).isEqualTo("172.18.0.0/28")
        assertThat(pick(subnets("172.16.0.0/13", "172.24.0.0/14", "172.28.0.0/15", "172.30.0.0/16", "172.31.0.0/17"))).isEqualTo("172.31.128.0/28")
    }

    /** 桌面很多时也不能重叠，并且始终在网关放行的范围内。 */
    @Test
    fun everyDesktopGetsItsOwnSubnet() {
        val used = mutableListOf<Subnet>()
        repeat(300) { NetworkSubnets.allocate({ used }) { subnet -> used.none(subnet::overlaps).also { used += subnet } } }

        assertThat(used).hasSize(300).doesNotHaveDuplicates().allMatch { it.overlaps(NetworkSubnets.ALLOWED) && it.prefix == 28 }
    }

    @Test
    fun reportsWhenTheRangeIsFull() {
        assertThatThrownBy { pick(subnets("172.16.0.0/12")) }
            .isInstanceOf(EngineException::class.java).hasMessageContaining("没有空闲的网段").hasMessageContaining("172.16.0.0/12")
    }

    @Test
    fun picksAnotherSubnetAfterAConflict() {
        val tried = mutableListOf<String>()
        val chosen = NetworkSubnets.allocate({ emptyList() }) { subnet -> tried.add(subnet.toString()) && tried.size == 3 }

        assertThat(tried).containsExactly("172.16.128.0/28", "172.16.128.16/28", "172.16.128.32/28")
        assertThat(chosen.toString()).isEqualTo("172.16.128.32/28")
    }

    /** 冲突说明有别的程序在创建网络，重试前要重新读取占用情况，不能只跳过选中的那一个。 */
    @Test
    fun readsTheNetworksAgainAfterAConflict() {
        val used = mutableListOf<Subnet>()
        val chosen = NetworkSubnets.allocate({ used }) { used.isNotEmpty().also { used += subnets("172.16.128.0/24") } }

        assertThat(chosen.toString()).isEqualTo("172.16.129.0/28")
    }

    @Test
    fun givesUpWhenEverySubnetConflicts() {
        var attempts = 0
        assertThatThrownBy { NetworkSubnets.allocate({ emptyList() }) { attempts++; false } }
            .isInstanceOf(EngineException::class.java).hasMessageContaining("没能给桌面分配网段")
        assertThat(attempts).isEqualTo(20)
    }
}

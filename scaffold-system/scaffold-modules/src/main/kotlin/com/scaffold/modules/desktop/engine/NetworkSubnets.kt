package com.scaffold.modules.desktop.engine

import com.scaffold.modules.network.domain.Subnet

/**
 * 给桌面的网络挑选网段。不能交给 Docker 自动分配：它默认每个网络占用一个 /16，172.17–172.31 用完后改用 192.168.x.x，
 * 而网关只放行 [ALLOWED]，落在外面的桌面回包会进 TUN，网页打不开。
 */
internal object NetworkSubnets {

    /** 必须在网关 `route_exclude_address` 放行的范围内，见 DesktopSpecs.singBoxConfig。 */
    val ALLOWED = checkNotNull(Subnet.parse("172.16.0.0/12"))

    /** Docker 默认不分配 172.16.x.x，优先用它，不和其他项目争。从后半段开始：局域网用到 172.16 时，路由器和服务器多在前面。 */
    private val PREFERRED = checkNotNull(Subnet.parse("172.16.128.0/17"))

    /** 可用 13 个地址。一台桌面的网络里最多有网关、订阅代理、虚拟网络和入口，手工再接入几个容器也够。 */
    private const val PREFIX = 28
    private const val MAX_ATTEMPTS = 20

    /**
     * 选一个空闲网段交给 [create]。[create] 返回 false 表示网段刚被别人占用，换一个再试；
     * 每次都重新读取 [used]，即本机全部 Docker 网络占用的网段。
     */
    fun allocate(used: () -> List<Subnet>, create: (Subnet) -> Boolean): Subnet {
        val rejected = mutableListOf<Subnet>()
        repeat(MAX_ATTEMPTS) {
            val taken = used() + rejected
            val subnet = candidates().firstOrNull { candidate -> taken.none { it.overlaps(candidate) } }
                ?: throw EngineException("没有空闲的网段可以分配给桌面：$ALLOWED 已被本机的 Docker 网络占满，请删除不再使用的 Docker 网络后重试")
            if (create(subnet)) return subnet
            rejected += subnet
        }
        throw EngineException("没能给桌面分配网段：连续 $MAX_ATTEMPTS 次选中的网段都被其他 Docker 网络占用，请稍后重试")
    }

    private fun candidates(): Sequence<Subnet> = sequenceOf(PREFERRED, ALLOWED).flatMap { range ->
        (0L..<(1L shl (PREFIX - range.prefix))).asSequence().map { Subnet(range.base + (it shl (32 - PREFIX)), PREFIX) }
    }
}

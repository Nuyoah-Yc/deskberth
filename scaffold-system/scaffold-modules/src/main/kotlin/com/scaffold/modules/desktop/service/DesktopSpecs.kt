package com.scaffold.modules.desktop.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.scaffold.modules.desktop.domain.BLOCKED_NODE
import com.scaffold.modules.desktop.domain.MAX_SUBSCRIPTION
import com.scaffold.modules.desktop.domain.DesktopInstance
import com.scaffold.modules.desktop.domain.MountTarget
import com.scaffold.modules.desktop.engine.ContainerFile
import com.scaffold.modules.desktop.engine.ContainerSpec
import com.scaffold.modules.desktop.engine.HealthSpec
import com.scaffold.modules.desktop.engine.MountSpec
import org.springframework.core.io.ClassPathResource
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat

const val LABEL_KEY = "deskberth.desktop.key"
const val LABEL_ROLE = "deskberth.desktop.role"
const val LABEL_HASH = "deskberth.desktop.hash"
const val ROLE_GATEWAY = "gateway"
const val ROLE_DESKTOP = "desktop"
const val ROLE_NETWORK = "network"
const val ROLE_PROXY = "proxy"

/** 网关要经过同一网络里的订阅代理。旧版创建的网关没有这个标签，据此区分是代理被删了，还是本来就没有。 */
const val LABEL_SUBSCRIBED = "deskberth.desktop.subscribed"

/** 试读订阅的临时容器；后端中途退出时会留下，下次启动按这个标签清理。 */
const val LABEL_PROBE = "deskberth.subscription.probe"
const val DMI_DIRECTORY = "/sys/devices/virtual/dmi/id"
const val HARDWARE_IMAGE_LABEL = "deskberth.desktop.hardware"

private const val CONFIG_PATH = "/etc/sing-box/config.json"
private const val GUARD_PATH = "/etc/sing-box/guard.nft"
private const val KEYRING_PATH = "/run/secrets/desktop_keyring"
private const val HARDWARE_PATH = "/etc/deskberth/hardware.json"
private const val ZEROTIER_HOME = "/var/lib/zerotier-one"
const val MIHOMO_CONFIG_PATH = "/root/.config/mihomo/config.yaml"

/** mihomo 把下载到的订阅原样存在这里，文件时间就是下载时间；启动时已经有这个文件，就直接使用。 */
const val SUBSCRIPTION_PATH = "/root/.config/mihomo/subscription.yaml"

/** 订阅代理监听的端口。mihomo 的接口只监听容器自己的 127.0.0.1，见 [DesktopSubscriptions]。 */
const val PROXY_PORT = 7890
const val PROXY_API_PORT = 9090

/** 直接用 IP 访问的加密 DNS，避开宿主机代理软件的虚拟地址（fake-ip）；同时查询，取最先返回的结果。 */
private val NODE_DNS = listOf("https://223.5.5.5/dns-query", "https://1.1.1.1/dns-query", "https://8.8.8.8/dns-query")

/** mihomo 自己的 DNS，只监听容器自己的 127.0.0.1。 */
private const val LOCAL_DNS = "127.0.0.1:1053"

/** mihomo 配置里的名称：[NODE_GROUP] 为用户选定的节点，可以是 [AUTO_GROUP]，即延迟最低的。 */
const val SUBSCRIPTION = "subscription"
const val NODE_GROUP = "DESKBERTH"
const val AUTO_GROUP = "AUTO"
private const val DELAY_URL = "https://www.gstatic.com/generate_204"

/** 网关自身出站连接的标记。桌面容器没有 NET_ADMIN 能力，无法伪造。 */
private const val GATEWAY_MARK = 8228

/**
 * 把数据库中的桌面配置换算成容器的创建参数：
 * 网关容器用 sing-box 的 TUN 接管全部流量，交给代理容器；代理容器用 mihomo 连接订阅里的节点，这是桌面上网的唯一途径。
 * 桌面容器共用网关的网络，自身没有任何额外能力。加入了虚拟网络的桌面另有一个容器负责连接，同样共用网关的网络，见 [network]。
 * 与根目录 `compose.yaml` 的做法一致，区别是配置来自数据库，且不挂载宿主机上的配置文件。
 */
@Component
class DesktopSpecs {

    /** 单独使用一个默认配置的实例：全局 JSON 设置变化时，配置摘要不应跟着变。 */
    private val objectMapper = ObjectMapper()

    private val seccomp: String by lazy {
        // 引擎接口要求传入配置内容而不是路径；去掉空白以缩短容器元数据
        val source = ClassPathResource("desktop/chromium-seccomp.json").inputStream.use { it.readBytes() }
        objectMapper.writeValueAsString(objectMapper.readTree(source))
    }

    fun networkName(instance: DesktopInstance): String = "deskberth-${instance.instanceKey}"

    fun labels(instance: DesktopInstance, role: String): Map<String, String> =
        mapOf(LABEL_KEY to instance.instanceKey, LABEL_ROLE to role)

    /** 桌面网页在统一入口下的路径。 */
    fun path(instance: DesktopInstance): String = "/${instance.instanceKey}/"

    /** 不映射宿主机端口，网页由统一入口转发，见 [DesktopEntry]。 */
    fun gateway(instance: DesktopInstance, gatewayImage: String): ContainerSpec {
        val files = buildList {
            add(ContainerFile(CONFIG_PATH, singBoxConfig(instance), 0b110_000_000))
            if (!instance.hostAccess) add(ContainerFile(GUARD_PATH, GUARD_RULES, 0b110_000_000))
        }
        // 桌面与网关共用 /etc/resolv.conf。指向公网 DNS 后查询会进入 TUN，由 sing-box 走加密 DNS，不经过宿主机。
        val script = buildString {
            append("printf 'nameserver 1.1.1.1\\nnameserver 8.8.8.8\\n' > /etc/resolv.conf; ")
            if (!instance.hostAccess) append("nft -f $GUARD_PATH; ")
            append("exec sing-box run -c $CONFIG_PATH")
        }
        return ContainerSpec(
            name = "deskberth-${instance.instanceKey}-gateway",
            image = gatewayImage,
            hostname = instance.hostname,
            entrypoint = listOf("/bin/sh", "-ec", script),
            labels = labels(instance, ROLE_GATEWAY) + ("deskberth.desktop.scope" to "lan") + (LABEL_SUBSCRIBED to "true"),
            networkMode = networkName(instance),
            // 这个别名和上面的 scope 标签以前用来区分「局域网」和「仅本机」，现在没有用处。去掉的话，已有的桌面都会提示需要重启
            aliases = listOf("deskberth-${instance.instanceKey}-lan"),
            capAdd = listOf("NET_ADMIN"),
            devices = listOf("/dev/net/tun"),
            extraHosts = listOf("host.docker.internal:host-gateway"),
            health = HealthSpec(listOf("CMD", "test", "-d", "/sys/class/net/tun0"), Duration.ofSeconds(3), Duration.ofSeconds(2), 20),
            files = files,
        )
    }

    /** 订阅代理。只在桌面自己的网络里提供服务，没有任何额外能力；选定的节点不在配置里，换节点不用重建。 */
    fun proxy(instance: DesktopInstance, proxyImage: String): ContainerSpec = ContainerSpec(
        name = proxyName(instance),
        image = proxyImage,
        labels = labels(instance, ROLE_PROXY),
        networkMode = networkName(instance),
        health = HealthSpec(listOf("CMD", "nc", "-z", "127.0.0.1", "$PROXY_PORT"), Duration.ofSeconds(3), Duration.ofSeconds(2), 20),
        files = listOf(ContainerFile(MIHOMO_CONFIG_PATH, mihomoConfig(instance.subscriptionUrl.orEmpty(), PROXY_PORT), 0b110_000_000)),
    )

    private fun proxyName(instance: DesktopInstance) = "deskberth-${instance.instanceKey}-proxy"

    /** 保存之前试读订阅的临时容器：不提供代理，读完就删除。 */
    fun probe(url: String, proxyImage: String): ContainerSpec = ContainerSpec(
        name = "deskberth-subscription-${DesktopRules.randomKey()}",
        image = proxyImage,
        labels = mapOf(LABEL_PROBE to "true"),
        networkMode = "bridge",
        files = listOf(ContainerFile(MIHOMO_CONFIG_PATH, mihomoConfig(url, null), 0b110_000_000)),
    )

    /** [maskDmi] 为 true 时用内存盘盖住宿主机的硬件信息目录，由桌面镜像写入随机生成的机型。 */
    fun desktop(instance: DesktopInstance, desktopImage: String, gatewayId: String, maskDmi: Boolean): ContainerSpec = ContainerSpec(
        name = "deskberth-${instance.instanceKey}-desktop",
        image = desktopImage,
        env = desktopEnv(instance),
        labels = labels(instance, ROLE_DESKTOP),
        networkMode = "container:$gatewayId",
        mounts = listOf(MountSpec(instance.dataVolume, MountTarget.HOME)),
        tmpfs = if (maskDmi) mapOf(DMI_DIRECTORY to "size=1m,mode=0755") else emptyMap(),
        shmBytes = 2L shl 30,
        memoryBytes = instance.memoryMb.toLong() shl 20,
        nanoCpus = instance.cpuLimit?.multiply(BigDecimal(1_000_000_000))?.toLong(),
        securityOpts = listOf("seccomp=$seccomp"),
        health = HealthSpec(
            listOf("CMD", "pgrep", "-x", "plasmashell|xfce4-session"),
            Duration.ofSeconds(5), Duration.ofSeconds(3), 5, Duration.ofSeconds(180),
        ),
        files = buildList {
            instance.keyringPassword?.takeIf { it.isNotEmpty() }?.let { add(ContainerFile(KEYRING_PATH, it, 0b100_100_100)) }
            DesktopRules.hardwareConfig(instance)?.let { add(ContainerFile(HARDWARE_PATH, it, 0b100_100_100)) }
        },
    )

    /**
     * 连接虚拟网络的容器，只在桌面加入了网络时创建。它和桌面共用网关 [gatewayId] 的网络，所以桌面里多出一块网卡 zt0，
     * 和网络里的设备直接互通，不需要转发。密钥在它自己的文件系统里，桌面里的程序读不到。
     */
    fun network(instance: DesktopInstance, image: String, gatewayId: String): ContainerSpec {
        val identity = instance.networkIdentity.orEmpty()
        val spec = ContainerSpec(
            name = "deskberth-${instance.instanceKey}-network",
            image = image,
            entrypoint = listOf("/bin/sh", "-ec", NETWORK_SCRIPT),
            labels = labels(instance, ROLE_NETWORK),
            networkMode = "container:$gatewayId",
            capAdd = listOf("NET_ADMIN"),
            devices = listOf("/dev/net/tun"),
            health = HealthSpec(
                listOf("CMD-SHELL", "zerotier-cli listnetworks | grep -q ' OK '"),
                Duration.ofSeconds(5), Duration.ofSeconds(3), 6, Duration.ofSeconds(60),
            ),
            files = listOf(
                ContainerFile("$ZEROTIER_HOME/identity.secret", identity, 0b110_000_000),
                ContainerFile("$ZEROTIER_HOME/identity.public", identity.substringBeforeLast(':')),
                // 有这个文件就会自动加入；只接受分配的地址，不让网络改动默认路由和 DNS
                ContainerFile("$ZEROTIER_HOME/networks.d/${instance.networkId}.conf", ""),
                ContainerFile("$ZEROTIER_HOME/networks.d/${instance.networkId}.local.conf", "allowManaged=1\nallowGlobal=0\nallowDefault=0\nallowDNS=0\n"),
                ContainerFile("$ZEROTIER_HOME/devicemap", "${instance.networkId}=zt0\n"),
                // 固定两个端口，NETWORK_SCRIPT 据此认出它自己的连接
                ContainerFile("$ZEROTIER_HOME/local.conf", """{"settings":{"primaryPort":9993,"secondaryPort":9994,"portMappingEnabled":false,"softwareUpdate":"disable"}}"""),
            ),
        )
        return spec.copy(labels = spec.labels + (LABEL_HASH to digest(spec.toString())))
    }

    private fun desktopEnv(instance: DesktopInstance): Map<String, String> = linkedMapOf(
        "CUSTOM_USER" to instance.loginUser,
        "PASSWORD" to instance.loginPassword,
        "SELKIES_ENABLE_BASIC_AUTH" to "true",
        "SUBFOLDER" to path(instance),
        // 空值表示只接受同一地址打开的网页
        "SELKIES_ALLOWED_ORIGINS" to instance.allowedOrigins.orEmpty(),
        "SELKIES_COMMAND_ENABLED" to "false",
        "PUID" to "1000",
        "PGID" to "1000",
        "TZ" to instance.timezone,
        "LANG" to "en_US.UTF-8",
        "LC_ALL" to "en_US.UTF-8",
        "LANGUAGE" to "en_US:en",
        "SELKIES_USE_CSS_SCALING" to "false",
        "SELKIES_SCALING_DPI" to "96",
        "GDK_SCALE" to instance.scale.toString(),
        "QT_SCALE_FACTOR" to instance.scale.toString(),
        "SELKIES_USE_BROWSER_CURSORS" to "true",
        "SELKIES_ENCODER" to "h264enc,jpeg",
        "SELKIES_VIDEO_CRF" to "20,5-50",
        "SELKIES_VIDEO_PAINTOVER_CRF" to "12,5-50",
        "SELKIES_VIDEO_FULLCOLOR" to "true",
        "SELKIES_JPEG_QUALITY" to "92,1-100",
        "SELKIES_PAINT_OVER_JPEG_QUALITY" to "100,1-100",
        "SELKIES_CPU_ENCODE_THREADING" to "true",
        "SELKIES_FRAMERATE" to "60,8-120",
        "SELKIES_MAC_CMD_AS_CTRL" to "true",
        "SELKIES_MICROPHONE_ON_START" to if (instance.microphone) "demand" else "false",
        "SELKIES_WEBCAM_ON_START" to if (instance.webcam) "demand" else "false",
        "TITLE" to instance.pageTitle,
    ).apply {
        if (instance.hardwareKey != null) {
            put("DESKBERTH_HARDWARE_FILE", HARDWARE_PATH)
            put("DESKBERTH_HARDWARE_ROOT", "/run/deskberth-hardware")
        }
    }

    /**
     * sing-box 配置，结构与 `proxy/sing-box.json.example` 相同，出站换成订阅代理。
     * 改动会让所有桌面都提示需要重启，[fingerprint] 的测试据此把关。
     */
    fun singBoxConfig(instance: DesktopInstance): String {
        val outbound = linkedMapOf<String, Any?>(
            "type" to "socks",
            "tag" to UPSTREAM,
            "server" to proxyName(instance),
            "server_port" to PROXY_PORT,
            "version" to "5",
            // 代理容器重启后可能换 IP，每次都重新查询
            "domain_resolver" to mapOf("server" to DOCKER_DNS, "disable_cache" to true),
        )
        val config = linkedMapOf(
            "log" to mapOf("level" to "warn", "timestamp" to true),
            "dns" to linkedMapOf(
                "servers" to listOf(
                    linkedMapOf("tag" to "remote", "type" to "https", "server" to "1.1.1.1", "detour" to UPSTREAM),
                    mapOf("tag" to "local", "type" to "local"),
                    // 只有 Docker 自带的 DNS 认识容器名
                    linkedMapOf("tag" to DOCKER_DNS, "type" to "udp", "server" to "127.0.0.11", "bind_interface" to "lo"),
                ),
                "rules" to listOf(mapOf("domain" to listOf("host.docker.internal"), "server" to "local")),
                "final" to "remote",
                "strategy" to "ipv4_only",
                "optimistic" to mapOf("enabled" to true, "timeout" to "1h"),
            ),
            "inbounds" to listOf(
                linkedMapOf(
                    "type" to "tun",
                    "tag" to "tun-in",
                    "interface_name" to "tun0",
                    "address" to listOf("10.213.0.1/30"),
                    "auto_route" to true,
                    "strict_route" to true,
                    "stack" to "gvisor",
                    "route_exclude_address" to listOf("127.0.0.0/8", "172.16.0.0/12", "192.168.65.0/24"),
                )
            ),
            "outbounds" to listOfNotNull(outbound, mapOf("type" to "direct", "tag" to LAN).takeIf { instance.hostAccess }),
            "route" to linkedMapOf(
                "auto_detect_interface" to true,
                "default_mark" to GATEWAY_MARK,
                "default_domain_resolver" to "local",
                "rules" to buildList {
                    add(mapOf("action" to "sniff"))
                    add(mapOf("protocol" to "dns", "action" to "hijack-dns"))
                    // 与 nft 规则配合，一起拦截局域网地址
                    if (!instance.hostAccess) add(mapOf("ip_is_private" to true, "action" to "reject"))
                    // 节点在公网上，到不了局域网，由网关直接连接
                    else add(mapOf("ip_is_private" to true, "outbound" to LAN))
                },
                "final" to UPSTREAM,
            ),
        )
        return objectMapper.writeValueAsString(config)
    }

    /**
     * mihomo 配置。只采用订阅里的节点，不采用它的规则和端口；没有节点可用时一律拒绝，不会改走直连。
     * 选定的节点从订阅里消失后，mihomo 改用组里的第一个，所以把 [BLOCKED_NODE] 放在最前：宁可断网，也不悄悄换成别的节点。
     * [port] 为代理端口，为空表示不提供代理。日志关闭：下载失败时它会写出完整的订阅链接。
     */
    fun mihomoConfig(url: String, port: Int?): String {
        val config = linkedMapOf(
            "mode" to "rule",
            "log-level" to "silent",
            "ipv6" to false,
            "mixed-port" to (port ?: 0),
            "allow-lan" to (port != null),
            "external-controller" to "127.0.0.1:$PROXY_API_PORT",
            "profile" to mapOf("store-selected" to true),
            "dns" to linkedMapOf(
                "enable" to true, "ipv6" to false, "enhanced-mode" to "redir-host", "nameserver" to NODE_DNS, "proxy-server-nameserver" to NODE_DNS,
            ),
            "proxy-providers" to mapOf(
                SUBSCRIPTION to linkedMapOf(
                    "type" to "http",
                    "url" to url,
                    // 就是 [SUBSCRIPTION_PATH]；写法不能改，否则升级后使用订阅的桌面都会提示需要重启
                    "path" to "./subscription.yaml",
                    "proxy" to "DIRECT",
                    "interval" to Duration.ofHours(12).toSeconds(),
                    "size-limit" to MAX_SUBSCRIPTION,
                    "exclude-type" to "direct|compatible|pass|pass-rule|reject|reject-drop|dns|rematch",
                    "exclude-filter" to "^($NODE_GROUP|$AUTO_GROUP|$BLOCKED_NODE)$",
                    "health-check" to linkedMapOf(
                        "enable" to true, "url" to DELAY_URL, "expected-status" to 204, "timeout" to 5000, "interval" to 600, "lazy" to false,
                    ),
                )
            ),
            "proxy-groups" to listOf(
                linkedMapOf(
                    "name" to NODE_GROUP, "type" to "select", "proxies" to listOf(BLOCKED_NODE, AUTO_GROUP), "use" to listOf(SUBSCRIPTION), "empty-fallback" to BLOCKED_NODE,
                ),
                linkedMapOf(
                    "name" to AUTO_GROUP, "type" to "url-test", "use" to listOf(SUBSCRIPTION), "url" to DELAY_URL, "expected-status" to 204,
                    "interval" to 600, "tolerance" to 75, "empty-fallback" to BLOCKED_NODE,
                ),
            ),
            // 节点不支持 UDP 时，mihomo 会跳过第一条规则；没有第二条就改走直连，暴露宿主机的出口
            "rules" to listOf("MATCH,$NODE_GROUP", "MATCH,$BLOCKED_NODE"),
        )
        return objectMapper.writeValueAsString(config)
    }

    /** [mihomoConfig] 生成的配置 [config] 里的订阅链接。 */
    fun linkOf(config: String): String = objectMapper.readTree(config).path("proxy-providers").path(SUBSCRIPTION).path("url").asText()

    /**
     * 把 [mihomoConfig] 生成的配置里的地址对照表换成 [hosts]，为空时去掉。
     * mihomo 查询节点的域名时不看 hosts，只有它自己的 DNS 才看，所以有对照表时让节点的域名都经过它自己查询。
     */
    fun withHosts(config: String, hosts: Map<String, Any>): String {
        val root = objectMapper.readTree(config) as ObjectNode
        val dns = root["dns"] as ObjectNode
        root.remove("hosts")
        dns.remove("listen")
        dns.set<ObjectNode>("proxy-server-nameserver", objectMapper.valueToTree(if (hosts.isEmpty()) NODE_DNS else listOf("udp://$LOCAL_DNS")))
        if (hosts.isNotEmpty()) {
            dns.put("listen", LOCAL_DNS)
            root.set<ObjectNode>("hosts", objectMapper.valueToTree(hosts))
        }
        return objectMapper.writeValueAsString(root)
    }

    /** 影响容器的全部配置的摘要：与容器创建时记录的不同，说明需要重建容器才能生效。 */
    fun fingerprint(instance: DesktopInstance, desktopImage: String, gatewayImage: String, proxyImage: String): String {
        val specs = listOf(gateway(instance, gatewayImage), desktop(instance, desktopImage, "gateway", maskDmi = false), proxy(instance, proxyImage))
        return digest(specs.toString())
    }

    private fun digest(text: String): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))

    companion object {
        private const val UPSTREAM = "upstream-proxy"
        private const val LAN = "lan"
        private const val DOCKER_DNS = "docker"

        /**
         * 让桌面直接使用 zt0。网关的规则不用改，这里只为两种流量开路，其余照旧经过节点：
         * 发往虚拟网络的，以及 ZeroTier 自己的连接（经过节点的话，设备之间无法直连）。
         * 办法是打上网关自己用的标记 [GATEWAY_MARK]，并在 sing-box 的路由规则（9000 起）之前查主路由表。
         * ZeroTier 的连接按端口和 root 用户辨认，桌面用户冒充不了；网络里的设备不能借道桌面访问别处。
         * 停止时撤销，退出虚拟网络后不留下任何改动。
         */
        private val NETWORK_SCRIPT = """
            fw=iptables
            ${'$'}fw -w -t mangle -S >/dev/null 2>&1 || fw=iptables-legacy
            undo() {
              ${'$'}fw -w -t mangle -D OUTPUT -j VIRTUAL 2>/dev/null || :
              ${'$'}fw -w -t mangle -F VIRTUAL 2>/dev/null || :
              ${'$'}fw -w -t mangle -X VIRTUAL 2>/dev/null || :
              ${'$'}fw -w -D FORWARD -i zt0 -j DROP 2>/dev/null || :
              ${'$'}fw -w -D FORWARD -o zt0 -j DROP 2>/dev/null || :
              ip rule del pref 8900 2>/dev/null || :
              ip rule del pref 8901 2>/dev/null || :
            }
            undo
            ${'$'}fw -w -t mangle -N VIRTUAL
            ${'$'}fw -w -t mangle -A VIRTUAL -o zt0 -j MARK --set-mark $GATEWAY_MARK
            ${'$'}fw -w -t mangle -A VIRTUAL -p udp -m multiport --sports 9993,9994 -m owner --uid-owner 0 -j MARK --set-mark $GATEWAY_MARK
            ${'$'}fw -w -t mangle -A OUTPUT -j VIRTUAL
            ${'$'}fw -w -I FORWARD -i zt0 -j DROP
            ${'$'}fw -w -I FORWARD -o zt0 -j DROP
            ip rule add pref 8900 lookup main suppress_prefixlength 0
            ip rule add pref 8901 fwmark $GATEWAY_MARK lookup main
            trap 'kill "${'$'}pid" 2>/dev/null; wait "${'$'}pid" 2>/dev/null; undo; exit 0' TERM INT
            zerotier-one -U &
            pid=${'$'}!
            wait "${'$'}pid"
        """.trimIndent()

        /** 除 sing-box 自己（带标记）和网页访问的回包外，桌面不能绕过 TUN 直接访问宿主机或相邻网络。 */
        private val GUARD_RULES = """
            table inet guard {
              chain output {
                type filter hook output priority 0; policy accept;
                ct state established,related accept
                oifname { "lo", "tun0" } accept
                meta mark $GATEWAY_MARK accept
                drop
              }
            }
        """.trimIndent() + "\n"
    }
}

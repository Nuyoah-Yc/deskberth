package com.scaffold.admin

import com.scaffold.modules.desktop.engine.ContainerSnapshot
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration

/** 虚拟网络：控制器是真实的 ZeroTier 容器，桌面的容器由 [FakeContainerEngine] 模拟。 */
@SpringBootTest(classes = [ScaffoldAdminApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class VirtualNetworkApiTest {

    @Autowired
    private lateinit var restTemplate: TestRestTemplate

    @Autowired
    private lateinit var jdbcTemplate: JdbcTemplate

    @Autowired
    private lateinit var engine: FakeContainerEngine

    private val admin: HttpHeaders by lazy { bearerHeaders(TestAuthClient.login(restTemplate, "admin", "admin123")) }

    @BeforeEach
    @AfterEach
    fun cleanup() {
        engine.reset()
        jdbcTemplate.update("DELETE FROM desktop_instance")
        networks().forEach { ok(HttpMethod.DELETE, "/api/networks/${it["id"]}") }
        jdbcTemplate.update("DELETE FROM sys_user_role WHERE user_id IN (SELECT id FROM sys_user WHERE username LIKE 'vnet_%')")
        jdbcTemplate.update("DELETE FROM sys_role_menu WHERE role_id IN (SELECT id FROM sys_role WHERE role_code LIKE 'vnet_%')")
        jdbcTemplate.update("DELETE FROM sys_role WHERE role_code LIKE 'vnet_%'")
        jdbcTemplate.update("DELETE FROM sys_user WHERE username LIKE 'vnet_%'")
    }

    // ── 网络 ──

    @Test
    fun networksAreCreatedRenamedAndRemoved() {
        val home = createNetwork("name" to " 家里 ", "subnet" to "10.66.7.9/24")
        createNetwork("name" to "自动网段")

        val (first, second) = networks()
        assertThat(first).containsEntry("id", home).containsEntry("name", "家里").containsEntry("subnet", "10.66.7.0/24")
            .containsEntry("approval", true).containsEntry("devices", 0).containsEntry("pending", 0).containsEntry("desktops", 0)
        assertThat(first["createdAt"] as String).matches("\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d")
        assertThat(second["subnet"] as String).matches("10\\.\\d+\\.\\d+\\.0/24").isNotEqualTo("10.66.7.0/24")
        val service = overview()["service"] as Map<*, *>
        assertThat(service["available"]).isEqualTo(true)
        assertThat(service["version"]).isEqualTo("1.16.2")

        ok(HttpMethod.PUT, "/api/networks/$home", mapOf("name" to "公司", "approval" to false))
        assertThat(networks().first()).containsEntry("name", "公司").containsEntry("approval", false).containsEntry("subnet", "10.66.7.0/24")
        ok(HttpMethod.PUT, "/api/networks/$home", mapOf("subnet" to "10.66.7.0/24"))
        rejected(HttpMethod.PUT, "/api/networks/$home", mapOf("subnet" to "10.66.8.0/24"), "不能修改")

        ok(HttpMethod.DELETE, "/api/networks/$home")
        assertThat(networks().map { it["name"] }).containsExactly("自动网段")
        rejected(HttpMethod.DELETE, "/api/networks/$home", null, "不存在")
        rejected(HttpMethod.GET, "/api/networks/status/devices", null, "不存在")
    }

    @Test
    fun unusableSubnetsAreRejected() {
        createNetwork("name" to "已有", "subnet" to "10.66.0.0/16")
        for ((subnet, message) in listOf(
            "10.66.0.0" to "格式", "10.70.0.0/8" to "/16", "10.70.0.0/30" to "/28", "172.20.0.0/24" to "Docker", "8.8.8.0/24" to "10.0.0.0/8", "10.66.200.0/24" to "重叠",
        )) rejected(HttpMethod.POST, "/api/networks", mapOf("name" to subnet, "subnet" to subnet), message)
        rejected(HttpMethod.POST, "/api/networks", mapOf("name" to " "), "名称")
        rejected(HttpMethod.POST, "/api/networks", mapOf("name" to "长".repeat(51)), "50")
        assertThat(networks()).hasSize(1)
    }

    // ── 设备 ──

    @Test
    fun devicesAreApprovedNamedAndRemoved() {
        val id = createNetwork("name" to "设备", "subnet" to "10.66.7.0/24")
        val laptop = "0123456789"
        val phone = "abcdef0123"
        // 只写名称相当于还没有批准
        save(id, laptop, "name" to "笔记本")
        save(id, phone.uppercase(), "name" to "手机", "approved" to true, "ip" to "10.66.7.50")

        assertThat(networks().single()).containsEntry("devices", 1).containsEntry("pending", 1)
        assertThat(devices(id).map { it["id"] }).containsExactly(laptop, phone)
        assertThat(devices(id).last()).containsEntry("name", "手机").containsEntry("approved", true).containsEntry("ip", "10.66.7.50")
            .containsEntry("online", false).containsEntry("desktopId", null)
        assertThat(devices(id, "state=pending").map { it["id"] }).containsExactly(laptop)
        assertThat(devices(id, "keyword=7.50").map { it["id"] }).containsExactly(phone)
        assertThat(devices(id, "pageSize=1&pageNum=2").map { it["id"] }).containsExactly(phone)

        for (ip in listOf("10.66.7.0", "10.66.7.255", "10.66.8.1", "abc")) rejected(HttpMethod.PUT, device(id, laptop), mapOf("ip" to ip), "10.66.7.0/24")
        rejected(HttpMethod.PUT, device(id, laptop), mapOf("ip" to "10.66.7.50"), "手机")
        rejected(HttpMethod.PUT, device(id, "xyz"), mapOf("approved" to true), "设备 ID")

        save(id, laptop, "approved" to true)
        save(id, phone, "approved" to false, "ip" to "")
        val byId = devices(id).associateBy { it["id"] }
        assertThat(byId.getValue(laptop)).containsEntry("approved", true).containsEntry("name", "笔记本")
        assertThat(byId.getValue(phone)).containsEntry("approved", false).containsEntry("ip", null)

        ok(HttpMethod.DELETE, device(id, phone))
        assertThat(devices(id).map { it["id"] }).containsExactly(laptop)
    }

    // ── 专属网络 ──

    /** 新建桌面时自动建一个专属网络，菜单里能看到，桌面删除时一起删除。 */
    @Test
    fun newDesktopGetsItsOwnNetwork() {
        val desktop = createDesktop("name" to "设计组", "networkId" to "new", "start" to true)
        await(desktop, "running")
        val network = networks().single()
        assertThat(network).containsEntry("name", "设计组").containsEntry("approval", true).containsEntry("desktops", 1).containsEntry("ownerDesktop", "设计组")
        assertThat(row(desktop)).containsEntry("networkId", network["id"]).containsEntry("ownNetwork", true)
        assertThat(row(desktop)["networkIp"] as String).isEqualTo((network["subnet"] as String).replace(".0/24", ".1"))
        assertThat(sidecar()!!.running).isTrue()

        val other = createDesktop("name" to "第二台", "networkId" to "new")
        assertThat(networks().map { it["name"] }).containsExactly("设计组", "第二台")
        assertThat(networks().map { it["subnet"] }).doesNotHaveDuplicates()

        // 改名时跟着改；管理员另外起过的名字不动
        update(desktop, "name" to "新名称")
        assertThat(networks().first()).containsEntry("name", "新名称").containsEntry("ownerDesktop", "新名称")
        ok(HttpMethod.PUT, "/api/networks/${network["id"]}", mapOf("name" to "自己起的"))
        update(desktop, "name" to "又改名")
        assertThat(networks().first()).containsEntry("name", "自己起的")

        // 再选一次「新建」不会重复建
        update(desktop, "networkId" to "new")
        assertThat(networks()).hasSize(2)

        ok(HttpMethod.DELETE, "/api/desktop/instances/$desktop")
        awaitUntil { networks().map { it["name"] } == listOf("第二台") }
        assertThat(row(other)).containsEntry("ownNetwork", true)
    }

    /** 换走或退出后删除专属网络；还有别的桌面在用时保留。手动建的网络从不自动删除。 */
    @Test
    fun ownNetworkIsRemovedOnlyWhenNobodyUsesIt() {
        val manual = createNetwork("name" to "手动建的")
        val first = createDesktop("name" to "甲", "networkId" to "new")
        val own = row(first)["networkId"] as String
        val second = createDesktop("name" to "乙", "networkId" to own)
        assertThat(row(second)).containsEntry("ownNetwork", false)

        update(first, "networkId" to manual)
        assertThat(networks().map { it["id"] }).describedAs("乙还在用").containsExactlyInAnyOrder(manual, own)
        assertThat(row(first)).containsEntry("ownNetwork", false).containsEntry("networkId", manual)

        update(first, "networkId" to "new")
        val replaced = row(first)["networkId"] as String
        assertThat(replaced).isNotEqualTo(own)
        update(first, "networkId" to "")
        assertThat(networks().map { it["id"] }).containsExactlyInAnyOrder(manual, own)
        assertThat(row(first)).containsEntry("networkId", null).containsEntry("ownNetwork", false)

        // 名称重复，桌面没有建成，不能留下没人用的网络
        rejected(HttpMethod.POST, "/api/desktop/instances", mapOf("name" to "甲", "remark" to "重名", "subscriptionUrl" to "https://sub.example.com/a", "networkId" to "new"), "名称已存在")
        assertThat(networks()).hasSize(2)
    }

    /** 加入别人桌面的专属网络就能连到那台桌面，所以数据权限范围之外的看不到，也不能加入。 */
    @Test
    fun ownNetworksOfOthersCannotBeJoined() {
        val foreign = createDesktop("name" to "管理员的", "networkId" to "new")
        val shared = createNetwork("name" to "共用")
        val id = row(foreign)["networkId"] as String
        val editor = login("desktop:instance:list", "desktop:instance:add", dataScope = "SELF")

        assertThat(mapList(options(editor)["networks"]).map { it["id"] }).containsExactly(shared)
        assertThat((options(editor)["defaults"] as Map<*, *>)["networkId"]).isEqualTo("new")
        fun create(name: String, network: String) =
            restTemplate.exchangeJson("/api/desktop/instances", HttpMethod.POST, mapOf("name" to name, "subscriptionUrl" to "https://sub.example.com/a", "networkId" to network), editor)
        assertThat(create("偷偷加入", id).body!!["message"] as String).contains("虚拟网络不存在")
        assertThat(create("加入共用", shared).statusCode).isEqualTo(HttpStatus.OK)
        assertThat(create("自己的", "new").statusCode).describedAs("新建专属网络不需要管理虚拟网络的权限").isEqualTo(HttpStatus.OK)
        assertThat(mapList(options()["networks"])).hasSize(3)
    }

    // ── 使用人批准设备 ──

    @Test
    fun peopleApproveDevicesForTheirOwnDesktop() {
        val (user, headers) = person()
        val desktop = createDesktop("name" to "分配的", "networkId" to "new", "userIds" to listOf(user))
        val network = row(desktop)["networkId"] as String
        val phone = "0123456789"
        fun mine(method: HttpMethod, path: String = "", body: Any? = null) = restTemplate.exchangeJson("/api/my/desktops/$desktop/devices$path", method, body, headers)
        fun list() = dataOf(mine(HttpMethod.GET).body)

        assertThat(list()).containsEntry("manageable", true).containsEntry("approval", true).containsEntry("devices", emptyList<Any>())
        // 不能凭空登记没有申请过的设备
        assertThat(mine(HttpMethod.PUT, "/$phone", mapOf("approved" to true)).body!!["message"]).isEqualTo("设备不存在，可能已被移除")

        save(network, phone, "approved" to false)
        assertThat(mapList(list()["devices"]).single()).containsEntry("id", phone).containsEntry("approved", false)
        // 批准时可以起名，但不能指定地址
        assertThat(mine(HttpMethod.PUT, "/$phone", mapOf("approved" to true, "name" to "我的手机", "ip" to "1.2.3.4")).statusCode).isEqualTo(HttpStatus.OK)
        assertThat(devices(network).single { it["id"] == phone }).containsEntry("approved", true).containsEntry("name", "我的手机").containsEntry("ip", null)
        val logged = jdbcTemplate.queryForList("SELECT module || action FROM sys_oper_log ORDER BY id DESC LIMIT 1", String::class.java).single()
        assertThat(logged).isEqualTo("我的桌面修改设备")

        // 桌面自己不在列表里，也不能动
        val member = devices(network).single { it["desktopId"] != null }["id"]
        assertThat(mapList(list()["devices"]).map { it["id"] }).containsExactly(phone)
        assertThat(mine(HttpMethod.DELETE, "/$member").statusCode).isEqualTo(HttpStatus.BAD_REQUEST)

        assertThat(mine(HttpMethod.PUT, "/$phone", mapOf("approved" to false)).statusCode).isEqualTo(HttpStatus.OK)
        assertThat(mapList(list()["devices"]).single()).containsEntry("approved", false)
        assertThat(mine(HttpMethod.DELETE, "/$phone").statusCode).isEqualTo(HttpStatus.OK)
        assertThat(mapList(list()["devices"])).isEmpty()

        // 不是使用人的不行，取消分配后也不行
        val (_, stranger) = person()
        assertThat(restTemplate.getJson("/api/my/desktops/$desktop/devices", stranger).body!!["message"]).isEqualTo("桌面不存在，或没有分配给你")
        update(desktop, "userIds" to emptyList<Long>())
        assertThat(mine(HttpMethod.GET).statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
    }

    /** 设备获准后能连接网络里的全部桌面，所以还有别人的桌面时，使用人不能批准。 */
    @Test
    fun sharedNetworksStayWithTheAdministrator() {
        val (user, headers) = person()
        val network = createNetwork("name" to "共用")
        val mine = createDesktop("name" to "我的", "networkId" to network, "userIds" to listOf(user))
        val other = createDesktop("name" to "别人的", "networkId" to network)
        save(network, "0123456789", "name" to "谁的手机")
        fun list() = dataOf(restTemplate.getJson("/api/my/desktops/$mine/devices", headers).body)
        fun approve() = restTemplate.exchangeJson("/api/my/desktops/$mine/devices/0123456789", HttpMethod.PUT, mapOf("approved" to true), headers)

        assertThat(list()).containsEntry("manageable", false).containsEntry("devices", emptyList<Any>())
        assertThat(approve().body!!["message"] as String).contains("别人的桌面", "管理员")
        assertThat(devices(network, "state=approved").map { it["desktopId"] }).doesNotContainNull()

        // 全部桌面都归他用时就可以
        update(other, "userIds" to listOf(user))
        assertThat(list()).containsEntry("manageable", true)
        assertThat(approve().statusCode).isEqualTo(HttpStatus.OK)

        update(mine, "networkId" to "")
        assertThat(restTemplate.getJson("/api/my/desktops/$mine/devices", headers).body!!["message"]).isEqualTo("这台桌面没有加入虚拟网络")
    }

    // ── 桌面 ──

    @Test
    fun desktopJoinsWhenItIsCreated() {
        val network = createNetwork("name" to "远程", "subnet" to "10.66.7.0/24")
        save(network, "0123456789", "approved" to true, "ip" to "10.66.7.1")
        assertThat(options()["networks"]).isEqualTo(listOf(mapOf("id" to network, "name" to "远程", "subnet" to "10.66.7.0/24")))
        assertThat((options()["defaults"] as Map<*, *>)["networkId"]).describedAs("默认新建专属网络").isEqualTo("new")

        val desktop = createDesktop("name" to "设计组", "networkId" to network, "start" to true)
        await(desktop, "running")

        // 跳过已经被占用的地址
        assertThat(row(desktop)).containsEntry("networkId", network).containsEntry("networkIp", "10.66.7.2")
        assertThat(row(desktop).keys).noneMatch { "identity" in it.lowercase() }
        val key = row(desktop)["instanceKey"]
        assertThat(runtime(desktop)["network"])
            .isEqualTo(mapOf("id" to network, "ip" to "10.66.7.2", "port" to 3001, "path" to "/$key/", "state" to "connected"))
        assertThat(roles()).containsExactlyInAnyOrder("gateway", "desktop", "proxy", "network")
        assertThat(runtime(desktop)["pendingRestart"]).isEqualTo(false)

        val member = devices(network).first()
        assertThat(member).containsEntry("name", "设计组").containsEntry("ip", "10.66.7.2").containsEntry("approved", true)
        assertThat((member["desktopId"] as Number).toLong()).isEqualTo(desktop)
        val files = engine.specs.getValue(sidecar()!!.id).files.associate { it.path.substringAfterLast('/') to it.content }
        assertThat(files.getValue("identity.secret")).startsWith("${member["id"]}:0:")
        assertThat(files).containsKey("$network.conf")
        assertThat(networks().single()).containsEntry("desktops", 1).containsEntry("devices", 1)

        rejected(HttpMethod.PUT, device(network, member["id"]), mapOf("approved" to false), "设计组")
        rejected(HttpMethod.DELETE, device(network, member["id"]), null, "设计组")
        rejected(HttpMethod.DELETE, "/api/networks/$network", null, "设计组")

        operate(desktop, "stop")
        await(desktop, "stopped")
        assertThat(sidecar()!!.running).isFalse()
        assertThat((runtime(desktop)["network"] as Map<*, *>)["state"]).isEqualTo("off")

        ok(HttpMethod.DELETE, "/api/desktop/instances/$desktop")
        awaitUntil { jdbcTemplate.queryForObject("SELECT deleted FROM desktop_instance WHERE id = ?", Int::class.java, desktop) == 1 }
        assertThat(managed()).isEmpty()
        assertThat(devices(network).map { it["id"] }).containsExactly("0123456789")
    }

    /** 换网络、退出和重新加入都立即生效，桌面的容器不动。 */
    @Test
    fun runningDesktopSwitchesNetworksWithoutRestarting() {
        val first = createNetwork("name" to "一", "subnet" to "10.66.7.0/24")
        val second = createNetwork("name" to "二", "subnet" to "10.66.8.0/24")
        val desktop = createDesktop("name" to "切换", "start" to true)
        await(desktop, "running")
        assertThat(runtime(desktop)["network"]).isNull()
        assertThat(roles()).containsExactlyInAnyOrder("gateway", "desktop", "proxy")
        val kept = managed().map { it.id to it.startedAt }

        assertThat(update(desktop, "networkId" to first)).isFalse()
        awaitUntil { sidecar()?.running == true }
        val member = devices(first).single()["id"]
        val old = sidecar()!!.id

        update(desktop, "networkId" to second)
        awaitUntil { sidecar().let { it != null && it.id != old && it.running } }
        assertThat(devices(first)).isEmpty()
        assertThat(devices(second).single()).containsEntry("id", member).containsEntry("ip", "10.66.8.1")

        // 只改名称不影响虚拟网络，列表里显示新名称
        val current = sidecar()!!.id
        update(desktop, "name" to "新名称")
        assertThat(devices(second).single()).containsEntry("name", "新名称")
        assertThat(sidecar()!!.id).isEqualTo(current)

        update(desktop, "networkId" to "")
        awaitUntil { sidecar() == null }
        assertThat(devices(second)).isEmpty()
        assertThat(row(desktop)).containsEntry("networkId", null).containsEntry("networkIp", null)

        update(desktop, "networkId" to first)
        awaitUntil { sidecar()?.running == true }
        assertThat(devices(first).single()["id"]).isEqualTo(member)
        assertThat(managed().filter { it.labels["deskberth.desktop.role"] != "network" }.map { it.id to it.startedAt }).containsExactlyInAnyOrderElementsOf(kept)
    }

    /** 桌面重启后网关换了新的网络，虚拟网卡要跟着重新接上，否则桌面里看不到它。 */
    @Test
    fun networkCardFollowsTheGateway() {
        val network = createNetwork("name" to "跟随网关")
        val desktop = createDesktop("name" to "跟随网关", "networkId" to network, "start" to true)
        await(desktop, "running")
        fun gateway() = managed().single { it.labels["deskberth.desktop.role"] == "gateway" }
        fun attached() = sidecar()?.let { it.running && it.networkMode == "container:${gateway().id}" && !it.startedAt!!.isBefore(gateway().startedAt) } == true
        assertThat(attached()).isTrue()
        val (first, started) = sidecar()!!.let { it.id to it.startedAt!! }

        operate(desktop, "restart")
        awaitUntil { runtime(desktop)["status"] == "running" && sidecar()!!.startedAt!!.isAfter(started) && attached() }
        assertThat(sidecar()!!.id).describedAs("网关没有重建，沿用原来的容器").isEqualTo(first)

        update(desktop, "memoryMb" to 4096)
        operate(desktop, "restart")
        awaitUntil { runtime(desktop)["status"] == "running" && sidecar().let { it != null && it.id != first } && attached() }
    }

    /** 容器被误删后自动补上；停着的桌面不会因此被启动。 */
    @Test
    fun missingContainerIsRestored() {
        val network = createNetwork("name" to "自愈")
        val desktop = createDesktop("name" to "自愈", "networkId" to network, "start" to true)
        await(desktop, "running")

        engine.remove(sidecar()!!.id)
        awaitUntil { sidecar()?.running == true }

        operate(desktop, "stop")
        await(desktop, "stopped")
        engine.remove(sidecar()!!.id)
        Thread.sleep(600)
        assertThat(sidecar()).isNull()
    }

    /** 虚拟网络的容器停不下来时，桌面和网关照样停止，页面说明原因。 */
    @Test
    fun stuckContainerDoesNotKeepTheDesktopRunning() {
        val network = createNetwork("name" to "停不下来")
        val desktop = createDesktop("name" to "停不下来", "networkId" to network, "start" to true)
        await(desktop, "running")

        engine.unstoppable = "-network"
        operate(desktop, "stop")
        awaitUntil { runtime(desktop)["error"] != null }
        assertThat(runtime(desktop)["error"] as String).contains("停止失败")
        assertThat(runtime(desktop)["status"]).isEqualTo("stopped")
        assertThat(managed().filter { it.running }.map { it.labels["deskberth.desktop.role"] }).containsExactly("network")

        engine.unstoppable = null
        operate(desktop, "stop")
        awaitUntil { !sidecar()!!.running }
    }

    /** 同时使用订阅和虚拟网络：四个容器一起启停，退出虚拟网络不影响正在使用的节点。 */
    @Test
    fun subscriptionAndVirtualNetworkWorkTogether() {
        val network = createNetwork("name" to "加上订阅")
        val desktop = createDesktop(
            "name" to "加上订阅", "networkId" to network, "proxyNode" to "日本 02", "start" to true,
        )
        await(desktop, "running")
        assertThat(roles()).containsExactlyInAnyOrder("gateway", "desktop", "proxy", "network")

        operate(desktop, "stop")
        await(desktop, "stopped")
        assertThat(managed()).hasSize(4).noneMatch { it.running }
        operate(desktop, "start")
        await(desktop, "running")
        assertThat(update(desktop, "networkId" to "")).isFalse()
        awaitUntil { sidecar() == null }
        assertThat(roles()).containsExactlyInAnyOrder("gateway", "desktop", "proxy")
        assertThat(dataOf(ok(HttpMethod.GET, "/api/desktop/instances/$desktop/subscription"))).containsEntry("current", "日本 02")
    }

    /** 虚拟网络服务没有启动时，除了加入和修改网络，桌面的其他功能照常。 */
    @Test
    fun desktopsWorkWithoutTheNetworkService() {
        val network = createNetwork("name" to "离线")
        val desktop = createDesktop("name" to "已加入", "networkId" to network)
        val hidden = Path.of("$ZEROTIER_TOKEN.hidden")
        Files.move(ZEROTIER_TOKEN, hidden, StandardCopyOption.REPLACE_EXISTING)
        try {
            val service = overview()["service"] as Map<*, *>
            assertThat(service["available"]).isEqualTo(false)
            assertThat(service["message"] as String).contains("zerotier")
            assertThat(networks()).isEmpty()
            assertThat(options()["networks"]).isNull()
            assertThat((options()["defaults"] as Map<*, *>)["networkId"]).isNull()
            rejected(HttpMethod.POST, "/api/desktop/instances", mapOf("name" to "加不进", "subscriptionUrl" to "https://sub.example.com/a", "networkId" to network), "zerotier")
            assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM desktop_instance", Int::class.java)).isEqualTo(1)

            createDesktop("name" to "不加入")
            operate(desktop, "start")
            await(desktop, "running")
            assertThat(sidecar()!!.running).isTrue()
            update(desktop, "networkId" to "")
            awaitUntil { sidecar() == null }
            ok(HttpMethod.DELETE, "/api/desktop/instances/$desktop")
            awaitUntil { jdbcTemplate.queryForObject("SELECT deleted FROM desktop_instance WHERE id = ?", Int::class.java, desktop) == 1 }
        } finally {
            Files.move(hidden, ZEROTIER_TOKEN, StandardCopyOption.REPLACE_EXISTING)
        }
        // 当时没能移除的设备留在网络里，名称还在，可以手动移除
        val left = devices(network).single()
        assertThat(left).containsEntry("name", "已加入").containsEntry("desktopId", null)
        ok(HttpMethod.DELETE, device(network, left["id"]))
    }

    @Test
    fun peopleSeeTheAddressOfTheirDesktops() {
        val network = createNetwork("name" to "使用人", "subnet" to "10.66.7.0/24")
        val name = "vnet_${System.nanoTime()}"
        val user = jdbcTemplate.queryForObject(
            "INSERT INTO sys_user (username, password, nickname, dept_id, status) SELECT ?, password, '使用人', 6, 1 FROM sys_user WHERE username = 'admin' RETURNING id",
            Long::class.java, name,
        )!!
        createDesktop("name" to "分配", "networkId" to network, "userIds" to listOf(user))

        val headers = bearerHeaders(TestAuthClient.login(restTemplate, name, "admin123"))
        val mine = mapList(dataOf(restTemplate.getJson("/api/my/desktops", headers).body)["desktops"]).single()
        @Suppress("UNCHECKED_CAST")
        assertThat(mine["network"] as JsonMap).containsEntry("id", network).containsEntry("ip", "10.66.7.1").containsEntry("state", "off")

        // 没有权限的人不能管理虚拟网络
        for ((method, path) in listOf(
            HttpMethod.GET to "", HttpMethod.POST to "", HttpMethod.PUT to "/$network", HttpMethod.DELETE to "/$network", HttpMethod.GET to "/$network/devices",
            HttpMethod.PUT to "/$network/devices/0123456789", HttpMethod.DELETE to "/$network/devices/0123456789",
        )) {
            val body = if (method == HttpMethod.POST || method == HttpMethod.PUT) emptyMap<String, Any>() else null
            assertThat(restTemplate.exchangeJson("/api/networks$path", method, body, headers).statusCode).describedAs("$method $path").isEqualTo(HttpStatus.FORBIDDEN)
        }
    }

    /** 硬件配置和虚拟网络互不影响：改一个不会丢掉另一个，硬件配置损坏时网络照常更换。 */
    @Test
    fun hardwareAndNetworkAreIndependent() {
        val first = createNetwork("name" to "硬件一", "subnet" to "10.66.7.0/24")
        val second = createNetwork("name" to "硬件二", "subnet" to "10.66.8.0/24")
        val desktop = createDesktop("name" to "两项都用", "hardwareKey" to "office", "networkId" to first, "start" to true)
        await(desktop, "running")
        assertThat(row(desktop)).containsEntry("hardwareKey", "office").containsEntry("networkId", first).containsEntry("networkIp", "10.66.7.1")
        val hardware = "/etc/deskberth/hardware.json"
        val withHardware = managed().filter { item -> engine.specs.getValue(item.id).files.any { it.path == hardware } }
        assertThat(withHardware.map { it.labels["deskberth.desktop.role"] }).containsExactly("desktop")

        // 换网络不用重启，改硬件配置要重启
        assertThat(update(desktop, "networkId" to second)).isFalse()
        awaitUntil { sidecar()?.let { item -> item.running && engine.specs.getValue(item.id).files.any { second in it.path } } == true }
        assertThat(row(desktop)).containsEntry("hardwareKey", "office").containsEntry("networkIp", "10.66.8.1")
        assertThat(update(desktop, "hardwareKey" to "")).isTrue()
        assertThat(row(desktop)).containsEntry("hardwareKey", null).containsEntry("networkId", second)
        assertThat(update(desktop, "hardwareKey" to "office")).isFalse()

        val value = jdbcTemplate.queryForObject("SELECT config_value FROM sys_config WHERE config_key = 'desktop.hardware.office'", String::class.java)
        jdbcTemplate.update("UPDATE sys_config SET config_value = 'invalid' WHERE config_key = 'desktop.hardware.office'")
        try {
            engine.remove(sidecar()!!.id)
            awaitUntil { sidecar()?.running == true }
            assertThat(runtime(desktop)["error"] as String).contains("desktop.hardware.office")
            assertThat((runtime(desktop)["network"] as Map<*, *>)["state"]).isEqualTo("connected")
        } finally {
            jdbcTemplate.update("UPDATE sys_config SET config_value = ? WHERE config_key = 'desktop.hardware.office'", value)
        }
    }

    /** 能看桌面列表、但不能新增和编辑桌面的人，看不到有哪些网络。 */
    @Test
    fun networksAreOfferedOnlyToThoseWhoConfigureDesktops() {
        val network = createNetwork("name" to "可选")
        val viewer = options(login("desktop:instance:list"))
        assertThat(viewer["networks"]).isNull()
        assertThat((viewer["defaults"] as Map<*, *>)["networkId"]).isNull()
        for (permission in listOf("desktop:instance:add", "desktop:instance:edit")) {
            val editor = options(login("desktop:instance:list", permission))
            assertThat(mapList(editor["networks"]).map { it["id"] }).describedAs(permission).containsExactly(network)
        }
    }

    // ── 辅助 ──

    /** 建一个没有任何角色的用户，返回主键和登录后的请求头。 */
    private fun person(): Pair<Long, HttpHeaders> {
        val name = "vnet_${System.nanoTime()}"
        val id = jdbcTemplate.queryForObject(
            "INSERT INTO sys_user (username, password, nickname, dept_id, status) SELECT ?, password, '使用人', 6, 1 FROM sys_user WHERE username = 'admin' RETURNING id", Long::class.java, name,
        )!!
        return id to bearerHeaders(TestAuthClient.login(restTemplate, name, "admin123"))
    }

    /** 建一个只有这些权限的用户并登录。 */
    private fun login(vararg permissions: String, dataScope: String = "DEPT"): HttpHeaders {
        val name = "vnet_${System.nanoTime()}"
        val user = jdbcTemplate.queryForObject(
            "INSERT INTO sys_user (username, password, nickname, dept_id, status) SELECT ?, password, '权限', 6, 1 FROM sys_user WHERE username = 'admin' RETURNING id", Long::class.java, name,
        )!!
        val role = jdbcTemplate.queryForObject("INSERT INTO sys_role (role_name, role_code, data_scope, sort, status) VALUES (?, ?, ?, 99, 1) RETURNING id", Long::class.java, name, name, dataScope)!!
        jdbcTemplate.update("INSERT INTO sys_user_role (user_id, role_id) VALUES (?, ?)", user, role)
        permissions.forEach { jdbcTemplate.update("INSERT INTO sys_role_menu (role_id, menu_id) SELECT ?, id FROM sys_menu WHERE permission = ?", role, it) }
        return bearerHeaders(TestAuthClient.login(restTemplate, name, "admin123"))
    }

    private fun ok(method: HttpMethod, path: String, body: Any? = null): JsonMap? {
        val response = restTemplate.exchangeJson(path, method, body, admin)
        assertThat(response.statusCode).describedAs("$method $path ${response.body}").isEqualTo(HttpStatus.OK)
        return response.body
    }

    private fun rejected(method: HttpMethod, path: String, body: Any?, message: String) {
        val response = restTemplate.exchangeJson(path, method, body, admin)
        assertThat(response.statusCode).describedAs("$method $path $body ${response.body}").isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(response.body!!["message"] as String).contains(message)
    }

    private fun overview(): JsonMap = dataOf(ok(HttpMethod.GET, "/api/networks"))
    private fun networks(): List<JsonMap> = mapList(overview()["networks"])
    private fun createNetwork(vararg fields: Pair<String, Any?>): String = dataOf(ok(HttpMethod.POST, "/api/networks", mapOf(*fields)))["id"] as String
    private fun device(network: String, id: Any?) = "/api/networks/$network/devices/$id"
    private fun devices(network: String, query: String = "pageSize=100"): List<JsonMap> = rowsOf(dataOf(ok(HttpMethod.GET, "/api/networks/$network/devices?$query")))
    private fun save(network: String, id: String, vararg fields: Pair<String, Any?>) = ok(HttpMethod.PUT, device(network, id), mapOf(*fields))

    private fun options(headers: HttpHeaders = admin): JsonMap = dataOf(restTemplate.getJson("/api/desktop/instances/options", headers).body)
    private fun createDesktop(vararg fields: Pair<String, Any?>): Long = idOf(ok(HttpMethod.POST, "/api/desktop/instances", mapOf("subscriptionUrl" to "https://sub.example.com/a") + fields))
    private fun update(id: Long, vararg fields: Pair<String, Any?>): Boolean = dataOf(ok(HttpMethod.PUT, "/api/desktop/instances/$id", mapOf(*fields)))["restartRequired"] as Boolean
    private fun operate(id: Long, action: String) = ok(HttpMethod.POST, "/api/desktop/instances/$id/$action", emptyMap<String, Any>())
    private fun row(id: Long): JsonMap = rowsOf(dataOf(ok(HttpMethod.GET, "/api/desktop/instances?pageSize=100"))).single { (it["id"] as Number).toLong() == id }
    private fun runtime(id: Long): JsonMap = mapList(dataOf(ok(HttpMethod.GET, "/api/desktop/runtime"))["instances"]).single { (it["id"] as Number).toLong() == id }
    private fun await(id: Long, status: String) = awaitUntil { runtime(id)["status"] == status }

    private fun managed(): List<ContainerSnapshot> = engine.list(mapOf("deskberth.desktop.key" to null))
    private fun roles() = managed().map { it.labels["deskberth.desktop.role"] }
    private fun sidecar(): ContainerSnapshot? = managed().singleOrNull { it.labels["deskberth.desktop.role"] == "network" }

    private fun awaitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (!condition()) {
            assertThat(System.nanoTime()).describedAs("等待超时").isLessThan(deadline)
            Thread.sleep(50)
        }
    }
}

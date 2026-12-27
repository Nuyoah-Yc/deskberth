package com.scaffold.modules.desktop.service

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.scaffold.common.exception.BusinessException
import com.scaffold.modules.desktop.domain.BLOCKED_NODE
import com.scaffold.modules.desktop.domain.SubscriptionView
import com.scaffold.modules.desktop.domain.nodeHosts
import com.scaffold.modules.desktop.domain.subscriptionEnded
import com.scaffold.modules.desktop.domain.subscriptionFailure
import com.scaffold.modules.desktop.domain.subscriptionNotice
import com.scaffold.modules.desktop.domain.subscriptionOf
import com.scaffold.modules.desktop.domain.subscriptionProblem
import com.scaffold.modules.desktop.domain.subscriptionStale
import com.scaffold.modules.desktop.engine.ContainerEngine
import com.scaffold.modules.desktop.engine.ContainerFile
import com.scaffold.modules.desktop.engine.EngineException
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 从代理容器里取出的订阅：[archive] 为原样的文件，带着下载时间；[url] 为它的链接。 */
class SavedSubscription(val url: String, val archive: ByteArray)

/**
 * 桌面的订阅：下载、解析、测速和连接节点都由代理容器里的 mihomo 完成，这里只负责查看状态和下达操作。
 * mihomo 的接口只监听容器自己的 127.0.0.1，后端也不在桌面的网络里，所以用在容器内执行命令的方式访问。
 */
@Component
class DesktopSubscriptions(
    private val engine: ContainerEngine,
    private val specs: DesktopSpecs,
    private val monitor: DesktopMonitor,
    @Value("\${scaffold.desktop.node-test-timeout:12s}") private val testTimeout: Duration,
) : DisposableBean {

    private val json = ObjectMapper()
    private val threads = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("desktop-subscription-", 0).factory())

    /** 每次试读都要启动一个容器，限制同时进行的数量。 */
    private val previews = Semaphore(MAX_PREVIEWS)

    /** 一个代理容器的情况，容器删除后由 [forget] 清除。 */
    private class ProxyState {
        /** 改动订阅文件和配置时持有。 */
        val lock = ReentrantLock()

        /** 最近核对过地址对照表的订阅内容，没有变化时不必重新解析。 */
        var digest: Int? = null

        /** 最近一次由后台下载订阅失败的原因；下载成功后清空。 */
        @Volatile
        var failure: String? = null

        /** 下次检查订阅有没有按时更新的时间。 */
        @Volatile
        var checkAt: Instant = Instant.EPOCH
    }

    private val states = ConcurrentHashMap<String, ProxyState>()

    private fun stateOf(container: String): ProxyState = states.computeIfAbsent(container) { ProxyState() }

    // ── 正在运行的桌面 ──

    /** [wanted] 为用户选定的节点，为空表示自动选择。 */
    fun read(container: String, wanted: String?): SubscriptionView {
        val selected = selected(container)
        val current = if (selected == AUTO_GROUP) get(container, "/proxies/$AUTO_GROUP").path("now").asText() else selected
        val view = subscriptionOf(provider(container), current.takeUnless { it.isEmpty() || it == BLOCKED_NODE })
        val failure = stateOf(container).failure
        val now = Instant.now()
        return view.copy(
            problem = subscriptionProblem(view, wanted, selected.takeUnless { it == AUTO_GROUP }, failure, now),
            notice = subscriptionNotice(view, failure, now),
        )
    }

    /** 订阅本身要不要用户处理：到期、流量用完，或者快到了，或者一直没能更新。与选了哪个节点、节点通不通无关。 */
    fun attention(container: String): String? {
        val view = subscriptionOf(provider(container))
        return subscriptionEnded(view, Instant.now()) ?: subscriptionNotice(view, stateOf(container).failure, Instant.now())
    }

    /**
     * mihomo 会自动更新订阅，失败了也会自己重试，但不说明原因。没有按时更新时在这里再下载一次，成功了最好，失败就记下原因。
     * 可以随时调用，没到时间什么也不做；返回原因是否有变化。
     */
    fun checkUpdates(container: String): Boolean {
        val state = stateOf(container)
        val now = Instant.now()
        if (now.isBefore(state.checkAt)) return false
        val view = subscriptionOf(provider(container))
        val before = state.failure
        if (!subscriptionStale(view, now)) {
            state.checkAt = now.plus(UPDATE_CHECK)
            state.failure = null
            return before != null
        }
        // 一个节点也没有时桌面正断着网，查得勤一些
        state.checkAt = now.plus(if (view.nodes.isEmpty()) UPDATE_CHECK else UPDATE_RETRY)
        try {
            download(container)
        } catch (ex: EngineException) {
            log.debug("订阅仍然没有更新成功：{}", ex.message)
        }
        return state.failure != before
    }

    /** 重新测试全部节点的延迟。一个新结果也没有等到时报错，不把上次的延迟当成这次的。 */
    fun test(container: String, wanted: String?): SubscriptionView {
        val untested = retest(container, testTimeout)
        val view = read(container, wanted)
        if (untested > 0 && untested >= view.nodes.size) throw EngineException("测速没有完成，请稍后再试")
        return view.copy(untested = untested)
    }

    /** 重新下载订阅；下载失败时继续使用原来的节点。[onDownloaded] 在下载成功后、测速之前执行，用来重新选定节点。 */
    fun refresh(container: String, wanted: String?, onDownloaded: () -> Unit): SubscriptionView {
        download(container)
        val reloaded = syncHosts(container)
        onDownloaded()
        if (reloaded) awaitFirstTests(container) else awaitTests(container, emptyMap(), testTimeout)
        return read(container, wanted)
    }

    /**
     * 有些机场的节点地址只是代号，要按订阅自带的 hosts 换成真正的服务器，而 mihomo 读取订阅时只取节点。
     * 把节点用得到的几条写进代理的配置并重新加载，选定的节点不变；返回是否有改动。
     * 订阅会自动更新，所以除了下载之后，定期检查时也要核对。
     */
    fun syncHosts(container: String): Boolean {
        val state = stateOf(container)
        state.lock.withLock {
            val subscription = engine.readFile(container, SUBSCRIPTION_PATH) ?: return false
            val digest = subscription.contentHashCode()
            if (state.digest == digest) return false
            val config = engine.readFile(container, MIHOMO_CONFIG_PATH)?.toString(Charsets.UTF_8) ?: return false
            val next = specs.withHosts(config, nodeHosts(subscription.toString(Charsets.UTF_8)))
            val changed = next != config && reload(container, next)
            state.digest = digest
            return changed
        }
    }

    /** 代理容器删除后不再需要的记录。 */
    fun forget(container: String) {
        states.remove(container)
    }

    // ── 保留和更换 ──

    /** 代理容器里已经下载好的订阅；还没有下载成功过，或者读不出来时为空。容器不需要在运行。 */
    fun saved(container: String): SavedSubscription? = try {
        engine.readFile(container, MIHOMO_CONFIG_PATH)?.toString(Charsets.UTF_8)?.let { config ->
            if (engine.readFile(container, SUBSCRIPTION_PATH) == null) null
            else SavedSubscription(specs.linkOf(config), engine.openArchive(container, SUBSCRIPTION_PATH).use { it.readAllBytes() })
        }
    } catch (ex: EngineException) {
        log.info("没能取出已经下载的订阅：{}", ex.message)
        null
    }

    /** 放进还没有启动的代理容器。mihomo 启动后直接使用这些节点，再自己去更新，机场暂时连不上也不会断网。 */
    fun restore(container: String, subscription: SavedSubscription) {
        try {
            engine.extractArchive(container, MIHOMO_HOME, subscription.archive.inputStream())
        } catch (ex: EngineException) {
            log.info("没能保留已经下载的订阅，启动时重新下载：{}", ex.message)
        }
    }

    /** 用临时容器下载 [url]，确认里面有节点。失败时说明原因。 */
    fun fetch(url: String): SavedSubscription =
        probe(url) { saved(it) ?: throw EngineException("没能保存下载到的订阅，请稍后再试") }

    /** 让运行中的代理改用已经下载好的 [next]，立即生效。选定的节点由调用方重新选。没有成功时仍使用原来的订阅。 */
    fun replace(container: String, next: SavedSubscription) {
        val state = stateOf(container)
        state.lock.withLock {
            val previous = saved(container)
            engine.extractArchive(container, MIHOMO_HOME, next.archive.inputStream())
            if (!reload(container, specs.mihomoConfig(next.url, PROXY_PORT))) {
                previous?.let { engine.extractArchive(container, MIHOMO_HOME, it.archive.inputStream()) }
                throw EngineException("订阅代理没有接受新的订阅")
            }
            state.digest = null
            state.failure = null
            syncHosts(container)
        }
        awaitFirstTests(container)
    }

    /** 配置里有订阅链接，所以写成文件，不放在命令的参数里。mihomo 接受之后才替换原来的配置，写坏了也不影响它下次启动。 */
    private fun reload(container: String, config: String): Boolean {
        engine.writeFiles(container, listOf(ContainerFile(NEXT_CONFIG_PATH, config, 0b110_000_000)))
        val reply = call(container, "PUT", "/configs", json.writeValueAsString(mapOf("path" to NEXT_CONFIG_PATH)), wait = RELOAD_TIMEOUT) ?: throw EngineException(NO_RESPONSE)
        val accepted = reply.status == 204
        engine.exec(container, if (accepted) listOf("mv", "-f", NEXT_CONFIG_PATH, MIHOMO_CONFIG_PATH) else listOf("rm", "-f", NEXT_CONFIG_PATH))
        if (!accepted) log.warn("mihomo 没有接受新的配置，继续使用原来的")
        return accepted
    }

    /** 代理现在用的是不是 [node]，为空表示自动选择。 */
    fun uses(container: String, node: String?): Boolean = selected(container) == (node ?: AUTO_GROUP)

    /** 让代理使用 [node]，为空表示自动选择。节点不在订阅里时断网并返回 false：用户选定了节点，就不能悄悄用别的。 */
    fun use(container: String, node: String?): Boolean {
        if (select(container, node)) return true
        if (selected(container) != BLOCKED_NODE) select(container, BLOCKED_NODE)
        return false
    }

    /** 切换节点，立即生效，[node] 为空表示自动选择；节点不在订阅里时返回 false，仍使用原来的节点。 */
    fun select(container: String, node: String?): Boolean {
        val reply = call(container, "PUT", "/proxies/$NODE_GROUP", json.writeValueAsString(mapOf("name" to (node ?: AUTO_GROUP))))
        return when (reply?.status) {
            204 -> true
            400 -> false
            else -> throw EngineException(NO_RESPONSE)
        }
    }

    /** 代理启动后等待读到节点；下载不了订阅时到时间就返回 false，之后 mihomo 会自己重试。[onWait] 在等待期间反复调用，可以抛出异常中止。 */
    fun awaitNodes(container: String, timeout: Duration, onWait: () -> Unit = {}): Boolean = poll(timeout, onWait) { hasNodes(container) }

    fun hasNodes(container: String): Boolean = !provider(container).path("proxies").isEmpty

    // ── 保存之前 ──

    /** 用临时容器读取 [url] 里的节点并测速。 */
    fun preview(url: String): SubscriptionView = probe(url) { id ->
        syncHosts(id)
        awaitFirstTests(id)
        val view = subscriptionOf(provider(id))
        val now = Instant.now()
        view.copy(problem = subscriptionProblem(view, null, null, null, now), notice = subscriptionNotice(view, null, now))
    }

    /** 用临时容器下载 [url]，成功后交给 [read]。整个过程要赶在网页请求超时（一分钟）之前结束。 */
    private fun <T> probe(url: String, read: (container: String) -> T): T {
        if (!previews.tryAcquire()) throw BusinessException("同时读取订阅的人太多，请稍后再试")
        try {
            val id = engine.create(specs.probe(url, localImage()))
            try {
                engine.start(id)
                if (!poll(START_TIMEOUT) { call(id, "GET", "/version")?.status == 200 }) throw EngineException("订阅代理没有响应，请稍后再试")
                // mihomo 启动时会自己下载一次，但失败时不说明原因，只能再主动下载一次
                if (!awaitNodes(id, FIRST_DOWNLOAD)) download(id)
                return read(id)
            } finally {
                forget(id)
                engine.remove(id)
            }
        } finally {
            previews.release()
        }
    }

    private class Pull(val image: String) {
        @Volatile
        var percent = 0
        lateinit var task: Future<*>
    }

    private var pull: Pull? = null

    /** 第一次使用时要先下载镜像。多人同时读取只下载一次；没能很快完成时先返回，下载在后台继续。 */
    private fun localImage(): String {
        val image = monitor.proxyImage()
        if (engine.imageId(image) != null) return image
        val current = synchronized(this) {
            pull?.takeIf { it.image == image && !it.task.isDone } ?: Pull(image).also { next ->
                next.task = threads.submit(Callable { engine.pull(image) { next.percent = it } })
                pull = next
            }
        }
        try {
            current.task.get(PULL_WAIT.toMillis(), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            throw BusinessException("第一次使用订阅，正在下载所需的镜像（${current.percent}%），请过一会儿再试")
        } catch (ex: ExecutionException) {
            throw ex.cause ?: ex
        }
        return image
    }

    /** 后端在试读途中退出时，临时容器会一直留着。 */
    @EventListener(ApplicationReadyEvent::class)
    fun removeLeftovers() {
        threads.execute {
            try {
                engine.list(mapOf(LABEL_PROBE to null)).forEach { engine.remove(it.id) }
            } catch (ex: EngineException) {
                log.debug("跳过清理试读订阅的容器：{}", ex.message)
            }
        }
    }

    // ── mihomo 接口 ──

    private class Reply(val status: Int, val body: String)

    private fun selected(container: String): String = get(container, "/proxies/$NODE_GROUP").path("now").asText()

    private fun provider(container: String): JsonNode = get(container, PROVIDER_PATH)

    private fun download(container: String) {
        val reply = call(container, "PUT", PROVIDER_PATH, wait = DOWNLOAD_TIMEOUT)
        val state = stateOf(container)
        if (reply?.status == 204) {
            state.failure = null
            return
        }
        val message = reply?.let { runCatching { json.readTree(it.body).path("message").asText() }.getOrNull() }
        throw EngineException(subscriptionFailure(message).also { state.failure = it })
    }

    /** 每个节点最近一次测速的时间；还没有测过的为空。 */
    private fun testedAt(container: String): Map<String, String?> =
        provider(container).path("proxies").associate { node -> node.path("name").asText() to node.path("history").lastOrNull()?.path("time")?.asText() }

    /** 等到每个节点都有比 [before] 更新的结果；节点很多又有不少连不上时，到时间就先返回。返回还没有新结果的节点数。 */
    private fun awaitTests(container: String, before: Map<String, String?>, timeout: Duration, onWait: (untested: Int) -> Unit = {}): Int {
        var untested = before.size
        poll(timeout, { onWait(untested) }) {
            untested = testedAt(container).count { (name, time) -> time == null || time == before[name] }
            untested == 0
        }
        return untested
    }

    /** 再测一遍全部节点并等待新的结果，返回还没有新结果的节点数。 */
    private fun retest(container: String, timeout: Duration): Int {
        val before = testedAt(container)
        // 上次测速刚结束的一秒内，mihomo 只返回原来的结果，不会真的再测。所以一个新结果也没有时，要再触发一次
        return awaitTests(container, before, timeout) { untested -> if (untested >= before.size) triggerTests(container) }
    }

    /**
     * 等待 mihomo 启动或重新加载配置之后的第一次测速。它在最后一步会断开自己的 DNS 连接，刚开始的测速查不到节点的域名，
     * 马上就判为连不上，其实还没有连过。所以有连不上的节点时，用剩下的时间再测一次。
     */
    private fun awaitFirstTests(container: String) {
        val deadline = System.nanoTime() + testTimeout.toNanos()
        awaitTests(container, emptyMap(), testTimeout)
        val remaining = Duration.ofNanos(deadline - System.nanoTime())
        if (remaining.isPositive && subscriptionOf(provider(container)).nodes.any { it.tested && it.delayMs == null }) retest(container, remaining)
    }

    /** 开始测速。有连不上的节点时要很久才返回，所以只管触发，不等结果。 */
    private fun triggerTests(container: String) {
        call(container, "GET", "$PROVIDER_PATH/healthcheck", wait = Duration.ofSeconds(1))
    }

    /** 桌面启动时补测一次，原因见 [awaitFirstTests]；不补测的话，要等十分钟后的定期测速才有正确的结果。失败不影响启动。 */
    fun testAfterStart(container: String) {
        try {
            triggerTests(container)
        } catch (ex: EngineException) {
            log.debug("启动后没能补测节点：{}", ex.message)
        }
    }

    private fun poll(timeout: Duration, onWait: () -> Unit = {}, done: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (true) {
            onWait()
            if (done()) return true
            if (System.nanoTime() > deadline) return false
            Thread.sleep(POLL_INTERVAL)
        }
    }

    private fun get(container: String, path: String): JsonNode {
        val reply = call(container, "GET", path)
        if (reply?.status != 200) throw EngineException(NO_RESPONSE)
        return json.readTree(reply.body)
    }

    /** 镜像里只有 busybox，它的 wget 不能发送 PUT，所以直接用 nc。没有响应或超过 [wait] 时返回 null。 */
    private fun call(container: String, method: String, path: String, body: String = "", wait: Duration = Duration.ofSeconds(5)): Reply? {
        val command = listOf("sh", "-c", REQUEST, "sh", method, path, body.toByteArray().size.toString(), body, wait.toSeconds().toString())
        val text = engine.exec(container, command, timeout = wait.plusSeconds(5)).text
        val status = text.substringBefore('\r').split(' ').getOrNull(1)?.toIntOrNull() ?: return null
        return Reply(status, text.substringAfter("\r\n\r\n", ""))
    }

    override fun destroy() {
        threads.shutdownNow()
    }

    private companion object {
        val log = LoggerFactory.getLogger(DesktopSubscriptions::class.java)
        const val PROVIDER_PATH = "/providers/proxies/$SUBSCRIPTION"
        const val NO_RESPONSE = "订阅代理没有响应，请重启桌面"

        /** 等待 mihomo 接受的新配置；要和正式的配置在同一个目录，mihomo 不读取别处的文件。 */
        const val NEXT_CONFIG_PATH = "$MIHOMO_CONFIG_PATH.next"
        val MIHOMO_HOME = MIHOMO_CONFIG_PATH.substringBeforeLast('/')
        const val MAX_PREVIEWS = 3
        val UPDATE_CHECK: Duration = Duration.ofMinutes(5)
        val UPDATE_RETRY: Duration = Duration.ofHours(1)
        val POLL_INTERVAL: Duration = Duration.ofMillis(300)
        val PULL_WAIT: Duration = Duration.ofSeconds(15)
        val START_TIMEOUT: Duration = Duration.ofSeconds(8)
        val FIRST_DOWNLOAD: Duration = Duration.ofSeconds(3)
        val DOWNLOAD_TIMEOUT: Duration = Duration.ofSeconds(15)
        val RELOAD_TIMEOUT: Duration = Duration.ofSeconds(10)

        /** 用 HTTP/1.0，响应结束后对方会断开连接，正文也不分块。nc 自带的 -w 只限制建立连接的时间，所以另用 timeout。 */
        const val REQUEST = "printf '%s %s HTTP/1.0\\r\\nHost: localhost\\r\\nContent-Type: application/json\\r\\nContent-Length: %s\\r\\n\\r\\n%s' " +
            "\"\$1\" \"\$2\" \"\$3\" \"\$4\" | timeout \"\$5\" nc 127.0.0.1 $PROXY_API_PORT"
    }
}

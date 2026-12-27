package com.scaffold.modules.desktop

import com.scaffold.modules.desktop.engine.DockerContainerEngine
import com.scaffold.modules.desktop.engine.EngineException
import com.scaffold.modules.desktop.engine.MountSpec
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/** 用真实的 Docker 验证数据卷占用查询。只创建一个随机命名的数据卷和一个不启动的临时容器，结束后删除。 */
class VolumeUsersTest {

    @Test
    fun stoppedContainersStillHoldTheVolume() {
        val engine = DockerContainerEngine("")
        if (engine.image(IMAGE) == null) engine.pull(IMAGE) {}
        val volume = "gctest-${System.nanoTime()}"
        val id = engine.createHelper(IMAGE, listOf("true"), listOf(MountSpec(volume, "/data")))
        try {
            assertThat(engine.volumeUsers(volume).keys).containsExactly(id)
            assertThat(engine.volumeUsers(volume).values.single()).isNotBlank().doesNotStartWith("/")
            // 按完整名称匹配，不会把名称相近的算进来
            assertThat(engine.volumeUsers(volume.dropLast(1))).isEmpty()
            assertThatThrownBy { engine.removeVolume(volume) }.isInstanceOf(EngineException::class.java)
        } finally {
            engine.remove(id)
            engine.removeVolume(volume)
            engine.destroy()
        }
    }

    private companion object {
        const val IMAGE = "redis:7-alpine"
    }
}

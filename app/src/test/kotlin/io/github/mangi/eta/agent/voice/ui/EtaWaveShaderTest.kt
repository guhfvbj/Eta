package io.github.mangi.eta.agent.voice.ui

import android.app.Application
import android.graphics.RuntimeShader
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
// API 36 在 Robolectric 中加载 libandroid_runtime，能实际编译子着色器的 eval 调用。
@Config(sdk = [36], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EtaWaveShaderTest {
    @Test fun effectCompilesWithAndroidShaderCompiler() {
        val source = RuntimeEnvironment.getApplication().assets.open("assistant/wave.agsl").bufferedReader().use { it.readText() }
        RuntimeShader(source)
    }
}

package tr.com.kumtas.yakut.aectest

import android.content.Context
import android.view.TextureView
import android.view.Choreographer
import android.util.Log
import com.google.android.filament.View
import com.google.android.filament.utils.ModelViewer
import com.google.android.filament.utils.Utils
import java.nio.ByteBuffer

class YakutVisual(context: Context, private val ready: Runnable) : TextureView(context) {
    private var viewer: ModelViewer? = null
    private var running = false
    private var announced = false
    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(time: Long) {
            if (!running) return
            val v = viewer ?: return
            v.render(time)
            if (!announced && isAvailable && v.asset != null) {
                announced = true
                postDelayed({ ready.run() }, 250)
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }
    init {
        isOpaque = false
        try {
            Utils.init()
            val v = ModelViewer(this)
            viewer = v
            v.scene.skybox = null
            val fill = com.google.android.filament.EntityManager.get().create()
            com.google.android.filament.LightManager.Builder(com.google.android.filament.LightManager.Type.DIRECTIONAL)
                .color(1f, 1f, 1f)
                .intensity(90000f)
                .direction(0f, -0.3f, -1f)
                .castShadows(false)
                .build(v.engine, fill)
            v.scene.addEntity(fill)
            val ambient = com.google.android.filament.IndirectLight.Builder()
                .irradiance(1, floatArrayOf(0.8f, 0.8f, 0.8f))
                .intensity(30000f)
                .build(v.engine)
            v.scene.indirectLight = ambient
            v.renderer.clearOptions = com.google.android.filament.Renderer.ClearOptions().apply {
                clear = true
                clearColor = floatArrayOf(0f, 0f, 0f, 0f)
            }
            v.view.blendMode = View.BlendMode.TRANSLUCENT
            val bytes = context.assets.open("yakut_v10.glb").use { it.readBytes() }
            v.loadModelGlb(ByteBuffer.allocateDirect(bytes.size).apply { put(bytes); rewind() })
            v.transformToUnitCube(com.google.android.filament.utils.Float3(0f, 0f, -2.0f))
            resumeFrames()
        } catch (e: Exception) {
            Log.e("YakutVisual", "3D model initialization failed", e)
        }
    }
    fun resumeFrames() {
        if (running || viewer == null) return
        running = true
        Choreographer.getInstance().postFrameCallback(frame)
    }
    fun pauseFrames() {
        running = false
        Choreographer.getInstance().removeFrameCallback(frame)
    }
    override fun onDetachedFromWindow() {
        pauseFrames()
        super.onDetachedFromWindow()
    }
}

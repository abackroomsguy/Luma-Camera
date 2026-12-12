package dev.a55.lens

import android.content.res.AssetManager
import android.opengl.GLES31.*
import android.os.PowerManager
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

internal enum class PreviewMode { OFF, LOW, MEDIUM, HIGH, AUTO }
internal enum class PreviewModel(val asset: String, val label: String) {
    FSRCNN("fsrcnn", "FSRCNN-small ×2"),
    ESPCN("espcn", "ESPCN ×2")
}
internal data class PreviewSettings(
    val mode: PreviewMode = PreviewMode.OFF,
    val autoZoom: Float = 5f,
    val strength: Float = 0.65f,
    val benchmarkModel: PreviewModel? = null,
    val benchmarkSide: Int = 0,
    val splitComparison: Boolean = false
) {
    fun level(zoom: Float) = if (mode != PreviewMode.AUTO) mode else when {
        zoom < autoZoom -> PreviewMode.OFF
        zoom < autoZoom * 1.65f -> PreviewMode.LOW
        zoom < autoZoom * 3f -> PreviewMode.MEDIUM
        else -> PreviewMode.HIGH
    }
}
internal data class PreviewStats(
    val mode: PreviewMode = PreviewMode.OFF,
    val model: String = "—",
    val backend: String = "Native",
    val width: Int = 0,
    val height: Int = 0,
    val inferenceFps: Float = 0f,
    val latencyMs: Float = 0f,
    val overBudget: Long = 0,
    val skipped: Long = 0
)

/** All objects belong to the preview's EGL thread. Two result slots and at most one fence. */
internal class LocalPreview(private val assets: AssetManager) {
    private class Layer(val program: Int, val weights: Int, val outputs: Int, val sizeUniform: Int)
    private class Slot {
        var input = 0
        var output = 0
        var readyAt = 0L
        var crop = 1f
    }
    private val slots = Array(2) { Slot() }
    private var layers = emptyList<Layer>()
    private var model: PreviewModel? = null
    private var sourceWidth = 0
    private var sourceHeight = 0
    private var buffers = IntArray(0)
    private val fbo = IntArray(1)
    private var compositor = 0
    private var compositorSize = -1
    private var useHistory = -1
    private var fence = 0L
    private var pending = -1
    private var front = -1
    private var invalidated = false
    private var submitted = 0L
    private var completed = 0
    private var rateSince = 0L
    private var rate = 0f
    private var latency = 0f
    private var skipped = 0L
    private var overBudget = 0L
    private var load = 0
    private var lastAdjustment = 0L
    private var fault = false
    var stats = PreviewStats()
        private set
    var detail = 0
        private set
    var detailStrength = 0f
        private set

    fun reset() {
        invalidated = fence != 0L
        front = -1
        detail = 0
    }

    private fun poll(now: Long) {
        if (rateSince == 0L) rateSince = now
        if (now - rateSince >= 1_000_000_000L) {
            rate = completed * 1_000_000_000f / (now - rateSince)
            completed = 0
            rateSince = now
        }
        if (fence == 0L) return
        val signal = glClientWaitSync(fence, 0, 0)
        if (signal == GL_TIMEOUT_EXPIRED) return
        glDeleteSync(fence)
        fence = 0
        if (signal == GL_WAIT_FAILED) {
            fault = true
            reset()
            return
        }
        val elapsed = (now - submitted) / 1_000_000f
        if (elapsed >= 32f) overBudget++
        if (!invalidated) {
            latency = if (latency == 0f) elapsed else latency * .8f + elapsed * .2f
            front = pending
            slots[front].readyAt = now
            completed++
        }
        pending = -1
        invalidated = false
    }

    // Poll on the render handler even between camera frames, without waiting on the GPU.
    fun awaitCompletion(): Boolean {
        if (fence == 0L) return false
        poll(SystemClock.elapsedRealtimeNanos())
        return fence != 0L
    }

    fun choose(settings: PreviewSettings, zoom: Float, crop: Float, thermal: Int) {
        val now = SystemClock.elapsedRealtimeNanos()
        poll(now)
        val requested = settings.level(zoom)
        val severe = thermal >= PowerManager.THERMAL_STATUS_SEVERE
        val level = when {
            severe -> PreviewMode.OFF
            requested >= PreviewMode.MEDIUM && (fault || load >= 4) -> PreviewMode.LOW
            else -> requested
        }
        detail = 0
        if (level < PreviewMode.MEDIUM) {
            if (requested >= PreviewMode.MEDIUM && !fault && !severe && now - lastAdjustment > 4_000_000_000L) {
                load = 3
                lastAdjustment = now
            }
            if (requested < PreviewMode.MEDIUM || severe) reset()
            stats = PreviewStats(level, backend = if (level == PreviewMode.LOW) "GLES spatial filter" else "Native",
                overBudget = overBudget, skipped = skipped)
            return
        }

        val chosen = settings.benchmarkModel ?: PreviewModel.FSRCNN
        if (settings.benchmarkSide == 0 && now - lastAdjustment > 1_500_000_000L && latency > 0) {
            if (latency > 24f) { load = (load + 1).coerceAtMost(4); lastAdjustment = now }
            else if (latency < 13f && load > 0) { load--; lastAdjustment = now }
        }
        if (front != -1) {
            val current = slots[front]
            if (now - current.readyAt < 105_000_000L && abs(crop / current.crop - 1f) < .013f) {
                detail = current.output
                detailStrength = (if (level == PreviewMode.HIGH) 1.15f else .72f) * settings.strength
            }
        }
        stats = PreviewStats(level, chosen.label, "OpenGL ES compute · FP16 storage", sourceWidth, sourceHeight,
            rate, latency, overBudget, skipped)
    }

    fun submit(settings: PreviewSettings, crop: Float, width: Int, height: Int, thermal: Int,
               draw: (Int, Int) -> Unit): Boolean {
        val level = stats.mode
        if (level < PreviewMode.MEDIUM) return false
        val now = SystemClock.elapsedRealtimeNanos()
        val chosen = settings.benchmarkModel ?: PreviewModel.FSRCNN
        val maxSide = settings.benchmarkSide.takeIf { it > 0 } ?: run {
            val size = if (level == PreviewMode.HIGH) 224 else 144
            (size - load * 24 - if (thermal >= PowerManager.THERMAL_STATUS_MODERATE) 32 else 0)
                .coerceIn(56, max(56, (1920 / crop).roundToInt())) / 8 * 8
        }
        val aspectScale = maxSide.toFloat() / max(width, height)
        val w = max(8, (width * aspectScale).roundToInt())
        val h = max(8, (height * aspectScale).roundToInt())
        if (fence != 0L || (load >= 2 && now - submitted < 60_000_000L)) {
            skipped++
            return false
        }

        return try {
            if (model != chosen) loadModel(chosen)
            if (sourceWidth != w || sourceHeight != h) allocate(w, h)
            val index = if (front == 0) 1 else 0
            val next = slots[index]
            val previous = detail
            // The input is the oriented, cropped camera image. Lens color handoff is applied later.
            glBindFramebuffer(GL_FRAMEBUFFER, fbo[0])
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, next.input, 0)
            check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE)
            submitted = SystemClock.elapsedRealtimeNanos()
            draw(w, h)
            glBindFramebuffer(GL_FRAMEBUFFER, 0)
            runLayers(next, previous)
            next.crop = crop
            pending = index
            fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
            check(fence != 0L)
            glFlush()
            true
        } catch (e: Exception) {
            android.util.Log.w("A55Preview", "Neural preview degraded to the spatial filter", e)
            fault = true
            reset()
            false
        } finally {
            glBindFramebuffer(GL_FRAMEBUFFER, 0)
            glActiveTexture(GL_TEXTURE0)
        }
    }

    private fun runLayers(slot: Slot, previous: Int) {
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, slot.input)
        for ((i, layer) in layers.withIndex()) {
            glUseProgram(layer.program)
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, layer.weights)
            if (i > 0) glBindTexture(GL_TEXTURE_2D_ARRAY, buffers[i - 1])
            glBindImageTexture(0, buffers[i], 0, true, 0, GL_WRITE_ONLY, GL_RGBA16F)
            glDispatchCompute((sourceWidth + 7)/8, (sourceHeight + 7)/8, layer.outputs)
            glMemoryBarrier(GL_SHADER_IMAGE_ACCESS_BARRIER_BIT or GL_TEXTURE_FETCH_BARRIER_BIT)
        }
        glUseProgram(compositor)
        glUniform1i(useHistory, if (previous != 0) 1 else 0)
        glActiveTexture(GL_TEXTURE1)
        glBindTexture(GL_TEXTURE_2D, previous)
        glActiveTexture(GL_TEXTURE2)
        glBindTexture(GL_TEXTURE_2D_ARRAY, buffers.last())
        glBindImageTexture(0,slot.output,0,false,0,GL_WRITE_ONLY,GL_RGBA16F)
        glDispatchCompute((sourceWidth*2+7)/8, (sourceHeight*2+7)/8, 1)
        glMemoryBarrier(GL_SHADER_IMAGE_ACCESS_BARRIER_BIT or GL_TEXTURE_FETCH_BARRIER_BIT)
    }

    private fun loadModel(chosen: PreviewModel) {
        disposeModel()
        val data = ByteBuffer.wrap(assets.open("preview/${chosen.asset}.bin").use { it.readBytes() })
            .order(ByteOrder.LITTLE_ENDIAN)
        val count = data.int
        repeat(count) { i ->
            val kernel = data.int
            val inputs = (data.int + 3)/4
            val outputs = (data.int + 3)/4
            val activation = data.int
            val size = outputs * (8 + 16 * kernel * kernel * inputs) * 4
            val weights = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
            repeat(size/4) { weights.putFloat(data.float) }
            weights.flip()
            val program = compute(convolution(i == 0, kernel, inputs, activation))
            val storage = IntArray(1)
            glGenBuffers(1, storage, 0)
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, storage[0])
            glBufferData(GL_SHADER_STORAGE_BUFFER, size, weights, GL_STATIC_DRAW)
            layers = layers + Layer(program, storage[0], outputs, glGetUniformLocation(program, "size"))
        }
        check(!data.hasRemaining())
        compositor = compute(COMPOSITOR)
        glUseProgram(compositor)
        compositorSize = glGetUniformLocation(compositor, "size")
        useHistory = glGetUniformLocation(compositor, "useHistory")
        glUniform1i(glGetUniformLocation(compositor, "history"), 1)
        glUniform1i(glGetUniformLocation(compositor, "predictions"), 2)
        glGenFramebuffers(1, fbo, 0)
        model = chosen
    }

    private fun allocate(w: Int, h: Int) {
        disposeTextures()
        val id = IntArray(1)
        fun texture(target: Int, format: Int, tw: Int, th: Int, depth: Int = 1): Int {
            glGenTextures(1,id,0)
            glBindTexture(target,id[0])
            if (target == GL_TEXTURE_2D) glTexStorage2D(target,1,format,tw,th)
            else glTexStorage3D(target,1,format,tw,th,depth)
            glTexParameteri(target, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
            glTexParameteri(target, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
            glTexParameteri(target, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
            glTexParameteri(target, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
            return id[0]
        }
        buffers = layers.map { texture(GL_TEXTURE_2D_ARRAY,GL_RGBA16F,w,h,it.outputs) }.toIntArray()
        for (slot in slots) {
            slot.input = texture(GL_TEXTURE_2D, GL_RGBA8,w,h)
            slot.output = texture(GL_TEXTURE_2D,GL_RGBA16F,w*2,h*2)
        }
        // GL uniforms persist for the lifetime of the linked program. Dimensions change only on resize.
        for (layer in layers) {
            glUseProgram(layer.program)
            glUniform2i(layer.sizeUniform, w, h)
        }
        glUseProgram(compositor)
        glUniform2i(compositorSize, w, h)
        sourceWidth = w
        sourceHeight = h
        check(glGetError() == GL_NO_ERROR) { "Texture storage allocation failed" }
    }

    private fun disposeTextures() {
        glDeleteTextures(buffers.size,buffers,0)
        buffers = IntArray(0)
        for (slot in slots) {
            glDeleteTextures(2,intArrayOf(slot.input,slot.output),0)
            slot.input = 0
            slot.output = 0
        }
        front = -1
        detail = 0
        sourceWidth = 0
        sourceHeight = 0
    }

    private fun disposeModel() {
        disposeTextures()
        for (layer in layers) {
            glDeleteProgram(layer.program)
            glDeleteBuffers(1,intArrayOf(layer.weights),0)
        }
        layers = emptyList()
        glDeleteProgram(compositor)
        compositor = 0
        glDeleteFramebuffers(1,fbo,0)
        fbo[0] = 0
        model = null
    }

    fun close() {
        if (fence != 0L) glDeleteSync(fence)
        fence = 0
        disposeModel()
    }

    private fun compute(code: String): Int {
        val shader = glCreateShader(GL_COMPUTE_SHADER)
        val program = glCreateProgram()
        val status = IntArray(1)
        try {
            glShaderSource(shader,code)
            glCompileShader(shader)
            glGetShaderiv(shader,GL_COMPILE_STATUS,status,0)
            check(status[0] != 0) { glGetShaderInfoLog(shader) }
            glAttachShader(program,shader)
            glLinkProgram(program)
            glGetProgramiv(program,GL_LINK_STATUS,status,0)
            check(status[0] != 0) { glGetProgramInfoLog(program) }
            return program
        } catch (e: Exception) {
            glDeleteProgram(program)
            throw e
        } finally {
            glDeleteShader(shader)
        }
    }
}

private fun convolution(first: Boolean, kernel: Int, inputs: Int, activation: Int) = """
    #version 310 es
    precision highp float;
    precision highp int;
    layout(local_size_x=8,local_size_y=8) in;
    uniform highp ${if (first) "sampler2D" else "sampler2DArray"} features;
    uniform ivec2 size;
    layout(rgba16f,binding=0) writeonly uniform highp image2DArray result;
    layout(std430,binding=0) readonly buffer Coefficients { vec4 weight[]; };
    void main() {
        ivec3 p = ivec3(gl_GlobalInvocationID);
        if (any(greaterThanEqual(p.xy,size))) return;
        int offset = p.z * ${2 + 4 * kernel * kernel * inputs};
        vec4 value = weight[offset];
        vec4 alpha = weight[offset+1];
        offset += 2;
        for (int ky=0;ky<$kernel;ky++) for (int kx=0;kx<$kernel;kx++) {
            ivec2 q = p.xy + ivec2(kx-${kernel/2},${kernel/2}-ky);
            if (any(lessThan(q,ivec2(0))) || any(greaterThanEqual(q,size))) { offset += ${inputs*4}; continue; }
            for (int i=0;i<$inputs;i++) {
                vec4 v = ${if (first) "vec4(dot(texelFetch(features,q,0).rgb,vec3(.299,.587,.114)),0,0,0)" else "texelFetch(features,ivec3(q,i),0)"};
                value += vec4(dot(weight[offset],v),dot(weight[offset+1],v),
                              dot(weight[offset+2],v),dot(weight[offset+3],v));
                offset += 4;
            }
        }
        ${when (activation) { 1 -> "value = max(value,0.0) + min(value,0.0)*alpha;" ; 2 -> "value=tanh(value);" ; else -> "" }}
        imageStore(result,p,value);
    }
""".trimIndent()

private const val COMPOSITOR = """#version 310 es
precision highp float;
precision highp int;
layout(local_size_x=8,local_size_y=8) in;
uniform highp sampler2D source;
uniform highp sampler2D history;
uniform highp sampler2DArray predictions;
uniform int useHistory;
uniform ivec2 size;
layout(rgba16f,binding=0) writeonly uniform highp image2D result;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (any(greaterThanEqual(p,2*size))) return;
    vec2 uv = (vec2(p)+.5)/vec2(2*size);
    float base = dot(textureLod(source,uv,0.0).rgb,vec3(.299,.587,.114));
    vec4 q = texelFetch(predictions,ivec3(p/2,0),0);
    float detail = clamp(q[(1-(p.y%2))*2+p.x%2]-base,-.055,.055);
    // Clip residuals originating in zero-padded borders.
    vec2 border = min(vec2(p),vec2(2*size-1-p));
    detail *= smoothstep(0.0,12.0,min(border.x,border.y));
    if (useHistory!=0) {
        vec2 past = textureLod(history,uv,0.0).rg;
        float stable = 1.0-smoothstep(.008,.045,abs(base-past.g));
        detail = mix(detail,past.r,stable*.25);
    }
    imageStore(result,p,vec4(detail,base,0,1));
}
"""

package dev.a55.lens

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES20.*
import android.os.Handler
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

// One GL owner consumes the camera buffer once and draws the magnified view and its overview.
internal class LensRenderer(target: SurfaceTexture, private val handler: Handler, private val onFrame: () -> Unit) {
    private val egl = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val config: EGLConfig
    private val context: android.opengl.EGLContext
    private val window: android.opengl.EGLSurface
    private val targetSurface = Surface(target)
    private val positions = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f,-1f, 1f,-1f, -1f,1f, 1f,1f)); position(0)
    }
    private var program = 0
    private var tex = 0
    private var stream: SurfaceTexture? = null
    private var srcSurface: Surface? = null
    private val uv = FloatArray(16)
    private val meanPixel = ByteBuffer.allocateDirect(8*8*4)
    private var outputW = 1
    private var outputH = 1
    private var cameraSize = Size(4,3)
    private var orientation = 90
    private var display = 0
    var crop = 1f
    @Volatile var navigation: Bitmap? = null
        private set
    @Volatile var fps = 0f
        private set
    private var startNs = 0L
    private var frames = 0
    private var lastThumb = 0L
    private var lastMean: FloatArray? = null
    private var previousMean: FloatArray? = null
    private var gainedAt = 0L
    private var gains = floatArrayOf(1f,1f,1f)
    private var locPos = 0
    private var locMatrix = 0
    private var locGain = 0
    private var locBasis = 0

    init {
        check(EGL14.eglInitialize(egl, IntArray(1),0,IntArray(1),0))
        val cfg = arrayOfNulls<EGLConfig>(1)
        val attrs = intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE,EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_RED_SIZE,8,EGL14.EGL_GREEN_SIZE,8,EGL14.EGL_BLUE_SIZE,8,EGL14.EGL_ALPHA_SIZE,8,EGL14.EGL_NONE)
        check(EGL14.eglChooseConfig(egl,attrs,0,cfg,0,1,IntArray(1),0))
        config = requireNotNull(cfg[0])
        context = EGL14.eglCreateContext(egl, config, EGL14.EGL_NO_CONTEXT,intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION,2,EGL14.EGL_NONE),0)
        window = EGL14.eglCreateWindowSurface(egl,config,targetSurface,intArrayOf(EGL14.EGL_NONE),0)
        check(EGL14.eglMakeCurrent(egl,window,window,context))
        val vs = shader(GL_VERTEX_SHADER,"""
            attribute vec2 pos;
            uniform mat4 sensor;
            uniform mat2 basis;
            varying vec2 uv;
            void main() {
                uv = (sensor * vec4(vec2(0.5) + basis * pos * 0.5, 0.0, 1.0)).xy;
                gl_Position = vec4(pos, 0.0, 1.0);
            }
        """)
        val fs = shader(GL_FRAGMENT_SHADER,"""
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES image;
            uniform vec3 gain;
            varying vec2 uv;
            void main() { gl_FragColor = vec4(texture2D(image, uv).rgb * gain, 1.0); }
        """.trimIndent())
        program = glCreateProgram()
        glAttachShader(program,vs); glAttachShader(program,fs); glLinkProgram(program)
        val linked = IntArray(1)
        glGetProgramiv(program,GL_LINK_STATUS,linked,0)
        check(linked[0]!=0) { glGetProgramInfoLog(program) }
        glDeleteShader(vs); glDeleteShader(fs)
        locPos = glGetAttribLocation(program,"pos")
        locMatrix = glGetUniformLocation(program,"sensor")
        locGain = glGetUniformLocation(program,"gain")
        locBasis = glGetUniformLocation(program,"basis")
    }

    private fun shader(type: Int, code: String): Int {
        val s = glCreateShader(type)
        glShaderSource(s,code); glCompileShader(s)
        val ok = IntArray(1)
        glGetShaderiv(s,GL_COMPILE_STATUS,ok,0)
        check(ok[0]!=0) { glGetShaderInfoLog(s) }
        return s
    }

    fun resize(w:Int,h:Int,displayDegrees:Int) {
        outputW = w.coerceAtLeast(1); outputH = h.coerceAtLeast(1); display = displayDegrees
    }

    fun connect(size:Size, sensorOrientation:Int):Surface {
        disconnect()
        previousMean = lastMean
        gains = floatArrayOf(1f,1f,1f)
        lastMean = null
        startNs = 0; frames = 0; fps = 0f
        cameraSize = size; orientation = sensorOrientation
        val names = IntArray(1)
        glGenTextures(1,names,0); tex = names[0]
        glBindTexture(GL_TEXTURE_EXTERNAL_OES,tex)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES,GL_TEXTURE_MIN_FILTER,GL_LINEAR)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES,GL_TEXTURE_MAG_FILTER,GL_LINEAR)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE)
        val input = SurfaceTexture(tex)
        input.setDefaultBufferSize(size.width,size.height)
        input.setOnFrameAvailableListener({ if (stream === it) frame(it) }, handler)
        stream = input
        return Surface(input).also { srcSurface = it }
    }

    fun disconnect() {
        stream?.setOnFrameAvailableListener(null)
        srcSurface?.release(); srcSurface = null
        stream?.release(); stream = null
        if (tex!=0) glDeleteTextures(1,intArrayOf(tex),0)
        tex = 0
        navigation = null
    }

    private fun draw(w:Int,h:Int,scale:Float,rgb:FloatArray) {
        glViewport(0,0,w,h)
        val rotated = (orientation - display + 360) % 180 != 0
        val aspect = if (rotated) cameraSize.height.toFloat()/cameraSize.width else cameraSize.width.toFloat()/cameraSize.height
        // Crop uniformly to the view aspect (identical for reference color samples and main output).
        val viewAspect = outputW.toFloat()/outputH
        val sx = min(1f,viewAspect/aspect)/scale
        val sy = min(1f,aspect/viewAspect)/scale
        val a = display * Math.PI / 180
        val c = cos(a).toFloat(); val s = sin(a).toFloat()
        glUniformMatrix2fv(locBasis,1,false,floatArrayOf(c*sx,-s*sx,s*sy,c*sy),0)
        glUniform3fv(locGain,1,rgb,0)
        glDrawArrays(GL_TRIANGLE_STRIP,0,4)
    }

    private fun frame(input: SurfaceTexture) {
        input.updateTexImage()
        input.getTransformMatrix(uv)
        glUseProgram(program)
        glBindTexture(GL_TEXTURE_EXTERNAL_OES,tex)
        glUniformMatrix4fv(locMatrix,1,false,uv,0)
        glEnableVertexAttribArray(locPos)
        glVertexAttribPointer(locPos,2,GL_FLOAT,false,0,positions)
        val now = SystemClock.elapsedRealtime()
        val white = floatArrayOf(1f,1f,1f)
        if (now-lastThumb>=220 || lastMean == null) {
            lastThumb = now
            draw(8,8,crop,white)
            meanPixel.clear()
            glReadPixels(0,0,8,8,GL_RGBA,GL_UNSIGNED_BYTE,meanPixel)
            val avg = FloatArray(3)
            for (p in 0 until 64) for (ch in 0..2) avg[ch] += (meanPixel.get(p*4+ch).toInt() and 255)/64f
            previousMean?.let { old ->
                gains = FloatArray(3) { (old[it]/max(8f,avg[it])).coerceIn(0.72f,1.4f) }
                previousMean = null; gainedAt = now
            }
            lastMean = avg
            if (crop >= 7f) {
                val w = min(160,outputW)
                val h = (w.toFloat()*outputH/outputW).roundToInt().coerceIn(1,min(320,outputH))
                draw(w,h,1f,white)
                val bytes = ByteBuffer.allocateDirect(w*h*4).order(ByteOrder.nativeOrder())
                glReadPixels(0,0,w,h,GL_RGBA,GL_UNSIGNED_BYTE,bytes)
                val pixels = IntArray(w*h)
                for (y in 0 until h) for (x in 0 until w) {
                    val i = ((h-1-y)*w+x)*4
                    pixels[y*w+x] = android.graphics.Color.rgb(bytes.get(i).toInt() and 255,bytes.get(i+1).toInt() and 255,bytes.get(i+2).toInt() and 255)
                }
                navigation = Bitmap.createBitmap(pixels,w,h,Bitmap.Config.ARGB_8888)
            } else navigation = null
        }
        val mix = (1f-(now-gainedAt)/500f).coerceIn(0f,1f)
        val rgb = FloatArray(3) { 1f+mix*(gains[it]-1f) }
        draw(outputW,outputH,crop,rgb)
        if (EGL14.eglSwapBuffers(egl,window)) {
            val t = input.timestamp
            if (startNs==0L) startNs = t
            frames++
            if (t-startNs >= 1_000_000_000L) {
                fps = (frames-1)*1e9f/(t-startNs)
                frames = 1; startNs = t
            }
            onFrame()
        }
    }

    fun close() {
        disconnect(); glDeleteProgram(program)
        EGL14.eglMakeCurrent(egl,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(egl,window); EGL14.eglDestroyContext(egl,context)
        EGL14.eglReleaseThread(); EGL14.eglTerminate(egl)
        targetSurface.release()
    }
}

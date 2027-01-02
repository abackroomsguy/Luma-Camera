package dev.a55.lens

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES20.*
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*
import luma.m43.M43ColorMath
import luma.m43.M43GpuProfile
import luma.m43.M43ProfileRegistry
import luma.m43.M43PreviewShader
import luma.m43.M43Style
import luma.m43.M43Transfer

// One GL owner consumes the camera buffer once and draws the magnified view and its overview.
internal class LensRenderer(target: SurfaceTexture, private val handler: Handler, assets: AssetManager, private val horizon:Horizon, private val onFrame: () -> Unit) {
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
    private val neural: LocalPreview?
    private val basis = FloatArray(4)
    private val white = floatArrayOf(1f, 1f, 1f)
    private val displayGain = FloatArray(3)
    private val scratch = FloatArray(3)
    private var navBytes = ByteBuffer.allocateDirect(0)
    private var navPixels = IntArray(0)
    private var lastSourceTimestamp = 0L
    private var startedWindow = 0L
    var crop = 1f
        set(value) {
            if (abs(value / field - 1f) > .09f) resetEnhancement()
            field = value
        }
    var zoom = 1f
    var thermal = 0
    var enhancement = PreviewSettings()
        set(value) {
            if (value != field) resetEnhancement()
            field = value
        }
    @Volatile var aiStats = PreviewStats()
        private set
    @Volatile var gpu = ""
        private set
    private val pollAi = object : Runnable {
        override fun run() {
            if (neural?.awaitCompletion() == true) handler.postDelayed(this, 3)
        }
    }

    fun resetEnhancement() { neural?.reset(); aiStats = PreviewStats() }
    @Volatile var navigation: Bitmap? = null
        private set
    @Volatile var fps = 0f
        private set
    private var frames = 0
    private var lastThumb = 0L
    @Volatile var meterLuma = -1f
        private set
    @Volatile var meterSequence = 0L
        private set
    private var lastMean: FloatArray? = null
    private var previousMean: FloatArray? = null
    private var gainedAt = 0L
    private var gains = floatArrayOf(1f,1f,1f)
    private var locPos = 0
    private var locMatrix = 0
    private var locGain = 0
    private var locBasis = 0
    private var locSplit = 0
    private var locFilter = 0
    private var locStepX = 0
    private var locStepY = 0
    private var locDetailWeight = 0
    private var locTools = 0
    private var locM43Strength = 0
    private var locM43Matrix = 0
    private var locM43Tone = 0
    private var locM43Areas = 0
    private var locM43Hues = 0
    private var locM43Shoulder = 0
    private var locM43Transfer = 0
    private var locM43Lut = 0
    private var locM43LutSize = 0
    private var locM43LutLayout = 0
    // M43 preview state. The profile is a flat uniform block; the only large
    // resource is one reusable 2D LUT atlas (RGBA8, 198x198 at 33^3).
    private var m43Profile: M43GpuProfile? = null
    private var m43StrengthOverride: Float? = null
    private var m43LutTexture = 0
    private var m43LutSize = 0
    private var m43LutColumns = 0
    private var m43LutRows = 0
    private var m43LutKey: FloatArray? = null
    private var m43LutUpload = ByteBuffer.allocateDirect(0)
    private var m43Closed = false
    var videoOptions: VideoOptions? = null
    @Volatile var horizonRoll = 0f
        private set
    private var realtime = false
    private var recordingSurface = EGL14.EGL_NO_SURFACE
    private var encoderSize = Size(0,0)
    private var lastEncode = 0L
    var recordingPaused = false

    fun attachEncoder(surface: Surface, size: Size) {
        detachEncoder()
        val target = EGL14.eglCreateWindowSurface(egl,config,surface,intArrayOf(EGL14.EGL_NONE),0)
        check(target != EGL14.EGL_NO_SURFACE) { "Video encoder could not attach to GLES" }
        recordingSurface = target
        encoderSize = size
        lastEncode = 0
        recordingPaused = false
    }

    fun detachEncoder() {
        if (recordingSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(egl,recordingSurface)
        recordingSurface = EGL14.EGL_NO_SURFACE
        recordingPaused = false
    }


    init {
        check(EGL14.eglInitialize(egl, IntArray(1),0,IntArray(1),0))
        val cfg = arrayOfNulls<EGLConfig>(1)
        val attrs = intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT or android.opengl.EGLExt.EGL_OPENGL_ES3_BIT_KHR, EGL14.EGL_SURFACE_TYPE,EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_RED_SIZE,8,EGL14.EGL_GREEN_SIZE,8,EGL14.EGL_BLUE_SIZE,8,EGL14.EGL_ALPHA_SIZE,8,0x3142,1,EGL14.EGL_NONE)
        val configs = IntArray(1)
        if (!EGL14.eglChooseConfig(egl,attrs,0,cfg,0,1,configs,0) || configs[0] == 0) {
            attrs[attrs.size-3] = EGL14.EGL_NONE
            check(EGL14.eglChooseConfig(egl,attrs,0,cfg,0,1,configs,0))
            if (configs[0]==0) {
                attrs[1] = EGL14.EGL_OPENGL_ES2_BIT
                check(EGL14.eglChooseConfig(egl,attrs,0,cfg,0,1,configs,0))
            }
        }
        config = requireNotNull(cfg[0])
        val modern = EGL14.eglCreateContext(egl, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION,3,EGL14.EGL_NONE),0)
        context = if (modern != EGL14.EGL_NO_CONTEXT) modern else EGL14.eglCreateContext(egl, config,
            EGL14.EGL_NO_CONTEXT,intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION,2,EGL14.EGL_NONE),0)
        window = EGL14.eglCreateWindowSurface(egl,config,targetSurface,intArrayOf(EGL14.EGL_NONE),0)
        check(EGL14.eglMakeCurrent(egl,window,window,context))
        val version = glGetString(GL_VERSION).orEmpty()
        gpu = "${glGetString(GL_RENDERER)} · $version"
        val compute = Regex("""OpenGL ES (\d+)\.(\d+)""").find(version)?.let {
            val major = it.groupValues[1].toInt()
            major > 3 || major == 3 && it.groupValues[2].toInt() >= 1
        } == true
        neural = if (compute) LocalPreview(assets) else null
        android.util.Log.i("A55Preview", "$gpu · compute=$compute")
        val vs = shader(GL_VERTEX_SHADER,"""
            attribute vec2 pos;
            uniform mat4 sensor;
            uniform mat2 basis;
            varying vec2 uv;
            varying vec2 screen;
            void main() {
                uv = (sensor * vec4(vec2(0.5) + basis * pos * 0.5, 0.0, 1.0)).xy;
                screen = pos * .5 + .5;
                gl_Position = vec4(pos, 0.0, 1.0);
            }
        """)
        val fs = shader(GL_FRAGMENT_SHADER,"""
            #extension GL_OES_EGL_image_external : require
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            uniform highp samplerExternalOES image;
            uniform highp sampler2D detailMap;
            #else
            precision mediump float;
            uniform mediump samplerExternalOES image;
            uniform mediump sampler2D detailMap;
            #endif
            uniform vec3 gain;
            uniform float detailWeight;
            uniform float filterStrength;
            uniform float splitComparison;
            uniform vec2 stepX;
            uniform vec2 stepY;
            uniform vec2 videoTools;
            varying vec2 uv;
            varying vec2 screen;
            const vec3 luma = vec3(.299,.587,.114);
            ${M43PreviewShader.FUNCTIONS}
            void main() {
                vec3 rgb = texture2D(image,uv).rgb;
                float y = dot(rgb,luma);
                bool enhanced = splitComparison < .5 || screen.x >= .5;
                if (enhanced && filterStrength > 0.0) {
                    vec4 n = vec4(dot(texture2D(image,uv+stepX).rgb,luma),dot(texture2D(image,uv-stepX).rgb,luma),
                                   dot(texture2D(image,uv+stepY).rgb,luma),dot(texture2D(image,uv-stepY).rgb,luma));
                    vec4 d = n-y;
                    vec4 w = 1.0-smoothstep(vec4(.008),vec4(.050),abs(d));
                    float smooth = dot(d,w)/(1.0+dot(w,vec4(1.0)));
                    float edge = -dot(d,vec4(.25));
                    float contrast = smoothstep(.004,.035,abs(edge));
                    float correction = mix(smooth*.65,clamp(edge*.95,-.045,.045),contrast);
                    // Use a broader band for local contrast while suppressing smooth-field noise.
                    vec4 outer = vec4(dot(texture2D(image,uv+stepX*2.7).rgb,luma),
                                      dot(texture2D(image,uv-stepX*2.7).rgb,luma),
                                      dot(texture2D(image,uv+stepY*2.7).rgb,luma),
                                      dot(texture2D(image,uv-stepY*2.7).rgb,luma));
                    float broad = y - dot(outer,vec4(.25));
                    float textureGate = smoothstep(.008,.04,abs(broad)) * (1.0-smoothstep(.12,.32,abs(broad)));
                    correction += clamp(broad*.34,-.024,.024)*textureGate;
                    float room = min(max(max(outer.x,outer.y),max(outer.z,outer.w))-y, y-min(min(outer.x,outer.y),min(outer.z,outer.w)));
                    rgb += filterStrength*clamp(correction,-max(.006,room),max(.006,room));
                }
                if (enhanced && detailWeight > 0.0) {
                    vec2 ai = texture2D(detailMap,screen).rg;
                    // Motion/AE changes should reveal the newer camera frame immediately.
                    float valid = 1.0-smoothstep(.018,.075,abs(y-ai.g));
                    float support = smoothstep(.012,.065,abs(ai.r));
                    rgb += ai.r*valid*detailWeight*(1.0-.35*support);
                }
                rgb = clamp(rgb * gain,0.0,1.0);
                rgb = m43Apply(rgb);
                if (videoTools.y > 0.0) {
                    vec3 palette;
                    if (y < .10) palette = vec3(.24,.12,.57);
                    else if (y < .25) palette = vec3(.10,.30,1);
                    else if (y < .48) palette = vec3(.13,.74,.28);
                    else if (y < .62) palette = vec3(1,.48,.65);
                    else if (y < .85) palette = vec3(.72);
                    else if (y < .95) palette = vec3(1,.93,.12);
                    else palette = vec3(1,.15,.13);
                    rgb = mix(rgb,palette,.78);
                }
                if (videoTools.x > 0.0 && y >= videoTools.x && mod((gl_FragCoord.x+gl_FragCoord.y)/5.0,2.0) < 1.0)
                    rgb = mix(rgb,vec3(1,.88,.18),.75);
                gl_FragColor = vec4(rgb,1.0);
            }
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
        locSplit = glGetUniformLocation(program,"splitComparison")
        locFilter = glGetUniformLocation(program,"filterStrength")
        locStepX = glGetUniformLocation(program,"stepX")
        locStepY = glGetUniformLocation(program,"stepY")
        locTools = glGetUniformLocation(program,"videoTools")
        locDetailWeight = glGetUniformLocation(program,"detailWeight")
        locM43Strength = glGetUniformLocation(program,"m43Strength")
        locM43Matrix = glGetUniformLocation(program,"m43Matrix")
        locM43Tone = glGetUniformLocation(program,"m43Tone")
        locM43Areas = glGetUniformLocation(program,"m43Areas")
        locM43Hues = glGetUniformLocation(program,"m43Hues")
        locM43Shoulder = glGetUniformLocation(program,"m43Shoulder")
        locM43Transfer = glGetUniformLocation(program,"m43Transfer")
        locM43Lut = glGetUniformLocation(program,"m43Lut")
        locM43LutSize = glGetUniformLocation(program,"m43LutSize")
        locM43LutLayout = glGetUniformLocation(program,"m43LutLayout")
        glUseProgram(program)
        glUniform1i(glGetUniformLocation(program,"image"),0)
        glUniform1i(glGetUniformLocation(program,"detailMap"),1)
        glUniform1i(locM43Lut,2)
        glUniform1f(locM43Strength,0f)
        glUniform1f(locM43LutSize,0f)
    }

    /** Called through CameraEngine.updateRenderer, on this renderer's GL thread. */
    fun setM43(profile: M43GpuProfile?) {
        check(Looper.myLooper() == handler.looper) { "M43 updates must run on the GL owner" }
        if (m43Closed) return
        glUseProgram(program)
        if (profile == null) {
            m43Profile = null
            m43StrengthOverride = null
            glUniform1f(locM43Strength,0f)
            glUniform1f(locM43LutSize,0f)
            return
        }
        require(profile.strength.isFinite() && profile.strength in 0f..1f)
        val matrix = M43ColorMath.multiply3(profile.matrix,
            M43ColorMath.multiply3(profile.wbMatrix,profile.inputMatrix))
        require(matrix.all { it.isFinite() }) { "Non-finite M43 matrix" }
        // GLES requires transpose=false; convert the Kotlin row-major matrix here.
        val columnMajor = FloatArray(9) { matrix[(it % 3)*3 + it/3] }
        glUniformMatrix3fv(locM43Matrix,1,false,columnMajor,0)
        glUniform4f(locM43Tone,profile.contrast,profile.saturation,profile.shadows,profile.highlights)
        glUniform4f(locM43Areas,profile.skinProtection,profile.foliage,profile.sky,
            if (profile.monochrome) 1f else 0f)
        glUniform4f(locM43Hues,profile.greenHue,profile.skyHue,profile.skinHue,profile.hueRotation)
        // Match M43Pipeline's style shoulder separately from its adjusted tone highlights.
        val style = requireNotNull(M43Style.fromKey(profile.styleKey)) { "Unknown M43 style" }
        glUniform1f(locM43Shoulder,M43ProfileRegistry.profile(style).highlights.coerceIn(0f,.65f))
        glUniform1i(locM43Transfer,when(profile.inputTransfer) {
            M43Transfer.SRGB -> 0
            M43Transfer.BT709 -> 1
            M43Transfer.LINEAR -> 2
        })
        configureM43Lut(profile)
        m43Profile = profile
        m43StrengthOverride = null
        glUniform1f(locM43Strength,profile.strength)
    }

    /** A strength change touches only a scalar; it never reallocates/reuploads a LUT. */
    fun setM43Strength(value: Float) {
        check(Looper.myLooper() == handler.looper) { "M43 updates must run on the GL owner" }
        if (m43Closed) return
        m43StrengthOverride = if (value.isFinite()) value.coerceIn(0f,1f) else 0f
    }

    private fun configureM43Lut(profile: M43GpuProfile) {
        val data = profile.lutData
        if (data == null) {
            require(profile.lutSize == 0) { "M43 LUT samples missing" }
            glUniform1f(locM43LutSize,0f)
            return
        }
        val size = profile.lutSize
        require(size in 2..65 && data.size == size*size*size*3 && data.all { it.isFinite() && it in 0f..1f }) {
            "M43 preview requires a bounded SDR LUT (finite output samples in 0..1)"
        }
        if (m43LutSize != size || m43LutKey?.contentEquals(data) != true) {
            val columns = ceil(sqrt(size.toDouble())).toInt()
            val rows = (size+columns-1)/columns
            val w = columns*size
            val h = rows*size
            val limit = IntArray(1)
            glGetIntegerv(GL_MAX_TEXTURE_SIZE,limit,0)
            require(w <= limit[0] && h <= limit[0]) { "M43 LUT exceeds texture size" }
            val bytes = w*h*4
            if (m43LutUpload.capacity() < bytes) m43LutUpload = ByteBuffer.allocateDirect(bytes)
            m43LutUpload.clear()
            m43LutUpload.limit(bytes)
            // Texture filtering is NEAREST; every tetrahedral vertex is sampled at its center.
            for (z in 0 until size) for (y in 0 until size) for (x in 0 until size) {
                val src = ((z*size+y)*size+x)*3
                val dst = ((z/columns*size+y)*w + z%columns*size+x)*4
                for (c in 0..2) m43LutUpload.put(dst+c,(data[src+c].coerceIn(0f,1f)*255f).roundToInt().toByte())
                m43LutUpload.put(dst+3,0xff.toByte())
            }
            if (m43LutTexture == 0) {
                val names = IntArray(1)
                glGenTextures(1,names,0)
                m43LutTexture = names[0]
            }
            glActiveTexture(GL_TEXTURE2)
            glBindTexture(GL_TEXTURE_2D,m43LutTexture)
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_NEAREST)
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_NEAREST)
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE)
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE)
            glPixelStorei(GL_UNPACK_ALIGNMENT,4)
            glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA,w,h,0,GL_RGBA,GL_UNSIGNED_BYTE,m43LutUpload)
            glActiveTexture(GL_TEXTURE0)
            m43LutSize=size; m43LutColumns=columns; m43LutRows=rows
            m43LutKey=data.copyOf()
        }
        glUniform1f(locM43LutSize,size.toFloat())
        glUniform2f(locM43LutLayout,m43LutColumns.toFloat(),m43LutRows.toFloat())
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
        if (w != outputW || h != outputH || displayDegrees != display) resetEnhancement()
        outputW = w.coerceAtLeast(1); outputH = h.coerceAtLeast(1); display = displayDegrees
    }

    fun connect(size:Size, sensorOrientation:Int, realtimeTimestamps:Boolean):Surface {
        realtime = realtimeTimestamps
        previousMean = lastMean
        gains = floatArrayOf(1f,1f,1f)
        lastMean = null
        frames = 0; fps = 0f; lastSourceTimestamp = 0L; startedWindow = 0L
        cameraSize = size; orientation = sensorOrientation
        val existing = stream
        val existingSurface = srcSurface
        if (existing != null && existingSurface != null && existingSurface.isValid) {
            existing.setDefaultBufferSize(size.width,size.height)
            existing.setOnFrameAvailableListener({ if (stream === it) frame(it) }, handler)
            navigation = null
            resetEnhancement()
            return existingSurface
        }
        disconnect()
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
        resetEnhancement()
    }

    private fun draw(w:Int,h:Int,scale:Float,rgb:FloatArray,filter:Float = 0f,detail:Int = 0,weight:Float = 0f,
                     video: VideoOptions? = null, monitor: Boolean = false, applyM43: Boolean = true) {
        glUseProgram(program)
        glUniform1f(locM43Strength,if (applyM43 && m43Profile != null)
            m43StrengthOverride ?: m43Profile!!.strength else 0f)
        glActiveTexture(GL_TEXTURE2)
        glBindTexture(GL_TEXTURE_2D,m43LutTexture)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_EXTERNAL_OES,tex)
        glUniformMatrix4fv(locMatrix,1,false,uv,0)
        glEnableVertexAttribArray(locPos)
        glVertexAttribPointer(locPos,2,GL_FLOAT,false,0,positions)
        glActiveTexture(GL_TEXTURE1)
        glBindTexture(GL_TEXTURE_2D,detail)
        glActiveTexture(GL_TEXTURE0)
        glUniform1f(locDetailWeight, weight)
        glUniform1f(locSplit,if (filter>0f && enhancement.splitComparison) 1f else 0f)
        glUniform1f(locFilter, filter)
        glUniform2f(locTools,if (monitor) (video?.zebra ?: 0)/100f else 0f,
            if (monitor && video?.falseColor == true) 1f else 0f)
        glViewport(0,0,w,h)
        val rotated = (orientation - display + 360) % 180 != 0
        val aspect = if (rotated) cameraSize.height.toFloat()/cameraSize.width else cameraSize.width.toFloat()/cameraSize.height
        // Crop uniformly to the view aspect (identical for reference color samples and main output).
        val viewAspect = if (video == null) outputW.toFloat()/outputH else w.toFloat()/h
        val roll = if (video?.horizon == true) horizonRoll else 0f
        val rc = cos(roll); val rs = sin(roll)
        // Rotate in physical display coordinates and shrink the sampled rectangle to hide corners.
        val inset = if (video?.horizon == true) Horizon.inset(aspect,viewAspect) else 1f
        val sx = min(1f,viewAspect/aspect)/(scale*inset)
        val sy = min(1f,aspect/viewAspect)/(scale*inset)
        val a = display * Math.PI / 180
        val c = cos(a).toFloat(); val s = sin(a).toFloat()
        val rx = rs*viewAspect
        val ry = rs/viewAspect
        basis[0] = c*sx*rc+s*sy*rx; basis[1] = -s*sx*rc+c*sy*rx
        basis[2] = -c*sx*ry+s*sy*rc; basis[3] = s*sx*ry+c*sy*rc
        glUniformMatrix2fv(locBasis,1,false,basis,0)
        val radius = if(filter>0f) sqrt(scale).coerceIn(1.25f,8f) else 1f
        glUniform2f(locStepX,(uv[0]*basis[0]+uv[4]*basis[1])*radius/w,(uv[1]*basis[0]+uv[5]*basis[1])*radius/w)
        glUniform2f(locStepY,(uv[0]*basis[2]+uv[4]*basis[3])*radius/h,(uv[1]*basis[2]+uv[5]*basis[3])*radius/h)
        glUniform3fv(locGain,1,rgb,0)
        glDrawArrays(GL_TRIANGLE_STRIP,0,4)
    }

    private fun frame(input: SurfaceTexture) {
        input.updateTexImage()
        input.getTransformMatrix(uv)
        val timestamp = input.timestamp
        if (timestamp <= lastSourceTimestamp) return
        val now = SystemClock.elapsedRealtime()
        if (lastMean == null || zoom >= NAVIGATION_ZOOM && now-lastThumb>=220 || now-lastThumb>=350) {
            lastThumb = now
            // Exposure/lens-transition measurements use the source, not a graded feedback loop.
            draw(8,8,crop,white,applyM43=false)
            meanPixel.clear()
            glReadPixels(0,0,8,8,GL_RGBA,GL_UNSIGNED_BYTE,meanPixel)
            val avg = scratch.apply { fill(0f) }
            for (p in 0 until 64) for (ch in 0..2) avg[ch] += (meanPixel.get(p*4+ch).toInt() and 255)/64f
            meterLuma = .299f*avg[0]+.587f*avg[1]+.114f*avg[2]
            meterSequence++
            previousMean?.let { old ->
                gains = FloatArray(3) { (old[it]/max(8f,avg[it])).coerceIn(0.72f,1.4f) }
                previousMean = null; gainedAt = now
            }
            if (lastMean == null) lastMean = avg.copyOf() else avg.copyInto(lastMean!!)
            if (zoom >= NAVIGATION_ZOOM) {
                val w = min(160,outputW)
                val h = (w.toFloat()*outputH/outputW).roundToInt().coerceIn(1,min(320,outputH))
                draw(w,h,1f,white)
                if (navBytes.capacity() < w*h*4) navBytes = ByteBuffer.allocateDirect(w*h*4)
                val bytes = navBytes.apply { clear() }
                glReadPixels(0,0,w,h,GL_RGBA,GL_UNSIGNED_BYTE,bytes)
                if (navPixels.size < w*h) navPixels = IntArray(w*h)
                val pixels = navPixels
                for (y in 0 until h) for (x in 0 until w) {
                    val i = ((h-1-y)*w+x)*4
                    pixels[y*w+x] = android.graphics.Color.rgb(bytes.get(i).toInt() and 255,bytes.get(i+1).toInt() and 255,bytes.get(i+2).toInt() and 255)
                }
                navigation = Bitmap.createBitmap(pixels,w,h,Bitmap.Config.ARGB_8888)
            } else navigation = null
        }
        val mix = (1f-(now-gainedAt)/500f).coerceIn(0f,1f)
        for (i in displayGain.indices) displayGain[i] = 1f + mix * (gains[i] - 1f)
        val video = videoOptions
        // Both preview and encoder must use exactly the same sample.
        horizonRoll = if (video?.horizon == true)
            horizon.frameCorrection(timestamp,display,realtime) else 0f
        val currentEnhancement = if (video != null) PreviewSettings() else enhancement
        val level = currentEnhancement.level(zoom)
        val allowSpatial = level != PreviewMode.OFF && thermal < android.os.PowerManager.THERMAL_STATUS_SEVERE
        neural?.choose(currentEnhancement, zoom, crop, thermal)
        aiStats = neural?.stats ?: PreviewStats(
            if (allowSpatial) PreviewMode.LOW else PreviewMode.OFF,
            backend = if (allowSpatial) "GLES spatial filter" else "Native")
        draw(outputW,outputH,crop,displayGain, if (allowSpatial) enhancement.strength else 0f,
            neural?.detail ?: 0, neural?.detailStrength ?: 0f, video, true)
        if (EGL14.eglSwapBuffers(egl,window)) {
            val receipt = SystemClock.elapsedRealtimeNanos()
            if (startedWindow == 0L) startedWindow = receipt
            frames++
            if (receipt-startedWindow >= 1_000_000_000L) {
                fps = frames*1e9f/(receipt-startedWindow)
                frames = 0; startedWindow = receipt
            }
            onFrame()
        }
        if (video != null && !recordingPaused && recordingSurface != EGL14.EGL_NO_SURFACE) {
            // SurfaceTexture delivery jitters with UI and GPU load. Keep the
            // original sensor cadence in MediaRecorder's monotonic clock domain.
            val nowNs = System.nanoTime()
            val sensorTick = timestamp + (nowNs-SystemClock.elapsedRealtimeNanos())
            val tick = if (video.horizon && realtime && nowNs-sensorTick in 0L..300_000_000L)
                sensorTick else nowNs
            val spacing = 1_000_000_000L/video.fps
            if (lastEncode==0L || tick-lastEncode>=spacing*85/100) {
                if (EGL14.eglMakeCurrent(egl,recordingSurface,recordingSurface,context)) {
                    try {
                        draw(encoderSize.width,encoderSize.height,crop,displayGain,video=video)
                        android.opengl.EGLExt.eglPresentationTimeANDROID(egl,recordingSurface,tick)
                        EGL14.eglSwapBuffers(egl,recordingSurface)
                        lastEncode=tick
                    } finally {
                        EGL14.eglMakeCurrent(egl,window,window,context)
                    }
                }
            }
        }
        lastSourceTimestamp = timestamp
        if (neural?.submit(currentEnhancement,crop,outputW,outputH,thermal) { w,h -> draw(w,h,crop,white,applyM43=false) } == true) {
            handler.removeCallbacks(pollAi)
            handler.postDelayed(pollAi, 3)
        }
    }

    fun close() {
        if (m43Closed) return
        m43Closed = true
        handler.removeCallbacks(pollAi)
        detachEncoder()
        disconnect(); neural?.close(); glDeleteProgram(program)
        if (m43LutTexture != 0) glDeleteTextures(1,intArrayOf(m43LutTexture),0)
        m43LutTexture=0; m43LutKey=null
        m43LutUpload=ByteBuffer.allocateDirect(0)
        EGL14.eglMakeCurrent(egl,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(egl,window); EGL14.eglDestroyContext(egl,context)
        EGL14.eglReleaseThread(); EGL14.eglTerminate(egl)
        targetSurface.release()
    }
}

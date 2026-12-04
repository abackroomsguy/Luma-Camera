package dev.a55.lens

import java.util.Locale
import kotlin.math.*

/** Low-frequency light and color estimates from the reference. Never moves or synthesizes pixels. */
internal class SignatureField(frame:ComputationalFrame,private val strength:Float) {
    private val cols=16
    private val rows=12
    private val light=FloatArray(cols*rows)
    private val gain=FloatArray(light.size)
    private val xScale=cols.toFloat()/frame.width
    private val yScale=rows.toFloat()/frame.height
    val redGain:Float
    val blueGain:Float
    val description:String

    init {
        var neutral=0
        var cbSum=0.0
        var crSum=0.0
        var samples=0
        var greens=0
        var sky=0
        var skin=0
        val histogram=IntArray(256)
        val skinMask=FloatArray(light.size)
        val skyMask=FloatArray(light.size)
        for(cy in 0 until rows) for(cx in 0 until cols) {
            var n=0
            var total=0
            var faces=0
            var blues=0
            for(y in cy*frame.height/rows until (cy+1)*frame.height/rows step max(1,frame.height/100))
                for(x in cx*frame.width/cols until (cx+1)*frame.width/cols step max(1,frame.width/140)) {
                    val l=frame.y[y*frame.width+x].toInt() and 255
                    val c=(y/2)*(frame.width/2)+x/2
                    val b=(frame.u[c].toInt() and 255)-128
                    val r=(frame.v[c].toInt() and 255)-128
                    if(abs(b)<8 && abs(r)<8 && l in 60..191) {neutral++;cbSum+=b;crSum+=r}
                    if(b in -45..-4 && r in 10..42 && l in 45..224) {faces++;skin++}
                    if(b>9 && r<4 && l>100) {blues++;sky++}
                    if(b<0 && r<0 && l in 40..198) greens++
                    histogram[l]++;samples++;n++;total+=l
                }
            val i=cy*cols+cx
            light[i]=total/(255f*max(1,n))
            skyMask[i]=blues.toFloat()/max(1,n)
            skinMask[i]=faces.toFloat()/max(1,n)
        }
        fun quantile(p:Float):Float {
            var count=0
            for(i in histogram.indices) { count+=histogram[i];if(count>=samples*p)return i/255f }
            return 1f
        }
        val low=quantile(.05f)
        val median=quantile(.5f)
        val high=quantile(.95f)
        val backlit=(high-low-.4f).coerceIn(0f,.5f)
        val night=median<.18f
        val neutralWeight=if(neutral>samples*.10f && !night) strength else 0f
        redGain=1f-(crSum/max(1,neutral)/135f).toFloat().coerceIn(-.035f,.035f)*neutralWeight
        blueGain=1f-(cbSum/max(1,neutral)/113f).toFloat().coerceIn(-.04f,.04f)*neutralWeight
        for(i in gain.indices) {
            val l=light[i]
            val localShadow=(median-l).coerceIn(0f,.35f)*backlit
            val shadow=localShadow*(if(night) .10f else .35f)*(1f+.4f*skinMask[i])
            val highlight=(l-.63f).coerceAtLeast(0f)*skyMask[i]*.11f
            gain[i]=(shadow-highlight)*strength
        }
        description=String.format(Locale.US,"Signature luminance P05/50/95 %.2f/%.2f/%.2f; color masks skin %.0f%%, foliage %.0f%%, sky-like %.0f%%; WB R/B %.3f/%.3f",
            low,median,high,skin*100f/samples,greens*100f/samples,sky*100f/samples,redGain,blueGain)
    }

    /** Range-guided interpolation keeps changes on the corresponding side of large brightness edges. */
    fun exposure(x:Float,y:Float,luma:Float):Float {
        val px=(x*xScale-.5f).coerceIn(0f,cols-1f)
        val py=(y*yScale-.5f).coerceIn(0f,rows-1f)
        val ix=min(cols-2,px.toInt())
        val iy=min(rows-2,py.toInt())
        val tx=px-ix
        val ty=py-iy
        var sum=0f
        var weights=0f
        for(j in 0..1) for(i in 0..1) {
            val k=(iy+j)*cols+ix+i
            val delta=luma-light[k]
            val weight=(if(i==0) 1f-tx else tx)*(if(j==0) 1f-ty else ty)/(1f+32f*delta*delta)
            sum+=weight*gain[k];weights+=weight
        }
        return 1f+sum/weights.coerceAtLeast(.001f)
    }
}

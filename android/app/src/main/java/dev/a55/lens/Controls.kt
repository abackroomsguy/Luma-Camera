package dev.a55.lens

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import kotlin.math.*

internal const val GOLD = 0xFFFFCF39.toInt()
internal val stops = floatArrayOf(.6f,1f,2f,3f,5f,10f,20f,30f,50f,100f)
internal fun zoomText(z:Float) = when {
    usesUltrawide(z) && z > MAIN_HANDOFF - .01f -> "1.99"
    z>=10f -> if(abs(z-z.roundToInt())<.05f) z.roundToInt().toString() else "%.1f".format(java.util.Locale.US,z)
    abs(z-z.roundToInt())<.005f -> z.roundToInt().toString()
    else -> "%.2f".format(java.util.Locale.US,z).trimEnd('0').trimEnd('.')
}
internal class Icon(ctx:Context, val kind:String):View(ctx) {
    var recordVideo=false
        set(value){field=value;invalidate()}
    var active=false
        set(v){field=v;invalidate()}
    private val p=Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth=1.5f;strokeCap=Paint.Cap.ROUND;strokeJoin=Paint.Join.ROUND }
    override fun onDraw(c:Canvas){
        val shutter=kind=="Shutter"
        val m=if(shutter) min(width,height)/76f else resources.displayMetrics.density
        c.save();c.translate(width/2f,height/2f);c.scale(m,m)
        p.color=if(active) GOLD else Color.WHITE
        p.style=Paint.Style.STROKE
        fun line(vararg xy:Float) {
            val path=Path();path.moveTo(xy[0],xy[1])
            for(i in 2 until xy.size step 2) path.lineTo(xy[i],xy[i+1])
            c.drawPath(path,p)
        }
        when(kind){
            "Shutter" -> {
                p.color=Color.WHITE;p.strokeWidth=2.2f;c.drawCircle(0f,0f,35f,p)
                p.style=Paint.Style.FILL
                if(recordVideo) p.color=0xffff444e.toInt()
                if(recordVideo && active)c.drawRoundRect(-14f,-14f,14f,14f,4f,4f,p)
                else c.drawCircle(0f,0f,30.5f,p)
            }
            "Torch" -> {line(1f,-10f,-6f,1f,-.5f,1f,-2f,10f,7f,-3f,1f,-3f,3f,-10f,1f,-10f);if(!active)line(-10f,-8f,9f,10f)}
            "Grid" -> { c.drawRoundRect(-9f,-8f,9f,8f,2f,2f,p);for(v in listOf(-3f,3f)){c.drawLine(v,-8f,v,8f,p);c.drawLine(-9f,v,9f,v,p)} }
            "Timer" -> {c.drawCircle(0f,1f,8f,p);line(0f,-4f,0f,1f,3f,3f);line(-3f,-10f,3f,-10f);line(6f,-6f,8f,-8f)}
            "Settings" -> {for(y in listOf(-6f,0f,6f)) {val x=if(y==0f) -3f else 4f;c.drawLine(-10f,y,x-2,y,p);c.drawCircle(x,y,1.8f,p);c.drawLine(x+2,y,10f,y,p)}}
            "Zoom dial" -> { c.drawCircle(0f,0f,14f,p);for(i in -4..4){val a=i*0.26;c.drawLine((sin(a)*10).toFloat(),(-cos(a)*10).toFloat(),(sin(a)*8).toFloat(),(-cos(a)*8).toFloat(),p)};line(-2f,2f,4f,-5f);c.drawCircle(0f,2f,1.4f,p) }
            "Gallery" -> { c.drawRoundRect(-12f,-12f,12f,12f,4f,4f,p);line(-9f,6f,-3f,0f,1f,3f,5f,-3f,10f,4f);c.drawCircle(-5f,-5f,1.6f,p) }
            "Back" -> line(4f,-8f,-4f,0f,4f,8f)
        }
        c.restore()
    }
}
internal class FinderOverlay(ctx:Context):View(ctx){
    private val p=Paint(Paint.ANTI_ALIAS_FLAG)
    var grid=false
        set(v){field=v;invalidate()}
    private var focusTime=0L
    private var fx=0f
    private var fy=0f
    fun mark(x:Float,y:Float){fx=x;fy=y;focusTime=SystemClock.uptimeMillis();invalidate()}
    override fun onDraw(c:Canvas){
        p.style=Paint.Style.STROKE;p.strokeWidth=resources.displayMetrics.density*.7f
        if(grid){p.color=0x65ffffff;for(k in 1..2){c.drawLine(width*k/3f,0f,width*k/3f,height.toFloat(),p);c.drawLine(0f,height*k/3f,width.toFloat(),height*k/3f,p)}}
        val age=SystemClock.uptimeMillis()-focusTime
        if(age<1600){
            val d=resources.displayMetrics.density;p.color=GOLD;p.alpha=min(255,((1600-age)*2).toInt());p.strokeWidth=d*1.3f
            val radius=(29f+8f*(1f-min(1f,age/160f)))*d
            val box=RectF(fx-radius,fy-radius,fx+radius,fy+radius)
            for(i in 0..3)c.drawArc(box,12f+i*90f,65f,false,p)
            val sx=fx+radius+9*d;c.drawCircle(sx,fy,3*d,p)
            for(i in 0..7){val a=Math.PI*i/4;c.drawLine(sx+(cos(a)*5*d).toFloat(),fy+(sin(a)*5*d).toFloat(),sx+(cos(a)*7*d).toFloat(),fy+(sin(a)*7*d).toFloat(),p)}
            postInvalidateDelayed(32)
        }
    }
}

internal class Wheel(ctx:Context, private val changed:(Float)->Unit, private val touch:(Boolean)->Unit):View(ctx){
    private val p=Paint(Paint.ANTI_ALIAS_FLAG)
    var zoom=1f
        set(v){field=v;invalidate()}
    private var lastX=0f
    private var downX=0f
    private var moved=false
    var minimum=.6f
        set(value){ if (field != value) { field=value; rebuildTicks() } }
    private val d=resources.displayMetrics.density
    private val arcScale=.72
    private val ticks = FloatArray(181)
    private val type = Typeface.create("sans-serif-medium",0)
    private var wheelStops=stops
    private var labels=stops.map(::zoomText)
    init { rebuildTicks() }
    private fun rebuildTicks(){
        for (i in ticks.indices) ticks[i]=minimum*(100f/minimum).pow(i/180f)
        wheelStops=floatArrayOf(minimum,*stops.filter { it>minimum+.05f }.toFloatArray())
        labels=wheelStops.map(::zoomText)
        invalidate()
    }
    fun setStops(values:FloatArray){ wheelStops=values; labels=values.map(::zoomText); invalidate() }
    fun dragBy(delta: Float) {
        if (delta != 0f && width > 0) changed((zoom*exp(-delta/(width*.65f*arcScale))).toFloat().coerceIn(minimum,100f))
    }
    private fun angle(value:Float)=ln(value.toDouble()/zoom)*arcScale
    override fun onDraw(c:Canvas){
        val radius=width*.65f
        val cx=width/2f
        val cy=radius+20*d
        p.style=Paint.Style.FILL;p.color=0xf0131418.toInt();c.drawCircle(cx,cy,radius+8*d,p)
        p.style=Paint.Style.STROKE
        p.strokeWidth=d*.65f
        p.color=0x70ffffff
        c.drawCircle(cx,cy,radius+8*d,p)
        p.style=Paint.Style.FILL
        p.strokeWidth=1.15f*d
        for(z in ticks){
            val a=angle(z);if(abs(a)>1.25)continue
            val r=radius-2*d
            p.color=0xffadb0b6.toInt()
            c.drawLine(cx+(sin(a)*r).toFloat(),cy-(cos(a)*r).toFloat(),cx+(sin(a)*(r-5*d)).toFloat(),cy-(cos(a)*(r-5*d)).toFloat(),p)
        }
        p.textAlign=Paint.Align.CENTER;p.textSize=13*d;p.typeface=type
        for((index,z) in wheelStops.withIndex()){
            val a=angle(z);if(abs(a)>1.3) continue
            p.color=if(abs(ln(z/zoom))<.035f) GOLD else Color.WHITE
            c.save();c.rotate(Math.toDegrees(a).toFloat(),cx,cy);c.drawLine(cx,cy-radius,cx,cy-radius+11*d,p)
            c.drawText(labels[index],cx,cy-radius+30*d,p);c.restore()
        }
        p.color=GOLD;p.strokeWidth=2*d;c.drawLine(cx,4*d,cx,20*d,p)
    }
    override fun onTouchEvent(e:MotionEvent):Boolean{
        when(e.actionMasked){
            MotionEvent.ACTION_DOWN->{lastX=e.x;downX=e.x;moved=false;touch(true);parent.requestDisallowInterceptTouchEvent(true)}
            MotionEvent.ACTION_MOVE->{val delta=e.x-lastX;lastX=e.x;if (abs(e.x-downX)>=5*d) moved=true;dragBy(delta)}
            MotionEvent.ACTION_UP->{if(!moved && abs(e.x-downX)<5*d){
                val a=atan2((e.x-width/2f).toDouble(),(width*.65f+20*d-e.y).toDouble())
                val target=(zoom*exp(a/arcScale)).toFloat().coerceIn(minimum,100f)
                changed(wheelStops.minBy{abs(ln(it/target))})
                performClick()
            };touch(false)}
            MotionEvent.ACTION_CANCEL->touch(false)
        }
        return true
    }
    override fun performClick():Boolean {super.performClick();return true}
}

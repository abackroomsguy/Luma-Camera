package dev.luma.zoomtest;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.FrameMetrics;
import android.view.Window;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Debug;
import java.util.ArrayList;
import java.util.Collections;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Instrument the installed camera through its actual input dispatch path and confirm displayed state. */
public class ZoomTest extends Instrumentation {
    private Activity activity;
    private View dial, finder;
    private TextView framing;
    private long down;
    private float cx, cy, span;
    private final StringBuilder measurements = new StringBuilder();
    private final ArrayList<Long> frameTimes=new ArrayList<>();
    private int misses, lost;
    private long peakPss;
    private long nextSample;
    private HandlerThread sampler;
    private final Window.OnFrameMetricsAvailableListener metrics=(window, frame, dropped) -> {
        synchronized(frameTimes) {
            long duration=frame.getMetric(FrameMetrics.TOTAL_DURATION);
            frameTimes.add(duration);
            if(duration>frame.getMetric(FrameMetrics.DEADLINE)) misses++;
            lost+=dropped;
        }
        if(SystemClock.uptimeMillis()>=nextSample) {
            peakPss=Math.max(peakPss,Debug.getPss());
            nextSample=SystemClock.uptimeMillis()+1000;
        }
    };
    private <T> T ui(Callable<T> action) throws Exception {
        FutureTask<T> call = new FutureTask<>(action);
        runOnMainSync(call);
        return call.get();
    }
    private View find(View view, String name) {
        if (name.contentEquals(view.getContentDescription() == null ? "" : view.getContentDescription())) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup)view;
            for (int i=0; i<group.getChildCount(); i++) {
                View result=find(group.getChildAt(i), name);
                if (result!=null) return result;
            }
        }
        return null;
    }
    private int[] bounds(View v) throws Exception {
        return ui(() -> { int[] xy=new int[2]; v.getLocationOnScreen(xy);
            return new int[]{xy[0],xy[1],xy[0]+v.getWidth(),xy[1]+v.getHeight()}; });
    }
    private static void require(boolean valid,String message) { if (!valid) throw new AssertionError(message); }
    private void event(int action,int count,float x0,float y0,float x1,float y1) {
        MotionEvent.PointerProperties[] props=new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coords=new MotionEvent.PointerCoords[count];
        for (int i=0;i<count;i++) {
            props[i]=new MotionEvent.PointerProperties(); props[i].id=i;
            props[i].toolType=MotionEvent.TOOL_TYPE_FINGER;
            coords[i]=new MotionEvent.PointerCoords();coords[i].x=i==0?x0:x1;coords[i].y=i==0?y0:y1;
            coords[i].pressure=1; coords[i].size=.08f;
        }
        MotionEvent e=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,count,props,coords,0,0,1,1,0,0,InputDevice.SOURCE_TOUCHSCREEN,0);
        try { sendPointerSync(e); } finally { e.recycle(); }
    }
    private void at(int action,int count,float width) { event(action,count,cx-width/2,cy,cx+width/2,cy); }
    private void startPinch() {
        down=SystemClock.uptimeMillis();
        at(MotionEvent.ACTION_DOWN,1,span);
        at(MotionEvent.ACTION_POINTER_DOWN | (1<<8),2,span);
    }
    private void stopPinch(float width) {
        at(MotionEvent.ACTION_POINTER_UP | (1<<8),2,width);
        at(MotionEvent.ACTION_UP,1,width);
    }
    private void pinch(float ratio) {
        startPinch();
        for(int i=1;i<=8;i++) { at(MotionEvent.ACTION_MOVE,2,span*(1+(ratio-1)*i/8));SystemClock.sleep(10); }
        stopPinch(span*ratio);
    }
    private boolean visible() throws Exception { return ui(() -> dial.isShown()); }
    private String label() throws Exception { return ui(() -> framing.getText().toString()); }
    private double value(String regexp) throws Exception {
        Matcher m=Pattern.compile(regexp).matcher(label());require(m.find(),"Invalid readout "+label());
        return Double.parseDouble(m.group(1));
    }
    private double zoom() throws Exception { return value("([0-9.]+)×"); }
    private void tapPreset(String z) throws Exception {
        View preset=ui(() -> find(activity.getWindow().getDecorView(),"Zoom "+z+"x"));
        require(preset!=null,"Missing "+z+"x preset");
        int[] box=bounds(preset);float x=(box[0]+box[2])/2f,y=(box[1]+box[3])/2f;
        down=SystemClock.uptimeMillis();event(MotionEvent.ACTION_DOWN,1,x,y,0,0);event(MotionEvent.ACTION_UP,1,x,y,0,0);
    }
    /** Wait for a main-relative zoom target without assuming a device lens topology. */
    private void expectZoom(double target) throws Exception {
        long start=SystemClock.uptimeMillis();
        while (SystemClock.uptimeMillis()-start<5500 && Math.abs(zoom()-target)>.035) SystemClock.sleep(25);
        require(Math.abs(zoom()-target)<.035,"Expected "+target+"; "+label());
        require(label().contains("mm equiv."),"Missing focal-length readout; "+label());
        if (!label().contains("\u2014 mm equiv.")) require(value("([0-9.]+) mm equiv")>0,"Non-positive focal length");
        measurements.append("  ").append(label()).append("  observed after ").append(SystemClock.uptimeMillis()-start).append(" ms\n");
    }
    private void check() throws Exception {
        Intent intent=getTargetContext().getPackageManager().getLaunchIntentForPackage("dev.a55.lens");
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK);
        activity=startActivitySync(intent);
        sampler=new HandlerThread("gesture-metrics");sampler.start();
        ui(() -> {activity.getWindow().addOnFrameMetricsAvailableListener(metrics,new Handler(sampler.getLooper()));return null;});
        dial=ui(() -> find(activity.getWindow().getDecorView(),"Radial zoom wheel"));
        finder=ui(() -> find(activity.getWindow().getDecorView(),"Camera viewfinder"));
        framing=(TextView)ui(() -> find(activity.getWindow().getDecorView(),"Zoom framing"));
        require(dial!=null && finder!=null && framing!=null,"Missing zoom controls");
        SystemClock.sleep(1300);
        int[] view=bounds(finder);
        cx=(view[0]+view[2])/2f;cy=view[1]+.33f*(view[3]-view[1]);span=.22f*(view[2]-view[0]);
        startPinch();SystemClock.sleep(2350);require(visible(),"Hidden during stationary two-finger hold");
        int[] read=bounds(framing), wheel=bounds(dial);
        require(read[3]<=wheel[1] && Math.abs(read[0]+read[2]-wheel[0]-wheel[2])<=2,"Readout overlaps or is off-center");
        double initialZoom=zoom();
        require(initialZoom>=.1 && initialZoom<=100,"Initial zoom out of range: "+label());
        require(label().contains("mm equiv."),"Initial readout missing focal length; "+label());
        stopPinch(span);
        double beforePinch=zoom();
        pinch(1.35f);SystemClock.sleep(700);
        require(zoom()>beforePinch,"Pinch-in did not increase zoom ("+beforePinch+" -> "+zoom()+")");
        tapPreset("2");expectZoom(2);
        double focalAtTwo = label().contains("\u2014 mm equiv.") ? -1 : value("([0-9.]+) mm equiv");
        if (focalAtTwo > 0) {
            double nearTwo = zoom();
            require(Math.abs(nearTwo - 2.0) <= .035, "Preset 2x drift: " + nearTwo);
            require(label().contains("mm equiv."), "Readout lost focal length at 2x");
        }
        tapPreset("5");expectZoom(5);
        tapPreset("10");expectZoom(10);
        require(focalAtTwo <= 0 || Math.abs(value("([0-9.]+) mm equiv") - focalAtTwo * 5) <= 12,
            "Equivalent framing is not proportional to main-relative zoom");
        // Keep one of the pinch contacts on the wheel, then drag without lifting it.
        startPinch();
        float wheelY=(wheel[1]+wheel[3])/2f;
        event(MotionEvent.ACTION_MOVE,2,cx-span/2,wheelY,cx+span/2,wheelY);
        double before=zoom();
        event(MotionEvent.ACTION_POINTER_UP|(1<<8),2,cx-span/2,wheelY,cx+span/2,wheelY);
        event(MotionEvent.ACTION_MOVE,1,cx-span/2,wheelY,0,0);
        require(Math.abs(zoom()-before)<.015,"Jump on pinch-to-wheel handoff");
        event(MotionEvent.ACTION_MOVE,1,cx-span/2-65,wheelY,0,0);
        require(zoom()>before,"Remaining wheel pointer failed to drag");
        event(MotionEvent.ACTION_UP,1,cx-span/2-65,wheelY,0,0);
        // Re-grab the wheel as its idle dismissal starts and keep it open on touch.
        SystemClock.sleep(2040);startPinch();SystemClock.sleep(350);require(visible(),"Failed to reverse retraction");
        stopPinch(span);
        for(int i=0;i<8 && zoom()<100;i++) { pinch(2.5f); SystemClock.sleep(180); }
        expectZoom(100);
        for(int i=0;i<10;i++) { pinch(.22f); SystemClock.sleep(120); }
        double minimum=zoom();
        require(minimum>=.1 && minimum<=1.0,"Unexpected minimum zoom "+minimum+" ("+label()+")");
        require(label().contains("mm equiv."),"Minimum zoom lost focal readout; "+label());
        SystemClock.sleep(2600);require(!visible(),"Wheel still open after idle deadline");
        measurements.append("PASS hold, bounds, bidirectional switching, pinch+wheel, reversal, rapid gestures, min/max and idle.\n");
        ui(() -> {activity.getWindow().removeOnFrameMetricsAvailableListener(metrics);activity.finish();return null;});
        sampler.quitSafely();sampler.join();
        synchronized(frameTimes) {
            require(!frameTimes.isEmpty(),"Missing frame timing samples");
            Collections.sort(frameTimes);
            int n=frameTimes.size();
            measurements.append(String.format(Locale.US,"UI frames=%d overDeadline=%d (%.1f%%) callbacksDropped=%d p50=%.2f ms p95=%.2f ms peakSampledPss=%d KiB%n",
                n,misses,100.0*misses/n,lost,frameTimes.get(n/2)/1e6,frameTimes.get((int)(.95*(n-1)))/1e6,peakPss));
        }
    }
    @Override public void onCreate(Bundle args) { super.onCreate(args);start(); }
    @Override public void onStart() {
        Bundle result=new Bundle();
        try { check();result.putString("stream",measurements.toString());finish(Activity.RESULT_OK,result); }
        catch(Throwable e) { result.putString("stream",measurements+android.util.Log.getStackTraceString(e));finish(Activity.RESULT_CANCELED,result); }
    }
}

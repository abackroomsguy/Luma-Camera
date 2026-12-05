package dev.luma.comptestdriver;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ContentResolver;
import android.provider.MediaStore;
import android.content.ContentUris;
import android.database.Cursor;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.os.Debug;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.MotionEvent;
import android.widget.TextView;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;

public class PhotoTest extends Instrumentation {
    private Activity activity;
    private SharedPreferences prefs;
    private ContentResolver media;
    private final StringBuilder log=new StringBuilder();
    private long largestPss;
    private <T> T ui(Callable<T> action) throws Exception {
        FutureTask<T> call=new FutureTask<>(action);runOnMainSync(call);return call.get();
    }
    private static void must(boolean ok,String message){if(!ok)throw new AssertionError(message);}
    private static View find(View v,String name){
        if(name.contentEquals(v.getContentDescription()==null?"":v.getContentDescription()) ||
            (v instanceof TextView && name.contentEquals(((TextView)v).getText()))) return v;
        if(v instanceof ViewGroup){
            ViewGroup group=(ViewGroup)v;
            for(int i=0;i<group.getChildCount();i++){View child=find(group.getChildAt(i),name);if(child!=null)return child;}
        }
        return null;
    }
    private void click(String name) throws Exception {
        ui(()->{View v=find(activity.getWindow().getDecorView(),name);
            must(v!=null && v.isShown(),"Missing control "+name);
            while(!v.isClickable() && v.getParent() instanceof View)v=(View)v.getParent();
            must(v.performClick(),"Could not click "+name);return null;});
    }
    private void launch(String mode,boolean night,String profile) throws Exception {
        prefs.edit().putString("photoMode",mode).putBoolean("photoNight",night).putBoolean("photoHdr",true)
            .putString("photoProfile",profile).putBoolean("photoReconstruct",false)
            .putBoolean("autoDevelop",false).putString("enhance","OFF").putBoolean("raw",false).commit();
        Intent intent=getTargetContext().getPackageManager().getLaunchIntentForPackage("dev.luma.comptest");
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK);
        activity=startActivitySync(intent);
    }
    private Object field(String name) throws Exception {
        java.lang.reflect.Field f=activity.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(activity);
    }
    private void waitForLens(String expected) throws Exception {
        long deadline=SystemClock.elapsedRealtime()+12000;
        do {
            if(ui(()->Boolean.TRUE.equals(field("ready")) && field("lensStatus").toString().endsWith("ID "+expected)))return;
            SystemClock.sleep(60);
        } while(SystemClock.elapsedRealtime()<deadline);
        throw new AssertionError("Camera did not report lens "+expected+" ready: "+state());
    }
    private String state() throws Exception {
        return ui(()->field("lensStatus")+" / "+((TextView)field("message")).getText()+" / "+
            activity.getClass().getMethod("getLastDevelopment$main").invoke(activity));
    }
    private Uri latest(){
        String rows=prefs.getString("history","");
        return rows.isEmpty()?null:Uri.parse(rows.split("\n")[0]);
    }
    private byte[] digest(Uri uri) throws Exception {
        MessageDigest md=MessageDigest.getInstance("SHA-256");
        try(InputStream in=media.openInputStream(uri)){
            byte[] buf=new byte[32768];int n;while((n=in.read(buf))!=-1)md.update(buf,0,n);
        }return md.digest();
    }
    private boolean isDisplayedCrop(Uri uri){
        try(Cursor c=media.query(uri,new String[]{MediaStore.MediaColumns.DISPLAY_NAME},null,null,null)){
            return c!=null && c.moveToFirst() && c.getString(0).endsWith("-digital.jpg");
        }
    }
    private String dimensions(Uri uri) throws Exception {
        BitmapFactory.Options info=new BitmapFactory.Options();info.inJustDecodeBounds=true;
        try(InputStream in=media.openInputStream(uri)){BitmapFactory.decodeStream(in,null,info);}
        must(info.outWidth>0 && info.outHeight>0,"Invalid image "+uri);
        return info.outWidth+"x"+info.outHeight;
    }
    private void compareSource() throws Exception {
        long deadline=SystemClock.elapsedRealtime()+8000;
        do {
            if(ui(()->{
                View v=find(activity.getWindow().getDecorView(),"Hold for original");
                if(v==null || !v.isShown()) return false;
                long now=SystemClock.uptimeMillis();
                MotionEvent down=MotionEvent.obtain(now,now,MotionEvent.ACTION_DOWN,5,5,0);
                MotionEvent up=MotionEvent.obtain(now,now+1,MotionEvent.ACTION_UP,5,5,0);
                try {
                    v.dispatchTouchEvent(down);
                    must("Original".contentEquals(((TextView)v).getText()),"Original did not appear during hold");
                    v.dispatchTouchEvent(up);
                    must("Hold for original".contentEquals(((TextView)v).getText()),"Release did not restore development");
                } finally { down.recycle();up.recycle(); }
                return true;
            }))return;
            SystemClock.sleep(80);
        } while(SystemClock.elapsedRealtime()<deadline);
        throw new AssertionError("Missing original comparison");
    }
    private void shot(String mode,boolean night,String profile,String zoom) throws Exception {
        launch(mode,night,profile);
        waitForLens("2");
        if(!zoom.equals("1")){click("Zoom "+zoom+"x");waitForLens("0");}
        Uri previous=latest(),first=null,output=null;
        long start=SystemClock.elapsedRealtime(),atFirst=0;
        byte[] before=null;
        boolean galleryOpen=false;
        click("Shutter");
        while(SystemClock.elapsedRealtime()-start<55000){
            Uri last=latest();
            if(last!=null && !last.equals(previous)){
                String linked=prefs.getString("compare:"+last,null);
                if(first==null){
                    first=linked==null?last:Uri.parse(linked);
                    before=digest(first);atFirst=SystemClock.elapsedRealtime()-start;
                    if(mode.equals("SMART")){
                        click("Recent photos");
                        galleryOpen=true;
                    }
                }
                if(linked!=null || (mode.equals("INSTANT") && isDisplayedCrop(last))){output=last;break;}
            }
            largestPss=Math.max(largestPss,Debug.getPss());
            SystemClock.sleep(140);
        }
        if(output==null) throw new AssertionError("Missing "+mode+" output at "+zoom+
            "x, first original observed="+(first!=null)+", current state="+state());
        long total=SystemClock.elapsedRealtime()-start;
        String report=(String)ui(()->activity.getClass().getMethod("getLastDevelopment$main").invoke(activity));
        must(java.util.Arrays.equals(before,digest(first)),"Saved source was overwritten");
        if(!mode.equals("INSTANT")){
            must(!output.equals(first),"Expected separate derivative");
            if(!galleryOpen) click("Recent photos");
            compareSource();
        }
        log.append(String.format(Locale.US,"%s %s night=%s zoom=%s original=%s result=%s observedOriginalMs=%d observedResultMs=%d peakSampledPssKiB=%d thermal=%d\n",
            mode,profile,night,zoom,dimensions(first),dimensions(output),atFirst,total,largestPss,
            getTargetContext().getSystemService(PowerManager.class).getCurrentThermalStatus()));
        log.append(report).append("\n");android.util.Log.i("LumaAcceptance",log.toString());
        ui(()->{activity.finish();return null;});SystemClock.sleep(400);
    }
    private void cleanTestCaptures(long startSeconds) {
        Uri collection=MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        String where="owner_package_name=? AND relative_path=? AND date_added>=? AND _display_name LIKE ?";
        String[] args={"dev.luma.comptest","DCIM/A55 Lens/",Long.toString(startSeconds),"Lens-%"};
        java.util.ArrayList<Long> ids=new java.util.ArrayList<>();
        try(Cursor c=media.query(collection,new String[]{"_id"},where,args,null)){
            if(c!=null)while(c.moveToNext())ids.add(c.getLong(0));
        }
        for(long id:ids) media.delete(ContentUris.withAppendedId(collection,id),null,null);
    }
    private void test() throws Exception {
        prefs=getTargetContext().getSharedPreferences("controls",0);
        media=getTargetContext().getContentResolver();
        long startSeconds=System.currentTimeMillis()/1000;
        try {
        shot("INSTANT",false,"Natural","1");
        shot("SMART",false,"Natural","1");
        shot("MAXIMUM",true,"Luma Signature","2");
        shot("DESKTOP_ULTRA",false,"Neutral","3");
        } finally {cleanTestCaptures(startSeconds);}
        log.append("PASS ordinary shutters, local offline modes, separate outputs, retained source and gallery comparison\n");
    }
    @Override public void onCreate(Bundle args){super.onCreate(args);start();}
    @Override public void onStart(){
        Bundle result=new Bundle();
        try{test();result.putString("stream",log.toString());finish(Activity.RESULT_OK,result);}
        catch(Throwable e){result.putString("stream",log+android.util.Log.getStackTraceString(e));finish(Activity.RESULT_CANCELED,result);}
    }
}

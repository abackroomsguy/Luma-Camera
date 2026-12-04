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
        SystemClock.sleep(1800);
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
    private void shot(String mode,boolean night,String profile,String zoom) throws Exception {
        launch(mode,night,profile);
        if(!zoom.equals("1")){click("Zoom "+zoom+"x");SystemClock.sleep(1750);}
        Uri previous=latest(),first=null,output=null;
        long start=SystemClock.elapsedRealtime(),atFirst=0;
        byte[] before=null;
        click("Shutter");
        while(SystemClock.elapsedRealtime()-start<55000){
            Uri last=latest();
            if(last!=null && !last.equals(previous)){
                String linked=prefs.getString("compare:"+last,null);
                if(first==null){
                    first=linked==null?last:Uri.parse(linked);
                    before=digest(first);atFirst=SystemClock.elapsedRealtime()-start;
                }
                if(linked!=null || (mode.equals("INSTANT") && isDisplayedCrop(last))){output=last;break;}
            }
            largestPss=Math.max(largestPss,Debug.getPss());
            SystemClock.sleep(140);
        }
        must(output!=null,"Missing "+mode+" output at "+zoom+"x");
        long total=SystemClock.elapsedRealtime()-start;
        String report=(String)ui(()->activity.getClass().getMethod("getLastDevelopment$main").invoke(activity));
        must(java.util.Arrays.equals(before,digest(first)),"Saved source was overwritten");
        if(!mode.equals("INSTANT")){
            must(!output.equals(first),"Expected separate derivative");
            click("Recent photos");SystemClock.sleep(850);
            must(ui(()->{View compare=find(activity.getWindow().getDecorView(),"Hold for original");
                return compare!=null && compare.isShown();}),"Missing original comparison");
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

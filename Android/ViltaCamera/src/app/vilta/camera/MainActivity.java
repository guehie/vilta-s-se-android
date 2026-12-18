package app.vilta.camera;

import android.Manifest.permission;
import android.app.*;
import android.bluetooth.BluetoothManager;
import android.content.Intent;
import android.content.pm.*;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.os.*;
import android.provider.MediaStore;
import android.provider.Settings;
import android.view.*;
import android.widget.*;

public final class MainActivity extends Activity implements ViltaLink.Listener, Lens.Listener {
    private static final int MINT=0xffbff5cf, INK=0xff101614, SOFT=0xffbbcac4, RED=0xffff625d;
    private static final int CAMERA=1, MIC=2, NEARBY=3;
    private Lens lens;
    private ViltaLink link;
    private TextView connection, hint, zoom;
    private Button connect, system, shutter, flip, movie, openCamera, pair;
    private FrameLayout finder;
    private LinearLayout controls;
    private ScrollView home;
    private TextView pairingHint;
    private Intent stock;
    private boolean inside, openAfterSwitch;
    private Chronometer elapsed;
    private boolean busy, linked, systemAvailable, active, wheelZoom=true;
    private Toast toast;

    private int dp(int value) { return Math.round(value*getResources().getDisplayMetrics().density); }
    private GradientDrawable shape(int color,int radius) {
        GradientDrawable d=new GradientDrawable();
        d.setCornerRadius(dp(radius)); d.setColor(color); return d;
    }
    private TextView text(String title,int size,int color) {
        TextView t=new TextView(this);
        t.setText(title); t.setTextSize(size); t.setTextColor(color);
        t.setGravity(Gravity.CENTER_VERTICAL);
        return t;
    }
    private Button button(String title,int bg,int fg,View.OnClickListener action) {
        Button b=new Button(this);
        b.setBackground(shape(bg,28)); b.setTextColor(fg); b.setAllCaps(false);
        b.setTextSize(14); b.setText(title); b.setMinWidth(0); b.setMinimumWidth(0);
        b.setPadding(dp(15),0,dp(15),0); b.setOnClickListener(action);
        return b;
    }
    private LinearLayout row() {
        LinearLayout r=new LinearLayout(this);
        r.setGravity(Gravity.CENTER); r.setPadding(dp(16),dp(8),dp(16),dp(8));
        return r;
    }
    private LinearLayout.LayoutParams fill() {return new LinearLayout.LayoutParams(0,-2,1);}
    // Open the actual preinstalled app as if launched from the home screen.
    // Never use a capture-for-result intent or substitute a third-party camera.
    private Intent stockCamera() {
        PackageManager pm=getPackageManager();
        for(String pkg:new String[]{"com.android.camera","com.vivo.camera"}) {
            try {
                ApplicationInfo app=pm.getApplicationInfo(pkg,PackageManager.MATCH_SYSTEM_ONLY);
                if(!app.enabled) continue;
                Intent launch=pm.getLaunchIntentForPackage(pkg);
                if(launch!=null) return launch;
            } catch(PackageManager.NameNotFoundException ignored) {}
        }
        Intent intent=new Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA);
        ResolveInfo info=pm.resolveActivity(intent,PackageManager.MATCH_DEFAULT_ONLY | PackageManager.MATCH_SYSTEM_ONLY);
        if(info==null || info.activityInfo==null || !info.activityInfo.exported ||
                "android".equals(info.activityInfo.packageName)) return null;
        return intent.setClassName(info.activityInfo.packageName,info.activityInfo.name);
    }
    private void launchStock() {
        if(stock!=null) {
            try {startActivity(stock);return;}
            catch(RuntimeException ignored) { /* Some ROMs restrict launching the camera. */ }
        }
        new AlertDialog.Builder(this).setTitle("请从桌面打开原厂相机")
                .setMessage("系统未提供可直接打开的相机入口。已配对的云台快门仍可在原厂相机里尝试使用。")
                .setPositiveButton("知道了",null).show();
    }
    private void openStock() {
        if(linked && systemAvailable) {
            openAfterSwitch=true;
            link.useSystemCamera();
        } else {
            link.close();
            launchStock();
        }
    }
    private void addHome(LinearLayout page) {
        stock=stockCamera();
        boolean vivo="vivo".equalsIgnoreCase(Build.MANUFACTURER) || "vivo".equalsIgnoreCase(Build.BRAND);
        home=new ScrollView(this); home.setFillViewport(true);
        LinearLayout content=new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL); content.setGravity(Gravity.CENTER_VERTICAL);
        content.setPadding(dp(26),dp(20),dp(26),dp(24));
        ImageView logo=new ImageView(this); logo.setImageResource(getApplicationInfo().icon);
        content.addView(logo,dp(64),dp(64));
        TextView title=text("用"+(vivo?" vivo ":"系统")+"相机拍摄",28,Color.WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD); title.setPadding(0,dp(16),0,dp(8));
        content.addView(title);
        TextView intro=text("直接打开原厂相机。在相机中选择镜头、色彩和录像规格，照片与视频由它保存。",15,SOFT);
        intro.setLineSpacing(dp(4),1); intro.setPadding(0,0,0,dp(24)); content.addView(intro);
        openCamera=button(vivo?"打开 vivo 相机":"打开系统相机",MINT,INK,v -> openStock());
        content.addView(openCamera,-1,dp(54));
        pairingHint=text("",14,SOFT); pairingHint.setLineSpacing(dp(4),1);
        pairingHint.setPadding(0,dp(22),0,dp(12)); content.addView(pairingHint);
        pair=button("配对云台快门",0xff263b34,MINT,v -> {
            openAfterSwitch=false; link.useSystemCamera();
        });
        content.addView(pair,-1,dp(50));
        Button fallback=button("改用内置相机",Color.TRANSPARENT,SOFT,v -> showInside(true));
        content.addView(fallback,-1,dp(54));
        home.addView(content,-1,-2); page.addView(home,new LinearLayout.LayoutParams(-1,0,1));
    }
    private void showInside(boolean show) {
        if(lens.recording()) return;
        inside=show;
        if(!show) lens.pause();
        home.setVisibility(show ? View.GONE : View.VISIBLE);
        finder.setVisibility(show ? View.VISIBLE : View.GONE);
        controls.setVisibility(show ? View.VISIBLE : View.GONE);
        if(show) {
            if(has(permission.CAMERA)) lens.resume();
            else ask(permission.CAMERA,CAMERA);
        }
        refresh();
    }
    private void buildView() {
        LinearLayout page=new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL); page.setBackgroundColor(INK);
        LinearLayout top=row(), identity=new LinearLayout(this);
        identity.setOrientation(LinearLayout.VERTICAL);
        TextView name=text("VILTA  S / SE",17,Color.WHITE);
        name.setTypeface(Typeface.DEFAULT_BOLD); name.setLetterSpacing(.04f);
        connection=text("",12,SOFT);
        identity.addView(name); identity.addView(connection);
        identity.setPadding(0,0,dp(10),0);
        top.addView(identity,fill());
        connect=button("连接云台",MINT,INK,v -> {
            if(busy || linked) { link.close(); onStatus("已断开",false,false,false); }
            else search();
        });
        top.addView(connect,-2,dp(48)); page.addView(top,-1,-2);

        addHome(page);
        finder=new FrameLayout(this);
        finder.setBackgroundColor(Color.BLACK);
        lens=new Lens(this,this);
        finder.addView(lens);
        hint=text("点击快门启用相机",15,SOFT);
        hint.setGravity(Gravity.CENTER); hint.setPadding(dp(18),0,dp(18),0);
        finder.addView(hint,new FrameLayout.LayoutParams(-1,-2,Gravity.CENTER));
        elapsed=new Chronometer(this); elapsed.setTextColor(Color.WHITE); elapsed.setTextSize(15);
        elapsed.setBackground(shape(0xe5ba262d,20)); elapsed.setPadding(dp(12),dp(4),dp(12),dp(4));
        FrameLayout.LayoutParams timerParams=new FrameLayout.LayoutParams(-2,-2,Gravity.TOP|Gravity.CENTER_HORIZONTAL);
        timerParams.topMargin=dp(10); finder.addView(elapsed,timerParams);
        zoom=text("1.0×",14,MINT); zoom.setBackground(shape(0x99000000,24));
        zoom.setPadding(dp(10),dp(6),dp(10),dp(6));
        FrameLayout.LayoutParams zip=new FrameLayout.LayoutParams(-2,-2,Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        zip.bottomMargin=dp(12); finder.addView(zoom,zip);
        system=button("返回原厂相机入口",0xdd213831,MINT,v -> showInside(false));
        FrameLayout.LayoutParams sp=new FrameLayout.LayoutParams(-2,dp(48),Gravity.END|Gravity.TOP);
        sp.setMargins(0,dp(8),dp(10),0); finder.addView(system,sp);
        page.addView(finder,new LinearLayout.LayoutParams(-1,0,1));

        controls=row();
        flip=button("翻转",0xff26332e,Color.WHITE,v -> lens.flip());
        movie=button("录像",0xff3d2625,0xffffaba8,v -> record());
        shutter=button("",Color.WHITE,INK,v -> {if(lens.recording()) record();else snap();});
        LinearLayout.LayoutParams center=new LinearLayout.LayoutParams(dp(68),dp(68));
        center.setMargins(dp(22),0,dp(22),0);
        controls.addView(flip,-2,dp(48)); controls.addView(shutter,center); controls.addView(movie,-2,dp(48));
        page.addView(controls,-1,-2); setContentView(page);
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(INK); getWindow().setNavigationBarColor(INK);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildView();
        link=new ViltaLink(this,this);
        onStatus("请先断开旧手机上的 FVShare",false,false,false);
        showInside(false);
    }
    @Override protected void onResume() {
        super.onResume(); active=true;
        if(inside && has(permission.CAMERA)) lens.resume();
    }
    @Override protected void onPause() { active=false; lens.pause(); super.onPause(); }
    @Override protected void onStop() {
        link.close(); if(linked || busy) onStatus("连接已断开，点右侧重新连接",false,false,false);
        super.onStop();
    }
    @Override protected void onDestroy() { lens.dispose(); super.onDestroy(); }
    @Override public void onBackPressed() {
        if(!inside) super.onBackPressed();
        else if(lens.recording()) notice("请先停止录像");
        else showInside(false);
    }

    private boolean has(String p) { return checkSelfPermission(p)==PackageManager.PERMISSION_GRANTED; }
    private void ask(String p,int code) {requestPermissions(new String[]{p},code);}
    private void search() {
        if(!has(permission.BLUETOOTH_CONNECT) || !has(permission.BLUETOOTH_SCAN)) {
            requestPermissions(new String[]{permission.BLUETOOTH_SCAN,permission.BLUETOOTH_CONNECT},NEARBY);
            return;
        }
        BluetoothManager bm=getSystemService(BluetoothManager.class);
        if(bm==null || bm.getAdapter()==null) {notice("手机没有可用的蓝牙适配器");return;}
        if(!bm.getAdapter().isEnabled()) { notice("请先开启蓝牙，再点连接云台"); bluetoothSettings(); return; }
        wheelZoom=true;
        link.scan();
    }
    @Override public void onRequestPermissionsResult(int request,String[] names,int[] results) {
        super.onRequestPermissionsResult(request,names,results);
        if(request==NEARBY) {
            if(has(permission.BLUETOOTH_SCAN) && has(permission.BLUETOOTH_CONNECT)) search();
            else onStatus("请在设置中允许访问附近设备",false,false,false);
        } else if(request==MIC) {
            notice(has(permission.RECORD_AUDIO)?"麦克风已开启，请再按一次录像":"录像需要麦克风权限");
        } else if(request==CAMERA) {
            if(!has(permission.CAMERA)) notice("未授权相机，仍可连接云台");
            else if(active && inside) lens.resume();
        }
    }
    private void bluetoothSettings() {
        try {startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));}
        catch(RuntimeException e) {notice("请手动打开手机蓝牙设置");}
    }
    @Override public void onStatus(String message,boolean working,boolean connected,boolean supported) {
        busy=working; linked=connected; systemAvailable=supported;
        connection.setText(message); connection.setTextColor(linked?MINT:SOFT);
        connect.setText(working?"取消":connected?"断开":"连接云台");
        if(working) pairingHint.setText(message);
        else if(!connected) pairingHint.setText("首次设置快门，请点右上角「连接云台」。已在系统蓝牙配对 VILTA 的手机可以直接打开相机。");
        else if(supported) pairingHint.setText("首次使用请点「配对云台快门」，在蓝牙设置里选择 VILTA 开头的设备。配对完成后返回这里打开相机。");
        else if(link.hasFirmwareVersion()) pairingHint.setText("该固件低于 01.00.02.40。可用原厂相机屏幕快门，或改用内置相机接收云台按键。");
        else pairingHint.setText("尚未读到固件版本。可直接打开原厂相机，或改用内置相机接收云台按键。");
        refresh();
    }
    @Override public void onSystemCamera() {
        if(active) {
            if(openAfterSwitch) { openAfterSwitch=false; launchStock(); }
            else {
                onStatus("配对 VILTA 后返回此页",false,false,false);
                bluetoothSettings();
            }
        }
    }
    @Override public void onButton(int command,int value) {
        if(!active || !linked || !inside) return;
        switch(command) {
            case 0x2d:
                if(value==1) snap();
                else if(value==2 || (value==0 && lens.recording())) record();
                break;
            case 0x13: lens.flip(); break;
            case 0x34: wheelZoom=value==0; break;
            case 0x35: if(wheelZoom) lens.wheel(value); break;
        }
    }

    private boolean allowed() {
        if(!has(permission.CAMERA)) {ask(permission.CAMERA,CAMERA);return false;}
        if(!lens.ready()) {lens.resume();notice("相机就绪后再按一次");return false;}
        return true;
    }
    private void snap() {if(!lens.recording() && allowed()) lens.photo();}
    private void record() {
        if(!allowed()) return;
        if(!lens.recording() && !has(permission.RECORD_AUDIO)) {ask(permission.RECORD_AUDIO,MIC);return;}
        lens.toggleRecord();
    }
    @Override public void notice(String info) {
        if(toast!=null) toast.cancel();
        toast=Toast.makeText(this,info,Toast.LENGTH_SHORT); toast.show();
    }
    @Override public void refresh() {
        boolean rec=lens.recording(), working=lens.busy();
        hint.setVisibility(!working && !lens.ready()?View.VISIBLE:View.GONE);
        zoom.setVisibility(lens.ready()?View.VISIBLE:View.GONE); zoom.setText(lens.zoomLabel());
        system.setVisibility(!rec && !working ?View.VISIBLE:View.GONE);
        pair.setVisibility(linked && systemAvailable ?View.VISIBLE:View.GONE);
        openCamera.setEnabled(!busy); openCamera.setAlpha(busy?.5f:1f);
        elapsed.setVisibility(rec?View.VISIBLE:View.GONE);
        if(rec) { elapsed.setBase(lens.startedAt()); elapsed.start(); } else elapsed.stop();
        flip.setEnabled(!working && !rec); flip.setAlpha(flip.isEnabled()?1f:.45f);
        flip.setContentDescription(lens.isFront()?"切换到后置镜头":"切换到前置镜头");
        shutter.setEnabled(!working); shutter.setAlpha(working?.45f:1f);
        shutter.setBackground(shape(rec?RED:Color.WHITE,rec?16:40));
        shutter.setContentDescription(rec?"结束录像":"拍照");
        movie.setText(rec?"停止":"录像"); movie.setEnabled(!working);
        connect.setEnabled(!rec); connect.setAlpha(rec?.45f:1f);
    }
}

package app.vilta.camera;

import android.app.Activity;
import android.content.*;
import android.graphics.ImageFormat;
import android.hardware.camera2.*;
import android.hardware.camera2.params.*;
import android.media.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.util.*;
import android.view.*;
import android.widget.FrameLayout;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;
import static android.hardware.camera2.CameraCharacteristics.*;
import static android.hardware.camera2.CaptureRequest.*;
import static android.provider.MediaStore.MediaColumns.*;

final class Lens extends FrameLayout implements SurfaceHolder.Callback {
    interface Listener { void refresh(); void notice(String text); }
    private final Activity screen;
    private final Listener ui;
    private final CameraManager manager;
    private final SurfaceView preview;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService photos = Executors.newSingleThreadExecutor();
    private CameraDevice camera;
    private CameraCaptureSession session;
    private CaptureRequest.Builder repeating;
    private ImageReader reader;
    private MediaRecorder recorder;
    private ParcelFileDescriptor videoFile;
    private Uri videoUri;
    private Size size;
    private int generation, sensor, afMode;
    private boolean front, granted, available, opening, taking, configuring;
    private float maxZoom=1, zoom=1;
    private long started;
    private final Runnable shotExpired=this::onShotExpired;
    private void onShotExpired() {
        taking=false;
        ui.notice("拍照超时，请重新打开相机");
        ui.refresh();
    }

    Lens(Activity a, Listener l) {
        super(a);
        screen=a; ui=l;
        manager=a.getSystemService(CameraManager.class);
        preview=new SurfaceView(a);
        addView(preview, new LayoutParams(-1,-1,Gravity.CENTER));
        preview.getHolder().addCallback(this);
    }

    boolean recording() { return started!=0; }
    long startedAt() { return started; }
    boolean busy() { return taking || opening || configuring; }
    boolean ready() { return session!=null && !busy(); }
    String zoomLabel() { return String.format(Locale.US,"%.1f×",zoom); }
    boolean isFront() { return front; }
    void resume() { granted=true; open(); }
    void pause() { granted=false; closeCamera(); }
    void dispose() { pause(); photos.shutdown(); }
    public void surfaceCreated(SurfaceHolder holder) { available=true; open(); }
    public void surfaceChanged(SurfaceHolder h,int format,int w,int hgt) { requestLayout(); }
    public void surfaceDestroyed(SurfaceHolder h) { available=false; closeCamera(); }

    private int rotation() {
        int display=screen.getDisplay().getRotation()*90;
        return (sensor+(front ? display : -display)+360)%360;
    }
    @Override protected void onMeasure(int w, int h) {
        super.onMeasure(w,h);
        if(size==null) return;
        double ratio=(double)size.getWidth()/size.getHeight();
        if(rotation()%180!=0) ratio=1/ratio;
        int width=Math.min(getMeasuredWidth(),(int)Math.round(getMeasuredHeight()*ratio));
        preview.measure(MeasureSpec.makeMeasureSpec(width,MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec((int)Math.round(width/ratio),MeasureSpec.EXACTLY));
    }
    private static int area(Size s) { return s.getWidth()*s.getHeight(); }
    private static double aspect(Size s) { return (double)s.getWidth()/s.getHeight(); }
    private void open() {
        if(!available || !granted || camera!=null || opening) return;
        int ticket=++generation;
        opening=true; ui.refresh();
        try {
            for(String id:manager.getCameraIdList()) {
                CameraCharacteristics c=manager.getCameraCharacteristics(id);
                if(c.get(LENS_FACING)!=(front ? LENS_FACING_FRONT : LENS_FACING_BACK)) continue;
                StreamConfigurationMap map=c.get(SCALER_STREAM_CONFIGURATION_MAP);
                if(map==null) continue;
                List<Size> movies=Arrays.asList(map.getOutputSizes(MediaRecorder.class));
                Optional<Size> common=Arrays.stream(map.getOutputSizes(SurfaceHolder.class))
                        .filter(s -> s.getWidth()<=1920 && s.getHeight()<=1080 && movies.contains(s))
                        .max(Comparator.comparingInt(Lens::area));
                if(!common.isPresent()) continue;
                size=common.get();
                sensor=c.get(SENSOR_ORIENTATION);
                Range<Float> range=c.get(CONTROL_ZOOM_RATIO_RANGE);
                maxZoom=range==null ? 1f : Math.min(range.getUpper(),10f);
                zoom=1;
                int[] af=c.get(CONTROL_AF_AVAILABLE_MODES);
                afMode=Arrays.stream(af).anyMatch(x -> x==CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        ? CONTROL_AF_MODE_CONTINUOUS_PICTURE : CONTROL_AF_MODE_OFF;
                preview.getHolder().setFixedSize(size.getWidth(),size.getHeight());
                requestLayout();
                Size jpeg=Arrays.stream(map.getOutputSizes(ImageFormat.JPEG))
                        .filter(s -> area(s)<=16000000)
                        .min(Comparator.<Size>comparingDouble(s -> Math.abs(aspect(s)-aspect(size)))
                                .thenComparingInt(s -> -area(s))).orElse(map.getOutputSizes(ImageFormat.JPEG)[0]);
                reader=ImageReader.newInstance(jpeg.getWidth(),jpeg.getHeight(),ImageFormat.JPEG,2);
                reader.setOnImageAvailableListener(this::imageReady, main);
                manager.openCamera(id,new CameraDevice.StateCallback() {
                    public void onOpened(CameraDevice d) {
                        if(generation!=ticket) {d.close(); return;}
                        camera=d; opening=false; configure(false);
                    }
                    public void onDisconnected(CameraDevice d) { onError(d,0); }
                    public void onError(CameraDevice d,int error) {
                        d.close();
                        if(generation==ticket) fail("相机已断开，点快门重试 ("+error+")");
                    }
                }, main);
                return;
            }
            fail("这枚镜头没有可用的预览尺寸，请切换镜头");
        } catch (CameraAccessException|RuntimeException e) { fail("无法打开相机，请检查权限或关闭其他相机应用"); }
    }
    private void fail(String msg) { closeCamera(); ui.notice(msg); }
    private void closeCamera() {
        generation++; main.removeCallbacks(shotExpired);
        if(recorder!=null) finishVideo();
        if(session!=null) session.close();
        if(camera!=null) camera.close();
        if(reader!=null) reader.close();
        session=null; camera=null; repeating=null; reader=null;
        configuring=opening=taking=false; ui.refresh();
    }

    private void configure(boolean movie) {
        int ticket=++generation;
        configuring=true; ui.refresh();
        if(session!=null) session.close();
        session=null;
        try {
            Surface view=preview.getHolder().getSurface();
            Surface other=movie ? recorder.getSurface() : reader.getSurface();
            repeating=camera.createCaptureRequest(movie ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
            repeating.addTarget(view);
            if(movie) repeating.addTarget(other);
            repeating.set(CONTROL_AF_MODE,afMode);
            List<OutputConfiguration> outputs=Arrays.asList(new OutputConfiguration(view),new OutputConfiguration(other));
            camera.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,outputs,
                    screen.getMainExecutor(),new CameraCaptureSession.StateCallback() {
                public void onConfigured(CameraCaptureSession s) {
                    if(ticket!=generation) {s.close();return;}
                    session=s;
                    try {
                        applyPreview();
                        if(movie) { recorder.start(); started=SystemClock.elapsedRealtime(); }
                        configuring=false; ui.refresh();
                    } catch(CameraAccessException|RuntimeException e) { fail("相机启动失败，点快门重试"); }
                }
                public void onConfigureFailed(CameraCaptureSession s) {
                    s.close();
                    if(ticket==generation) fail("镜头不支持当前模式，请切换镜头");
                }
            }));
        } catch(CameraAccessException|RuntimeException e) { fail("无法配置相机，点快门重试"); }
    }
    private void applyPreview() throws CameraAccessException {
        if(maxZoom>1) repeating.set(CONTROL_ZOOM_RATIO,zoom);
        session.setRepeatingRequest(repeating.build(),null,main);
    }
    void wheel(int delta) {
        if(!ready() || maxZoom<=1) return;
        zoom=Math.max(1,Math.min(maxZoom,zoom+delta*(maxZoom-1)/100f));
        try { applyPreview(); ui.refresh(); }
        catch(CameraAccessException|RuntimeException e) { ui.notice("镜头暂不支持变焦"); }
    }
    void flip() {
        if(recording() || busy()) return;
        closeCamera(); front=!front; open();
    }

    private Uri pending(boolean video) throws IOException {
        ContentValues row=new ContentValues();
        row.put(DISPLAY_NAME,"VILTA_"+System.currentTimeMillis()+(video?".mp4":".jpg"));
        row.put(MIME_TYPE,video?"video/mp4":"image/jpeg");
        row.put(RELATIVE_PATH,"DCIM/VILTA");
        row.put(IS_PENDING,1);
        Uri uri=screen.getContentResolver().insert(video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                : MediaStore.Images.Media.EXTERNAL_CONTENT_URI,row);
        if(uri==null) throw new IOException("MediaStore insert failed");
        return uri;
    }
    private boolean publish(Uri uri,boolean ok) {
        if(uri==null) return false;
        ContentResolver store=screen.getContentResolver();
        try {
            if(!ok) {store.delete(uri,null,null);return false;}
            ContentValues row=new ContentValues(); row.put(IS_PENDING,0);
            return store.update(uri,row,null,null)==1;
        } catch(RuntimeException e) {return false;}
    }
    void photo() {
        if(!ready() || recording()) {open();return;}
        try {
            CaptureRequest.Builder shot=camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            shot.addTarget(reader.getSurface());
            shot.set(JPEG_ORIENTATION,rotation());
            shot.set(CONTROL_AF_MODE,afMode);
            if(maxZoom>1) shot.set(CONTROL_ZOOM_RATIO,zoom);
            taking=true; ui.refresh(); main.postDelayed(shotExpired,5000);
            session.capture(shot.build(),new CameraCaptureSession.CaptureCallback() {
                public void onCaptureFailed(CameraCaptureSession s,CaptureRequest req,CaptureFailure f) {
                    if(s==session) {main.removeCallbacks(shotExpired); taking=false; ui.notice("拍照失败"); ui.refresh();}
                }
            },main);
        } catch(CameraAccessException|RuntimeException e) { fail("拍照失败，请重新打开相机"); }
    }
    private void imageReady(ImageReader source) {
        if(source!=reader) return;
        try(Image image=source.acquireNextImage()) {
            if(image==null) return;
            ByteBuffer bytes=image.getPlanes()[0].getBuffer();
            byte[] data=new byte[bytes.remaining()]; bytes.get(data);
            main.removeCallbacks(shotExpired);
            photos.execute(() -> {
                Uri uri=null; boolean written=false;
                try {
                    uri=pending(false);
                    try(OutputStream file=screen.getContentResolver().openOutputStream(uri)) {
                        if(file==null) throw new IOException("No output stream");
                        file.write(data);
                    }
                    written=true;
                } catch(IOException|RuntimeException e) { Log.w("Lens","Photo write failed",e); }
                boolean saved=publish(uri,written);
                main.post(() -> {
                    if(source==reader) {taking=false; ui.refresh();}
                    if(!screen.isDestroyed()) ui.notice(saved?"照片已存入相册":"照片保存失败，请检查剩余空间");
                });
            });
        } catch(RuntimeException e) {fail("读取照片失败");}
    }

    void toggleRecord() {
        if(!ready()) {open();return;}
        if(recording()) {finishVideo();configure(false);return;}
        try {
            videoUri=pending(true);
            videoFile=screen.getContentResolver().openFileDescriptor(videoUri,"rw");
            if(videoFile==null) throw new IOException("No video file");
            recorder=new MediaRecorder(screen);
            recorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setVideoSize(size.getWidth(),size.getHeight());
            recorder.setVideoFrameRate(30);
            recorder.setVideoEncodingBitRate(area(size)*6);
            recorder.setOrientationHint(rotation());
            recorder.setOutputFile(videoFile.getFileDescriptor());
            recorder.setOnErrorListener((r,what,extra) -> {if(r==recorder) fail("录制发生错误");});
            recorder.setOnInfoListener((r,what,extra) -> {
                if(r==recorder && what==MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) toggleRecord();
            });
            recorder.prepare();
            configure(true);
        } catch(IOException|RuntimeException e) { finishVideo(); ui.notice("无法录像，请检查麦克风和剩余空间"); }
    }
    private void finishVideo() {
        boolean ok=false;
        if(recorder!=null) {
            try {
                if(recording()) {recorder.stop();ok=true;}
            } catch(RuntimeException e) {Log.w("Lens","Incomplete recording",e);}
            recorder.release(); recorder=null;
        }
        if(videoFile!=null) try {videoFile.close();} catch(IOException e) {Log.w("Lens","Close failed",e);}
        boolean saved=publish(videoUri,ok);
        if(recording()) ui.notice(saved?"视频已存入相册":"视频未能保存，请检查时长和剩余空间");
        videoUri=null; videoFile=null; started=0;
    }
}

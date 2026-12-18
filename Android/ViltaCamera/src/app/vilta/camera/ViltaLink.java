package app.vilta.camera;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.widget.ArrayAdapter;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;

@SuppressLint("MissingPermission") // MainActivity requests SCAN and CONNECT before starting.
@SuppressWarnings("deprecation")
final class ViltaLink {
    interface Listener {
        void onStatus(String text, boolean busy, boolean connected, boolean canSystemCamera);
        void onButton(int command, int value);
        void onSystemCamera();
    }

    private static final UUID FM300 = UUID.fromString("1f050001-9aa7-4b28-a611-e20af1f9dd79");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private final Activity activity;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ArrayDeque<byte[]> writes = new ArrayDeque<>();
    private BluetoothLeScanner scanner;
    private ScanCallback scanCallback;
    private AlertDialog picker;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic tx, rx;
    private boolean subscribed, ready, switching, supportsSystem;
    private String version;
    private int lastKey;
    private long lastPress;
    private final Runnable timeout = () -> finish("云台响应超时，请重新连接");

    ViltaLink(Activity activity, Listener listener) {
        this.activity = activity;
        this.listener = listener;
    }

    boolean hasFirmwareVersion() { return version != null; }

    void scan() {
        if (picker != null || gatt != null) return;
        ArrayList<BluetoothDevice> devices = new ArrayList<>();
        ArrayAdapter<String> names = new ArrayAdapter<>(activity, android.R.layout.simple_list_item_1);
        try {
            BluetoothAdapter adapter = activity.getSystemService(BluetoothManager.class).getAdapter();
            scanner = adapter == null ? null : adapter.getBluetoothLeScanner();
            if (scanner == null) {
                finish("请开启蓝牙后重试");
                return;
            }
            picker = new AlertDialog.Builder(activity)
                    .setTitle("正在搜索 VILTA-S / SE…")
                    .setAdapter(names, (dialog, index) -> {
                        if (dialog == picker) connect(devices.get(index));
                    })
                    .setNegativeButton("取消", (dialog, which) -> close())
                    .setOnCancelListener(dialog -> close())
                    .show();
            scanCallback = new ScanCallback() {
                @Override public void onScanResult(int type, ScanResult result) {
                    if (this != scanCallback) return;
                    BluetoothDevice device = result.getDevice();
                    if (devices.contains(device)) return;
                    ScanRecord record = result.getScanRecord();
                    boolean matches = record != null && record.getServiceUuids() != null
                            && record.getServiceUuids().contains(new ParcelUuid(FM300));
                    String name = record == null ? null : record.getDeviceName();
                    try {
                        if (name == null) name = device.getName();
                    } catch (SecurityException denied) {
                        finish("请允许访问附近设备");
                        return;
                    }
                    if (!matches && (name == null || !name.regionMatches(true, 0, "VILTA", 0, 5))) return;
                    devices.add(device);
                    names.add((name == null ? "VILTA-S / SE" : name) + "   ·   " + device.getAddress().substring(12));
                    picker.setTitle("选择你的云台");
                }

                @Override public void onScanFailed(int error) {
                    if (this == scanCallback) finish("搜索失败（" + error + "），请稍后重试");
                }
            };
            listener.onStatus("正在搜索云台…", true, false, false);
            scanner.startScan(scanCallback);
            main.postDelayed(() -> {
                stopScan();
                if (devices.isEmpty()) finish("未发现云台，请确认已开机并断开旧手机");
                else listener.onStatus("请选择云台", true, false, false);
            }, 10000);
        } catch (SecurityException | IllegalStateException error) {
            finish("请检查蓝牙和附近设备权限");
        }
    }

    private void stopScan() {
        ScanCallback callback = scanCallback;
        scanCallback = null;
        if (scanner != null && callback != null) {
            try { scanner.stopScan(callback); } catch (SecurityException | IllegalStateException ignored) {}
        }
        scanner = null;
    }

    private void connect(BluetoothDevice device) {
        main.removeCallbacksAndMessages(null);
        stopScan();
        picker = null;
        listener.onStatus("正在连接 VILTA-S / SE…", true, false, false);
        try {
            gatt = device.connectGatt(activity, false, callback, BluetoothDevice.TRANSPORT_LE);
            if (gatt == null) finish("无法建立蓝牙连接");
            else main.postDelayed(timeout, 15000);
        } catch (SecurityException | IllegalStateException error) {
            finish("请检查蓝牙和附近设备权限");
        }
    }

    // Ignore callbacks queued by a previous session, including after onStop.
    private void dispatch(BluetoothGatt source, Runnable work) {
        main.post(() -> {
            if (source != gatt) return;
            try { work.run(); }
            catch (SecurityException | IllegalStateException error) { finish("蓝牙连接已中断"); }
        });
    }

    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
            dispatch(g, () -> {
                if (status != BluetoothGatt.GATT_SUCCESS || state == BluetoothProfile.STATE_DISCONNECTED)
                    finish("云台已断开，请重新连接");
                else if (state == BluetoothProfile.STATE_CONNECTED && !g.discoverServices())
                    finish("无法读取云台服务");
            });
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            dispatch(g, () -> {
                BluetoothGattService service = g.getService(FM300);
                if (status != BluetoothGatt.GATT_SUCCESS || service == null) {
                    finish("未找到 VILTA-S / SE 服务，请检查所选设备");
                    return;
                }
                for (BluetoothGattCharacteristic c : service.getCharacteristics()) {
                    if ((c.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) tx = c;
                    if ((c.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) rx = c;
                }
                BluetoothGattDescriptor descriptor = rx == null ? null : rx.getDescriptor(CCCD);
                if (tx == null || descriptor == null || !g.setCharacteristicNotification(rx, true)) {
                    finish("云台缺少可用的按键通道");
                    return;
                }
                byte[] enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
                boolean started = Build.VERSION.SDK_INT >= 33
                        ? g.writeDescriptor(descriptor, enable) == BluetoothStatusCodes.SUCCESS
                        : descriptor.setValue(enable) && g.writeDescriptor(descriptor);
                if (!started) finish("无法订阅云台按键");
            });
        }

        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            dispatch(g, () -> {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    finish("云台按键订阅失败");
                    return;
                }
                subscribed = true;
                enqueue(frame(0x3a, 0x1a, 0)); // GMU version
                if (gatt != null) enqueue(frame(0x5a, 0x57, 0)); // In-app camera
            });
        }

        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            dispatch(g, () -> {
                if (c != tx || writes.isEmpty()) return;
                main.removeCallbacks(timeout);
                byte[] sent = writes.remove();
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    finish("云台通信失败，请重新连接");
                    return;
                }
                if (sent[0] == 0x5a && sent[1] == 0x57) {
                    if (sent[2] == 1) {
                        finish("请在系统蓝牙设置中连接 VILTA");
                        listener.onSystemCamera();
                        return;
                    }
                    ready = true;
                    showConnected();
                    if (version == null) main.postDelayed(() -> {
                        if (ready && !switching && version == null) {
                            try { enqueue(frame(0x3a, 0x1a, 0)); }
                            catch (SecurityException | IllegalStateException error) { finish("云台通信中断"); }
                        }
                    }, 700);
                }
                if (!writes.isEmpty()) writeNext();
            });
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] bytes) {
            dispatch(g, () -> { if (c == rx) receive(bytes); });
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            if (Build.VERSION.SDK_INT < 33) onCharacteristicChanged(g, c, c.getValue());
        }
    };

    private static byte[] frame(int header, int command, int value) {
        byte[] bytes = new byte[20];
        bytes[0] = (byte) header;
        bytes[1] = (byte) command;
        bytes[2] = (byte) value;
        return bytes;
    }

    private void enqueue(byte[] bytes) {
        if (writes.size() >= 48) {
            finish("云台通信拥堵，请重新连接");
            return;
        }
        writes.add(bytes);
        if (writes.size() == 1) writeNext();
    }

    private void writeNext() {
        byte[] bytes = writes.element();
        int type = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        tx.setWriteType(type);
        boolean started = Build.VERSION.SDK_INT >= 33
                ? gatt.writeCharacteristic(tx, bytes, type) == BluetoothStatusCodes.SUCCESS
                : tx.setValue(bytes) && gatt.writeCharacteristic(tx);
        main.removeCallbacks(timeout);
        if (started) main.postDelayed(timeout, 4500);
        else finish("无法向云台发送数据");
    }

    private void receive(byte[] bytes) {
        if (!subscribed || switching || bytes == null || bytes.length < 2 || bytes.length > 20) return;
        int command = bytes[1] & 255;
        if (bytes[0] == (byte) 0xa3 && command == 0x1a && bytes.length >= 18) {
            int a = bytes[17] & 255, b = bytes[16] & 255, c = bytes[15] & 255, d = bytes[14] & 255;
            // FVShare displays each byte as two hex digits. In particular, 0x32 is "32", not "50".
            if (a == 0xff || b == 0xff || c == 0xff || d == 0xff) return;
            version = String.format(Locale.ROOT, "%02X.%02X.%02X.%02X", a, b, c, d);
            supportsSystem = version.compareTo("01.00.02.40") >= 0;
            if (ready) showConnected();
            return;
        }
        if (bytes[0] != 0x5a) return;
        // FVShare echoes the entire notification, padding short values to 20 bytes.
        byte[] ack = Arrays.copyOf(bytes, 20);
        ack[0] = (byte) 0xa5;
        enqueue(ack);
        if (!ready || (command != 0x13 && bytes.length < 3)) return;
        int value = ack[2] & 255;
        switch (command) {
            case 0x13: // Switch lens
            case 0x2d: // Stop, photo, video toggle
                if (command == 0x2d && value > 2) return;
                int key = command << 8 | value;
                long now = SystemClock.elapsedRealtime();
                if (key == lastKey && now - lastPress < 240) return;
                lastKey = key;
                lastPress = now;
                break;
            case 0x30: // Focus
            case 0x34: // Wheel mode
                break;
            case 0x35: // Signed little-endian wheel delta
                if (bytes.length < 4) return;
                value |= bytes[3] << 8;
                break;
            default: return;
        }
        listener.onButton(command, value);
    }

    private void showConnected() {
        String detail = version == null ? "已连接" : "固件 " + version;
        listener.onStatus("VILTA-S / SE · " + detail, false, true, supportsSystem);
    }

    void useSystemCamera() {
        if (!ready || switching || !supportsSystem) return;
        switching = true;
        listener.onStatus("正在切换至系统相机…", true, false, false);
        try { enqueue(frame(0x5a, 0x57, 1)); }
        catch (SecurityException | IllegalStateException error) { finish("无法切换相机模式"); }
    }

    void close() {
        if (picker != null || gatt != null || scanner != null) finish("云台未连接");
    }

    private void finish(String message) {
        main.removeCallbacksAndMessages(null);
        stopScan();
        if (picker != null) picker.dismiss();
        picker = null;
        BluetoothGatt old = gatt;
        gatt = null;
        if (old != null) {
            try { old.disconnect(); } catch (SecurityException | IllegalStateException ignored) {}
            try { old.close(); } catch (SecurityException | IllegalStateException ignored) {}
        }
        tx = rx = null;
        writes.clear();
        subscribed = ready = switching = supportsSystem = false;
        version = null;
        lastKey = 0;
        listener.onStatus(message, false, false, false);
    }
}

package online.bridgegames.tellopilot;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.DisplayCutout;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity implements TelloClient.Listener {

    private static final float[] SPEEDS = {0.3f, 0.6f, 1.0f};

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private TelloClient client;
    private H264Parser parser;
    private VideoDecoder decoder;
    private final VideoRecorder recorder = new VideoRecorder();

    private ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback netCallback;
    private Network telloNetwork;

    private AspectTextureView video;
    private View waitPanel, controls;
    private TextView tvWait, tvConn, tvBattery, tvHeight, tvTime, tvWifi, tvRec, tvLog;
    private final java.util.ArrayDeque<String> logLines = new java.util.ArrayDeque<>();
    private String rcLine = "RC: 0 0 0 0";
    private long lastRcUiMs;
    private Button btnRecord, btnSpeed;
    private JoystickView stickLeft, stickRight;

    private int speedIdx = 1;
    private float lx, ly, rx, ry;
    private int connState = TelloClient.STATE_IDLE;
    private boolean wifiConnected, onTelloWifi;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);
        hideSystemBars();

        video = findViewById(R.id.video);
        waitPanel = findViewById(R.id.waitPanel);
        controls = findViewById(R.id.controls);
        tvWait = findViewById(R.id.tvWait);
        tvConn = findViewById(R.id.tvConn);
        tvBattery = findViewById(R.id.tvBattery);
        tvHeight = findViewById(R.id.tvHeight);
        tvTime = findViewById(R.id.tvTime);
        tvWifi = findViewById(R.id.tvWifi);
        tvRec = findViewById(R.id.tvRec);
        tvLog = findViewById(R.id.tvLog);
        tvLog.setOnClickListener(v -> v.setAlpha(v.getAlpha() > 0.5f ? 0.15f : 1f));
        btnRecord = findViewById(R.id.btnRecord);
        btnSpeed = findViewById(R.id.btnSpeed);
        stickLeft = findViewById(R.id.stickLeft);
        stickRight = findViewById(R.id.stickRight);

        controls.setOnApplyWindowInsetsListener((v, insets) -> {
            int pad = (int) (12 * getResources().getDisplayMetrics().density);
            int l = pad, t = pad, r = pad, b = pad;
            DisplayCutout cut = insets.getDisplayCutout();
            if (cut != null) {
                l += cut.getSafeInsetLeft();
                t += cut.getSafeInsetTop();
                r += cut.getSafeInsetRight();
                b += cut.getSafeInsetBottom();
            }
            v.setPadding(l, t, r, b);
            return insets;
        });

        decoder = new VideoDecoder(() -> ui.post(this::refreshWaitPanel));
        parser = new H264Parser(au -> {
            decoder.decode(au);
            recorder.onAccessUnit(au);
        });
        client = new TelloClient(this, (data, len) -> parser.push(data, len));

        video.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                decoder.setSurface(new Surface(st));
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) { }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                decoder.setSurface(null);
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) { }
        });

        stickLeft.setLabels("góra", "dół   ⟲ obrót ⟳");
        stickRight.setLabels("przód", "tył   ← boki →");
        stickLeft.setListener((x, y) -> { lx = x; ly = y; pushRc(); });
        stickRight.setListener((x, y) -> { rx = x; ry = y; pushRc(); });

        findViewById(R.id.btnWifi).setOnClickListener(v -> openWifiSettings());

        findViewById(R.id.btnTakeoff).setOnClickListener(v -> {
            if (requireReady()) client.send("takeoff");
        });
        findViewById(R.id.btnLand).setOnClickListener(v -> {
            if (requireReady()) client.send("land");
        });
        View emergency = findViewById(R.id.btnEmergency);
        emergency.setOnClickListener(v ->
                toast("Przytrzymaj przycisk, aby natychmiast wyłączyć silniki"));
        emergency.setOnLongClickListener(v -> {
            client.send("emergency");
            toast("Silniki wyłączone");
            return true;
        });

        findViewById(R.id.btnPhoto).setOnClickListener(v -> takePhoto());
        btnRecord.setOnClickListener(v -> toggleRecording());
        btnSpeed.setOnClickListener(v -> {
            speedIdx = (speedIdx + 1) % SPEEDS.length;
            updateSpeedLabel();
            pushRc();
        });
        updateSpeedLabel();
        refreshWaitPanel();
    }

    @Override
    protected void onStart() {
        super.onStart();
        cm = getSystemService(ConnectivityManager.class);
        NetworkRequest req = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build();
        netCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                ui.post(() -> {
                    wifiConnected = true;
                    refreshWaitPanel();
                });
            }

            @Override
            public void onLinkPropertiesChanged(Network network, LinkProperties lp) {
                boolean tello = isTelloSubnet(lp);
                ui.post(() -> onWifiLink(network, tello));
            }

            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                int dbm = caps.getSignalStrength();
                ui.post(() -> {
                    if (network.equals(telloNetwork) && dbm != NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED) {
                        tvWifi.setText(String.format(Locale.ROOT, "Wi‑Fi %d dBm", dbm));
                        tvWifi.setTextColor(dbm < -75 ? 0xFFFF6B6B : 0xFFFFFFFF);
                    }
                });
            }

            @Override
            public void onLost(Network network) {
                ui.post(() -> {
                    if (network.equals(telloNetwork)) disconnectTello();
                    wifiConnected = false;
                    onTelloWifi = false;
                    refreshWaitPanel();
                });
            }
        };
        cm.registerNetworkCallback(req, netCallback);
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (recorder.isActive()) toggleRecording();
        if (cm != null && netCallback != null) {
            try { cm.unregisterNetworkCallback(netCallback); } catch (Exception ignored) { }
        }
        disconnectTello();
        wifiConnected = false;
        onTelloWifi = false;
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    // --------------------------------------------------------------- sieć

    private static boolean isTelloSubnet(LinkProperties lp) {
        if (lp == null) return false;
        for (LinkAddress a : lp.getLinkAddresses()) {
            String ip = a.getAddress().getHostAddress();
            if (ip != null && ip.startsWith("192.168.10.")) return true;
        }
        return false;
    }

    private void onWifiLink(Network network, boolean tello) {
        wifiConnected = true;
        onTelloWifi = tello;
        if (tello && !network.equals(telloNetwork)) {
            telloNetwork = network;
            cm.bindProcessToNetwork(network);
            client.start(network);
        } else if (!tello && network.equals(telloNetwork)) {
            disconnectTello();
        }
        refreshWaitPanel();
    }

    private void disconnectTello() {
        stickLeft.reset();
        stickRight.reset();
        client.stop();
        parser.reset();
        decoder.release();
        if (cm != null) cm.bindProcessToNetwork(null);
        telloNetwork = null;
        connState = TelloClient.STATE_IDLE;
        tvBattery.setText("Bateria –");
        tvHeight.setText("Wys. –");
        tvTime.setText("Lot –");
        tvWifi.setText("Wi‑Fi –");
    }

    private void openWifiSettings() {
        try {
            startActivity(new Intent(Settings.Panel.ACTION_WIFI));
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
        }
    }

    // --------------------------------------------------------- sterowanie

    private void pushRc() {
        float s = SPEEDS[speedIdx];
        client.setRc(axis(rx, s), axis(ry, s), axis(ly, s), axis(lx, s));
    }

    private static int axis(float v, float speed) {
        if (Math.abs(v) < 0.06f) return 0; // martwa strefa
        return Math.round(v * 100f * speed);
    }

    private void updateSpeedLabel() {
        btnSpeed.setText(String.format(Locale.ROOT, "Prędkość %d%%", Math.round(SPEEDS[speedIdx] * 100)));
    }

    private boolean requireReady() {
        if (client.isReady()) return true;
        toast("Dron nie jest jeszcze połączony");
        return false;
    }

    // ------------------------------------------------------ zdjęcia/wideo

    private void takePhoto() {
        if (!decoder.hasPicture()) {
            toast("Brak obrazu z kamery");
            return;
        }
        final Bitmap bmp = video.getBitmap(960, 720);
        if (bmp == null) {
            toast("Nie udało się zrobić zdjęcia");
            return;
        }
        video.animate().alpha(0.3f).setDuration(80).withEndAction(() -> video.animate().alpha(1f).setDuration(120));
        io.execute(() -> {
            try {
                MediaSaver.saveJpeg(this, bmp, "Tello_" + stamp() + ".jpg");
                ui.post(() -> toast("Zdjęcie zapisane w Galerii (Pictures/Tello)"));
            } catch (Exception e) {
                ui.post(() -> toast("Błąd zapisu zdjęcia: " + e.getMessage()));
            } finally {
                bmp.recycle();
            }
        });
    }

    private void toggleRecording() {
        if (!recorder.isActive()) {
            if (!decoder.hasPicture()) {
                toast("Brak obrazu z kamery");
                return;
            }
            recorder.start(new File(getCacheDir(), "rec_" + stamp() + ".mp4"));
            btnRecord.setText("■ STOP");
            tvRec.setVisibility(View.VISIBLE);
        } else {
            final File f = recorder.stop();
            btnRecord.setText("● NAGRYWAJ");
            tvRec.setVisibility(View.GONE);
            if (f == null) {
                toast("Nagranie było puste");
                return;
            }
            io.execute(() -> {
                try {
                    MediaSaver.saveMp4(getApplicationContext(), f, "Tello_" + stamp() + ".mp4");
                    ui.post(() -> toast("Film zapisany w Galerii (Movies/Tello)"));
                } catch (Exception e) {
                    ui.post(() -> toast("Błąd zapisu filmu: " + e.getMessage()));
                }
            });
        }
    }

    private static String stamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(new Date());
    }

    // -------------------------------------------------- TelloClient.Listener

    @Override
    public void onConnectionState(int state, String message) {
        ui.post(() -> {
            connState = state;
            switch (state) {
                case TelloClient.STATE_CONNECTED:
                    tvConn.setText("● Połączono");
                    tvConn.setTextColor(0xFF7CFC7C);
                    break;
                case TelloClient.STATE_CONNECTING:
                    tvConn.setText("● Łączę…");
                    tvConn.setTextColor(0xFFFFD166);
                    break;
                case TelloClient.STATE_LOST:
                    tvConn.setText("● Brak sygnału");
                    tvConn.setTextColor(0xFFFF6B6B);
                    break;
                default:
                    tvConn.setText("● Rozłączono");
                    tvConn.setTextColor(0xFFBBBBBB);
                    break;
            }
            refreshWaitPanel();
        });
    }

    @Override
    public void onTelemetry(int battery, int heightCm, int flightTimeSec, int tempC) {
        ui.post(() -> {
            if (battery >= 0) {
                tvBattery.setText(String.format(Locale.ROOT, "Bateria %d%%", battery));
                tvBattery.setTextColor(battery <= 15 ? 0xFFFF6B6B : battery <= 30 ? 0xFFFFD166 : 0xFFFFFFFF);
            }
            if (heightCm >= 0) {
                tvHeight.setText(String.format(Locale.ROOT, "Wys. %.1f m", heightCm / 100f));
            }
            if (flightTimeSec >= 0) {
                tvTime.setText(String.format(Locale.ROOT, "Lot %d:%02d", flightTimeSec / 60, flightTimeSec % 60));
            }
        });
    }

    @Override
    public void onDroneResponse(String command, String response) {
        String r = response.toLowerCase(Locale.ROOT);
        if (!r.startsWith("error")) return;
        ui.post(() -> {
            if ("takeoff".equals(command)) {
                toast("Dron nie wystartował (" + response + "). Sprawdź baterię i postaw go na płaskim podłożu.");
            } else {
                toast("Dron: " + response);
            }
        });
    }

    @Override
    public void onLog(String line) {
        ui.post(() -> {
            logLines.addLast(line);
            while (logLines.size() > 5) logLines.removeFirst();
            renderLog();
        });
    }

    @Override
    public void onRcSent(int roll, int pitch, int throttle, int yaw) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastRcUiMs < 200 && (roll | pitch | throttle | yaw) != 0) return;
        lastRcUiMs = now;
        final String line = "RC wysyłane: boki " + roll + "  przód " + pitch + "  góra " + throttle + "  obrót " + yaw;
        ui.post(() -> {
            rcLine = line;
            renderLog();
        });
    }

    private void renderLog() {
        StringBuilder sb = new StringBuilder(rcLine);
        for (String l : logLines) sb.append('\n').append(l);
        tvLog.setText(sb);
    }

    // --------------------------------------------------------------- UI

    private void refreshWaitPanel() {
        boolean picture = decoder.hasPicture();
        String msg = null;
        if (!wifiConnected) {
            msg = "Włącz drona i połącz telefon z siecią Wi‑Fi „TELLO‑…”";
        } else if (!onTelloWifi) {
            msg = "Telefon jest w innej sieci Wi‑Fi.\nPołącz się z siecią „TELLO‑…”";
        } else if (connState != TelloClient.STATE_CONNECTED) {
            msg = "Łączę z dronem…";
        } else if (!picture) {
            msg = "Połączono. Czekam na obraz z kamery…";
        }
        waitPanel.setVisibility(msg == null ? View.GONE : View.VISIBLE);
        if (msg != null) tvWait.setText(msg);
        findViewById(R.id.btnWifi).setVisibility(
                (!wifiConnected || !onTelloWifi) ? View.VISIBLE : View.GONE);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    @SuppressWarnings("deprecation")
    private void hideSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        }
    }
}

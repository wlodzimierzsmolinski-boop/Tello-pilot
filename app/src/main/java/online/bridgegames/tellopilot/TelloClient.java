package online.bridgegames.tellopilot;

import android.net.Network;
import android.os.SystemClock;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Komunikacja z dronem Tello przez oficjalne Tello SDK (UDP):
 * komendy na 192.168.10.1:8889, telemetria na porcie 8890, wideo H.264 na porcie 11111.
 * Wszystkie gniazda są przypinane do sieci Wi‑Fi drona, żeby Android nie wysyłał
 * pakietów przez dane komórkowe (sieć drona nie ma internetu).
 */
public class TelloClient {

    public static final int STATE_IDLE = 0;
    public static final int STATE_CONNECTING = 1;
    public static final int STATE_CONNECTED = 2;
    public static final int STATE_LOST = 3;

    public interface Listener {
        void onConnectionState(int state, String message);
        void onTelemetry(int batteryPct, int heightCm, int flightTimeSec, int tempC);
        void onDroneResponse(String command, String response);
        void onLog(String line);
        void onRcSent(int roll, int pitch, int throttle, int yaw);
    }

    public interface VideoSink {
        void onVideoPacket(byte[] data, int length);
    }

    private static final String DRONE_IP = "192.168.10.1";
    private static final int CMD_PORT = 8889;
    private static final int STATE_PORT = 8890;
    private static final int VIDEO_PORT = 11111;

    private final Listener listener;
    private final VideoSink videoSink;
    private final ExecutorService sender = Executors.newSingleThreadExecutor();
    private final Object handshakeLock = new Object();

    private volatile boolean running;
    private volatile boolean sdkReady;
    private volatile boolean gotOk;
    private volatile long lastStateMs;
    private volatile long lastVideoMs;
    private volatile String lastCommand = "";
    private volatile int rcRoll, rcPitch, rcThrottle, rcYaw;
    private volatile long rcPausedUntil;

    private Thread sessionThread;
    private volatile DatagramSocket cmdSocket, stateSocket, videoSocket;
    private InetAddress droneAddress;

    public TelloClient(Listener listener, VideoSink videoSink) {
        this.listener = listener;
        this.videoSink = videoSink;
    }

    public boolean isReady() {
        return running && sdkReady;
    }

    public synchronized void start(final Network network) {
        stop();
        running = true;
        sessionThread = new Thread(() -> runSession(network), "tello-session");
        sessionThread.start();
    }

    public synchronized void stop() {
        if (!running && sessionThread == null) return;
        // Ostatnia komenda: zawiśnij w miejscu (wysyłka poza wątkiem UI).
        if (sdkReady) {
            Thread t = new Thread(() -> sendRaw("rc 0 0 0 0"));
            t.start();
            try { t.join(300); } catch (InterruptedException ignored) { }
        }
        running = false;
        sdkReady = false;
        closeSockets();
        if (sessionThread != null) {
            sessionThread.interrupt();
            try { sessionThread.join(1500); } catch (InterruptedException ignored) { }
            sessionThread = null;
        }
        listener.onConnectionState(STATE_IDLE, "");
    }

    /** Wartości -100..100: roll (lewo/prawo), pitch (przód/tył), throttle (góra/dół), yaw (obrót). */
    public void setRc(int roll, int pitch, int throttle, int yaw) {
        rcRoll = clamp(roll);
        rcPitch = clamp(pitch);
        rcThrottle = clamp(throttle);
        rcYaw = clamp(yaw);
    }

    /** Wysyła komendę z wątku w tle (np. takeoff, land, emergency). */
    public void send(final String command) {
        if (!running) return;
        sender.execute(() -> {
            lastCommand = command;
            // Na czas startu/lądowania wstrzymujemy strumień "rc", żeby nie zagłuszał komendy.
            if (command.equals("takeoff") || command.equals("land")) {
                rcPausedUntil = SystemClock.elapsedRealtime() + 7000;
            }
            listener.onLog("→ " + command);
            sendRaw(command);
        });
    }

    // ------------------------------------------------------------------

    private void runSession(Network network) {
        while (running) {
            try {
                openSockets(network);
                startReceivers();
                listener.onConnectionState(STATE_CONNECTING, "Łączę z dronem…");
                if (!handshake()) break;
                lastStateMs = SystemClock.elapsedRealtime();
                lastVideoMs = 0;
                listener.onLog("← ok  (command) – tryb SDK włączony");
                sendRaw("streamon");
                listener.onConnectionState(STATE_CONNECTED, "Połączono");
                controlLoop();
            } catch (IOException e) {
                if (running) listener.onConnectionState(STATE_LOST, "Błąd sieci: " + e.getMessage());
            } finally {
                sdkReady = false;
                closeSockets();
            }
            if (!running) break;
            sleep(1000);
        }
    }

    private void openSockets(Network network) throws IOException {
        droneAddress = InetAddress.getByName(DRONE_IP);
        cmdSocket = openSocket(network, CMD_PORT);
        stateSocket = openSocket(network, STATE_PORT);
        videoSocket = openSocket(network, VIDEO_PORT);
        try { videoSocket.setReceiveBufferSize(1024 * 1024); } catch (SocketException ignored) { }
    }

    private static DatagramSocket openSocket(Network network, int port) throws IOException {
        DatagramSocket s = new DatagramSocket(null);
        s.setReuseAddress(true);
        if (network != null) network.bindSocket(s);
        s.bind(new InetSocketAddress(port));
        s.setSoTimeout(1000);
        return s;
    }

    private void closeSockets() {
        DatagramSocket a = cmdSocket, b = stateSocket, c = videoSocket;
        cmdSocket = null;
        stateSocket = null;
        videoSocket = null;
        if (a != null) a.close();
        if (b != null) b.close();
        if (c != null) c.close();
    }

    private void startReceivers() {
        final DatagramSocket cmd = cmdSocket, state = stateSocket, video = videoSocket;

        new Thread(() -> {
            byte[] buf = new byte[1024];
            while (running && !cmd.isClosed()) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    cmd.receive(p);
                    String resp = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8).trim();
                    if (!sdkReady && resp.toLowerCase(Locale.ROOT).startsWith("ok")) {
                        synchronized (handshakeLock) {
                            gotOk = true;
                            handshakeLock.notifyAll();
                        }
                    } else if (sdkReady) {
                        rcPausedUntil = 0; // dron skończył komendę – wracamy do joysticków
                        listener.onLog("← " + resp + "  (" + lastCommand + ")");
                        listener.onDroneResponse(lastCommand, resp);
                    }
                } catch (SocketTimeoutException ignored) {
                } catch (IOException e) {
                    break;
                }
            }
        }, "tello-cmd-rx").start();

        new Thread(() -> {
            byte[] buf = new byte[1024];
            while (running && !state.isClosed()) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    state.receive(p);
                    lastStateMs = SystemClock.elapsedRealtime();
                    parseState(new String(p.getData(), 0, p.getLength(), StandardCharsets.US_ASCII));
                } catch (SocketTimeoutException ignored) {
                } catch (IOException e) {
                    break;
                }
            }
        }, "tello-state-rx").start();

        Thread vt = new Thread(() -> {
            byte[] buf = new byte[2048];
            while (running && !video.isClosed()) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    video.receive(p);
                    lastVideoMs = SystemClock.elapsedRealtime();
                    videoSink.onVideoPacket(p.getData(), p.getLength());
                } catch (SocketTimeoutException ignored) {
                } catch (IOException e) {
                    break;
                } catch (RuntimeException e) {
                    // Uszkodzony pakiet wideo nie może zatrzymać odbioru.
                }
            }
        }, "tello-video-rx");
        vt.setPriority(Thread.MAX_PRIORITY);
        vt.start();
    }

    /** Wysyła "command" aż dron odpowie "ok". Zwraca false, gdy klient został zatrzymany. */
    private boolean handshake() {
        sdkReady = false;
        gotOk = false;
        while (running) {
            sendRaw("command");
            synchronized (handshakeLock) {
                if (!gotOk) {
                    try { handshakeLock.wait(1000); } catch (InterruptedException e) { return false; }
                }
                if (gotOk) {
                    sdkReady = true;
                    return true;
                }
            }
        }
        return false;
    }

    private void controlLoop() {
        long lastStreamOn = SystemClock.elapsedRealtime();
        long lastRcSent = 0;
        String lastRc = "";
        while (running) {
            long now = SystemClock.elapsedRealtime();
            if (now >= rcPausedUntil) {
                int a = rcRoll, b = rcPitch, c = rcThrottle, d = rcYaw;
                String rc = "rc " + a + " " + b + " " + c + " " + d;
                boolean moving = (a | b | c | d) != 0;
                // Ruch: 10 razy na sekundę. Bez ruchu: 2 razy na sekundę (podtrzymanie połączenia).
                long interval = (moving || !rc.equals(lastRc)) ? 100 : 500;
                if (now - lastRcSent >= interval) {
                    sendRaw(rc);
                    lastRcSent = now;
                    lastRc = rc;
                    listener.onRcSent(a, b, c, d);
                }
            }
            if (now - lastStateMs > 3000) {
                listener.onLog("! brak telemetrii od 3 s – ponowne łączenie");
                listener.onConnectionState(STATE_LOST, "Utracono połączenie z dronem – łączę ponownie…");
                return;
            }
            if (now - lastVideoMs > 3000 && now - lastStreamOn > 3000) {
                sendRaw("streamon");
                lastStreamOn = now;
            }
            if (!sleep(20)) return;
        }
    }

    private void sendRaw(String text) {
        DatagramSocket s = cmdSocket;
        InetAddress addr = droneAddress;
        if (s == null || addr == null) return;
        byte[] data = text.getBytes(StandardCharsets.US_ASCII);
        try {
            s.send(new DatagramPacket(data, data.length, addr, CMD_PORT));
        } catch (IOException ignored) {
        }
    }

    private void parseState(String s) {
        int bat = -1, h = -1, time = -1, temp = -1;
        for (String part : s.trim().split(";")) {
            int i = part.indexOf(':');
            if (i <= 0) continue;
            String key = part.substring(0, i);
            String val = part.substring(i + 1);
            try {
                switch (key) {
                    case "bat": bat = Integer.parseInt(val); break;
                    case "h": h = Integer.parseInt(val); break;
                    case "time": time = Integer.parseInt(val); break;
                    case "temph": temp = Integer.parseInt(val); break;
                    default: break;
                }
            } catch (NumberFormatException ignored) { }
        }
        listener.onTelemetry(bat, h, time, temp);
    }

    private static int clamp(int v) {
        return Math.max(-100, Math.min(100, v));
    }

    private static boolean sleep(long ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            return false;
        }
    }
}

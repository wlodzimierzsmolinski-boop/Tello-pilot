package online.bridgegames.tellopilot;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/**
 * Składa surowy strumień H.264 (Annex B) z pakietów UDP Tello w pełne klatki
 * (access units). Tello dzieli klatkę na pakiety po 1460 bajtów – krótszy
 * pakiet oznacza koniec klatki, co pozwala oddać ją bez czekania na następną.
 */
public class H264Parser {

    public static final class AccessUnit {
        public final byte[] data;      // cała klatka ze wszystkimi NAL (do dekodera)
        public final byte[] muxData;   // tylko dane obrazu, bez SPS/PPS (do pliku MP4)
        public final boolean keyFrame;
        public final byte[] sps;
        public final byte[] pps;

        AccessUnit(byte[] data, byte[] muxData, boolean keyFrame, byte[] sps, byte[] pps) {
            this.data = data;
            this.muxData = muxData;
            this.keyFrame = keyFrame;
            this.sps = sps;
            this.pps = pps;
        }
    }

    public interface Callback {
        void onAccessUnit(AccessUnit au);
    }

    private static final int TELLO_PACKET_SIZE = 1460;
    private static final int MAX_BUFFER = 4 * 1024 * 1024;

    private final Callback callback;
    private byte[] buf = new byte[256 * 1024];
    private int len;

    private byte[] sps, pps;
    private final ByteArrayOutputStream au = new ByteArrayOutputStream(128 * 1024);
    private final ByteArrayOutputStream auMux = new ByteArrayOutputStream(128 * 1024);
    private boolean auHasSlice, auKey;

    public H264Parser(Callback callback) {
        this.callback = callback;
    }

    public void reset() {
        len = 0;
        resetAu();
    }

    /** Dodaje jeden pakiet UDP ze strumienia wideo. */
    public void push(byte[] data, int length) {
        if (len + length > MAX_BUFFER) {
            reset(); // coś poszło nie tak – zaczynamy od czystej karty
        }
        if (len + length > buf.length) {
            buf = Arrays.copyOf(buf, Math.max(buf.length * 2, len + length));
        }
        System.arraycopy(data, 0, buf, len, length);
        len += length;

        int start = findStartCode(0);
        if (start < 0) {
            // Brak początku NAL – zostaw ostatnie 3 bajty (mogą być początkiem kodu startu).
            if (len > 3) {
                System.arraycopy(buf, len - 3, buf, 0, 3);
                len = 3;
            }
            return;
        }
        while (true) {
            int next = findStartCode(start + 3);
            if (next < 0) break;
            onNal(buf, start, next - start);
            start = next;
        }
        if (start > 0) {
            System.arraycopy(buf, start, buf, 0, len - start);
            len -= start;
        }

        if (length < TELLO_PACKET_SIZE) {
            // Koniec klatki: ostatni NAL jest kompletny.
            if (len > 4 && findStartCode(0) == 0) {
                onNal(buf, 0, len);
                len = 0;
            }
            finishAu();
        }
    }

    /** Indeks pierwszego bajtu kodu startu (00 00 01 lub 00 00 00 01) od pozycji from. */
    private int findStartCode(int from) {
        for (int i = from; i + 2 < len; i++) {
            if (buf[i + 2] > 1) { i += 2; continue; }
            if (buf[i] == 0 && buf[i + 1] == 0 && buf[i + 2] == 1) {
                return (i > from && buf[i - 1] == 0) ? i - 1 : i;
            }
        }
        return -1;
    }

    private void onNal(byte[] b, int off, int n) {
        int sc = (b[off + 2] == 1) ? 3 : 4;
        if (n <= sc) return;
        int header = b[off + sc] & 0xff;
        int type = header & 0x1f;
        boolean slice = (type == 1 || type == 5);
        boolean firstSliceOfFrame = slice && n > sc + 1 && (b[off + sc + 1] & 0x80) != 0;

        if ((type == 6 || type == 7 || type == 8 || type == 9 || firstSliceOfFrame) && auHasSlice) {
            finishAu();
        }

        if (type == 7) sps = Arrays.copyOfRange(b, off, off + n);
        else if (type == 8) pps = Arrays.copyOfRange(b, off, off + n);

        au.write(b, off, n);
        if (type != 7 && type != 8 && type != 9) auMux.write(b, off, n);
        if (slice) auHasSlice = true;
        if (type == 5) auKey = true;
    }

    private void finishAu() {
        if (!auHasSlice) return; // same SPS/PPS – dołączą do następnej klatki
        AccessUnit unit = new AccessUnit(au.toByteArray(), auMux.toByteArray(), auKey, sps, pps);
        resetAu();
        callback.onAccessUnit(unit);
    }

    private void resetAu() {
        au.reset();
        auMux.reset();
        auHasSlice = false;
        auKey = false;
    }
}

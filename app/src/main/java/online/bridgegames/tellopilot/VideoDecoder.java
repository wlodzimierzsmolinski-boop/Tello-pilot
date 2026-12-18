package online.bridgegames.tellopilot;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.view.Surface;

import java.nio.ByteBuffer;

/** Sprzętowe dekodowanie obrazu H.264 z Tello prosto na ekran (Surface). */
public class VideoDecoder {

    public interface Listener {
        void onFirstFrame();
    }

    private static final int WIDTH = 960;
    private static final int HEIGHT = 720;

    private final Listener listener;
    private MediaCodec codec;
    private Surface surface;
    private long frameIndex;
    private boolean firstFrameShown;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

    public VideoDecoder(Listener listener) {
        this.listener = listener;
    }

    public synchronized void setSurface(Surface s) {
        release();
        surface = s;
    }

    public synchronized boolean hasPicture() {
        return codec != null && firstFrameShown;
    }

    public synchronized void decode(H264Parser.AccessUnit au) {
        if (surface == null) return;
        if (codec == null) {
            // Dekoder startuje dopiero od klatki kluczowej z parametrami SPS/PPS.
            if (!au.keyFrame || au.sps == null || au.pps == null) return;
            try {
                start(au.sps, au.pps);
            } catch (Exception e) {
                release();
                return;
            }
        }
        try {
            int idx = codec.dequeueInputBuffer(10_000);
            if (idx >= 0) {
                ByteBuffer in = codec.getInputBuffer(idx);
                if (in != null && au.data.length <= in.capacity()) {
                    in.clear();
                    in.put(au.data);
                    codec.queueInputBuffer(idx, 0, au.data.length, frameIndex++ * 33_333L, 0);
                } else {
                    codec.queueInputBuffer(idx, 0, 0, frameIndex++ * 33_333L, 0);
                }
            }
            drain();
        } catch (Exception e) {
            // Po błędzie dekoder zostanie uruchomiony od nowa przy następnej klatce kluczowej.
            release();
        }
    }

    private void start(byte[] sps, byte[] pps) throws Exception {
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT);
        f.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
        f.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        }
        codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        codec.configure(f, surface, null, 0);
        codec.start();
        frameIndex = 0;
    }

    private void drain() {
        for (int guard = 0; guard < 16; guard++) {
            int out = codec.dequeueOutputBuffer(info, 0);
            if (out >= 0) {
                codec.releaseOutputBuffer(out, true);
                if (!firstFrameShown) {
                    firstFrameShown = true;
                    listener.onFirstFrame();
                }
            } else if (out == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return;
            }
            // INFO_OUTPUT_FORMAT_CHANGED itp. – po prostu sprawdzamy dalej
        }
    }

    public synchronized void release() {
        if (codec != null) {
            try { codec.stop(); } catch (Exception ignored) { }
            try { codec.release(); } catch (Exception ignored) { }
            codec = null;
        }
        firstFrameShown = false;
    }
}

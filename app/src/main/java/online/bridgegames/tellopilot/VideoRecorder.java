package online.bridgegames.tellopilot;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.SystemClock;

import java.io.File;
import java.nio.ByteBuffer;

/**
 * Nagrywa obraz z drona do pliku MP4 bez ponownego kodowania
 * (zapisuje oryginalny strumień H.264, więc nie obciąża telefonu).
 */
public class VideoRecorder {

    private MediaMuxer muxer;
    private int track = -1;
    private File file;
    private boolean active;
    private long firstUs;
    private long lastUs;
    private int samples;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

    public synchronized boolean isActive() {
        return active;
    }

    public synchronized void start(File outFile) {
        stopInternal();
        file = outFile;
        active = true;
        samples = 0;
    }

    public synchronized void onAccessUnit(H264Parser.AccessUnit au) {
        if (!active) return;
        try {
            if (muxer == null) {
                // Nagranie musi zacząć się od klatki kluczowej.
                if (!au.keyFrame || au.sps == null || au.pps == null) return;
                MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 960, 720);
                f.setByteBuffer("csd-0", ByteBuffer.wrap(au.sps));
                f.setByteBuffer("csd-1", ByteBuffer.wrap(au.pps));
                muxer = new MediaMuxer(file.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                track = muxer.addTrack(f);
                muxer.start();
                firstUs = SystemClock.elapsedRealtimeNanos() / 1000;
                lastUs = -1;
            }
            if (au.muxData.length == 0) return;
            long ts = SystemClock.elapsedRealtimeNanos() / 1000 - firstUs;
            if (ts <= lastUs) ts = lastUs + 1;
            lastUs = ts;
            info.set(0, au.muxData.length, ts, au.keyFrame ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
            muxer.writeSampleData(track, ByteBuffer.wrap(au.muxData), info);
            samples++;
        } catch (Exception e) {
            stopInternal();
        }
    }

    /** Kończy nagrywanie. Zwraca gotowy plik albo null, jeśli nic się nie nagrało. */
    public synchronized File stop() {
        return stopInternal();
    }

    private File stopInternal() {
        active = false;
        File result = null;
        if (muxer != null) {
            try {
                if (samples > 0) {
                    muxer.stop();
                    result = file;
                }
            } catch (Exception ignored) {
                result = null;
            }
            try { muxer.release(); } catch (Exception ignored) { }
            muxer = null;
        }
        if (result == null && file != null) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
        track = -1;
        samples = 0;
        return result;
    }
}

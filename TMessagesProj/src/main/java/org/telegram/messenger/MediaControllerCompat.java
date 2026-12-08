package org.telegram.messenger;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.media.AudioManager;
import android.net.Uri;

import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.upstream.DefaultAllocator;

import org.telegram.messenger.MediaController.CropState;
import org.telegram.messenger.secretmedia.ExtendedDefaultDataSourceFactory;
import org.telegram.tgnet.InputSerializedData;
import org.telegram.tgnet.OutputSerializedData;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;

/**
 * Fork-owned helpers used by {@link MediaController}. Upstream keeps these in org.telegram.ui classes
 * (VideoPlayer, PhotoFilterView, PhotoViewer) that this fork deleted; they live here instead of inside
 * MediaController to keep the upstream file's merge surface small. MediaController static-imports them.
 */
public final class MediaControllerCompat {

    private MediaControllerCompat() {
    }

    static class AudioPlayerWrapper implements Player.Listener {
        public interface Delegate {
            void onStateChanged(boolean playWhenReady, int playbackState);
            void onError(AudioPlayerWrapper player, Exception e);
        }

        public ExoPlayer player;
        private final DefaultTrackSelector trackSelector;
        private final ExtendedDefaultDataSourceFactory mediaDataSourceFactory;
        private Delegate delegate;
        private int lastReportedPlaybackState = ExoPlayer.STATE_IDLE;
        private boolean autoplay;
        private final boolean shouldPauseOther;

        public AudioPlayerWrapper() {
            this(true);
        }

        public AudioPlayerWrapper(boolean pauseOther) {
            this.shouldPauseOther = pauseOther;
            mediaDataSourceFactory = new ExtendedDefaultDataSourceFactory(ApplicationLoader.applicationContext, "Mozilla/5.0 (X11; Linux x86_64; rv:10.0) Gecko/20150101 Firefox/47.0 (Chrome)");
            trackSelector = new DefaultTrackSelector(ApplicationLoader.applicationContext, new AdaptiveTrackSelection.Factory());
        }

        public void setDelegate(Delegate delegate) {
            this.delegate = delegate;
        }

        private void ensurePlayerCreated() {
            if (player == null) {
                DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                        .setAllocator(new DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE))
                        .setBufferDurationsMs(DefaultLoadControl.DEFAULT_MIN_BUFFER_MS, DefaultLoadControl.DEFAULT_MAX_BUFFER_MS, 100, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS)
                        .setTargetBufferBytes(DefaultLoadControl.DEFAULT_TARGET_BUFFER_BYTES)
                        .setPrioritizeTimeOverSizeThresholds(DefaultLoadControl.DEFAULT_PRIORITIZE_TIME_OVER_SIZE_THRESHOLDS)
                        .setBackBuffer(DefaultLoadControl.DEFAULT_BACK_BUFFER_DURATION_MS, DefaultLoadControl.DEFAULT_RETAIN_BACK_BUFFER_FROM_KEYFRAME)
                        .build();
                DefaultRenderersFactory factory = new DefaultRenderersFactory(ApplicationLoader.applicationContext);
                factory.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER);
                player = new ExoPlayer.Builder(ApplicationLoader.applicationContext)
                        .setRenderersFactory(factory)
                        .setTrackSelector(trackSelector)
                        .setLoadControl(loadControl)
                        .build();
                player.addListener(this);
                player.setPlayWhenReady(autoplay);
            }
        }

        public void preparePlayer(Uri uri, String type) {
            ensurePlayerCreated();
            MediaItem mediaItem = new MediaItem.Builder().setUri(uri).build();
            MediaSource mediaSource = new ProgressiveMediaSource.Factory(mediaDataSourceFactory).createMediaSource(mediaItem);
            player.setMediaSource(mediaSource, true);
            player.prepare();
        }

        public void play() {
            autoplay = true;
            if (player != null) {
                player.setPlayWhenReady(true);
            }
        }

        public void pause() {
            autoplay = false;
            if (player != null) {
                player.setPlayWhenReady(false);
            }
        }

        public void seekTo(long positionMs) {
            if (player != null) {
                player.seekTo(positionMs);
            }
        }

        public void releasePlayer(boolean async) {
            if (player != null) {
                player.removeListener(this);
                player.release();
                player = null;
            }
        }

        public boolean isPlaying() {
            return autoplay && player != null;
        }

        public boolean isBuffering() {
            return player != null && lastReportedPlaybackState == ExoPlayer.STATE_BUFFERING;
        }

        public void setVolume(float volume) {
            if (player != null) {
                player.setVolume(volume);
            }
        }

        public void setMute(boolean value) {
            setVolume(value ? 0.0f : 1.0f);
        }

        public void setStreamType(int type) {
            if (player != null) {
                player.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(type == AudioManager.STREAM_VOICE_CALL ? C.USAGE_VOICE_COMMUNICATION : C.USAGE_MEDIA)
                        .build(), false);
            }
        }

        public void setPlaybackSpeed(float speed) {
            try {
                if (player != null) {
                    player.setPlaybackParameters(new PlaybackParameters(speed, speed > 1.0f ? 0.98f : 1.0f));
                }
            } catch (Exception ignore) {
            }
        }

        public long getDuration() {
            return player != null ? player.getDuration() : 0;
        }

        public long getCurrentPosition() {
            return player != null ? player.getCurrentPosition() : 0;
        }

        public long getBufferedPosition() {
            return player != null ? player.getBufferedPosition() : 0;
        }

        @Override
        public void onPlayerStateChanged(boolean playWhenReady, int playbackState) {
            lastReportedPlaybackState = playbackState;
            if (shouldPauseOther && playbackState == ExoPlayer.STATE_READY && playWhenReady) {
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.playerDidStartPlaying, this);
            }
            if (delegate != null) {
                delegate.onStateChanged(playWhenReady, playbackState);
            }
        }

        @Override
        public void onPlayerError(PlaybackException error) {
            if (delegate != null) {
                delegate.onError(this, error);
            }
        }
    }

    public static class CurvesValue {
        private static final int curveGranularity = 100;
        private static final int curveDataStep = 2;

        public float blacksLevel = 0.0f;
        public float shadowsLevel = 25.0f;
        public float midtonesLevel = 50.0f;
        public float highlightsLevel = 75.0f;
        public float whitesLevel = 100.0f;

        public float previousBlacksLevel = 0.0f;
        public float previousShadowsLevel = 25.0f;
        public float previousMidtonesLevel = 50.0f;
        public float previousHighlightsLevel = 75.0f;
        public float previousWhitesLevel = 100.0f;

        public float[] cachedDataPoints;

        public float[] getDataPoints() {
            if (cachedDataPoints == null) {
                interpolateCurve();
            }
            return cachedDataPoints;
        }

        public void saveValues() {
            previousBlacksLevel = blacksLevel;
            previousShadowsLevel = shadowsLevel;
            previousMidtonesLevel = midtonesLevel;
            previousHighlightsLevel = highlightsLevel;
            previousWhitesLevel = whitesLevel;
        }

        public void restoreValues() {
            blacksLevel = previousBlacksLevel;
            shadowsLevel = previousShadowsLevel;
            midtonesLevel = previousMidtonesLevel;
            highlightsLevel = previousHighlightsLevel;
            whitesLevel = previousWhitesLevel;
            interpolateCurve();
        }

        public float[] interpolateCurve() {
            float[] points = new float[]{
                    -0.001f, blacksLevel / 100.0f,
                    0.0f, blacksLevel / 100.0f,
                    0.25f, shadowsLevel / 100.0f,
                    0.5f, midtonesLevel / 100.0f,
                    0.75f, highlightsLevel / 100.0f,
                    1f, whitesLevel / 100.0f,
                    1.001f, whitesLevel / 100.0f
            };

            ArrayList<Float> dataPoints = new ArrayList<>(100);
            ArrayList<Float> interpolatedPoints = new ArrayList<>(100);

            interpolatedPoints.add(points[0]);
            interpolatedPoints.add(points[1]);

            for (int index = 1; index < points.length / 2 - 2; index++) {
                float point0x = points[(index - 1) * 2];
                float point0y = points[(index - 1) * 2 + 1];
                float point1x = points[(index) * 2];
                float point1y = points[(index) * 2 + 1];
                float point2x = points[(index + 1) * 2];
                float point2y = points[(index + 1) * 2 + 1];
                float point3x = points[(index + 2) * 2];
                float point3y = points[(index + 2) * 2 + 1];

                for (int i = 1; i < curveGranularity; i++) {
                    float t = (float) i * (1.0f / (float) curveGranularity);
                    float tt = t * t;
                    float ttt = tt * t;

                    float pix = 0.5f * (2 * point1x + (point2x - point0x) * t + (2 * point0x - 5 * point1x + 4 * point2x - point3x) * tt + (3 * point1x - point0x - 3 * point2x + point3x) * ttt);
                    float piy = 0.5f * (2 * point1y + (point2y - point0y) * t + (2 * point0y - 5 * point1y + 4 * point2y - point3y) * tt + (3 * point1y - point0y - 3 * point2y + point3y) * ttt);

                    piy = Math.max(0, Math.min(1, piy));

                    if (pix > point0x) {
                        interpolatedPoints.add(pix);
                        interpolatedPoints.add(piy);
                    }

                    if ((i - 1) % curveDataStep == 0) {
                        dataPoints.add(piy);
                    }
                }
                interpolatedPoints.add(point2x);
                interpolatedPoints.add(point2y);
            }
            interpolatedPoints.add(points[12]);
            interpolatedPoints.add(points[13]);

            cachedDataPoints = new float[dataPoints.size()];
            for (int a = 0; a < cachedDataPoints.length; a++) {
                cachedDataPoints[a] = dataPoints.get(a);
            }
            float[] retValue = new float[interpolatedPoints.size()];
            for (int a = 0; a < retValue.length; a++) {
                retValue[a] = interpolatedPoints.get(a);
            }
            return retValue;
        }

        public boolean isDefault() {
            return Math.abs(blacksLevel - 0) < 0.00001 && Math.abs(shadowsLevel - 25) < 0.00001 && Math.abs(midtonesLevel - 50) < 0.00001 && Math.abs(highlightsLevel - 75) < 0.00001 && Math.abs(whitesLevel - 100) < 0.00001;
        }

        public void serializeToStream(OutputSerializedData stream) {
            stream.writeFloat(blacksLevel);
            stream.writeFloat(shadowsLevel);
            stream.writeFloat(midtonesLevel);
            stream.writeFloat(highlightsLevel);
            stream.writeFloat(whitesLevel);
        }

        public void readParams(InputSerializedData stream, boolean exception) {
            blacksLevel = previousBlacksLevel = stream.readFloat(exception);
            shadowsLevel = previousShadowsLevel = stream.readFloat(exception);
            midtonesLevel = previousMidtonesLevel = stream.readFloat(exception);
            highlightsLevel = previousHighlightsLevel = stream.readFloat(exception);
            whitesLevel = previousWhitesLevel = stream.readFloat(exception);
        }
    }

    public static class CurvesToolValue {
        public CurvesValue luminanceCurve = new CurvesValue();
        public CurvesValue redCurve = new CurvesValue();
        public CurvesValue greenCurve = new CurvesValue();
        public CurvesValue blueCurve = new CurvesValue();
        public ByteBuffer curveBuffer;

        public int activeType;

        public final static int CurvesTypeLuminance = 0;
        public final static int CurvesTypeRed = 1;
        public final static int CurvesTypeGreen = 2;
        public final static int CurvesTypeBlue = 3;

        public CurvesToolValue() {
            curveBuffer = ByteBuffer.allocateDirect(200 * 4);
            curveBuffer.order(ByteOrder.LITTLE_ENDIAN);
        }

        public void fillBuffer() {
            curveBuffer.position(0);
            float[] luminanceCurveData = luminanceCurve.getDataPoints();
            float[] redCurveData = redCurve.getDataPoints();
            float[] greenCurveData = greenCurve.getDataPoints();
            float[] blueCurveData = blueCurve.getDataPoints();
            for (int a = 0; a < 200; a++) {
                curveBuffer.put((byte) (redCurveData[a] * 255));
                curveBuffer.put((byte) (greenCurveData[a] * 255));
                curveBuffer.put((byte) (blueCurveData[a] * 255));
                curveBuffer.put((byte) (luminanceCurveData[a] * 255));
            }
            curveBuffer.position(0);
        }

        public boolean shouldBeSkipped() {
            return luminanceCurve.isDefault() && redCurve.isDefault() && greenCurve.isDefault() && blueCurve.isDefault();
        }

        public void serializeToStream(OutputSerializedData stream) {
            luminanceCurve.serializeToStream(stream);
            redCurve.serializeToStream(stream);
            greenCurve.serializeToStream(stream);
            blueCurve.serializeToStream(stream);
        }

        public void readParams(InputSerializedData stream, boolean exception) {
            luminanceCurve.readParams(stream, exception);
            redCurve.readParams(stream, exception);
            greenCurve.readParams(stream, exception);
            blueCurve.readParams(stream, exception);
        }
    }

    interface DecodeBitmapCallback {
        Bitmap decode(BitmapFactory.Options options);
    }

    static Bitmap getScaledBitmap(DecodeBitmapCallback decode, int maxWidth, int maxHeight, boolean scale) {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        decode.decode(opts);

        opts.inJustDecodeBounds = false;
        opts.inScaled = false;

        final Runtime runtime = Runtime.getRuntime();
        final long availableMemory = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory());
        final boolean enoughMemory = (opts.outWidth * opts.outHeight * 4L + maxWidth * maxHeight * 4L) * 1.1 <= availableMemory;

        if (opts.outWidth <= maxWidth && opts.outHeight <= maxHeight) {
            return decode.decode(opts);
        }

        if (scale && enoughMemory && SharedConfig.getDevicePerformanceClass() >= SharedConfig.PERFORMANCE_CLASS_AVERAGE) {
            Bitmap bitmap = decode.decode(opts);

            final float scaleX = maxWidth / (float) bitmap.getWidth(), scaleY = maxHeight / (float) bitmap.getHeight();
            float s = Math.max(scaleX, scaleY);
            final int w = (int) (bitmap.getWidth() * s), h = (int) (bitmap.getHeight() * s);

            Bitmap scaledBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Utilities.libyuvARGBSaleBitmap(bitmap, scaledBitmap, Utilities.libyuv_ScaleFilter.Box);
            return scaledBitmap;
        } else {
            opts.inScaled = true;
            final float scaleX = maxWidth / (float) opts.outWidth;
            final float scaleY = maxHeight / (float) opts.outHeight;
            if (scaleX > scaleY) {
                opts.inDensity = opts.outWidth;
                opts.inTargetDensity = maxWidth;
            } else {
                opts.inDensity = opts.outHeight;
                opts.inTargetDensity = maxHeight;
            }
            return decode.decode(opts);
        }
    }

    static Bitmap createCroppedBitmap(Bitmap bitmap, CropState cropState, int[] extraTransform, boolean mirror) {
        try {
            int tr = (cropState.transformRotation + (extraTransform != null ? extraTransform[0] : 0)) % 360;
            int inv = extraTransform != null && extraTransform.length > 1 ? extraTransform[1] : 0;
            int w = bitmap.getWidth();
            int h = bitmap.getHeight();
            int fw = w, rotatedW = w;
            int fh = h, rotatedH = h;
            if (tr == 90 || tr == 270) {
                int temp = fw;
                fw = rotatedW = fh;
                fh = rotatedH = temp;
            }
            fw *= cropState.cropPw;
            fh *= cropState.cropPh;
            Bitmap canvasBitmap = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888);
            Matrix matrix = new Matrix();
            matrix.postTranslate(-w / 2, -h / 2);
            if (mirror && cropState.mirrored) {
                if (tr == 90 || tr == 270) {
                    matrix.postScale(1, -1);
                } else {
                    matrix.postScale(-1, 1);
                }
            }
            if (inv == 1) {
                matrix.postScale(-1, 1);
            } else if (inv == 2) {
                matrix.postScale(1, -1);
            }
            matrix.postRotate(cropState.cropRotate + tr);
            matrix.postTranslate(cropState.cropPx * rotatedW, cropState.cropPy * rotatedH);
            matrix.postScale(cropState.cropScale, cropState.cropScale);
            matrix.postTranslate(fw / 2, fh / 2);
            Canvas canvas = new Canvas(canvasBitmap);
            canvas.drawBitmap(bitmap, matrix, new Paint(Paint.FILTER_BITMAP_FLAG));
            return canvasBitmap;
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return null;
    }
}

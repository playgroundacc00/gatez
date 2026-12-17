package org.forwiroh;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Size;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.TextView;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.NotFoundException;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * QR invitation scanner built directly on Camera2 plus ZXing core decoding.
 *
 * <p>This replaces the previous unmaintained Camera1 based scanner
 * activity, which could close the app on modern devices instead of
 * scanning. Every failure path here finishes with an
 * error result for {@link MainActivity} to display; nothing throws out of
 * the activity lifecycle.
 */
public final class ScanActivity extends Activity {
    static final String EXTRA_CONTENTS = "contents";
    static final String EXTRA_ERROR = "error";

    private TextureView preview;
    private HandlerThread thread;
    private Handler background;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader reader;
    private Size previewSize;
    private final AtomicBoolean finished = new AtomicBoolean();
    private final MultiFormatReader decoder = new MultiFormatReader();

    private final TextureView.SurfaceTextureListener textureListener =
            new TextureView.SurfaceTextureListener() {
                @Override public void onSurfaceTextureAvailable(SurfaceTexture surface, int w, int h) {
                    configureTransform(w, h);
                    openCamera();
                }
                @Override public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int w, int h) {
                    configureTransform(w, h);
                }
                @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
                    return true;
                }
                @Override public void onSurfaceTextureUpdated(SurfaceTexture surface) { }
            };

    private final CameraDevice.StateCallback cameraCallback = new CameraDevice.StateCallback() {
        @Override public void onOpened(CameraDevice device) {
            camera = device;
            createSession();
        }
        @Override public void onDisconnected(CameraDevice device) {
            device.close();
            if (camera == device) camera = null;
            finishWithError("Camera was disconnected");
        }
        @Override public void onError(CameraDevice device, int error) {
            device.close();
            if (camera == device) camera = null;
            finishWithError("Camera error (" + error + ")");
        }
    };

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, Collections.singletonList(BarcodeFormat.QR_CODE));
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        decoder.setHints(hints);

        FrameLayout root = new FrameLayout(this);
        preview = new TextureView(this);
        preview.setSurfaceTextureListener(textureListener);
        root.addView(preview, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        TextView hint = new TextView(this);
        hint.setText("Point the camera at a Gatez invitation QR");
        hint.setTextColor(Color.WHITE);
        hint.setTextSize(16);
        hint.setTypeface(Typeface.DEFAULT_BOLD);
        hint.setGravity(Gravity.CENTER);
        hint.setBackground(pill(0xcc013c42));
        hint.setPadding(dp(20), dp(12), dp(20), dp(12));
        FrameLayout.LayoutParams hintParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        hintParams.topMargin = dp(20);
        hintParams.leftMargin = dp(16);
        hintParams.rightMargin = dp(16);
        root.addView(hint, hintParams);
        Button cancel = new Button(this);
        cancel.setText("Cancel");
        cancel.setAllCaps(false);
        cancel.setTextSize(16);
        cancel.setTypeface(Typeface.DEFAULT_BOLD);
        cancel.setTextColor(Color.WHITE);
        cancel.setMinHeight(dp(52));
        cancel.setPadding(dp(32), dp(12), dp(32), dp(12));
        cancel.setBackground(new RippleDrawable(ColorStateList.valueOf(0x40ffffff),
                pill(0xff15695e), pill(Color.WHITE)));
        cancel.setOnClickListener(v -> {
            if (finished.compareAndSet(false, true)) {
                setResult(RESULT_CANCELED);
                finish();
            }
        });
        FrameLayout.LayoutParams cancelParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        cancelParams.bottomMargin = dp(24);
        root.addView(cancel, cancelParams);
        setContentView(root);
    }

    @Override protected void onResume() {
        super.onResume();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            finishWithError("Camera permission is not granted");
            return;
        }
        startThread();
        if (preview.isAvailable()) {
            configureTransform(preview.getWidth(), preview.getHeight());
            openCamera();
        } else {
            preview.setSurfaceTextureListener(textureListener);
        }
    }

    @Override protected void onPause() {
        closeCamera();
        stopThread();
        super.onPause();
    }

    @Override protected void onDestroy() {
        closeCamera();
        stopThread();
        super.onDestroy();
    }

    private void startThread() {
        if (thread != null) return;
        thread = new HandlerThread("forwiroh-qr-scan");
        thread.start();
        background = new Handler(thread.getLooper());
    }

    private void stopThread() {
        if (thread == null) return;
        thread.quitSafely();
        try {
            thread.join(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        thread = null;
        background = null;
    }

    private void openCamera() {
        if (finished.get() || camera != null || background == null) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            finishWithError("Camera permission is not granted");
            return;
        }
        try {
            CameraManager manager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
            if (manager == null) {
                finishWithError("Camera service is unavailable");
                return;
            }
            String chosen = null;
            CameraCharacteristics chosenInfo = null;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics info = manager.getCameraCharacteristics(id);
                Integer facing = info.get(CameraCharacteristics.LENS_FACING);
                if (chosen == null || (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK)) {
                    chosen = id;
                    chosenInfo = info;
                    if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) break;
                }
            }
            if (chosen == null || chosenInfo == null) {
                finishWithError("No camera is available on this device");
                return;
            }
            StreamConfigurationMap map = chosenInfo.get(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) {
                finishWithError("Camera does not expose a usable configuration");
                return;
            }
            Size imageSize = chooseSize(map.getOutputSizes(ImageReader.class), 1280, 720);
            previewSize = imageSize == null ? null : chooseSize(
                    map.getOutputSizes(SurfaceTexture.class),
                    imageSize.getWidth(), imageSize.getHeight());
            if (imageSize == null || previewSize == null) {
                finishWithError("Camera does not support a usable preview size");
                return;
            }
            reader = ImageReader.newInstance(
                    imageSize.getWidth(), imageSize.getHeight(), ImageFormat.YUV_420_888, 2);
            reader.setOnImageAvailableListener(this::onFrame, background);
            SurfaceTexture texture = preview.getSurfaceTexture();
            if (texture == null) {
                finishWithError("Camera preview is unavailable");
                return;
            }
            texture.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            manager.openCamera(chosen, cameraCallback, background);
        } catch (CameraAccessException | SecurityException | IllegalArgumentException e) {
            finishWithError("Could not open the camera: " + message(e));
        }
    }

    private void createSession() {
        if (finished.get() || camera == null || reader == null || background == null) return;
        try {
            SurfaceTexture texture = preview.getSurfaceTexture();
            if (texture == null) {
                finishWithError("Camera preview is unavailable");
                return;
            }
            texture.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            Surface previewSurface = new Surface(texture);
            List<Surface> surfaces = Arrays.asList(previewSurface, reader.getSurface());
            camera.createCaptureSession(surfaces, new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession configured) {
                    if (finished.get() || camera == null) {
                        configured.close();
                        return;
                    }
                    session = configured;
                    try {
                        CaptureRequest.Builder request =
                                camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                        request.addTarget(previewSurface);
                        request.addTarget(reader.getSurface());
                        request.set(CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                        request.set(CaptureRequest.CONTROL_AE_MODE,
                                CaptureRequest.CONTROL_AE_MODE_ON);
                        session.setRepeatingRequest(request.build(), null, background);
                    } catch (CameraAccessException | IllegalStateException e) {
                        finishWithError("Could not start the camera preview: " + message(e));
                    }
                }
                @Override public void onConfigureFailed(CameraCaptureSession configured) {
                    finishWithError("Could not configure the camera");
                }
            }, background);
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            finishWithError("Could not start the camera: " + message(e));
        }
    }

    private void closeCamera() {
        if (session != null) {
            try { session.close(); } catch (RuntimeException ignored) { }
            session = null;
        }
        if (camera != null) {
            try { camera.close(); } catch (RuntimeException ignored) { }
            camera = null;
        }
        if (reader != null) {
            try { reader.close(); } catch (RuntimeException ignored) { }
            reader = null;
        }
    }

    /** Runs on the background thread; drops frames instead of queueing them. */
    private void onFrame(ImageReader source) {
        if (finished.get()) return;
        try (Image image = source.acquireLatestImage()) {
            if (image == null || image.getPlanes().length == 0) return;
            LuminanceSource luminance = luminance(image);
            if (luminance == null) return;
            String contents = decode(luminance);
            if (contents == null && luminance.isRotateSupported()) {
                LuminanceSource rotated = luminance.rotateCounterClockwise();
                contents = decode(rotated);
                if (contents == null && rotated.isRotateSupported()) {
                    contents = decode(rotated.rotateCounterClockwise());
                }
            }
            if (contents != null) finishWithContents(contents);
        } catch (RuntimeException e) {
            // A single bad frame must not kill scanning; the next frame retries.
        }
    }

    private String decode(LuminanceSource source) {
        try {
            Result result = decoder.decodeWithState(
                    new BinaryBitmap(new HybridBinarizer(source)));
            String text = result.getText();
            return text == null || text.isEmpty() ? null : text;
        } catch (NotFoundException e) {
            return null;
        } finally {
            decoder.reset();
        }
    }

    /**
     * Builds a luminance source from the Y plane, honouring rowStride (which
     * may exceed the image width) and pixelStride.
     */
    private LuminanceSource luminance(Image image) {
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer();
        int width = image.getWidth();
        int height = image.getHeight();
        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();
        if (width <= 0 || height <= 0 || rowStride < width) return null;
        if (pixelStride == 1) {
            byte[] data = new byte[buffer.remaining()];
            buffer.get(data);
            if (data.length < rowStride * (height - 1) + width) return null;
            return new PlanarYUVLuminanceSource(
                    data, rowStride, height, 0, 0, width, height, false);
        }
        byte[] data = new byte[width * height];
        byte[] row = new byte[rowStride];
        for (int y = 0; y < height; y++) {
            int offset = y * rowStride;
            if (offset + (width - 1) * pixelStride >= buffer.capacity()) return null;
            buffer.position(offset);
            buffer.get(row, 0, Math.min(rowStride, buffer.remaining()));
            for (int x = 0; x < width; x++) data[y * width + x] = row[x * pixelStride];
        }
        return new PlanarYUVLuminanceSource(data, width, height, 0, 0, width, height, false);
    }

    private void finishWithContents(String contents) {
        if (!finished.compareAndSet(false, true)) return;
        Intent result = new Intent();
        result.putExtra(EXTRA_CONTENTS, contents);
        runOnUiThread(() -> {
            setResult(RESULT_OK, result);
            finish();
        });
    }

    private void finishWithError(String error) {
        if (!finished.compareAndSet(false, true)) return;
        Intent result = new Intent();
        result.putExtra(EXTRA_ERROR, error);
        runOnUiThread(() -> {
            setResult(RESULT_CANCELED, result);
            finish();
        });
    }

    private Size chooseSize(Size[] sizes, int targetWidth, int targetHeight) {
        if (sizes == null || sizes.length == 0) return null;
        List<Size> candidates = new ArrayList<>();
        for (Size size : sizes) {
            if (size.getWidth() <= 1920 && size.getHeight() <= 1080) candidates.add(size);
        }
        if (candidates.isEmpty()) candidates.addAll(Arrays.asList(sizes));
        Size best = null;
        long bestScore = Long.MAX_VALUE;
        for (Size size : candidates) {
            long score = Math.abs((long) size.getWidth() * size.getHeight()
                    - (long) targetWidth * targetHeight);
            // Prefer the target aspect ratio when areas are comparable.
            if (Math.abs(size.getWidth() * targetHeight - size.getHeight() * targetWidth)
                    > targetWidth) score += (long) targetWidth * targetHeight;
            if (score < bestScore) {
                bestScore = score;
                best = size;
            }
        }
        return best;
    }

    private void configureTransform(int viewWidth, int viewHeight) {
        if (previewSize == null || viewWidth == 0 || viewHeight == 0) return;
        int rotation = getWindowManager().getDefaultDisplay().getRotation();
        Matrix matrix = new Matrix();
        RectF viewRect = new RectF(0, 0, viewWidth, viewHeight);
        RectF bufferRect = new RectF(0, 0, previewSize.getHeight(), previewSize.getWidth());
        float centerX = viewRect.centerX();
        float centerY = viewRect.centerY();
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY());
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL);
            float scale = Math.max((float) viewHeight / previewSize.getHeight(),
                    (float) viewWidth / previewSize.getWidth());
            matrix.postScale(scale, scale, centerX, centerY);
            matrix.postRotate(90 * (rotation - 2), centerX, centerY);
        } else if (rotation == Surface.ROTATION_180) {
            matrix.postRotate(180, centerX, centerY);
        }
        preview.setTransform(matrix);
    }

    private String message(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    private GradientDrawable pill(int fill) {
        GradientDrawable shape = new GradientDrawable();
        shape.setShape(GradientDrawable.RECTANGLE);
        shape.setCornerRadius(dp(28));
        shape.setColor(fill);
        return shape;
    }

    private int dp(int size) {
        return Math.round(size * getResources().getDisplayMetrics().density);
    }
}

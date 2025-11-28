package com.rodrigograca.canvas2image;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Log;

import org.apache.cordova.CallbackContext;
import org.apache.cordova.CordovaPlugin;

import org.json.JSONArray;
import org.json.JSONException;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Cordova plugin to save canvas images to the device gallery in a way that is
 * compatible with scoped storage (Android 10+) and still works on older Android versions.
 *
 * This implementation avoids WRITE_EXTERNAL_STORAGE completely by:
 *  - Writing into the app-specific external Pictures directory
 *  - Registering the file in MediaStore / via MediaScanner so that it appears in the Gallery
 */
public class Canvas2ImagePlugin extends CordovaPlugin {

    private static final String TAG = "Canvas2ImagePlugin";

    private static final String ACTION_SAVE_IMAGE_DATA = "saveImageDataToLibrary";
    private static final String ACTION_SAVE_IMAGE = "saveImageToLibrary";

    @Override
    public boolean execute(String action, final JSONArray args, final CallbackContext callbackContext) throws JSONException {
        if (ACTION_SAVE_IMAGE_DATA.equals(action)) {
            final String imageData = args.getString(0);
            final String format = (args.length() > 1 && !args.isNull(1)) ? args.getString(1) : "png";

            cordova.getThreadPool().execute(new Runnable() {
                @Override
                public void run() {
                    saveBase64Image(imageData, format, callbackContext);
                }
            });

            return true;

        } else if (ACTION_SAVE_IMAGE.equals(action)) {
            // Optional alternate API: pass a file path that should be copied into Pictures
            final String filePath = args.getString(0);

            cordova.getThreadPool().execute(new Runnable() {
                @Override
                public void run() {
                    saveFileImage(filePath, callbackContext);
                }
            });

            return true;
        }

        return false;
    }

    private void saveBase64Image(String imageData, String format, CallbackContext callbackContext) {
        try {
            // imageData is expected WITHOUT data URL prefix (handled in JS side)
            byte[] decoded = Base64.decode(imageData, Base64.DEFAULT);
            InputStream is = new ByteArrayInputStream(decoded);

            Bitmap bitmap = BitmapFactory.decodeStream(is);
            if (bitmap == null) {
                callbackContext.error("Unable to decode image data");
                return;
            }

            Uri uri = saveBitmapToGallery(bitmap, format);
            if (uri == null) {
                callbackContext.error("Error saving image");
            } else {
                callbackContext.success(uri.toString());
            }

        } catch (IllegalArgumentException e) {
            Log.e(TAG, "Base64 decode error", e);
            callbackContext.error("Base64 decode error: " + e.getMessage());
        } catch (Exception e) {
            Log.e(TAG, "Error saving image", e);
            callbackContext.error("Error saving image: " + e.getMessage());
        }
    }

    private void saveFileImage(String filePath, CallbackContext callbackContext) {
        try {
            Bitmap bitmap = BitmapFactory.decodeFile(filePath);
            if (bitmap == null) {
                callbackContext.error("Unable to decode image file");
                return;
            }

            Uri uri = saveBitmapToGallery(bitmap, "png");
            if (uri == null) {
                callbackContext.error("Error saving image");
            } else {
                callbackContext.success(uri.toString());
            }

        } catch (Exception e) {
            Log.e(TAG, "Error saving image from file", e);
            callbackContext.error("Error saving image from file: " + e.getMessage());
        }
    }

    /**
     * Saves the given bitmap into the app-specific external Pictures directory and
     * registers it so it shows up in the system Gallery.
     */
    private Uri saveBitmapToGallery(Bitmap bitmap, String format) {
        Context context = cordova.getActivity().getApplicationContext();
        String extension = "png";
        Bitmap.CompressFormat compressFormat = Bitmap.CompressFormat.PNG;
        String mimeType = "image/png";

        if (format != null) {
            String lower = format.toLowerCase();
            if ("jpg".equals(lower) || "jpeg".equals(lower)) {
                extension = "jpg";
                compressFormat = Bitmap.CompressFormat.JPEG;
                mimeType = "image/jpeg";
            }
        }

        String fileName = "c2i_" + System.currentTimeMillis() + "." + extension;

        File picturesDir = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES);
        if (picturesDir == null) {
            Log.e(TAG, "External pictures directory is null");
            return null;
        }

        File appDir = new File(picturesDir, "Canvas2Image");
        if (!appDir.exists() && !appDir.mkdirs()) {
            Log.e(TAG, "Unable to create app pictures directory");
            return null;
        }

        File imageFile = new File(appDir, fileName);
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(imageFile);
            bitmap.compress(compressFormat, 100, fos);
            fos.flush();
        } catch (IOException e) {
            Log.e(TAG, "Error writing bitmap", e);
            return null;
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (IOException ignore) {
                }
            }
        }

        // On Android Q+ we also create an entry in MediaStore with RELATIVE_PATH.
        // On older devices we rely on MediaScannerConnection.
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentResolver resolver = context.getContentResolver();
                ContentValues values = new ContentValues();
                values.put(MediaStore.Images.Media.DISPLAY_NAME, fileName);
                values.put(MediaStore.Images.Media.MIME_TYPE, mimeType);
                values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Canvas2Image");
                values.put(MediaStore.Images.Media.IS_PENDING, 1);

                Uri collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
                Uri item = resolver.insert(collection, values);
                if (item == null) {
                    Log.e(TAG, "Failed to insert image into MediaStore");
                    return null;
                }

                java.io.OutputStream out = resolver.openOutputStream(item);
                if (out == null) {
                    Log.e(TAG, "Failed to get output stream from MediaStore");
                    return null;
                }

                bitmap.compress(compressFormat, 100, out);
                out.flush();
                out.close();

                values.clear();
                values.put(MediaStore.Images.Media.IS_PENDING, 0);
                resolver.update(item, values, null, null);

                // Also ask MediaScanner to scan our app-specific file path
                MediaScannerConnection.scanFile(
                        context,
                        new String[]{imageFile.getAbsolutePath()},
                        new String[]{mimeType},
                        null
                );

                return item;

            } else {
                // Pre-Android Q: just scan the file; it will be added to the MediaStore automatically.
                MediaScannerConnection.scanFile(
                        context,
                        new String[]{imageFile.getAbsolutePath()},
                        new String[]{mimeType},
                        null
                );

                // We don't have a direct content Uri, so just return the file Uri.
                return Uri.fromFile(imageFile);
            }

        } catch (Exception e) {
            Log.e(TAG, "Error inserting image into MediaStore / scanning", e);
            return null;
        }
    }
}

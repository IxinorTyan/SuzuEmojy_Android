package com.suzu.test.share;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

// Runs in the test APK's own process, which has no access to the target's Kotlin runtime.
public class ShareReceiverFixture extends Activity {
    @Override
    @SuppressWarnings("deprecation")
    public void onCreate(Bundle state) {
        super.onCreate(state);
        Intent share = getIntent();
        Uri uri = share.getParcelableExtra(Intent.EXTRA_STREAM);
        try (InputStream input = getContentResolver().openInputStream(uri);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            sendBroadcast(new Intent("com.suzu.test.SHARE_RECEIVED")
                .setPackage(share.getStringExtra("resultPackage"))
                .putExtra("bytes", output.toByteArray())
                .putExtra("uri", uri.toString())
                .putExtra("mime", share.getType())
                .putExtra("component", share.getComponent().getClassName())
                .putExtra("clip", share.getClipData().getItemAt(0).getUri().toString()));
        } catch (IOException exception) {
            throw new RuntimeException(exception);
        }
        finish();
    }
}

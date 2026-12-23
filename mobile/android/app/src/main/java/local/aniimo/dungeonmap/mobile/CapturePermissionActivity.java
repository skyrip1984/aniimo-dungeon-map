package local.aniimo.dungeonmap.mobile;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.widget.Toast;

/**
 * Translucent helper activity to request MediaProjection permission directly from the overlay
 * or SettingsActivity, then hand the result token off to CaptureService.
 */
public final class CapturePermissionActivity extends Activity {
    private static final int REQ_CAPTURE = 91;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) return;
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        if (mpm == null) {
            Toast.makeText(this, "当前设备不支持屏幕识别", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        try {
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
        } catch (RuntimeException error) {
            Toast.makeText(this, "无法发起录屏授权，请重试", Toast.LENGTH_SHORT).show();
            finish();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_CAPTURE) {
            if (resultCode == RESULT_OK && data != null) {
                CaptureService.start(this, resultCode, data);
            } else {
                Toast.makeText(this, "已取消屏幕识别授权", Toast.LENGTH_SHORT).show();
            }
        }
        finish();
    }
}

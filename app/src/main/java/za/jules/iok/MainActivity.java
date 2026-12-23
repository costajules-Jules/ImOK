package za.jules.iok;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.util.ArrayList;

/** Shows the IOK screen (a web page inside the app) and passes the buttons on to IokService. */
public class MainActivity extends Activity {

    private WebView web;
    private boolean full = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());
        web.addJavascriptInterface(new Bridge(), "IOK");
        web.loadUrl("file:///android_asset/index.html");
        askPermissions();
    }

    @Override
    protected void onDestroy() {
        if (web != null) {
            web.removeJavascriptInterface("IOK");
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        moveTaskToBack(true);   // keep running; use QUIT to stop
    }

    // ---------------- permissions ----------------

    private boolean fromButton = false;

    /** Called from the GRANT PERMISSIONS button. */
    private void askPermissionsButton() {
        fromButton = true;
        if (!askPermissions()) {
            fromButton = false;
            IokService.log("All permissions already allowed");
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        boolean button = fromButton;
        fromButton = false;
        if (!granted(Manifest.permission.SEND_SMS)) {
            IokService.log("SMS still not allowed");
            // Android blocked it (restricted setting, or refused before): open IOK's own settings page
            if (button) openAppSettings();
        }
    }

    private void openAppSettings() {
        IokService.log("Opening IOK settings: Permissions > SMS > Allow");
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            IokService.log("Could not open settings: " + e.getMessage());
        }
    }

    /** Asks for any missing permissions. Returns false if nothing was missing. */
    private boolean askPermissions() {
        ArrayList<String> want = new ArrayList<>();
        want.add(Manifest.permission.SEND_SMS);
        want.add(Manifest.permission.ACCESS_FINE_LOCATION);
        want.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        if (Build.VERSION.SDK_INT >= 33) want.add(Manifest.permission.POST_NOTIFICATIONS);
        ArrayList<String> missing = new ArrayList<>();
        for (String p : want) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) missing.add(p);
        }
        if (missing.isEmpty()) return false;
        requestPermissions(missing.toArray(new String[0]), 1);
        return true;
    }

    private boolean granted(String p) {
        return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    private String permsJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("sms", granted(Manifest.permission.SEND_SMS));
            o.put("location", granted(Manifest.permission.ACCESS_FINE_LOCATION)
                    || granted(Manifest.permission.ACCESS_COARSE_LOCATION));
            o.put("notify", Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS));
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            o.put("battery", pm != null && pm.isIgnoringBatteryOptimizations(getPackageName()));
            boolean fsi = true;
            if (Build.VERSION.SDK_INT >= 34) {
                NotificationManager nm = getSystemService(NotificationManager.class);
                fsi = nm != null && nm.canUseFullScreenIntent();
            }
            o.put("fullscreenAlert", fsi);
            return o.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    private void askBattery() {
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); } catch (Exception e2) { }
        }
    }

    private void askFullScreenAlerts() {
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception e) { }
        }
    }

    // ---------------- fullscreen ----------------

    @SuppressWarnings("deprecation")
    private void toggleFull() {
        full = !full;
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                int bars = WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars();
                if (full) {
                    c.hide(bars);
                    c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                } else {
                    c.show(bars);
                }
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(full
                    ? (View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
                    : 0);
        }
    }

    // ---------------- commands to the service ----------------

    private void send(String action) {
        boolean needsStart = IokService.ACT_START.equals(action) || IokService.ACT_SOS.equals(action)
                || IokService.ACT_TEST.equals(action);
        if (!IokService.running && !needsStart) return;   // nothing to do
        Intent i = new Intent(this, IokService.class).setAction(action);
        try {
            if (IokService.running) startService(i);
            else startForegroundService(i);
        } catch (Exception e) {
            IokService.log("Could not start IOK service: " + e.getMessage());
        }
    }

    private void quit() {
        stopService(new Intent(this, IokService.class));
        finishAndRemoveTask();
    }

    /** Functions the web page can call as IOK.xxx() */
    private class Bridge {
        @JavascriptInterface
        public String getState() {
            return IokService.stateJson(MainActivity.this);
        }

        @JavascriptInterface
        public String getSettings() {
            return Prefs.load(MainActivity.this).toJson();
        }

        @JavascriptInterface
        public void saveSettings(String json) {
            Prefs.saveJson(MainActivity.this, json);
            runOnUiThread(() -> send(IokService.ACT_RELOAD));
        }

        @JavascriptInterface
        public void cmd(String action) {
            runOnUiThread(() -> send(action));
        }

        @JavascriptInterface
        public String perms() {
            return permsJson();
        }

        @JavascriptInterface
        public void askPerms() {
            runOnUiThread(MainActivity.this::askPermissionsButton);
        }

        @JavascriptInterface
        public void appSettings() {
            runOnUiThread(MainActivity.this::openAppSettings);
        }

        @JavascriptInterface
        public void batterySettings() {
            runOnUiThread(MainActivity.this::askBattery);
        }

        @JavascriptInterface
        public void alertSettings() {
            runOnUiThread(MainActivity.this::askFullScreenAlerts);
        }

        @JavascriptInterface
        public void fullscreen() {
            runOnUiThread(MainActivity.this::toggleFull);
        }

        @JavascriptInterface
        public void quit() {
            runOnUiThread(MainActivity.this::quit);
        }
    }
}

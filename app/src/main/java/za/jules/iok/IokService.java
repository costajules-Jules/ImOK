package za.jules.iok;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.telephony.SmsManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;

/**
 * Runs in the background (with a permanent notification) and does all the work:
 * check-in timer, fall detection, GPS, beeps and sending SMS from the phone's own SIM.
 */
public class IokService extends Service implements SensorEventListener, LocationListener {

    public static final String ACT_START = "start";
    public static final String ACT_STOP = "stop";
    public static final String ACT_OK = "ok";
    public static final String ACT_SOS = "sos";
    public static final String ACT_TEST = "test";
    public static final String ACT_SIMFALL = "simfall";
    public static final String ACT_RELOAD = "reload";

    private static final String CH_RUN = "iok_run";
    private static final String CH_ALERT = "iok_alert";
    private static final int NOTIF_RUN = 1;
    private static final int NOTIF_ALERT = 2;
    private static final String SMS_SENT = "za.jules.iok.SMS_SENT";

    // ---- state shared with the screen (read via MainActivity) ----
    static volatile boolean running = false;
    static volatile boolean monitoring = false;
    static volatile String state = "STOPPED";   // STOPPED MONITOR CHECKIN FALL SENDING SENT
    static volatile String info = "";
    static volatile long nextCheck = 0, deadline = 0;
    static volatile double gNow = 1, gPeak = 1;
    static volatile Location lastLoc = null;
    private static final ArrayList<String> logLines = new ArrayList<>();

    // ---- internals ----
    private Prefs c;
    private Handler h;
    private PowerManager.WakeLock wl;
    private SensorManager sm;
    private Sensor accel;
    private LocationManager lm;
    private boolean locOn = false;
    private ToneGenerator tg;
    private Vibrator vib;
    private long beepAt = 0, idleSince = 0, retryAt = 0;
    private long ffAt = 0, lastFallAt = 0;
    private int savedVol = -1;
    private String alertKind = "", alertDetail = "";
    private boolean clearAfter = false;
    private int smsSeq = 0, pendingSms = 0;
    private final HashMap<Integer, SmsJob> jobs = new HashMap<>();

    private static class SmsJob {
        String to, kind, role, text;   // kind: alert/test/clear  role: P/B
        int remaining;
        boolean failed;
    }

    // ================= logging + status for the screen =================

    static void log(String t) {
        String line = new SimpleDateFormat("HH:mm", Locale.US).format(new Date()) + "  " + t;
        synchronized (logLines) {
            logLines.add(0, line);
            while (logLines.size() > 10) logLines.remove(logLines.size() - 1);
        }
    }

    static String stateJson(Context ctx) {
        try {
            JSONObject o = new JSONObject();
            o.put("running", running);
            o.put("monitoring", monitoring);
            o.put("state", state);
            o.put("info", info);
            o.put("now", System.currentTimeMillis());
            o.put("nextCheck", nextCheck);
            o.put("deadline", deadline);
            o.put("gNow", gNow);
            o.put("gPeak", gPeak);
            Location l = lastLoc;
            if (l != null) {
                o.put("lat", l.getLatitude());
                o.put("lon", l.getLongitude());
                o.put("acc", Math.round(l.getAccuracy()));
                o.put("locAge", (System.currentTimeMillis() - l.getTime()) / 1000);
            }
            o.put("battery", batteryPct(ctx));
            JSONArray a = new JSONArray();
            synchronized (logLines) {
                for (String s : logLines) a.put(s);
            }
            o.put("log", a);
            return o.toString();
        } catch (Exception e) {
            return "{\"state\":\"STOPPED\"}";
        }
    }

    static int batteryPct(Context ctx) {
        try {
            BatteryManager bm = (BatteryManager) ctx.getSystemService(Context.BATTERY_SERVICE);
            return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
        } catch (Exception e) {
            return -1;
        }
    }

    // ================= service lifecycle =================

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        c = Prefs.load(this);
        h = new Handler(Looper.getMainLooper());
        makeChannels();

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "iok:run");
        wl.setReferenceCounted(false);
        wl.acquire();

        sm = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        vib = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        try {
            tg = new ToneGenerator(AudioManager.STREAM_ALARM, 100);
        } catch (RuntimeException e) {
            tg = null;
        }

        IntentFilter f = new IntentFilter(SMS_SENT);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(sentRx, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(sentRx, f);

        idleSince = System.currentTimeMillis();
        h.post(tick);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        goForeground();
        startLocation();
        String a = intent != null ? intent.getAction() : null;
        if (a == null) a = Prefs.wasMonitoring(this) ? ACT_START : ACT_STOP;   // restarted by Android
        switch (a) {
            case ACT_START: if (!monitoring) startMonitoring(); break;
            case ACT_STOP: if (monitoring) stopMonitoring(); break;
            case ACT_OK: pressOk(); break;
            case ACT_SOS: sos(); break;
            case ACT_TEST: sendTest(); break;
            case ACT_SIMFALL: if ("MONITOR".equals(state)) startFall(0); break;
            case ACT_RELOAD: reload(); break;
            default: break;
        }
        updateRunNotif();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        h.removeCallbacksAndMessages(null);
        try { sm.unregisterListener(this); } catch (Exception e) { }
        stopLocation();
        try { unregisterReceiver(sentRx); } catch (Exception e) { }
        stopSound();
        restoreVolume();
        if (tg != null) tg.release();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.cancel(NOTIF_ALERT);
        if (wl != null && wl.isHeld()) wl.release();
        Prefs.setMonitoring(this, false);
        monitoring = false;
        state = "STOPPED";
        info = "";
        running = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ================= main loop (4 times a second) =================

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            step();
            h.postDelayed(this, 250);
        }
    };

    private void step() {
        long now = System.currentTimeMillis();
        switch (state) {
            case "MONITOR":
                if (now >= nextCheck) startCheckin();
                break;
            case "CHECKIN":
                if (now >= deadline) {
                    sendAlert("MISSED CHECK-IN", "No I'M OK response within " + fmtNum(c.window) + " min of the reminder");
                } else if (now >= beepAt) {
                    beepCheck();
                    beepAt = now + 5000;
                }
                break;
            case "FALL":
                if (now >= deadline) {
                    sendAlert("POSSIBLE FALL", "Fall detected and not cancelled within " + c.fallSecs + " s");
                } else if (now >= beepAt) {
                    siren();
                    beepAt = now + 600;
                }
                break;
            case "SENDING":
                if (pendingSms == 0 && retryAt > 0 && now >= retryAt) attemptSend();
                break;
            default:
                break;
        }
        gPeak = Math.max(gNow, gPeak * 0.97);
        if (!monitoring && "STOPPED".equals(state) && pendingSms == 0 && now - idleSince > 5000) {
            stopSelf();
        }
    }

    // ================= monitoring =================

    private void startMonitoring() {
        c = Prefs.load(this);
        if (accel != null) sm.registerListener(this, accel, SensorManager.SENSOR_DELAY_GAME);
        monitoring = true;
        Prefs.setMonitoring(this, true);
        state = "MONITOR";
        resetTimer();
        toneOk();
        log("Monitoring started (" + fmtNum(c.interval) + " min)");
    }

    private void stopMonitoring() {
        try { sm.unregisterListener(this); } catch (Exception e) { }
        monitoring = false;
        Prefs.setMonitoring(this, false);
        stopSound();
        restoreVolume();
        getSystemService(NotificationManager.class).cancel(NOTIF_ALERT);
        state = "STOPPED";
        info = "";
        gNow = 1;
        gPeak = 1;
        idleSince = System.currentTimeMillis();
        log("Monitoring stopped");
    }

    private void reload() {
        double oldInt = c.interval;
        c = Prefs.load(this);
        if ("MONITOR".equals(state) && oldInt != c.interval) resetTimer();
    }

    private void resetTimer() {
        nextCheck = System.currentTimeMillis() + (long) (c.interval * 60000);
        updateRunNotif();
    }

    private void startCheckin() {
        state = "CHECKIN";
        deadline = System.currentTimeMillis() + (long) (c.window * 60000);
        beepAt = 0;
        info = "Press I'M OK now. If you do not, an SMS alert goes to " + c.primary + ".";
        loud(false);
        showAlertNotif("IOK CHECK-IN", "Tap I'M OK within " + fmtNum(c.window) + " min");
        log("Check-in beep");
    }

    private void startFall(double g) {
        state = "FALL";
        deadline = System.currentTimeMillis() + c.fallSecs * 1000L;
        beepAt = 0;
        info = (g > 0 ? String.format(Locale.US, "Impact %.1f g. ", g) : "") + "Press I'M OK if you are fine.";
        loud(true);
        showAlertNotif("IOK FALL DETECTED", "Tap I'M OK within " + c.fallSecs + " s");
        log(g > 0 ? String.format(Locale.US, "Fall detected (%.1f g)", g) : "Fall detected (simulated)");
    }

    private void pressOk() {
        switch (state) {
            case "MONITOR":
                resetTimer();
                toneOk();
                log("I'M OK pressed");
                break;
            case "CHECKIN":
                log("Checked in");
                toneOk();
                backToNormal();
                break;
            case "FALL":
                log("Fall cancelled");
                toneOk();
                backToNormal();
                break;
            case "SENDING":
                clearAfter = pendingSms > 0;
                log("Alert cancelled");
                toneOk();
                backToNormal();
                break;
            case "SENT":
                toneOk();
                backToNormal();
                sendClear();
                break;
            default:
                break;
        }
    }

    private void backToNormal() {
        stopSound();
        restoreVolume();
        getSystemService(NotificationManager.class).cancel(NOTIF_ALERT);
        info = "";
        retryAt = 0;
        state = monitoring ? "MONITOR" : "STOPPED";
        if (monitoring) resetTimer();
        idleSince = System.currentTimeMillis();
        updateRunNotif();
    }

    private void sos() {
        c = Prefs.load(this);
        if (c.primary.isEmpty()) {
            log("No phone number set - open SETTINGS");
            return;
        }
        if ("SENDING".equals(state) || "SENT".equals(state)) return;
        vibrate(new long[]{0, 300, 100, 300});
        sendAlert("EMERGENCY", "Emergency button pressed");
    }

    // ================= fall detection =================

    @Override
    public void onSensorChanged(SensorEvent e) {
        float x = e.values[0], y = e.values[1], z = e.values[2];
        double g = Math.sqrt(x * x + y * y + z * z) / 9.81;
        gNow = g;
        if (g > gPeak) gPeak = g;
        if (!c.fall || !"MONITOR".equals(state)) return;
        long t = SystemClock.elapsedRealtime();
        if (g < 0.45) ffAt = t;
        if (t - lastFallAt < 5000) return;
        double imp, solo;
        if ("low".equals(c.sens)) { imp = 3.0; solo = 4.5; }
        else if ("high".equals(c.sens)) { imp = 2.0; solo = 3.0; }
        else { imp = 2.5; solo = 3.8; }
        if ((g > imp && t - ffAt < 1000) || g > solo) {
            lastFallAt = t;
            startFall(g);
        }
    }

    @Override
    public void onAccuracyChanged(Sensor s, int accuracy) { }

    // ================= location =================

    private boolean hasLocPerm() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    @SuppressWarnings("MissingPermission")
    private void startLocation() {
        if (locOn || !hasLocPerm()) return;
        try {
            String[] providers = {LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER};
            for (String p : providers) {
                if (!lm.isProviderEnabled(p)) continue;
                lm.requestLocationUpdates(p, 30000, 0, this, Looper.getMainLooper());
                Location l = lm.getLastKnownLocation(p);
                if (l != null) consider(l);
                locOn = true;
            }
        } catch (Exception e) {
            log("Location error: " + e.getMessage());
        }
    }

    private void stopLocation() {
        try { lm.removeUpdates(this); } catch (Exception e) { }
        locOn = false;
    }

    private void consider(Location l) {
        Location cur = lastLoc;
        if (cur == null || l.getTime() - cur.getTime() > 30000 || l.getAccuracy() <= cur.getAccuracy()) {
            lastLoc = l;
        }
    }

    @Override public void onLocationChanged(Location l) { consider(l); }
    @Override public void onStatusChanged(String provider, int status, Bundle extras) { }
    @Override public void onProviderEnabled(String provider) { }
    @Override public void onProviderDisabled(String provider) { }

    // ================= alerts =================

    private void sendAlert(String kind, String detail) {
        alertKind = kind;
        alertDetail = detail;
        clearAfter = false;
        retryAt = 0;
        state = "SENDING";
        info = kind + " - sending SMS to " + c.primary + (c.backup.isEmpty() ? "" : " and backup") + "...";
        stopSound();
        showAlertNotif("IOK SENDING ALERT", kind);
        log("ALERT: " + kind);
        attemptSend();
    }

    private void attemptSend() {
        retryAt = 0;
        String text = buildText("alert");
        sms(c.primary, text, "alert", "P");
        if (!c.backup.isEmpty() && "always".equals(c.backupMode)) sms(c.backup, text, "alert", "B");
    }

    private void sendClear() {
        String text = buildText("clear");
        sms(c.primary, text, "clear", "P");
        if (!c.backup.isEmpty()) sms(c.backup, text, "clear", "B");
    }

    private void sendTest() {
        c = Prefs.load(this);
        if (c.primary.isEmpty()) {
            log("No phone number set - open SETTINGS");
            return;
        }
        String text = buildText("test");
        sms(c.primary, text, "test", "P");
        if (!c.backup.isEmpty()) sms(c.backup, text, "test", "B");
        log("Sending test SMS...");
    }

    private String buildText(String type) {
        String name = c.name.isEmpty() ? "IOK user" : c.name;
        String time = new SimpleDateFormat("d MMM HH:mm", Locale.US).format(new Date());
        if ("test".equals(type)) return "IOK TEST from " + name + ": this is only a test, no action needed. " + time;
        if ("clear".equals(type)) return "IOK ALL CLEAR: " + name + " pressed I'M OK and is fine. Please ignore the earlier alert. " + time;

        StringBuilder s = new StringBuilder();
        s.append("IOK ALERT - ").append(alertKind).append(": ").append(name).append(". ")
                .append(alertDetail).append(". ").append(time).append(".");
        Location l = lastLoc;
        if (l != null) {
            long ageMin = (System.currentTimeMillis() - l.getTime()) / 60000;
            s.append(String.format(Locale.US, " Location: https://maps.google.com/?q=%.5f,%.5f (+/-%d m",
                    l.getLatitude(), l.getLongitude(), Math.round(l.getAccuracy())));
            if (ageMin > 0) s.append(", ").append(ageMin).append(" min old");
            s.append(").");
        } else {
            s.append(" Location not available.");
        }
        int b = batteryPct(this);
        if (b >= 0) s.append(" Battery ").append(b).append("%.");
        s.append(" Please check on them.");
        return s.toString();
    }

    // ================= SMS from the phone's own SIM =================

    @SuppressWarnings("deprecation")
    private void sms(String to, String text, String kind, String role) {
        SmsJob j = new SmsJob();
        j.to = to;
        j.kind = kind;
        j.role = role;
        j.text = text;
        if (checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            log("SMS permission not granted");
            onSmsResult(j, false);
            return;
        }
        try {
            SmsManager m = Build.VERSION.SDK_INT >= 31 ? getSystemService(SmsManager.class) : SmsManager.getDefault();
            final int id = ++smsSeq;
            Intent it = new Intent(SMS_SENT).setPackage(getPackageName()).putExtra("id", id);
            PendingIntent pi = PendingIntent.getBroadcast(this, id, it,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            ArrayList<String> parts = m.divideMessage(text);
            j.remaining = parts.size();
            jobs.put(id, j);
            pendingSms++;
            if (parts.size() > 1) {
                ArrayList<PendingIntent> sent = new ArrayList<>();
                for (int i = 0; i < parts.size(); i++) sent.add(pi);
                m.sendMultipartTextMessage(to, null, parts, sent, null);
            } else {
                m.sendTextMessage(to, null, text, pi, null);
            }
            // if the phone never reports back, treat it as failed after 90 s
            h.postDelayed(() -> finishSms(id, false), 90000);
        } catch (Exception e) {
            log("SMS error: " + e.getMessage());
            onSmsResult(j, false);
        }
    }

    private final BroadcastReceiver sentRx = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent i) {
            int id = i.getIntExtra("id", 0);
            SmsJob j = jobs.get(id);
            if (j == null) return;
            if (getResultCode() != Activity.RESULT_OK) j.failed = true;
            j.remaining--;
            if (j.remaining <= 0) finishSms(id, !j.failed);
        }
    };

    private void finishSms(int id, boolean ok) {
        SmsJob j = jobs.remove(id);
        if (j == null) return;
        pendingSms = Math.max(0, pendingSms - 1);
        onSmsResult(j, ok);
    }

    private void onSmsResult(SmsJob j, boolean ok) {
        String what = "alert".equals(j.kind) ? "Alert" : ("test".equals(j.kind) ? "Test" : "All-clear");
        log(what + (ok ? " SMS sent to " : " SMS FAILED to ") + j.to);
        if (!"alert".equals(j.kind)) {
            idleSince = System.currentTimeMillis();
            return;
        }
        if (ok) {
            if ("SENDING".equals(state)) {
                state = "SENT";
                info = "Alert sent to " + j.to + ". Press I'M OK to send an all-clear SMS.";
                showAlertNotif("IOK ALERT SENT", "Sent to " + j.to + ". Tap I'M OK to send all-clear.");
            } else if ("SENT".equals(state)) {
                info = "Alert sent to " + c.primary + (c.backup.isEmpty() ? "" : " and " + c.backup)
                        + ". Press I'M OK to send an all-clear SMS.";
            } else if (clearAfter) {
                // user pressed I'M OK while the alert was going out
                clearAfter = false;
                sendClear();
            }
        } else {
            if ("P".equals(j.role) && !c.backup.isEmpty() && "failover".equals(c.backupMode)
                    && ("SENDING".equals(state) || "SENT".equals(state))) {
                sms(c.backup, j.text, "alert", "B");
                return;
            }
        }
        if ("SENDING".equals(state) && pendingSms == 0) {
            retryAt = System.currentTimeMillis() + 60000;
            info = "Could not send yet (no signal?). Retrying every 60 s.";
            log("Will retry in 60 s");
        }
    }

    // ================= sound + vibration =================

    private void beepCheck() {
        if (tg != null) tg.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 1200);
        vibrate(new long[]{0, 200, 100, 200, 100, 400});
    }

    private void siren() {
        if (tg != null) tg.startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, 550);
        vibrate(new long[]{0, 400});
    }

    private void toneOk() {
        if (tg != null) tg.startTone(ToneGenerator.TONE_PROP_ACK, 300);
    }

    private void stopSound() {
        if (tg != null) tg.stopTone();
        if (vib != null) vib.cancel();
    }

    private void vibrate(long[] pattern) {
        try {
            if (vib != null && vib.hasVibrator()) vib.vibrate(VibrationEffect.createWaveform(pattern, -1));
        } catch (Exception e) { }
    }

    /** Make the alarm volume loud enough: full for a fall, at least 60% for a check-in. */
    private void loud(boolean full) {
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            int max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM);
            int cur = am.getStreamVolume(AudioManager.STREAM_ALARM);
            int want = full ? max : Math.max(cur, (int) Math.ceil(max * 0.6));
            if (want != cur) {
                if (savedVol < 0) savedVol = cur;
                am.setStreamVolume(AudioManager.STREAM_ALARM, want, 0);
            }
        } catch (Exception e) { }
    }

    private void restoreVolume() {
        if (savedVol < 0) return;
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            am.setStreamVolume(AudioManager.STREAM_ALARM, savedVol, 0);
        } catch (Exception e) { }
        savedVol = -1;
    }

    // ================= notifications =================

    private void makeChannels() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel run = new NotificationChannel(CH_RUN, "IOK monitoring", NotificationManager.IMPORTANCE_LOW);
        NotificationChannel al = new NotificationChannel(CH_ALERT, "IOK alerts", NotificationManager.IMPORTANCE_HIGH);
        al.setSound(null, null);
        al.enableVibration(false);
        al.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        al.setBypassDnd(true);
        nm.createNotificationChannel(run);
        nm.createNotificationChannel(al);
    }

    private PendingIntent openApp() {
        Intent i = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification.Action okAction() {
        Intent i = new Intent(this, IokService.class).setAction(ACT_OK);
        PendingIntent pi = PendingIntent.getService(this, 1, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Action.Builder((Icon) null, "I'M OK", pi).build();
    }

    private Notification runNotif() {
        String text;
        if (monitoring && "MONITOR".equals(state)) {
            text = "Monitoring - next check-in at " + new SimpleDateFormat("HH:mm", Locale.US).format(new Date(nextCheck));
        } else if (monitoring) {
            text = "Monitoring";
        } else {
            text = "Standby";
        }
        Notification.Builder b = new Notification.Builder(this, CH_RUN)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("IOK")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openApp());
        if (monitoring) b.addAction(okAction());
        return b.build();
    }

    private void goForeground() {
        Notification n = runNotif();
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
                if (hasLocPerm()) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
                startForeground(NOTIF_RUN, n, type);
            } else if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_RUN, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            } else {
                startForeground(NOTIF_RUN, n);
            }
        } catch (Exception e) {
            try {
                startForeground(NOTIF_RUN, n);
            } catch (Exception e2) {
                log("Could not start background mode: " + e2.getMessage());
            }
        }
    }

    private void updateRunNotif() {
        try {
            getSystemService(NotificationManager.class).notify(NOTIF_RUN, runNotif());
        } catch (Exception e) { }
    }

    private void showAlertNotif(String title, String text) {
        try {
            Notification n = new Notification.Builder(this, CH_ALERT)
                    .setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setCategory(Notification.CATEGORY_ALARM)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setOngoing(true)
                    .setContentIntent(openApp())
                    .setFullScreenIntent(openApp(), true)
                    .addAction(okAction())
                    .build();
            getSystemService(NotificationManager.class).notify(NOTIF_ALERT, n);
        } catch (Exception e) { }
    }

    private static String fmtNum(double v) {
        if (v == Math.rint(v)) return String.valueOf((long) v);
        return String.valueOf(v);
    }
}

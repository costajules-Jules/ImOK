package za.jules.iok;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

/** Settings, stored on the phone. Field names match the web page. */
public class Prefs {
    public String name = "";
    public String primary = "";
    public String backup = "";
    public String cc = "27";
    public String backupMode = "always";   // "always" or "failover"
    public double interval = 30;           // minutes between check-in beeps
    public double window = 2;              // minutes to answer
    public boolean fall = true;
    public String sens = "med";            // low, med, high
    public int fallSecs = 30;

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences("iok", Context.MODE_PRIVATE);
    }

    public static Prefs load(Context c) {
        Prefs p = new Prefs();
        try {
            String j = sp(c).getString("cfg", null);
            if (j != null) p.apply(new JSONObject(j));
        } catch (Exception e) { /* keep defaults */ }
        return p;
    }

    private void apply(JSONObject o) {
        name = o.optString("name", name);
        primary = o.optString("primary", primary);
        backup = o.optString("backup", backup);
        cc = o.optString("cc", cc);
        backupMode = o.optString("backupMode", backupMode);
        interval = clamp(o.optDouble("interval", interval), 1, 720);
        window = clamp(o.optDouble("window", window), 0.5, 60);
        fall = o.optBoolean("fall", fall);
        sens = o.optString("sens", sens);
        fallSecs = (int) clamp(o.optInt("fallSecs", fallSecs), 5, 300);
    }

    private static double clamp(double v, double lo, double hi) {
        if (Double.isNaN(v)) return lo;
        return Math.max(lo, Math.min(hi, v));
    }

    public static void saveJson(Context c, String json) {
        try {
            Prefs p = load(c);
            p.apply(new JSONObject(json));
            sp(c).edit().putString("cfg", p.toJson()).apply();
        } catch (Exception e) { /* ignore bad input */ }
    }

    public String toJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("name", name);
            o.put("primary", primary);
            o.put("backup", backup);
            o.put("cc", cc);
            o.put("backupMode", backupMode);
            o.put("interval", interval);
            o.put("window", window);
            o.put("fall", fall);
            o.put("sens", sens);
            o.put("fallSecs", fallSecs);
            return o.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    public static boolean wasMonitoring(Context c) {
        return sp(c).getBoolean("monitoring", false);
    }

    public static void setMonitoring(Context c, boolean on) {
        sp(c).edit().putBoolean("monitoring", on).apply();
    }
}

package com.scan2com.app;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.database.Cursor;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import androidx.activity.result.ActivityResult;
import com.getcapacitor.annotation.ActivityCallback;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import android.annotation.SuppressLint;
import android.app.AppOpsManager;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.CancellationSignal;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/** Puente con la web: lista de Bluetooth emparejados, permisos, ubicación y configuración del modo coche. */
@CapacitorPlugin(name = "ScanAuto")
public class ScanAutoPlugin extends Plugin {
    private boolean granted(String p) { return getContext().checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }
    private boolean locGranted() { return granted(Manifest.permission.ACCESS_FINE_LOCATION) || granted(Manifest.permission.ACCESS_COARSE_LOCATION); }
    private boolean locEnabled() {
        LocationManager lm = (LocationManager) getContext().getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return false;
        if (Build.VERSION.SDK_INT >= 28) return lm.isLocationEnabled();
        return lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
    }

    /** Avisos por zona: pide el permiso de ubicación. La primera vez sale la ventana de Android; si ya se denegó, se abren los ajustes de la app;
     *  si el permiso está pero la ubicación del móvil está apagada, se abre la pantalla para encenderla. */
    @PluginMethod
    public void askLocation(PluginCall call) {
        JSObject r = new JSObject();
        android.content.SharedPreferences sp = getContext().getSharedPreferences(Auto.PREFS, 0);
        if (!locGranted()) {
            boolean asked = sp.getBoolean("loc_asked", false);
            boolean rationale = getActivity().shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION);
            if (!asked || rationale) {
                sp.edit().putBoolean("loc_asked", true).apply();
                getActivity().requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, 79);
                r.put("step", "prompt");
            } else { go(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getContext().getPackageName()))); r.put("step", "settings"); }
            call.resolve(r); return;
        }
        if (!locEnabled()) { go(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)); r.put("step", "gps"); call.resolve(r); return; }
        r.put("step", "ok"); call.resolve(r);
    }

    // QR de wifi: Android 11+ muestra el diálogo del sistema «¿Guardar esta red?» y se conecta; antes, abre los ajustes de wifi
    @PluginMethod
    public void joinWifi(PluginCall call) {
        String ssid = call.getString("ssid", ""), pass = call.getString("pass", ""), type = call.getString("type", "");
        boolean hidden = Boolean.TRUE.equals(call.getBoolean("hidden", false));
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                android.net.wifi.WifiNetworkSuggestion.Builder b = new android.net.wifi.WifiNetworkSuggestion.Builder().setSsid(ssid).setIsHiddenSsid(hidden);
                String t = type == null ? "" : type.toUpperCase();
                if (pass != null && !pass.isEmpty() && !"NOPASS".equals(t)) {
                    if (t.contains("SAE")) b.setWpa3Passphrase(pass); else b.setWpa2Passphrase(pass);
                }
                ArrayList<android.os.Parcelable> list = new ArrayList<>(); list.add(b.build());
                Intent i = new Intent(Settings.ACTION_WIFI_ADD_NETWORKS);
                i.putParcelableArrayListExtra(Settings.EXTRA_WIFI_NETWORK_LIST, list);
                getActivity().startActivity(i);
                JSObject r = new JSObject(); r.put("ok", true); r.put("mode", "dialog"); call.resolve(r);
            } else {
                getActivity().startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
                JSObject r = new JSObject(); r.put("ok", true); r.put("mode", "settings"); call.resolve(r);
            }
        } catch (Exception e) { call.reject(e.getMessage()); }
    }

    @PluginMethod
    public void openAppSettings(PluginCall call) {
        go(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getContext().getPackageName())));
        call.resolve();
    }

    /** Dónde se dejó cada vehículo (al desconectarse su Bluetooth): id → {lat, lng, acc, at}. Solo está en este móvil. */
    @PluginMethod
    public void parked(PluginCall call) {
        android.content.SharedPreferences sp = getContext().getSharedPreferences(Auto.PREFS, 0); JSObject m = new JSObject();
        for (java.util.Map.Entry<String, ?> e : sp.getAll().entrySet()) if (e.getKey().startsWith("park_") && e.getValue() instanceof String) {
            try { m.put(e.getKey().substring(5), new JSObject((String) e.getValue())); } catch (Exception ignored) {} }
        JSObject r = new JSObject(); r.put("codes", m);
        try { String d = sp.getString("park_dbg", null); if (d != null) r.put("last", new JSObject(d)); } catch (Exception ignored) {}
        call.resolve(r);
    }

    /** Códigos de vehículo que se van a activar solos (Bluetooth desconectado): id → hora de activación (ms). */
    @PluginMethod
    public void pending(PluginCall call) {
        android.content.SharedPreferences sp = getContext().getSharedPreferences(Auto.PREFS, 0); long now = System.currentTimeMillis(); JSObject m = new JSObject();
        for (java.util.Map.Entry<String, ?> e : sp.getAll().entrySet()) if (e.getKey().startsWith("pend_") && e.getValue() instanceof Long && (Long) e.getValue() > now) m.put(e.getKey().substring(5), (long) (Long) e.getValue());
        JSObject r = new JSObject(); r.put("codes", m); r.put("now", now); call.resolve(r);
    }

    @PluginMethod
    public void status(PluginCall call) {
        JSObject r = new JSObject();
        r.put("bt", Build.VERSION.SDK_INT < 31 || granted(Manifest.permission.BLUETOOTH_CONNECT));
        r.put("btOn", btOn());
        r.put("loc", granted(Manifest.permission.ACCESS_FINE_LOCATION));
        r.put("bg", Build.VERSION.SDK_INT < 29 || granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION));
        PowerManager pm = (PowerManager) getContext().getSystemService(Context.POWER_SERVICE);
        r.put("battery", pm != null && pm.isIgnoringBatteryOptimizations(getContext().getPackageName()));
        call.resolve(r);
    }

    /** Pide el siguiente permiso que falte (uno cada vez; la web vuelve a llamar después). */
    @PluginMethod
    public void ask(PluginCall call) {
        List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31 && !granted(Manifest.permission.BLUETOOTH_CONNECT)) need.add(Manifest.permission.BLUETOOTH_CONNECT);
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) { need.add(Manifest.permission.ACCESS_FINE_LOCATION); need.add(Manifest.permission.ACCESS_COARSE_LOCATION); }
        JSObject r = new JSObject();
        if (!need.isEmpty()) { getActivity().requestPermissions(need.toArray(new String[0]), 77); r.put("step", "basic"); call.resolve(r); return; }
        if (Build.VERSION.SDK_INT >= 29 && !granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
            // Android 11+: pedir ACCESS_BACKGROUND_LOCATION abre directamente la pantalla «Ubicación» de la app (con «Permitir todo el tiempo»)
            try { getActivity().requestPermissions(new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION}, 78); }
            catch (Exception e) { getActivity().startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getContext().getPackageName()))); }
            r.put("step", "background"); call.resolve(r); return;
        }
        PowerManager pm = (PowerManager) getContext().getSystemService(Context.POWER_SERVICE);
        if (pm != null && !pm.isIgnoringBatteryOptimizations(getContext().getPackageName())) {
            @SuppressLint("BatteryLife") Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getContext().getPackageName()));
            try { getActivity().startActivity(i); } catch (Exception ignored) {}
            r.put("step", "battery"); call.resolve(r); return;
        }
        r.put("step", "done"); call.resolve(r);
    }

    /** Color de la barra de arriba del móvil (hora, batería) igual que la barra de la app; iconos oscuros si el fondo es claro (Luis 05-12) */
    @PluginMethod
    public void statusBar(PluginCall call) {
        final String col = call.getString("color", "#171b1d"); final boolean light = Boolean.TRUE.equals(call.getBoolean("light", false));
        getActivity().runOnUiThread(() -> {
            try {
                android.view.Window w = getActivity().getWindow();
                w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
                final int c = android.graphics.Color.parseColor(col);
                w.setStatusBarColor(c); w.setNavigationBarColor(c);
                // Capacitor 8 dibuja de borde a borde: las barras del sistema son transparentes y se ve el fondo de la ventana (gris). Se pinta ese fondo.
                w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(c));
                w.getDecorView().setBackgroundColor(c);
                try { android.view.View wv = getBridge().getWebView(); android.view.ViewParent vp = wv.getParent();
                    while (vp instanceof android.view.View) { ((android.view.View) vp).setBackgroundColor(c); vp = vp.getParent(); } } catch (Exception ignored) {}
                if (Build.VERSION.SDK_INT >= 30 && w.getInsetsController() != null) {
                    int f = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    w.getInsetsController().setSystemBarsAppearance(light ? f : 0, f);
                } else if (Build.VERSION.SDK_INT >= 23) {
                    android.view.View d = w.getDecorView(); int v = d.getSystemUiVisibility();
                    d.setSystemUiVisibility(light ? (v | android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR) : (v & ~android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR));
                }
            } catch (Exception ignored) {}
        });
        call.resolve();
    }

    /** ¿Está encendido el Bluetooth del móvil? (sin él no salen los dispositivos emparejados) */
    private boolean btOn() {
        try { BluetoothManager bm = (BluetoothManager) getContext().getSystemService(Context.BLUETOOTH_SERVICE); BluetoothAdapter ad = bm != null ? bm.getAdapter() : null; return ad != null && ad.isEnabled(); }
        catch (Exception e) { return false; }
    }

    /** Encender el Bluetooth: el diálogo de Android «¿Activar Bluetooth?»; si no se puede, la pantalla de ajustes de Bluetooth */
    @PluginMethod
    public void enableBt(PluginCall call) {
        try { getActivity().startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)); }
        catch (Exception e) { go(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); }
        call.resolve();
    }

    /** Ajustes de Bluetooth del móvil (para emparejar el vehículo) */
    @PluginMethod
    public void btSettings(PluginCall call) { go(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); call.resolve(); }

    @PluginMethod
    @SuppressLint("MissingPermission")
    public void bonded(PluginCall call) {
        JSArray list = new JSArray();
        try {
            BluetoothManager bm = (BluetoothManager) getContext().getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter ad = bm != null ? bm.getAdapter() : null;
            if (ad != null) for (BluetoothDevice d : ad.getBondedDevices()) { JSObject o = new JSObject(); o.put("name", d.getName()); o.put("addr", d.getAddress()); list.put(o); }
        } catch (Exception ignored) {}
        JSObject r = new JSObject(); r.put("devices", list); call.resolve(r);
    }

    @PluginMethod
    public void here(PluginCall call) {
        new Thread(() -> {
            Location l = Auto.location(getContext(), 15000);
            if (l == null) { call.reject("Sin ubicación"); return; }
            JSObject r = new JSObject(); r.put("lat", l.getLatitude()); r.put("lng", l.getLongitude()); r.put("acc", l.getAccuracy()); call.resolve(r);
        }).start();
    }

    @PluginMethod
    public void setConfig(PluginCall call) {
        String json = call.getString("json", "{}");
        Auto.saveCfg(getContext(), json);
        call.resolve();
    }

    /* ---------- configuración de avisos: notificaciones, batería, autoinicio (Xiaomi, Oppo, Vivo, Huawei…) ---------- */
    private static final String[][] AUTOSTART = {
        {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"},
        {"com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"},
        {"com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"},
        {"com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"},
        {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"},
        {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"},
        {"com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
        {"com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"},
        {"com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"},
        {"com.asus.mobilemanager", "com.asus.mobilemanager.autostart.AutoStartActivity"},
    };
    private static boolean needsAutostart() {
        String b = (Build.MANUFACTURER + " " + Build.BRAND).toLowerCase();
        for (String k : new String[]{"xiaomi", "redmi", "poco", "oppo", "realme", "vivo", "iqoo", "huawei", "honor", "oneplus", "asus"}) if (b.contains(k)) return true;
        return false;
    }
    /** Xiaomi permite saber si el autoinicio está activado: 1 sí, 0 no, -1 no se sabe. */
    private int autostartOn() {
        String b = (Build.MANUFACTURER + " " + Build.BRAND).toLowerCase();
        if (!(b.contains("xiaomi") || b.contains("redmi") || b.contains("poco"))) return -1;
        try {
            AppOpsManager ops = (AppOpsManager) getContext().getSystemService(Context.APP_OPS_SERVICE);
            Method m = AppOpsManager.class.getMethod("checkOpNoThrow", int.class, int.class, String.class);
            int r = (int) m.invoke(ops, 10008, android.os.Process.myUid(), getContext().getPackageName());
            return r == AppOpsManager.MODE_ALLOWED ? 1 : 0;
        } catch (Exception e) { return -1; }
    }

    @PluginMethod
    public void avisos(PluginCall call) {
        Context c = getContext();
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        JSObject r = new JSObject();
        r.put("notif", nm != null && nm.areNotificationsEnabled() && (Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS)));
        r.put("battery", pm != null && pm.isIgnoringBatteryOptimizations(c.getPackageName()));
        r.put("autostart", needsAutostart());
        r.put("autostartOn", autostartOn());
        r.put("fullscreen", Build.VERSION.SDK_INT < 34 || (nm != null && nm.canUseFullScreenIntent()));
        r.put("brand", Build.MANUFACTURER);
        r.put("loc", locGranted());
        r.put("locOn", locEnabled());
        call.resolve(r);
    }

    private void go(Intent i) {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try { getActivity().startActivity(i); }
        catch (Exception e) {
            try { getActivity().startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getContext().getPackageName())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); } catch (Exception ignored) {}
        }
    }

    /** Si el permiso de notificaciones ya se denegó, Android no vuelve a preguntar: se abre su pantalla de ajustes. */
    @PluginMethod
    public void openNotif(PluginCall call) {
        Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, getContext().getPackageName());
        go(i); call.resolve();
    }

    @PluginMethod
    public void askBattery(PluginCall call) {
        @SuppressLint("BatteryLife") Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getContext().getPackageName()));
        go(i); call.resolve();
    }

    @PluginMethod
    public void openAutostart(PluginCall call) {
        for (String[] a : AUTOSTART) {
            Intent i = new Intent().setComponent(new ComponentName(a[0], a[1])).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try { getActivity().startActivity(i); call.resolve(); return; } catch (Exception ignored) {}
        }
        go(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getContext().getPackageName())));
        call.resolve();
    }

    @PluginMethod
    public void openFullScreen(PluginCall call) {
        if (Build.VERSION.SDK_INT >= 34) go(new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:" + getContext().getPackageName())));
        call.resolve();
    }

    /** llamada contestada, rechazada o terminada en la web: deja de sonar la notificación de llamada */
    @PluginMethod
    public void callStop(PluginCall call) { AlarmService.stopCall(getContext()); call.resolve(); }
    /** llamada por la app: modo llamada; sale por el auricular (como una llamada normal) o por el altavoz */
    @PluginMethod
    public void callAudio(PluginCall call) {
        boolean speaker = Boolean.TRUE.equals(call.getBoolean("speaker", false));
        JSObject r = new JSObject(); StringBuilder info = new StringBuilder(Build.MANUFACTURER + " " + Build.MODEL + " sdk" + Build.VERSION.SDK_INT);
        try {
            android.media.AudioManager am = (android.media.AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
            am.setMode(android.media.AudioManager.MODE_IN_COMMUNICATION);
            try { am.setBluetoothScoOn(false); } catch (Exception e) { }
            if (Build.VERSION.SDK_INT >= 31) {
                int want = speaker ? android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER : android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE;
                boolean set = false; info.append(" devs=");
                for (android.media.AudioDeviceInfo d : am.getAvailableCommunicationDevices()) { info.append(d.getType()).append(','); if (!set && d.getType() == want) set = am.setCommunicationDevice(d); }
                info.append(" set=").append(set);
                if (!set && !speaker) am.clearCommunicationDevice();
            }
            // además, la forma clásica: en algunos móviles es la única que obedece (y no estorba en los demás)
            try { am.setSpeakerphoneOn(speaker); } catch (Exception e) { info.append(" spkErr"); }
            boolean now = am.isSpeakerphoneOn();
            if (Build.VERSION.SDK_INT >= 31) { android.media.AudioDeviceInfo cd = am.getCommunicationDevice(); if (cd != null) { info.append(" cur=").append(cd.getType()); now = cd.getType() == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER; } }
            info.append(" spk=").append(am.isSpeakerphoneOn()).append(" mode=").append(am.getMode());
            r.put("speaker", now); r.put("ok", now == speaker);
        } catch (Exception e) { info.append(" err=").append(e.getClass().getSimpleName()); r.put("ok", false); }
        r.put("info", info.toString());
        call.resolve(r);
    }
    private void audioReset() {
        try {
            android.media.AudioManager am = (android.media.AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice(); else am.setSpeakerphoneOn(false);
            am.setMode(android.media.AudioManager.MODE_NORMAL);
        } catch (Exception e) { }
    }
    /** llamada terminada: la app deja de verse encima de la pantalla de bloqueo */
    @PluginMethod
    public void callDone(PluginCall call) {
        AlarmService.stopCall(getContext()); audioReset();
        if (Build.VERSION.SDK_INT >= 27 && getActivity() != null) getActivity().runOnUiThread(() -> { getActivity().setShowWhenLocked(false); getActivity().setTurnScreenOn(false); });
        call.resolve();
    }

    // ---------- desbloqueo con huella / cara (o el PIN o patrón del propio móvil) ----------
    @SuppressLint({"NewApi", "MissingPermission"})
    @PluginMethod
    public void bioAvailable(PluginCall call) {
        JSObject r = new JSObject(); boolean ok = false;
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                BiometricManager bm = getContext().getSystemService(BiometricManager.class);
                ok = bm != null && bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) == BiometricManager.BIOMETRIC_SUCCESS;
            } else if (Build.VERSION.SDK_INT >= 29) {
                BiometricManager bm = getContext().getSystemService(BiometricManager.class);
                ok = bm != null && bm.canAuthenticate() == BiometricManager.BIOMETRIC_SUCCESS;
            } else if (Build.VERSION.SDK_INT >= 28) {
                ok = getContext().getPackageManager().hasSystemFeature(PackageManager.FEATURE_FINGERPRINT);
            }
        } catch (Exception e) { ok = false; }
        r.put("ok", ok); call.resolve(r);
    }

    @SuppressLint({"NewApi", "MissingPermission"})
    @PluginMethod
    public void bioAuth(PluginCall call) {
        if (Build.VERSION.SDK_INT < 28) { JSObject r = new JSObject(); r.put("ok", false); r.put("error", "old"); call.resolve(r); return; }
        final String title = call.getString("title", "Desbloquear Scan2Com");
        getActivity().runOnUiThread(() -> {
            try {
                BiometricPrompt.Builder b = new BiometricPrompt.Builder(getContext()).setTitle(title).setSubtitle("Usa tu huella o tu cara");
                if (Build.VERSION.SDK_INT >= 30) b.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
                else if (Build.VERSION.SDK_INT >= 29) b.setDeviceCredentialAllowed(true);
                else b.setNegativeButton("Usar el PIN", getContext().getMainExecutor(), (d, w) -> { JSObject r = new JSObject(); r.put("ok", false); r.put("error", "cancel"); call.resolve(r); });
                b.build().authenticate(new CancellationSignal(), getContext().getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                    @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult res) { JSObject r = new JSObject(); r.put("ok", true); call.resolve(r); }
                    @Override public void onAuthenticationError(int code, CharSequence msg) { JSObject r = new JSObject(); r.put("ok", false); r.put("error", String.valueOf(msg)); call.resolve(r); }
                });
            } catch (Exception e) { JSObject r = new JSObject(); r.put("ok", false); r.put("error", e.getMessage()); call.resolve(r); }
        });
    }

    // ---------- copia de seguridad automática: un archivo en Descargas/Scan2Com/Backups (Android 10+, sin pedir permisos) ----------
    @SuppressLint("NewApi")
    @PluginMethod
    public void saveBackup(PluginCall call) {
        JSObject r = new JSObject();
        String name = call.getString("name", "scan2com-copia-automatica.s2c"), data = call.getString("data", ""), sub = call.getString("sub", ""); boolean bin = Boolean.TRUE.equals(call.getBoolean("b64", false));
        if (Build.VERSION.SDK_INT < 29) { r.put("ok", false); r.put("error", "old"); call.resolve(r); return; }
        try {
            ContentResolver cr = getContext().getContentResolver();
            Uri col = MediaStore.Downloads.EXTERNAL_CONTENT_URI; String rel = Environment.DIRECTORY_DOWNLOADS + "/Scan2Com/Backups/" + (sub.isEmpty() ? "" : sub.replaceAll("[^A-Za-z0-9_-]", "") + "/");
            Uri uri = null;
            try (Cursor c = cr.query(col, new String[]{MediaStore.MediaColumns._ID}, MediaStore.MediaColumns.RELATIVE_PATH + "=? AND " + MediaStore.MediaColumns.DISPLAY_NAME + "=?", new String[]{rel, name}, null)) {
                if (c != null && c.moveToFirst()) uri = ContentUris.withAppendedId(col, c.getLong(0));
            }
            if (uri == null) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name); v.put(MediaStore.MediaColumns.MIME_TYPE, call.getString("mime", "application/octet-stream")); v.put(MediaStore.MediaColumns.RELATIVE_PATH, rel);
                uri = cr.insert(col, v);
            }
            if (uri == null) throw new Exception("insert");
            try (OutputStream o = cr.openOutputStream(uri, "wt")) { o.write(bin ? android.util.Base64.decode(data, android.util.Base64.DEFAULT) : data.getBytes(StandardCharsets.UTF_8)); }
            r.put("ok", true); r.put("path", "Descargas/Scan2Com/Backups/" + name);
        } catch (Exception e) { r.put("ok", false); r.put("error", String.valueOf(e.getMessage())); }
        call.resolve(r);
    }

    // selector de archivos del móvil abierto ya en Descargas/Scan2Com/Backups; devuelve el contenido del archivo elegido
    @PluginMethod
    public void pickBackup(PluginCall call) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT); i.addCategory(Intent.CATEGORY_OPENABLE); i.setType("*/*");
        if (Build.VERSION.SDK_INT >= 26) {
            try { i.putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download/Scan2Com/Backups")); } catch (Exception e) { }
        }
        startActivityForResult(call, i, "pickBackupDone");
    }

    @ActivityCallback
    private void pickBackupDone(PluginCall call, ActivityResult res) {
        if (call == null) return;
        JSObject r = new JSObject();
        if (res.getResultCode() != Activity.RESULT_OK || res.getData() == null || res.getData().getData() == null) { r.put("ok", false); r.put("error", "cancel"); call.resolve(r); return; }
        try (InputStream in = getContext().getContentResolver().openInputStream(res.getData().getData())) {
            ByteArrayOutputStream b = new ByteArrayOutputStream(); byte[] buf = new byte[65536]; int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            r.put("ok", true); r.put("data", new String(b.toByteArray(), StandardCharsets.UTF_8));
        } catch (Exception e) { r.put("ok", false); r.put("error", String.valueOf(e.getMessage())); }
        call.resolve(r);
    }

    // recuperar eligiendo la carpeta Backups (permite leer la copia y su multimedia aunque los dejara la instalación anterior)
    @PluginMethod
    public void pickBackupFolder(PluginCall call) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        if (Build.VERSION.SDK_INT >= 26) {
            try { i.putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download/Scan2Com/Backups")); } catch (Exception e) { }
        }
        startActivityForResult(call, i, "pickFolderDone");
    }

    private void listInto(Uri tree, String docId, String prefix, JSArray out) {
        Uri kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        try (Cursor c = getContext().getContentResolver().query(kids, new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_LAST_MODIFIED}, null, null, null)) {
            while (c != null && c.moveToNext()) {
                String id = c.getString(0), nm = c.getString(1), mt = c.getString(2);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mt)) { if (prefix.isEmpty()) listInto(tree, id, nm + "/", out); continue; }
                JSObject f = new JSObject(); f.put("name", prefix + nm); f.put("uri", DocumentsContract.buildDocumentUriUsingTree(tree, id).toString()); f.put("at", c.getLong(3)); out.put(f);
            }
        }
    }

    @ActivityCallback
    private void pickFolderDone(PluginCall call, ActivityResult res) {
        if (call == null) return;
        JSObject r = new JSObject();
        if (res.getResultCode() != Activity.RESULT_OK || res.getData() == null || res.getData().getData() == null) { r.put("ok", false); r.put("error", "cancel"); call.resolve(r); return; }
        try {
            Uri tree = res.getData().getData();
            JSArray files = new JSArray(); listInto(tree, DocumentsContract.getTreeDocumentId(tree), "", files);
            r.put("ok", true); r.put("files", files);
        } catch (Exception e) { r.put("ok", false); r.put("error", String.valueOf(e.getMessage())); }
        call.resolve(r);
    }

    // lee un archivo de esa carpeta: texto (la copia) o base64 (multimedia)
    @PluginMethod
    public void readDoc(PluginCall call) {
        JSObject r = new JSObject();
        try (InputStream in = getContext().getContentResolver().openInputStream(Uri.parse(call.getString("uri", "")))) {
            ByteArrayOutputStream b = new ByteArrayOutputStream(); byte[] buf = new byte[65536]; int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            r.put("ok", true);
            r.put("data", Boolean.TRUE.equals(call.getBoolean("b64", false)) ? android.util.Base64.encodeToString(b.toByteArray(), android.util.Base64.NO_WRAP) : new String(b.toByteArray(), StandardCharsets.UTF_8));
        } catch (Exception e) { r.put("ok", false); r.put("error", String.valueOf(e.getMessage())); }
        call.resolve(r);
    }
}

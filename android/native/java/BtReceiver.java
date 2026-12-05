package com.scan2com.app;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.location.Location;
import android.os.Build;
import java.util.List;
import org.json.JSONObject;

/** Bluetooth del coche.
 *  Al conectar: el código se desactiva al momento (estás dentro o al lado del coche; así nunca suena conduciendo).
 *  Al desconectar: se guarda en ese momento dónde quedó el coche (si aceptó los avisos por zona) y, si no es un lugar seguro,
 *  el código se activa a los 30 segundos salvo que el Bluetooth vuelva a conectar antes (cortes breves mientras conduces). */
public class BtReceiver extends BroadcastReceiver {
    static final String ACT_ON = "com.scan2com.app.BT_ACTIVATE";
    static final long DELAY = 30 * 1000;
    static final int NOTI_CD = 5102;   // notificación de la cuenta atrás

    static PendingIntent pending(Context c, String addr) {
        SharedPreferences sp = c.getSharedPreferences(Auto.PREFS, 0); String tok = sp.getString("bt_tok", null);
        if (tok == null) { tok = java.util.UUID.randomUUID().toString(); sp.edit().putString("bt_tok", tok).apply(); }
        Intent i = new Intent(c, BtReceiver.class).setAction(ACT_ON).putExtra("bt", addr).putExtra("tok", tok);
        return PendingIntent.getBroadcast(c, addr.hashCode(), i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static boolean hasPend(SharedPreferences sp, List<JSONObject> codes) { for (JSONObject o : codes) if (sp.contains("pend_" + o.optString("id"))) return true; return false; }

    /** Enciende los códigos del vehículo en el servidor y avisa. */
    static void activate(Context ctx, SharedPreferences sp, List<JSONObject> codes) {
        Auto.cancel(ctx, NOTI_CD);
        StringBuilder names = new StringBuilder();
                    for (JSONObject o : codes) if (Auto.setOn(ctx, o.optString("id"), true)) { sp.edit().putBoolean("auto_on_" + o.optString("id"), true).apply(); names.append(names.length() > 0 ? ", " : "").append(o.optString("name", "Coche")); }
                    if (names.length() > 0) Auto.notify(ctx, 5100, "Código activado: " + names, anyVeh(codes) ? "Has bajado del coche. Quien escanee la pegatina ya puede avisarte." : "Se ha desconectado su Bluetooth. Quien escanee el código ya puede contactarte.");
    }

    /** Códigos con esa opción («drive» = Auto on‑off, «loc» = Ubicación automática); sin el dato, sí (como antes). */
    static List<JSONObject> with(List<JSONObject> codes, String k) { List<JSONObject> r = new java.util.ArrayList<>(); for (JSONObject o : codes) if (o.optBoolean(k, true)) r.add(o); return r; }

    static boolean anyVeh(List<JSONObject> codes) { for (JSONObject o : codes) if (o.optBoolean("veh", true)) return true; return false; }

    static void clearPend(SharedPreferences sp, List<JSONObject> codes) { SharedPreferences.Editor e = sp.edit(); for (JSONObject o : codes) e.remove("pend_" + o.optString("id")); e.apply(); }

    @Override
    public void onReceive(Context c, Intent i) {
        final String action = i.getAction();
        final SharedPreferences sp = c.getSharedPreferences(Auto.PREFS, 0);
        final Context ctx = c.getApplicationContext();
        if (ACT_ON.equals(action)) {   // han pasado 30 segundos desde que se desconectó
            final String addr = i.getStringExtra("bt");
            if (addr == null || sp.getBoolean("conn_" + addr, false)) return;
            String tok = sp.getString("bt_tok", null); if (tok == null || !tok.equals(i.getStringExtra("tok"))) return;   // solo nuestra propia alarma   // ha vuelto a conectar: no se activa
            final List<JSONObject> codes = with(Auto.codesFor(c, addr, false), "drive");
            if (codes.isEmpty() || !hasPend(sp, codes)) return;   // ya se activó a su hora
            clearPend(sp, codes);
            final PendingResult pr = goAsync();
            new Thread(() -> { try { activate(ctx, sp, codes); } finally { pr.finish(); } }).start();
            return;
        }
        BluetoothDevice dev = Build.VERSION.SDK_INT >= 33 ? i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class) : i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
        if (dev == null) return;
        final String addr = dev.getAddress();
        final List<JSONObject> codes = Auto.codesFor(c, addr, false);
        if (codes.isEmpty()) return;
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
            sp.edit().putBoolean("conn_" + addr, true).apply(); clearPend(sp, codes); Auto.cancel(ctx, NOTI_CD);
            final List<JSONObject> drv = with(codes, "drive");
            try { am.cancel(pending(c, addr)); } catch (Exception ignored) {}
            final PendingResult pr = goAsync();
            new Thread(() -> {
                try {
                    StringBuilder names = new StringBuilder();
                    for (JSONObject o : drv) { String id = o.optString("id");
                        if (Auto.setOn(ctx, id, false) && sp.getBoolean("auto_on_" + id, false)) { sp.edit().putBoolean("auto_on_" + id, false).apply(); names.append(names.length() > 0 ? ", " : "").append(o.optString("name", "Coche")); } }
                    if (names.length() > 0) Auto.notify(ctx, 5101, "Código desactivado: " + names, anyVeh(drv) ? "Estás en el coche. Se activará solo al bajarte." : "Su Bluetooth está conectado. Se activará solo al desconectarse.");
                    for (JSONObject o : codes) Auto.park(ctx, o.optString("id"), null, true);   // ya no está aparcado: se borra el sitio compartido
                } finally { pr.finish(); }
            }).start();
            return;
        }
        if (!BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) return;
        sp.edit().putBoolean("conn_" + addr, false).apply();
        final long t0 = System.currentTimeMillis(), at = t0 + DELAY;   // cuenta desde que se desconecta
        final List<JSONObject> drv = with(codes, "drive"), lc = with(codes, "loc");   // Auto on‑off / Ubicación automática
        if (drv.isEmpty() && lc.isEmpty()) return;
        { SharedPreferences.Editor e = sp.edit(); for (JSONObject o : drv) e.putLong("pend_" + o.optString("id"), at); e.apply(); }
        if (!drv.isEmpty()) { StringBuilder nm = new StringBuilder(); for (JSONObject o : drv) nm.append(nm.length() > 0 ? ", " : "").append(o.optString("name", "tu vehículo"));
          try { Auto.countdown(ctx, NOTI_CD, "Bluetooth desconectado: " + nm, "El código se activará solo al terminar la cuenta atrás. Si vuelves a conectar, no se activa.", at); } catch (Exception ignored) {} }
        final PendingResult pr = goAsync();
        new Thread(() -> {
            try {
                Location loc = Auto.location(ctx, 12000);   // la posición se toma ahora, no a los 30 segundos
                // dónde has dejado el vehículo: se guarda solo en este móvil (la app lo enseña en la pantalla del código)
                // solo la posición del momento de la desconexión (tomada desde 30 s antes); una antigua podría llevar a un sitio equivocado
                Location pl = loc != null && loc.getTime() >= t0 - 30000 ? loc : null;
                try { sp.edit().putString("park_dbg", new JSONObject().put("at", t0).put("perm", Auto.hasLoc(ctx)).put("last", pl != null).toString()).apply(); } catch (Exception ignored) {}
                if (pl != null) { final Location loc0 = pl; SharedPreferences.Editor e = sp.edit(); for (JSONObject o : lc) {
                    try { e.putString("park_" + o.optString("id"), new JSONObject().put("lat", loc0.getLatitude()).put("lng", loc0.getLongitude()).put("acc", loc0.hasAccuracy() ? loc0.getAccuracy() : 0).put("at", t0).put("fix", loc0.getTime()).toString()); } catch (Exception ignored) {} } e.apply(); }
                for (JSONObject o : codes) Auto.setGeo(ctx, o.optString("id"), loc);   // última posición del coche (avisos por zona)
                Location sl = pl;
                if (sl != null) for (JSONObject o : lc) Auto.park(ctx, o.optString("id"), sl, false);   // compartido con los vinculados, si lo eligió
                if (drv.isEmpty()) return;   // solo ubicación: no se enciende nada
                if (Auto.safePlace(ctx, loc) != null) { clearPend(sp, drv); Auto.cancel(ctx, NOTI_CD); return; }   // lugares seguros (con Auto on‑off): en casa / parking no se activa   // lugares seguros: solo vehículos  // en casa / parking: no se activa
                if (sp.getBoolean("conn_" + addr, false)) return;
                try { if (Build.VERSION.SDK_INT >= 23) am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(ctx, addr)); else am.set(AlarmManager.RTC_WAKEUP, at, pending(ctx, addr)); } catch (Exception ignored) {}   // de reserva
                // la alarma normal de Android puede llegar minutos tarde: se espera aquí hasta la hora exacta y se activa
                long wait = at - System.currentTimeMillis(); if (wait > 0) try { Thread.sleep(wait); } catch (InterruptedException ignored) {}
                if (sp.getBoolean("conn_" + addr, false) || !hasPend(sp, drv)) return;   // ha vuelto a conectar o ya se activó
                clearPend(sp, drv); try { am.cancel(pending(ctx, addr)); } catch (Exception ignored) {}
                activate(ctx, sp, drv);
            } finally { pr.finish(); }
        }).start();
    }
}

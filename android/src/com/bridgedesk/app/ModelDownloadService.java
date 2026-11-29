package com.bridgedesk.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

/**
 * Downloads an offline model (one GGUF file from Hugging Face) in a foreground service so it
 * survives leaving the app. Resumes partial downloads, checks free space first, and verifies the
 * pinned size + SHA-256 before the model is used. Started only by the user from Settings.
 */
public class ModelDownloadService extends Service {
    private static final String CHAN = "aria_model";
    private static final int NOTE_ID = 9;
    public static final String EXTRA_MODEL = "model";
    public static final String ACTION_CANCEL = "model_cancel";

    /** Live status for the Settings screen. */
    public static volatile String status = "";
    public static volatile String downloading = null; // model id
    public static volatile int percent = 0;
    private volatile boolean cancel;

    public static void start(Context c, String id) {
        Intent i = new Intent(c, ModelDownloadService.class).putExtra(EXTRA_MODEL, id);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
    }
    public static void cancel(Context c) { c.startService(new Intent(c, ModelDownloadService.class).setAction(ACTION_CANCEL)); }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        if (i != null && ACTION_CANCEL.equals(i.getAction())) { cancel = true; if (downloading == null) stopSelf(); return START_NOT_STICKY; }
        final LocalLlm.Model m = LocalLlm.byId(i == null ? "" : i.getStringExtra(EXTRA_MODEL));
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTE_ID, note("Preparing…", 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        else startForeground(NOTE_ID, note("Preparing…", 0));
        if (m == null || downloading != null) { if (downloading == null) stopSelf(); return START_NOT_STICKY; }
        downloading = m.id; percent = 0; cancel = false;
        new Thread(() -> run(m), "model-dl").start();
        return START_NOT_STICKY;
    }

    private void run(LocalLlm.Model m) {
        File dest = LocalLlm.file(this, m);
        File part = new File(dest.getPath() + ".part");
        try {
            if (LocalLlm.installed(this, m)) { finish(m, true, "Already downloaded"); return; }
            long have = part.isFile() ? part.length() : 0;
            long free = LocalLlm.dir(this).getUsableSpace();
            if (free + have < m.size + 300_000_000L)
                throw new Exception("Not enough storage: need " + m.sizeText() + " free");
            HttpURLConnection c = (HttpURLConnection) new URL(m.url).openConnection();
            c.setInstanceFollowRedirects(true);
            c.setConnectTimeout(20000); c.setReadTimeout(60000);
            if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");
            int code = c.getResponseCode();
            if (code == 200) have = 0; // server ignored the range — start over
            else if (code != 206) throw new Exception("HTTP " + code);
            long lastNote = 0;
            try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(part, have > 0)) {
                byte[] buf = new byte[1 << 16]; int n; long got = have;
                while ((n = in.read(buf)) > 0) {
                    if (cancel) throw new InterruptedException();
                    out.write(buf, 0, n); got += n;
                    percent = (int) (got * 100 / m.size);
                    long now = System.currentTimeMillis();
                    if (now - lastNote > 1500) {
                        lastNote = now;
                        status = "Downloading " + m.label + " · " + percent + "%";
                        notifyNote(status, percent);
                    }
                }
            } finally { c.disconnect(); }
            if (part.length() != m.size) throw new Exception("Download incomplete — tap Download again to resume");
            status = "Verifying " + m.label + "…"; notifyNote(status, 100);
            if (!m.sha256.equalsIgnoreCase(sha256(part))) { part.delete(); throw new Exception("Checksum mismatch — file discarded"); }
            if (dest.exists()) dest.delete();
            if (!part.renameTo(dest)) throw new Exception("Couldn't save the model");
            new Store(this).setOfflineModel(m.id);
            finish(m, true, "Offline brain ready: " + m.label);
        } catch (InterruptedException e) {
            finish(m, false, "Download paused — tap Download to resume");
        } catch (Exception e) {
            finish(m, false, "Download failed: " + e.getMessage());
        }
    }

    private void finish(LocalLlm.Model m, boolean ok, String msg) {
        status = msg; downloading = null; percent = ok ? 100 : percent;
        stopForeground(true);
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.notify(NOTE_ID + 1, new Notification.Builder(this, CHAN)
                .setContentTitle(ok ? "✨ Aria offline brain" : "Aria offline brain").setContentText(msg)
                .setSmallIcon(android.R.drawable.stat_sys_download_done).setAutoCancel(true)
                .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE))
                .build());
        stopSelf();
    }

    private static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[1 << 20]; int n;
            while ((n = in.read(b)) > 0) md.update(b, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte x : md.digest()) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private void notifyNote(String text, int pct) { getSystemService(NotificationManager.class).notify(NOTE_ID, note(text, pct)); }

    private Notification note(String text, int pct) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(new NotificationChannel(CHAN, "Aria offline model", NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 2, new Intent(this, ModelDownloadService.class).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHAN)
                .setContentTitle("Aria · offline brain").setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setProgress(100, pct, pct == 0)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Pause", stop).build())
                .build();
    }
}

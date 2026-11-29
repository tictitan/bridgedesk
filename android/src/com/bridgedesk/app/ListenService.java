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
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import java.util.ArrayList;

/**
 * Listening mode — Aria as an ambient companion, but only while the user has switched it on.
 * A microphone foreground service keeps a permanent "Aria is listening" notification visible,
 * runs speech-to-text in a loop (on-device recognition preferred), and every few minutes hands
 * the transcript chunk to Aria, who may ONLY remember notes and notify the user (no alarms, no
 * sending, no other actions from overheard speech). The raw transcript is never stored — only
 * the extracted notes land in Aria's memory.
 */
public class ListenService extends Service implements RecognitionListener {
    public static final String ACTION_STOP = "listen_stop";
    private static final String CHAN = "aria_listen";
    private static final int NOTE_ID = 8;
    static volatile boolean running = false;

    private static final String PROMPT =
            "LISTENING MODE. Below is a speech-to-text transcript chunk of a conversation the user chose "
          + "to record with Aria (it may contain recognition errors; speakers are not labeled). Extract only "
          + "what the user will want later: promises or commitments (by them or others — say who to whom), "
          + "tasks and follow-ups, dates/times/deadlines, names and how they relate, important facts or "
          + "decisions. For each one call remember once with a short self-contained note (who/what/when). "
          + "If something is time-sensitive or you can clearly help (a meeting to schedule, something to "
          + "reply to, a reminder to set), call notify_me with a one-line suggestion. Do not invent anything; "
          + "if nothing is notable, call no tools and reply 'nothing'. Never store small talk, passwords, "
          + "codes, card numbers or health details.\n\nTranscript:\n";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final StringBuilder buf = new StringBuilder();
    private final Anthropic analyst = new Anthropic().onlyTools("remember", "recall", "notify_me");
    private SpeechRecognizer sr;
    private Store store;
    private long lastFlush;
    private int notes;
    private boolean stopping;

    @Override public void onCreate() {
        super.onCreate();
        store = new Store(this);
        if (Build.VERSION.SDK_INT >= 30) startForeground(NOTE_ID, note(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        else startForeground(NOTE_ID, note());
        running = true;
        ListenTileService.ping(this);
        lastFlush = System.currentTimeMillis();
        main.post(this::startRecognizer);
        main.postDelayed(tick, 60_000);
    }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        if (i != null && ACTION_STOP.equals(i.getAction())) stopSelf();
        return START_NOT_STICKY; // never resume the mic on its own — only when the user turns it on
    }

    @Override public void onDestroy() {
        running = false;
        ListenTileService.ping(this);
        stopping = true;
        main.removeCallbacksAndMessages(null);
        try { if (sr != null) { sr.cancel(); sr.destroy(); } } catch (Exception ignored) {}
        flush(); // analyze whatever was heard last
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) { return null; }

    // ---- recognition loop ----
    private void startRecognizer() {
        if (stopping) return;
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            update("No speech recognition available on this phone");
            stopSelf();
            return;
        }
        try {
            if (sr == null) { sr = SpeechRecognizer.createSpeechRecognizer(this); sr.setRecognitionListener(this); }
            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                    .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
            sr.startListening(i);
        } catch (Exception e) {
            restart(1500);
        }
    }

    private void restart(long delay) { if (!stopping) main.postDelayed(this::startRecognizer, delay); }

    @Override public void onResults(Bundle b) {
        ArrayList<String> r = b == null ? null : b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (r != null && !r.isEmpty() && !r.get(0).trim().isEmpty()) buf.append(r.get(0).trim()).append(". ");
        restart(150);
    }

    @Override public void onError(int error) {
        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
            update("Microphone permission was removed — listening stopped");
            stopSelf();
            return;
        }
        restart(error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ? 1500 : 400);
    }

    @Override public void onReadyForSpeech(Bundle p) {}
    @Override public void onBeginningOfSpeech() {}
    @Override public void onRmsChanged(float v) {}
    @Override public void onBufferReceived(byte[] b) {}
    @Override public void onEndOfSpeech() {}
    @Override public void onPartialResults(Bundle b) {}
    @Override public void onEvent(int t, Bundle p) {}

    // ---- periodic analysis ----
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            long now = System.currentTimeMillis();
            if (buf.length() >= 600 || (buf.length() > 0 && now - lastFlush > 4 * 60_000)) flush();
            if (!stopping) main.postDelayed(this, 60_000);
        }
    };

    private void flush() {
        String chunk = buf.toString().trim();
        buf.setLength(0);
        lastFlush = System.currentTimeMillis();
        if (chunk.length() < 40) return; // too little to mean anything
        if (!store.canThink()) { update("Set up a brain in Aria → ⚙ → Assistant (key or offline model) to get notes"); return; }
        analyst.reset();
        analyst.ask(getApplicationContext(), store, PROMPT + chunk, new Anthropic.Listener() {
            public void onDelta(String t) {}
            public void onTool(String name) { if ("remember".equals(name)) { notes++; main.post(() -> update(null)); } }
            public void onToolResult(String t) {}
            public void onDone(String t) {}
            public void onError(String m) { main.post(() -> update("Couldn't analyze: " + m)); }
        }, (tool, in) -> false); // nothing here may change anything
    }

    // ---- notification ----
    private Notification note() { return build("Listening — notes go to Aria's memory"); }

    private void update(String text) {
        if (!running) return;
        String t = text != null ? text : (notes == 0 ? "Listening — notes go to Aria's memory" : "Listening · " + notes + " note" + (notes == 1 ? "" : "s") + " saved");
        getSystemService(NotificationManager.class).notify(NOTE_ID, build(t));
    }

    private Notification build(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(new NotificationChannel(CHAN, "Aria listening", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, ListenService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHAN)
                .setContentTitle("🎙 Aria is listening")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build())
                .setOngoing(true)
                .build();
    }

    public static void start(Context c) {
        Intent i = new Intent(c, ListenService.class);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
    }
    public static void stop(Context c) { c.startService(new Intent(c, ListenService.class).setAction(ACTION_STOP)); }
}

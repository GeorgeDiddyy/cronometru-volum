package com.george.cronometru;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.VolumeProvider;

import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.speech.tts.TextToSpeech;
import android.view.KeyEvent;
import java.util.Locale;

public class CronometruService extends Service {
    public static final String CH_ID = "cronometru_volum_ch";
    public static final String ACT_ARM_ON = "com.george.cronometru.ARM_ON";
    public static final String ACT_ARM_OFF = "com.george.cronometru.ARM_OFF";
    public static final String ACT_TOGGLE_TIMER = "com.george.cronometru.TOGGLE_TIMER";
    public static final String ACT_RESET_TIMER = "com.george.cronometru.RESET_TIMER";
    public static final String ACT_SYNC_CFG = "com.george.cronometru.SYNC_CFG";

    public static volatile boolean isArmed = false;
    public static volatile boolean isTimerRunning = false;
    public static volatile long startTimeMs = 0L;
    public static volatile long elapsedPausedMs = 0L;
    public static volatile long lastCompletedMs = 0L;
    public static volatile String lastCompletedTag = "";
    public static volatile long lastCompletedStamp = 0L;

    public static volatile boolean speakStart = false;
    public static volatile String startPhrase = "Start cronometru";
    public static volatile int intervalMinutes = 0;
    public static volatile boolean speakStop = true;
    public static volatile String currentTag = "Acasă → Muncă";

    private TextToSpeech tts;
    private boolean ttsReady = false;
    private MediaSession mediaSession;
    private AudioTrack silentTrack;
    private PowerManager.WakeLock wakeLock;
    private Handler handler;
    private int lastAnnouncedMin = 0;

    private final Runnable tickRunnable = new Runnable() {
        @Override
        public void run() {
            if (isTimerRunning) {
                long totalMs = getCurrentElapsedMs();
                int mins = (int) (totalMs / 60000L);
                if (intervalMinutes > 0 && mins > 0 && mins != lastAnnouncedMin && (mins % intervalMinutes == 0)) {
                    lastAnnouncedMin = mins;
                    speakText(mins + (mins == 1 ? " minut" : " minute"));
                }
                updateNotification();
                handler.postDelayed(this, 1000L);
            }
        }
    };

    public static long getCurrentElapsedMs() {
        if (isTimerRunning) {
            return elapsedPausedMs + Math.max(0L, System.currentTimeMillis() - startTimeMs);
        }
        return elapsedPausedMs;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        handler = new Handler(Looper.getMainLooper());
        createChannel();
        loadPrefs();

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CronometruVolum::Lock");
            wakeLock.setReferenceCounted(false);
        }

        tts = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                int res = tts.setLanguage(new Locale("ro", "RO"));
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.setLanguage(Locale.getDefault());
                }
                ttsReady = true;
            }
        });

        setupMediaSession();
        startForeground(202, buildNotification());
    }

    private void loadPrefs() {
        SharedPreferences sp = getSharedPreferences("crono_prefs", MODE_MULTI_PROCESS);
        isArmed = sp.getBoolean("isArmed", false);
        speakStart = sp.getBoolean("speakStart", false);
        startPhrase = sp.getString("startPhrase", "Start cronometru");
        intervalMinutes = sp.getInt("intervalMinutes", 0);
        speakStop = sp.getBoolean("speakStop", true);
        currentTag = sp.getString("currentTag", "Acasă → Muncă");
    }

    private void savePrefs() {
        getSharedPreferences("crono_prefs", MODE_MULTI_PROCESS).edit()
            .putBoolean("isArmed", isArmed)
            .putBoolean("isTimerRunning", isTimerRunning)
            .putLong("startTimeMs", startTimeMs)
            .putLong("elapsedPausedMs", elapsedPausedMs)
            .putLong("lastCompletedMs", lastCompletedMs)
            .putString("lastCompletedTag", lastCompletedTag)
            .putLong("lastCompletedStamp", lastCompletedStamp)
            .putBoolean("speakStart", speakStart)
            .putString("startPhrase", startPhrase)
            .putInt("intervalMinutes", intervalMinutes)
            .putBoolean("speakStop", speakStop)
            .putString("currentTag", currentTag)
            .commit();
    }

    private void setupMediaSession() {
        mediaSession = new MediaSession(this, "CronometruVolumSession");
        mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override
            public boolean onMediaButtonEvent(Intent mediaButtonIntent) {
                KeyEvent ke = mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                if (ke != null && ke.getAction() == KeyEvent.ACTION_DOWN) {
                    int code = ke.getKeyCode();
                    if (isArmed && (code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)) {
                        toggleTimer();
                        return true;
                    }
                }
                return super.onMediaButtonEvent(mediaButtonIntent);
            }
        });
        VolumeProvider vp = new VolumeProvider(VolumeProvider.VOLUME_CONTROL_RELATIVE, 100, 50) {
            @Override
            public void onAdjustVolume(int direction) {
                if (isArmed && direction < 0) {
                    toggleTimer();
                }
            }
        };
        mediaSession.setPlaybackToRemote(vp);
        updateMediaState();
    }


    private void updateMediaState() {
        if (mediaSession == null) return;
        if (isArmed || isTimerRunning) {
            PlaybackState state = new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE)
                .setState(PlaybackState.STATE_PLAYING, 0L, 1.0f)
                .build();
            mediaSession.setPlaybackState(state);
            mediaSession.setActive(true);
            startSilentKeepAlive();
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
        } else {
            mediaSession.setActive(false);
            stopSilentKeepAlive();
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        }
    }
      private void startSilentKeepAlive() {
        if (silentTrack != null) return;
        try {
            int bufSize = AudioTrack.getMinBufferSize(8000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            silentTrack = new AudioTrack(
                new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                

                    .build(),
                new AudioFormat.Builder()
                    .setSampleRate(8000)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
                Math.max(bufSize, 1024),
                AudioTrack.MODE_STATIC,
                0
            );
            byte[] silence = new byte[Math.max(bufSize, 1024)];
            silentTrack.write(silence, 0, silence.length);
            silentTrack.setLoopPoints(0, silence.length / 2, -1);
            silentTrack.play();
        } catch (Exception ignored) {}
    }

    private void stopSilentKeepAlive() {
        if (silentTrack != null) {
            try {
                silentTrack.stop();
                silentTrack.release();
            } catch (Exception ignored) {}
            silentTrack = null;
        }
    }

    private void vibratePattern(long[] pattern) {
        try {
            Vibrator vib;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                VibratorManager vm = (VibratorManager) getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                vib = vm != null ? vm.getDefaultVibrator() : null;
            } else {
                vib = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (vib != null && vib.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vib.vibrate(VibrationEffect.createWaveform(pattern, -1));
                } else {
                    vib.vibrate(pattern, -1);
                }
            }
        } catch (Exception ignored) {}
    }

    public void toggleTimer() {
        if (!isTimerRunning) {
            elapsedPausedMs = 0L;
            startTimeMs = System.currentTimeMillis();
            isTimerRunning = true;
            lastAnnouncedMin = 0;
            vibratePattern(new long[]{0, 220});
            if (speakStart && startPhrase != null && !startPhrase.trim().isEmpty()) {
                speakText(startPhrase.trim());
            }
            handler.removeCallbacks(tickRunnable);
            handler.postDelayed(tickRunnable, 1000L);
        } else {
            long totalMs = getCurrentElapsedMs();
            isTimerRunning = false;
            elapsedPausedMs = totalMs;
            handler.removeCallbacks(tickRunnable);
            vibratePattern(new long[]{0, 160, 140, 160});
            lastCompletedMs = totalMs;
            lastCompletedTag = currentTag;
            lastCompletedStamp = System.currentTimeMillis();
            if (speakStop) {
                speakText(formatDurationRo(totalMs));
            }
        }
        updateMediaState();
        updateNotification();
                savePrefs();
        
    }

    private String formatDurationRo(long ms) {
        long totalSec = Math.round(ms / 1000.0);
        long h = totalSec / 3600L;
        long m = (totalSec % 3600L) / 60L;
        long s = totalSec % 60L;
        StringBuilder sb = new StringBuilder();
        if (h > 0) sb.append(h).append(h == 1 ? " oră " : " ore ");
        if (m > 0) sb.append(m).append(m == 1 ? " minut " : " minute ");
        if (s > 0 || sb.length() == 0) {
            if (sb.length() > 0) sb.append("și ");
            sb.append(s).append(s == 1 ? " secundă" : " de secunde");
        }
        return sb.toString().trim();
    }

    private void speakText(String text) {
        if (!ttsReady || tts == null || text == null || text.isEmpty()) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "crono_" + System.currentTimeMillis());
        } else {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            String act = intent.getAction();
            if (ACT_ARM_ON.equals(act)) {
                isArmed = true;
                savePrefs();
            } else if (ACT_ARM_OFF.equals(act)) {
                isArmed = false;
                savePrefs();
            } else if (ACT_TOGGLE_TIMER.equals(act)) {
                toggleTimer();
            } else if (ACT_RESET_TIMER.equals(act)) {
                isTimerRunning = false;
                elapsedPausedMs = 0L;
                handler.removeCallbacks(tickRunnable);
                                savePrefs();
                
            } else if (ACT_SYNC_CFG.equals(act)) {
                speakStart = intent.getBooleanExtra("speakStart", false);
                String p = intent.getStringExtra("startPhrase");
                if (p != null) startPhrase = p;
                intervalMinutes = intent.getIntExtra("intervalMinutes", 0);
                speakStop = intent.getBooleanExtra("speakStop", true);
                String t = intent.getStringExtra("currentTag");
                if (t != null) currentTag = t;
                savePrefs();
            }
        }
        updateMediaState();
        updateNotification();
        return START_STICKY;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CH_ID, "Cronometru Volum", NotificationManager.IMPORTANCE_LOW);
            ch.setSound(null, null);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification() {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String status = isTimerRunning ? "⏱️ Cronometru PORNIT (" + currentTag + ")" : (isArmed ? "🎛️ Volum Jos ACTIV (Apasă pentru Start)" : "⏸️ Buton Volum Oprit");
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ? new Notification.Builder(this, CH_ID) : new Notification.Builder(this);
        return b.setContentTitle("Cronometru Volum")
            .setContentText(status)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(pi)
            .setOngoing(true)
            .build();
    }

    private void updateNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(202, buildNotification());
    }
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (isArmed || isTimerRunning) {
            Intent restartIntent = new Intent(getApplicationContext(), CronometruService.class);
            restartIntent.setPackage(getPackageName());
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(restartIntent);
            } else {
                startService(restartIntent);
            }
        }
        super.onTaskRemoved(rootIntent);
    }

    
    @Override
    public void onDestroy() {
        handler.removeCallbacks(tickRunnable);
        stopSilentKeepAlive();
        if (mediaSession != null) mediaSession.release();
        if (tts != null) { tts.stop(); tts.shutdown(); }
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
              }
          

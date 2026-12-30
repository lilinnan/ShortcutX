package com.lilinnan.shortcutx.api;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.ToneGenerator;
import android.speech.tts.TextToSpeech;

import java.util.Locale;

/**
 * Audio playback, volume/ringer control, TTS, and media transport keys exposed as {@code api.media}.
 */
public final class MediaApi {

    private static final Object TTS_LOCK = new Object();
    private static volatile TextToSpeech sTts;
    private static volatile boolean sTtsReady = false;
    private static volatile String sPendingSpeakText;

    private final ApiHost mHost;

    public MediaApi(ApiHost host) {
        this.mHost = host;
    }

    public void playPause() {
        mHost.root.screen.key(85);
    }

    public void next() {
        mHost.root.screen.key(87);
    }

    public void prev() {
        mHost.root.screen.key(88);
    }

    public boolean isPlaying() {
        try {
            AudioManager am = (AudioManager) mHost.context.getSystemService(Context.AUDIO_SERVICE);
            return am != null && am.isMusicActive();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public int volume(String stream) {
        try {
            AudioManager am = (AudioManager) mHost.context.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return -1;
            return am.getStreamVolume(resolveStream(stream));
        } catch (Throwable t) {
            return -1;
        }
    }

    public void setVolume(String stream, int level) {
        try {
            AudioManager am = (AudioManager) mHost.context.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            int streamType = resolveStream(stream);
            int max = am.getStreamMaxVolume(streamType);
            am.setStreamVolume(streamType, Math.max(0, Math.min(max, level)), AudioManager.FLAG_SHOW_UI);
        } catch (Throwable t) {
            mHost.log("media.setVolume error: " + t.getMessage());
        }
    }

    private static int resolveStream(String stream) {
        if ("ring".equalsIgnoreCase(stream)) return AudioManager.STREAM_RING;
        if ("alarm".equalsIgnoreCase(stream)) return AudioManager.STREAM_ALARM;
        if ("call".equalsIgnoreCase(stream)) return AudioManager.STREAM_VOICE_CALL;
        if ("notification".equalsIgnoreCase(stream)) return AudioManager.STREAM_NOTIFICATION;
        return AudioManager.STREAM_MUSIC;
    }

    public boolean isMuted() {
        try {
            AudioManager am = (AudioManager) mHost.context.getSystemService(Context.AUDIO_SERVICE);
            return am != null && am.getRingerMode() != AudioManager.RINGER_MODE_NORMAL;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public void setRingerMode(String mode) {
        try {
            AudioManager am = (AudioManager) mHost.context.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            if ("silent".equalsIgnoreCase(mode)) am.setRingerMode(AudioManager.RINGER_MODE_SILENT);
            else if ("vibrate".equalsIgnoreCase(mode)) am.setRingerMode(AudioManager.RINGER_MODE_VIBRATE);
            else am.setRingerMode(AudioManager.RINGER_MODE_NORMAL);
        } catch (Throwable t) {
            mHost.log("media.setRingerMode error: " + t.getMessage());
        }
    }

    public boolean isHeadsetConnected() {
        try {
            AudioManager am = (AudioManager) mHost.context.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return false;
            AudioDeviceInfo[] devs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            for (AudioDeviceInfo d : devs) {
                int t = d.getType();
                if (t == AudioDeviceInfo.TYPE_WIRED_HEADSET
                        || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                        || t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                        || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        || t == AudioDeviceInfo.TYPE_USB_HEADSET) {
                    return true;
                }
            }
        } catch (Throwable t) {
            mHost.log("media.isHeadsetConnected error: " + t.getMessage());
        }
        return false;
    }

    public void speak(final String text) {
        if (text == null || text.isEmpty()) return;
        mHost.mainHandler.post(() -> {
            try {
                synchronized (TTS_LOCK) {
                    if (sTts == null) {
                        sPendingSpeakText = text;
                        sTts = new TextToSpeech(mHost.context, status -> {
                            synchronized (TTS_LOCK) {
                                if (status == TextToSpeech.SUCCESS && sTts != null) {
                                    sTts.setLanguage(Locale.SIMPLIFIED_CHINESE);
                                    sTts.setAudioAttributes(new AudioAttributes.Builder()
                                            .setUsage(AudioAttributes.USAGE_MEDIA)
                                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                            .build());
                                    sTtsReady = true;
                                    String toSpeak = sPendingSpeakText;
                                    sPendingSpeakText = null;
                                    if (toSpeak != null && !toSpeak.isEmpty()) {
                                        sTts.speak(toSpeak, TextToSpeech.QUEUE_FLUSH, null, "sx_tts");
                                    }
                                }
                            }
                        });
                    } else if (!sTtsReady) {
                        sPendingSpeakText = text;
                    } else {
                        sTts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "sx_tts");
                    }
                }
            } catch (Throwable t) {
                mHost.log("media.speak error: " + t.getMessage());
            }
        });
    }

    public void beep() {
        try {
            ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80);
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 150);
            mHost.mainHandler.postDelayed(tg::release, 300);
        } catch (Throwable t) {
            mHost.log("media.beep error: " + t.getMessage());
        }
    }

    public void playAudio(final String path) {
        if (path == null || path.isEmpty()) return;
        mHost.mainHandler.post(() -> {
            MediaPlayer mp = null;
            try {
                mp = new MediaPlayer();
                mp.setDataSource(path);
                mp.setOnCompletionListener(MediaPlayer::release);
                mp.setOnErrorListener((player, what, extra) -> {
                    try { player.release(); } catch (Throwable ignored) {}
                    return true;
                });
                mp.prepare();
                mp.start();
            } catch (Throwable t) {
                if (mp != null) {
                    try { mp.release(); } catch (Throwable ignored) {}
                }
                mHost.log("media.playAudio error: " + t.getMessage());
            }
        });
    }
}

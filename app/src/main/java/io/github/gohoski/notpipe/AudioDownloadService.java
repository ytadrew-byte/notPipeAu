package io.github.gohoski.notpipe;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.IBinder;
import android.os.Build;
import android.provider.DocumentsContract;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.List;
import java.util.Locale;

import io.github.gohoski.notpipe.api.Manager;
import io.github.gohoski.notpipe.api.TypeType;
import io.github.gohoski.notpipe.config.Config;
import io.github.gohoski.notpipe.config.ConfigManager;
import io.github.gohoski.notpipe.http.HttpClient;

/**
 * Keeps audio downloads independent from VideoActivity and displays their progress in a foreground notification.
 */
public class AudioDownloadService extends Service {
    public static final String ACTION_START = "io.github.gohoski.notpipe.action.START_AUDIO_DOWNLOAD";
    private static final int NOTIFICATION_ID = 7401;
    private static final String PREFS_NAME = "pending_audio_downloads";
    private static volatile boolean running;

    public static boolean isRunning() {
        return running;
    }

    private volatile Thread workerThread;
    private NotificationManager notificationManager;
    private String currentVideoId;
    private String currentFileName;
    private String currentTitle;
    private boolean foregroundStarted;

    @Override
    public void onCreate() {
        super.onCreate();
        notificationManager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || !ACTION_START.equals(intent.getAction())) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        synchronized (this) {
            if (workerThread != null && workerThread.isAlive()) return START_NOT_STICKY;
            currentVideoId = intent.getStringExtra("video_id");
            currentFileName = intent.getStringExtra("file_name");
            currentTitle = intent.getStringExtra("title");
            if (currentVideoId == null || intent.getStringExtra("itag") == null) {
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            running = true;
            showNotification(getString(R.string.resolving_audio), 0, -1, true, true);
            if (NotPipe.SDK >= 5) {
                startForeground(NOTIFICATION_ID, buildNotification(
                        getString(R.string.download_audio), getString(R.string.resolving_audio), 0, -1, true, true));
                foregroundStarted = true;
            }
            final Intent request = new Intent(intent);
            workerThread = new Thread(new Runnable() {
                @Override public void run() {
                    runDownload(request);
                }
            }, "AudioDownloadService");
            workerThread.start();
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void runDownload(Intent request) {
        String videoId = request.getStringExtra("video_id");
        String itag = request.getStringExtra("itag");
        String codec = request.getStringExtra("codec");
        String extension = request.getStringExtra("extension");
        String title = request.getStringExtra("title");
        String pendingName = request.getStringExtra("file_name");
        String pendingTreeUri = request.getStringExtra("tree_uri");
        String pendingDocumentUri = request.getStringExtra("document_uri");
        String pendingFilePath = request.getStringExtra("file_path");
        String fileName = pendingName;

        try {
            TypeType.AudioStreamOption selected = findAudioOption(videoId, itag);
            String[] resolved = Manager.getInstance().getAudioDownload(
                    videoId, selected, HttpClient.CONVERSION_TIMEOUT);

            if (fileName == null || fileName.length() == 0) {
                String safeTitle = title != null ? title.replaceAll("[\\\\/:*?\\\"<>|]", "_").trim() : videoId;
                if (safeTitle.length() == 0) safeTitle = videoId;
                fileName = safeTitle + "." + resolved[1];
            }
            currentFileName = fileName;

            Config config = ConfigManager.getInstance().getConfig();
            boolean hasPendingFile = pendingName != null || pendingDocumentUri != null || pendingFilePath != null;
            String treeUriString = hasPendingFile ? pendingTreeUri : config.getDownloadTreeUri();
            HttpClient.DownloadStatusListener listener = new HttpClient.DownloadStatusListener() {
                private long lastUpdateTime;
                @Override public void onResumeAccepted() {
                    showNotification(getString(R.string.audio_resuming), 0, -1, true, true);
                }
                @Override public boolean onProgress(long bytesDownloaded, long totalBytes) {
                    long now = System.currentTimeMillis();
                    if (lastUpdateTime == 0 || now - lastUpdateTime >= 500) {
                        showNotification(getString(R.string.downloading_audio), bytesDownloaded, totalBytes,
                                totalBytes <= 0, true);
                        lastUpdateTime = now;
                    }
                    return true;
                }
            };

            if (treeUriString != null && treeUriString.length() > 0 && NotPipe.SDK >= 21) {
                Uri treeUri = Uri.parse(treeUriString);
                Uri parentDocumentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri,
                        DocumentsContract.getTreeDocumentId(treeUri));
                String mimeType = "m4a".equalsIgnoreCase(resolved[1]) ? "audio/mp4" : "audio/webm";
                Uri documentUri;
                if (pendingDocumentUri != null) {
                    documentUri = Uri.parse(pendingDocumentUri);
                } else {
                    documentUri = DocumentsContract.createDocument(getContentResolver(),
                            parentDocumentUri, mimeType, fileName);
                    if (documentUri == null) throw new IOException("Unable to create file in selected folder");
                    savePending(videoId, selected, fileName, treeUriString, documentUri.toString(), null);
                }

                Exception lastError = null;
                for (int attempt = 1; attempt <= 4; attempt++) {
                    try {
                        long offset = attempt == 1 && pendingDocumentUri == null ? 0 : getDocumentSize(documentUri);
                        if (offset < 0) throw new IOException("Unable to determine partial file size");
                        OutputStream output = getContentResolver().openOutputStream(documentUri, offset > 0 ? "wa" : "w");
                        if (output == null) throw new IOException("Unable to open file in selected folder");
                        HttpClient.downloadToStream(resolved[0], output, HttpClient.CONVERSION_TIMEOUT, listener, offset);
                        clearPending(videoId);
                        complete(fileName);
                        return;
                    } catch (Exception e) {
                        lastError = e;
                        if (attempt == 4) break;
                        showNotification(getString(R.string.audio_retrying), 0, -1, true, true);
                        Thread.sleep(1500L * attempt);
                    }
                }
                throw lastError instanceof IOException ? (IOException) lastError
                        : new IOException("Audio download failed after 4 attempts", lastError);
            }

            String folderPath = config.getDownloadFolder();
            if (folderPath == null || folderPath.trim().length() == 0 || !folderPath.startsWith("/"))
                folderPath = Config.DEFAULT_DOWNLOAD_FOLDER;
            File downloadDir = new File(folderPath.trim());
            if (!downloadDir.exists() && !downloadDir.mkdirs())
                throw new IOException("Unable to create download folder");
            if (!downloadDir.isDirectory() || !downloadDir.canWrite())
                throw new IOException("Download folder is not writable");
            File outputFile = pendingFilePath != null ? new File(pendingFilePath) : new File(downloadDir, fileName);
            if (pendingFilePath == null) {
                if (outputFile.exists() && !outputFile.delete())
                    throw new IOException("Unable to replace existing audio file");
                savePending(videoId, selected, fileName, null, null, outputFile.getAbsolutePath());
            }

            Exception lastError = null;
            for (int attempt = 1; attempt <= 4; attempt++) {
                try {
                    long offset = outputFile.exists() ? outputFile.length() : 0;
                    FileOutputStream output = new FileOutputStream(outputFile, offset > 0);
                    HttpClient.downloadToStream(resolved[0], output, HttpClient.CONVERSION_TIMEOUT, listener, offset);
                    clearPending(videoId);
                    complete(outputFile.getAbsolutePath());
                    return;
                } catch (Exception e) {
                    lastError = e;
                    if (attempt == 4) break;
                    showNotification(getString(R.string.audio_retrying), 0, -1, true, true);
                    Thread.sleep(1500L * attempt);
                }
            }
            throw lastError instanceof IOException ? (IOException) lastError
                    : new IOException("Audio download failed after 4 attempts", lastError);
        } catch (Exception e) {
            e.printStackTrace();
            String message = e.getMessage();
            if (message == null || message.length() == 0) message = getString(R.string.download_failed);
            fail(message, fileName != null ? fileName : currentFileName);
        }
    }

    private TypeType.AudioStreamOption findAudioOption(String videoId, String itag) throws IOException {
        List<TypeType.AudioStreamOption> options = Manager.getInstance().getAudioStreamOptions(
                videoId, HttpClient.CONVERSION_TIMEOUT);
        for (int i = 0; i < options.size(); i++) {
            TypeType.AudioStreamOption option = options.get(i);
            if (itag.equals(option.itag)) return option;
        }
        throw new IOException("The selected audio format is no longer available");
    }

    private long getDocumentSize(Uri uri) throws IOException {
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(uri,
                    new String[]{DocumentsContract.Document.COLUMN_SIZE}, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE);
                if (index >= 0 && !cursor.isNull(index)) return cursor.getLong(index);
            }
        } catch (Exception e) {
            throw new IOException("Unable to determine partial file size in selected folder", e);
        } finally {
            if (cursor != null) cursor.close();
        }
        return -1;
    }

    private void savePending(String videoId, TypeType.AudioStreamOption option, String fileName,
                             String treeUri, String documentUri, String filePath) {
        android.content.SharedPreferences.Editor editor = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit();
        editor.putString(key(videoId, "itag"), option.itag);
        editor.putString(key(videoId, "codec"), option.codec);
        editor.putString(key(videoId, "extension"), option.extension);
        editor.putString(key(videoId, "fileName"), fileName);
        if (treeUri != null) editor.putString(key(videoId, "treeUri"), treeUri);
        else editor.remove(key(videoId, "treeUri"));
        if (documentUri != null) editor.putString(key(videoId, "documentUri"), documentUri);
        else editor.remove(key(videoId, "documentUri"));
        if (filePath != null) editor.putString(key(videoId, "filePath"), filePath);
        else editor.remove(key(videoId, "filePath"));
        editor.commit();
    }

    private String key(String videoId, String field) {
        return "audio_" + videoId + "_" + field;
    }

    private void clearPending(String videoId) {
        android.content.SharedPreferences.Editor editor = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit();
        String[] fields = new String[]{"itag", "codec", "extension", "fileName", "treeUri", "documentUri", "filePath"};
        for (int i = 0; i < fields.length; i++) editor.remove(key(videoId, fields[i]));
        editor.commit();
    }

    private void complete(String result) {
        String name = result;
        if (result != null && result.startsWith("/")) name = new File(result).getName();
        if (result != null && result.startsWith("/")) {
            try {
                sendBroadcast(new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, Uri.fromFile(new File(result))));
            } catch (Exception ignored) {}
        }
        finishServiceNotification(getString(R.string.download_complete, name),
                getString(R.string.audio_notification_complete), false);
    }

    private void fail(String message, String fileName) {
        String body = message;
        if (fileName != null && fileName.length() > 0) {
            body = body + ". " + getString(R.string.partial_download_saved, fileName);
        }
        finishServiceNotification(getString(R.string.download_failed), body, true);
    }

    private void finishServiceNotification(String title, String body, boolean failed) {
        running = false;
        stopForegroundCompat();
        Notification notification = buildNotification(title, body, 0, -1, false, false);
        if (notificationManager != null) notificationManager.notify(NOTIFICATION_ID, notification);
        stopSelf();
    }

    private void showNotification(String text, long bytes, long total, boolean indeterminate, boolean ongoing) {
        String body = text;
        int progress = -1;
        if (total > 0) {
            progress = (int) Math.min(100, (bytes * 100L) / total);
            body = getString(R.string.percent, progress);
        } else if (bytes > 0) {
            body = getString(R.string.downloaded_audio_mb,
                    String.format(Locale.US, "%.1f", bytes / (1024.0 * 1024.0)));
        }
        Notification notification = buildNotification(
                currentTitle != null && currentTitle.length() > 0 ? currentTitle : getString(R.string.download_audio),
                body, bytes, total, indeterminate, ongoing);
        if (foregroundStarted && NotPipe.SDK >= 5) {
            startForeground(NOTIFICATION_ID, notification);
        } else if (notificationManager != null) {
            notificationManager.notify(NOTIFICATION_ID, notification);
        }
    }

    private Notification buildNotification(String title, String text, long bytes, long total,
                                           boolean indeterminate, boolean ongoing) {
        Intent openIntent = new Intent(this, VideoActivity.class);
        openIntent.putExtra("ID", currentVideoId);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT);
        if (NotPipe.SDK >= 11) {
            Notification.Builder builder = new Notification.Builder(this)
                    .setSmallIcon(R.drawable.main_icon)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setContentIntent(contentIntent)
                    .setOngoing(ongoing)
                    .setOnlyAlertOnce(true)
                    .setAutoCancel(!ongoing);
            if (total > 0) {
                int percent = (int) Math.min(100, (bytes * 100L) / total);
                builder.setProgress(100, percent, false);
            } else if (indeterminate && ongoing) {
                builder.setProgress(0, 0, true);
            }
            return builder.getNotification();
        }
        Notification notification = new Notification(R.drawable.main_icon, text, System.currentTimeMillis());
        notification.flags = ongoing ? Notification.FLAG_ONGOING_EVENT : Notification.FLAG_AUTO_CANCEL;
        notification.contentIntent = contentIntent;
        try {
            java.lang.reflect.Method method = Notification.class.getMethod("setLatestEventInfo",
                    android.content.Context.class, CharSequence.class, CharSequence.class, PendingIntent.class);
            method.invoke(notification, this, title, text, contentIntent);
        } catch (Exception ignored) {}
        return notification;
    }

    private void stopForegroundCompat() {
        if (foregroundStarted && NotPipe.SDK >= 5) {
            stopForeground(true);
            foregroundStarted = false;
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        stopForegroundCompat();
        super.onDestroy();
    }
}

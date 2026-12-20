package cn.bjtu.courseassistant;

import android.app.*;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.*;

/** The existing background WebView owns the session; never restart without its task. */
public final class ChatSessionService extends Service {
    static final int STOP = 1;
    private static final String CHANNEL = "chat-session";
    private ResultReceiver callback;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || "stop".equals(intent.getAction())) {
            if (callback != null) callback.send(STOP, null);
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        callback = intent.getParcelableExtra("callback");
        try {
            getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "聊天室后台连接", NotificationManager.IMPORTANCE_LOW));
            PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE);
            PendingIntent stop = PendingIntent.getService(this, 0,
                new Intent(this, ChatSessionService.class).setAction("stop"), PendingIntent.FLAG_IMMUTABLE);
            Notification notification = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.extension_icon).setContentTitle("聊天室后台接收已开启")
                .setContentText("正在维护局域网聊天连接").setContentIntent(open)
                .setOngoing(true).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_SERVICE)
                .addAction(new Notification.Action.Builder(null, "关闭后台接收", stop).build()).build();
            if (Build.VERSION.SDK_INT >= 34)
                startForeground(1897, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            else startForeground(1897, notification);
        } catch (RuntimeException error) {
            Bundle data = new Bundle();
            data.putString("error", error.toString());
            if (callback != null) callback.send(0, data);
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }
}

package one.hqc.app

import android.Manifest
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/** Shows the hub's notices (SPEC §16), each opened with the device's key, and keeps the hub's
 *  copy of the FCM token current. */
class NoticeService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        val origin = Hub(this).origin ?: return
        Push.register(this, origin, token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val enc = message.data["enc"] ?: return
        val n = Push.open(this, enc) ?: return
        val session = n.optString("session_id").ifEmpty { null }
        val target = n.optString("open_session_id").ifEmpty { null } ?: session
        // The session is on the screen: the user sees it there.
        if (target != null && target == Push.shownSession) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        Push.channel(this)
        val open = Intent(this, MainActivity::class.java)
            .setAction(MainActivity.ACTION_OPEN_SESSION)
            .putExtra(MainActivity.EXTRA_SESSION, target)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val tag = message.data["tag"] ?: target ?: "hqc"
        val pending = PendingIntent.getActivity(
            this, tag.hashCode(), open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = n.optString("title").ifEmpty { "hqc" }
        val body = n.optString("body")
        val urgent = n.optString("category") in setOf("APPROVAL", "QUESTION")
        val notice = NotificationCompat.Builder(this, Push.CHANNEL)
            .setSmallIcon(R.drawable.ic_notice)
            .setColor(getColor(R.color.accent))
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(if (urgent) NotificationCompat.CATEGORY_REMINDER else NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        runCatching { NotificationManagerCompat.from(this).notify(tag, 0, notice) }
    }
}

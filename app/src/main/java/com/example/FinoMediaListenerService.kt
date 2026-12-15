package com.example

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class FinoMediaListenerService : NotificationListenerService() {

  override fun onListenerConnected() {
    super.onListenerConnected()
    refreshActiveMedia(this)
  }

  override fun onNotificationPosted(sbn: StatusBarNotification?) {
    super.onNotificationPosted(sbn)
    refreshActiveMedia(this)
  }

  override fun onNotificationRemoved(sbn: StatusBarNotification?) {
    super.onNotificationRemoved(sbn)
    refreshActiveMedia(this)
  }

  companion object {
    @Volatile
    var onMediaSnapshotChanged: ((title: String, artist: String, player: String, playing: Boolean) -> Unit)? = null

    fun refreshActiveMedia(context: Context) {
      try {
        val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager ?: return
        val comp = ComponentName(context, FinoMediaListenerService::class.java)
        val controllers: List<MediaController> = msm.getActiveSessions(comp)
        if (controllers.isEmpty()) {
          onMediaSnapshotChanged?.invoke("", "", "", false)
          return
        }
        // Prioritize Lark Player if active, otherwise first playing session
        val preferred =
          controllers.firstOrNull {
            it.packageName == "com.dywx.larkplayer" &&
              it.playbackState?.state == PlaybackState.STATE_PLAYING
          }
            ?: controllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: controllers.firstOrNull { it.packageName == "com.dywx.larkplayer" }
            ?: controllers.first()

        val meta = preferred.metadata
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val artist =
          meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST).orEmpty()
        val playing = preferred.playbackState?.state == PlaybackState.STATE_PLAYING
        val pkg = preferred.packageName.orEmpty()
        val player =
          when {
            pkg == "com.dywx.larkplayer" -> "Lark Player"
            pkg.contains("spotify") -> "Spotify"
            pkg.contains("youtube") -> "YouTube"
            else -> {
              try {
                val ai = context.packageManager.getApplicationInfo(pkg, 0)
                context.packageManager.getApplicationLabel(ai).toString()
              } catch (_: Exception) {
                pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() }
              }
            }
          }
        onMediaSnapshotChanged?.invoke(title, artist, player, playing)
      } catch (_: SecurityException) {
        // Notification listener permission not yet enabled by user
      } catch (_: Exception) {
      }
    }
  }
}

package com.example

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject

class ActivityBridgeManager(
  private val context: Context,
  private val onActivityChanged: (JSONObject) -> Unit,
) {
  private var trackTitle = ""
  private var trackArtist = ""
  private var playerName = ""
  private var isPlaying = false
  private var receiverRegistered = false

  private val knownGames =
    listOf(
      "com.dts.freefireth" to "Free Fire",
      "com.dts.freefiremax" to "Free Fire MAX",
      "com.supercell.brawlstars" to "Brawl Stars",
      "com.supercell.clashroyale" to "Clash Royale",
      "com.supercell.clashofclans" to "Clash of Clans",
      "com.roblox.client" to "Roblox",
      "com.mojang.minecraftpe" to "Minecraft",
      "com.tencent.ig" to "PUBG Mobile",
      "com.activision.callofduty.shooter" to "Call of Duty Mobile",
      "com.kiloo.subwaysurf" to "Subway Surfers",
      "com.innersloth.spacemafia" to "Among Us",
      "com.mobile.legends" to "Mobile Legends",
      "com.kitkagames.fallbuddies" to "Stumble Guys",
      "com.robtopx.geometryjump" to "Geometry Dash",
      "jp.konami.pesam" to "eFootball",
    )

  private val mediaReceiver =
    object : BroadcastReceiver() {
      override fun onReceive(ctx: Context?, intent: Intent?) {
        val action = intent?.action ?: return
        val title = intent.getStringExtra("track") ?: intent.getStringExtra("title") ?: ""
        val artist = intent.getStringExtra("artist") ?: ""
        val playing =
          if (intent.hasExtra("playing")) intent.getBooleanExtra("playing", true)
          else !action.contains("pause", ignoreCase = true)
        val player = if (action.contains("larkplayer")) "Lark Player" else "Reproductor"
        if (title.isNotBlank()) {
          trackTitle = title
          trackArtist = artist
          playerName = player
          isPlaying = playing
          emitState()
        }
      }
    }

  init {
    FinoMediaListenerService.onMediaSnapshotChanged = { title, artist, player, playing ->
      trackTitle = title
      trackArtist = artist
      playerName = player
      isPlaying = playing
      emitState()
    }
    registerMediaBroadcasts()
    FinoMediaListenerService.refreshActiveMedia(context)
  }

  private fun registerMediaBroadcasts() {
    if (receiverRegistered) return
    val filter =
      IntentFilter().apply {
        addAction("com.dywx.larkplayer.metachanged")
        addAction("com.dywx.larkplayer.playstatechanged")
        addAction("com.android.music.metachanged")
        addAction("com.android.music.playstatechanged")
        addAction("com.spotify.music.metachanged")
      }
    ContextCompat.registerReceiver(context, mediaReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
    receiverRegistered = true
  }

  fun isNotificationAccessEnabled(): Boolean {
    val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
    val cn = ComponentName(context, FinoMediaListenerService::class.java).flattenToString()
    return flat.contains(cn)
  }

  fun openNotificationAccessSettings() {
    val intent =
      Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
    try {
      context.startActivity(intent)
    } catch (_: Exception) {}
  }

  fun isLarkPlayerInstalled(): Boolean {
    return isPackageInstalled("com.dywx.larkplayer")
  }

  fun openLarkPlayer(): Boolean {
    val launch = context.packageManager.getLaunchIntentForPackage("com.dywx.larkplayer") ?: return false
    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return try {
      context.startActivity(launch)
      true
    } catch (_: Exception) {
      false
    }
  }

  fun refreshAndGetJson(): String {
    FinoMediaListenerService.refreshActiveMedia(context)
    return buildStateJson().toString()
  }

  fun getInstalledGamesJson(): String {
    val arr = JSONArray()
    for ((pkg, label) in knownGames) {
      if (isPackageInstalled(pkg)) {
        arr.put(JSONObject().put("packageName", pkg).put("name", label))
      }
    }
    return arr.toString()
  }

  private fun isPackageInstalled(pkg: String): Boolean {
    return try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        context.packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
      } else {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(pkg, 0)
      }
      true
    } catch (_: Exception) {
      false
    }
  }

  private fun buildStateJson(): JSONObject {
    val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    val audioActive = am?.isMusicActive == true
    return JSONObject()
      .put("type", "activity_state")
      .put("larkInstalled", isLarkPlayerInstalled())
      .put("listenerEnabled", isNotificationAccessEnabled())
      .put("trackTitle", trackTitle)
      .put("trackArtist", trackArtist)
      .put("playerName", playerName)
      .put("isPlaying", isPlaying || (audioActive && trackTitle.isNotBlank()))
      .put("audioActive", audioActive)
  }

  private fun emitState() {
    onActivityChanged(buildStateJson())
  }

  fun destroy() {
    FinoMediaListenerService.onMediaSnapshotChanged = null
    if (receiverRegistered) {
      try {
        context.unregisterReceiver(mediaReceiver)
      } catch (_: Exception) {}
      receiverRegistered = false
    }
  }
}

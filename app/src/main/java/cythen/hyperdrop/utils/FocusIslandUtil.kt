package cythen.hyperdrop.utils

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.os.Handler
import android.os.Looper
import com.xzakota.hyper.notification.focus.FocusNotification
import cythen.hyperdrop.BuildConfig
import cythen.hyperdrop.R
import cythen.hyperdrop.config.PodImagePrefs
import cythen.hyperdrop.device.DeviceModels
import cythen.hyperdrop.hook.Log
import cythen.hyperdrop.utils.SystemApisUtils.notifyAsUser
import cythen.hyperdrop.utils.miuiStrongToast.data.BatteryParams

/**
 * HyperOS Focus Island sender.
 *
 * Keep this deliberately close to the working HyperOriG/OppoPods implementation:
 * - notification is created from the com.xiaomi.bluetooth process;
 * - images come from the same loader the in-app pages use, so a picture the user
 *   picked for this headset also shows up on the island;
 * - a fresh channel id avoids a stale/disabled channel left by older test builds;
 * - the island notification is short lived and has no normal notification card.
 */
@SuppressLint("WrongConstant")
object FocusIslandUtil {
    private const val TAG = "HyperDrop-FocusIsland"
    private const val CHANNEL_ID = "hyperdrop_focus_island_v2"
    private const val CHANNEL_NAME = "HyperDrop Focus Island"
    private const val NOTIFICATION_ID = 10086
    private const val DISMISS_DELAY_MS = 5_000L

    /** The island renders the icon at ~40 dp; never ship a full-resolution photo over Binder. */
    private const val ISLAND_ICON_MAX_PX = 128

    @Volatile
    private var lastShownAt = 0L

    fun showBatteryIsland(
        context: Context,
        prefs: SharedPreferences,
        batteryParams: BatteryParams,
        address: String,
    ): Boolean {
        try {
            val leftConnected = batteryParams.left?.isConnected == true
            val rightConnected = batteryParams.right?.isConnected == true
            if (!leftConnected && !rightConnected) {
                Log.i(TAG, "skip island: no connected ear")
                return false
            }

            // Avoid duplicate islands when both the connection event and notification refresh
            // deliver the same battery snapshot almost at the same time.
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastShownAt < 700L) return true

            val earphone = runCatching { PodImagePrefs.findOrLatest(prefs, address) }.getOrNull()
            val profile = earphone?.name?.let { DeviceModels.match(it) }
            // The user's own left/right artwork wins, then the custom case image, then the
            // built-in art of the matched model, then the generic drawables. Reading it here
            // keeps the island and the in-app pages showing the same pictures.
            val leftBitmap = scaleIslandIcon(PodImageLoader.loadIslandLeftBitmap(context, prefs, address))
            val rightBitmap = scaleIslandIcon(PodImageLoader.loadIslandRightBitmap(context, prefs, address))
            if (leftBitmap == null || rightBitmap == null) {
                Log.e(TAG) { "decode island icons failed left=$leftBitmap right=$rightBitmap" }
                return false
            }

            val displayName = earphone?.name?.takeIf { it.isNotBlank() }
                ?: profile?.displayName
                ?: "HyperDrop"

            val leftText = if (leftConnected) "${batteryParams.left!!.battery}" else "-"
            val rightText = if (rightConnected) "${batteryParams.right!!.battery}" else "-"
            val leftIcon = Icon.createWithBitmap(leftBitmap)
            val rightIcon = Icon.createWithBitmap(rightBitmap)

            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_DEFAULT).apply {
                    setSound(null, null)
                    enableVibration(false)
                    setAllowBubbles(true)
                }
            )

            val contentParts = mutableListOf<String>()
            if (leftConnected) contentParts.add("L: ${batteryParams.left!!.battery}%")
            if (rightConnected) contentParts.add("R: ${batteryParams.right!!.battery}%")
            val contentText = contentParts.joinToString("  ")

            val extras = FocusNotification.buildV3 {
                val picLeft = createPicture("key_pic_left", leftIcon)
                val picRight = createPicture("key_pic_right", rightIcon)

                enableFloat = true
                ticker = displayName
                tickerPic = picLeft
                isShowNotification = false

                island {
                    islandProperty = 1
                    bigIslandArea {
                        imageTextInfoLeft {
                            type = 1
                            picInfo {
                                type = 1
                                pic = picLeft
                            }
                            textInfo {
                                title = leftText
                                content = "%"
                            }
                        }
                        imageTextInfoRight {
                            type = 2
                            picInfo {
                                type = 1
                                pic = picRight
                            }
                            textInfo {
                                title = rightText
                                content = "%"
                            }
                        }
                    }
                    shareData {
                        title = displayName
                        content = contentText
                        shareContent = contentText
                    }
                }
            } ?: return false

            val popupIntent = PendingIntent.getActivity(
                context,
                35001,
                Intent("cythen.hyperdrop.action.show_pods_ui").apply {
                    setClassName(BuildConfig.APPLICATION_ID, "cythen.hyperdrop.PopupActivity")
                    putExtra("bluetoothaddress", address)
                    // Seed the popup title/capabilities; it no longer depends on a race-prone broadcast.
                    putExtra("device_name", earphone?.name.orEmpty())
                    setIdentifier("HyperDropFocus:$address")
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            val notification = Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle(displayName)
                .setContentText(contentText)
                .setTicker(displayName)
                .setContentIntent(popupIntent)
                .setOnlyAlertOnce(true)
                .addExtras(extras)
                .build()

            // The island payload is dropped for a non-current user (appUid=-1), so
            // publish explicitly for this user instead of the plain notify() default.
            nm.notifyAsUser(null, NOTIFICATION_ID, notification, android.os.Process.myUserHandle())
            lastShownAt = now
            Handler(Looper.getMainLooper()).postDelayed({
                runCatching { nm.cancel(NOTIFICATION_ID) }
            }, DISMISS_DELAY_MS)

            Log.i(TAG) { "Focus Island shown L=$leftText R=$rightText package=${context.packageName}" }
            return true
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to show Focus Island", e)
            return false
        }
    }

    private fun scaleIslandIcon(bitmap: Bitmap?): Bitmap? {
        if (bitmap == null) return null
        val maxSide = maxOf(bitmap.width, bitmap.height)
        if (maxSide <= ISLAND_ICON_MAX_PX) return bitmap
        val scale = ISLAND_ICON_MAX_PX.toFloat() / maxSide
        val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }
}

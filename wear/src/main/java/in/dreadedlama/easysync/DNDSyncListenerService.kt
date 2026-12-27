package `in`.dreadedlama.quietsync

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.os.*
import android.provider.Settings
import android.util.Log
import androidx.core.content.getSystemService
import androidx.preference.PreferenceManager
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import `in`.dreadedlama.quietsync.shared.MessagePaths
import `in`.dreadedlama.quietsync.shared.PhoneSignal
import `in`.dreadedlama.quietsync.shared.StringPreferenceKeys
import org.apache.commons.lang3.SerializationUtils


class DNDSyncListenerService : WearableListenerService() {
    val SAMSUNG: String = "Samsung"
    val GOOGLE: String = "Google"
    val manufacturer: String? = Build.MANUFACTURER
    val isSamsung = manufacturer.equals(SAMSUNG, ignoreCase = true)
    val isGoogle = manufacturer.equals(GOOGLE, ignoreCase = true)
    private val handler = Handler(Looper.getMainLooper())
    private val samsungBedtimeLauncher = Runnable { launchSamsungBedtimeUIWithRetry() }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        if (messageEvent.getPath().equals(MessagePaths.REQUEST_MANUFACTURER, ignoreCase = true)) {
            Log.d(TAG, "received path: ${MessagePaths.REQUEST_MANUFACTURER}")
            handleManufacturerRequest(messageEvent.sourceNodeId)
            return
        }

        if (messageEvent.getPath().equals(DND_SYNC_MESSAGE_PATH, ignoreCase = true)) {
            Log.d(TAG, "received path: $DND_SYNC_MESSAGE_PATH")

            // data is now a PhoneSignal object, it must be deserialized
            val data = messageEvent.data
            val phoneSignal = SerializationUtils.deserialize<PhoneSignal>(data)

            Log.d(TAG, "dndStatePhone: " + phoneSignal.dndState)

            handleTheaterMode(phoneSignal)

            // get dnd state
            val mNotificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val currentDndState = mNotificationManager.getCurrentInterruptionFilter()

            Log.d(TAG, "currentDndState: $currentDndState")
            if (currentDndState < 0 || currentDndState > 4) {
                Log.d(TAG, "Current DND state is suspicious, should be in range [0,4]")
            }

            if (phoneSignal.dndState != null && phoneSignal.dndState == currentDndState) {
                // avoid issue that happens due to redundant signal propagation:
                // if dnd_as_bedtime and watch_sync_dnd are activated, when dnd is activated
                // from the watch, dnd is activated to the phone and then bedtime is activated
                // back on the watch. This early return avoids that.
                return
            } else if (phoneSignal.dndState != null) {
                Log.d(TAG, "dndStatePhone != currentDndState: " + phoneSignal.dndState + " != " + currentDndState)
                changeDndSetting(mNotificationManager, phoneSignal.dndState!!)
                Log.d(TAG, "vibrate: " + phoneSignal.vibratePref)
                if (phoneSignal.vibratePref) {
                    vibrate()
                }
            }

            val currentBedtimeState = Settings.Global.getInt(
                applicationContext.contentResolver, getBedtimeSettingName(), -1
            )

            if (phoneSignal.bedtimeState != null && phoneSignal.bedtimeState != currentBedtimeState) {
                Log.d(
                    TAG,
                    "bedtimeStatePhone != currentBedtimeState: " + phoneSignal.bedtimeState + " != " + currentBedtimeState
                )

                // If Google watch, set only bedtime mode as it does not allow setting both dnd and bedtime mode together
                if (!isGoogle) {
                    val dndState = if (phoneSignal.bedtimeState == 1) 2 else 1
                    changeDndSetting(mNotificationManager, dndState)
                } else {
                    Log.d(TAG, "Is Google watch: skipping DND change for bedtime sync")
                }

                val bedtimeModeSuccess = changeBedtimeSetting(phoneSignal)
                if (bedtimeModeSuccess) {
                    Log.d(TAG, "Bedtime mode value toggled")
                } else {
                    Log.d(TAG, "Bedtime mode toggle failed")
                }

                if (phoneSignal.powersavePref) {
                    val powerModeSuccess = changePowerModeSetting(phoneSignal.bedtimeState!!)
                    if (powerModeSuccess) {
                        Log.d(TAG, "Power Saver mode toggled")
                    } else {
                        Log.d(TAG, "Power Saver mode toggle failed")
                    }
                }

                Log.d(TAG, "vibrate: " + phoneSignal.vibratePref)
                if (phoneSignal.vibratePref) {
                    vibrate()
                }

//                if (phoneSignal.samsungMode != null) {
//                    handleSamsungMode(mNotificationManager, phoneSignal)
//                }
            }
        } else {
            super.onMessageReceived(messageEvent)
        }
    }

    /**
     * Reads the watch manufacturer, stores it in preferences once (if not already set), and
     * replies to the requesting phone node with the manufacturer string.
     */
    private fun handleManufacturerRequest(sourceNodeId: String) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        var storedManufacturer = prefs.getString(StringPreferenceKeys.WATCH_MANUFACTURER, "") ?: ""

        if (storedManufacturer.isEmpty()) {
            // Only fetch and persist once.
            storedManufacturer = Build.MANUFACTURER ?: ""
            if (storedManufacturer.isNotEmpty()) {
                prefs.edit().putString(StringPreferenceKeys.WATCH_MANUFACTURER, storedManufacturer).apply()
                Log.d(TAG, "Stored watch manufacturer: $storedManufacturer")
            }
        }

        val data = storedManufacturer.toByteArray(Charsets.UTF_8)
        Thread {
            try {
                Tasks.await(
                    Wearable.getMessageClient(this)
                        .sendMessage(sourceNodeId, MessagePaths.WATCH_MANUFACTURER, data)
                )
                Log.d(TAG, "Sent manufacturer to $sourceNodeId")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send manufacturer", e)
            }
        }.start()
    }

//    private fun handleSamsungMode(mNotificationManager: NotificationManager, phoneSignal: PhoneSignal) {
//        val mode: Int = phoneSignal.samsungMode!!
//        Log.d(TAG, "samsungMode received: " + mode)
//
//        // Reuse the same galaxy-watch vs non-galaxy bedtime key detection as above.
//        var settingBedtimeStr = "setting_bedtime_mode_running_state"
//        val probe = Settings.Global.getInt(getApplicationContext().getContentResolver(), settingBedtimeStr, -1)
//        if (probe == -1) {
//            settingBedtimeStr = "bedtime_mode"
//        }
//
//        when (mode) {
//            PhoneSignal.SAMSUNG_MODE_SLEEP -> {
//                // Samsung Sleep Mode -> treat like Bedtime ON (DND priority + bedtime).
//                changeDndSetting(mNotificationManager, 2)
//                changeBedtimeSetting(1)
//                if (phoneSignal.powersavePref) {
//                    changePowerModeSetting(1)
//                }
//                if (phoneSignal.vibratePref) {
//                    vibrate()
//                }
//            }
//
////            PhoneSignal.SAMSUNG_MODE_THEATRE -> {
////                // Theatre Mode -> DND on, but not bedtime.
////                changeDndSetting(mNotificationManager, 2)
////                if (phoneSignal.vibratePref) {
////                    vibrate()
////                }
////            }
//
//            PhoneSignal.SAMSUNG_MODE_NORMAL -> {
//                // Normal / no mode -> Bedtime OFF, DND off.
//                changeBedtimeSetting(0)
//                changeDndSetting(mNotificationManager, 1)
//                if (phoneSignal.powersavePref) {
//                    changePowerModeSetting(0)
//                }
//            }
//
//            else -> {
//                changeBedtimeSetting(0)
//                changeDndSetting(mNotificationManager, 1)
//                if (phoneSignal.powersavePref) {
//                    changePowerModeSetting(0)
//                }
//            }
//        }
//    }

    private fun handleTheaterMode(phoneSignal: PhoneSignal) {
        val samsungMode = phoneSignal.samsungMode ?: return
        if (!isGoogle) {
            return
        }

        val target = if (samsungMode == PhoneSignal.SAMSUNG_MODE_THEATRE) 1 else 0
        val current = Settings.Global.getInt(contentResolver, THEATER_MODE_ON, -1)
        if (current == target) {
            return
        }

        try {
            val success = Settings.Global.putInt(contentResolver, THEATER_MODE_ON, target)
            Log.d(TAG, "theater_mode_on set to $target: $success")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to set theater_mode_on", e)
        }
    }

    private fun changeDndSetting(mNotificationManager: NotificationManager, newSetting: Int) {
        if (mNotificationManager.isNotificationPolicyAccessGranted) {
            mNotificationManager.setInterruptionFilter(newSetting)
            Log.d(TAG, "DND set to $newSetting")
        } else {
            Log.d(TAG, "attempting to set DND but access not granted")
        }
    }

    private fun getBedtimeSettingName(): String {
        return if (isSamsung) "setting_bedtime_mode_running_state" else "bedtime_mode"
    }

    private fun changeBedtimeSetting(phoneSignal: PhoneSignal): Boolean {
        var newSetting = phoneSignal.bedtimeState!!

        // Phone is of Samsung, use mode_id
        if(phoneSignal.samsungMode != null) {
            if(phoneSignal.samsungMode == PhoneSignal.SAMSUNG_MODE_SLEEP) {
                Log.d(TAG, "Samsung Mode, setting bedTime value to 1")
                newSetting = 1
            } else if(phoneSignal.samsungMode == PhoneSignal.SAMSUNG_MODE_NORMAL) {
                Log.d(TAG, "Samsung Mode, setting bedTime value to 0")
                newSetting = 0
            }
        }

        val bedtimeModeSuccess = setGlobalSettingIfPresent(getBedtimeSettingName(), newSetting);
        val zenModeSuccess = setGlobalSettingIfPresent("zen_mode", newSetting);
        val nightDisplayActivated = setSecureSettingIfPresent("night_display_activated", newSetting);

        // Trigger Samsung bedtime UI launch
        if (isSamsung) {
            handler.removeCallbacks(samsungBedtimeLauncher);
            handler.postDelayed(samsungBedtimeLauncher, 1000);
        }

        return bedtimeModeSuccess && zenModeSuccess && nightDisplayActivated
    }

    private fun setGlobalSettingIfPresent(settingName: String?, value: Int): Boolean {
        try {
            if (Settings.Global.getString(contentResolver, settingName) == null) {
                return true
            }
            return Settings.Global.putInt(contentResolver, settingName, value)
        } catch (e: Exception) {
            return true
        }
    }

    private fun setSecureSettingIfPresent(settingName: String?, value: Int): Boolean {
        try {
            if (Settings.Secure.getString(contentResolver, settingName) == null) {
                return true
            }
            return Settings.Secure.putInt(contentResolver, settingName, value)
        } catch (e: SecurityException) {
            return true
        }
    }

    private fun launchSamsungBedtimeUIWithRetry() {
        val intent = Intent()
        intent.component = ComponentName(
            "com.google.android.apps.wearable.settings",
            "com.samsung.android.clockwork.settings.advanced.bedtimemode.StBedtimeModeReservedActivity"
        )
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        try {
            startActivity(intent)
            Log.d(TAG, "Samsung bedtime activity launch requested")
        } catch (e: java.lang.Exception) {
            Log.e(TAG, "Failed to launch Samsung bedtime activity", e)
        }
    }

    /**
     * Changes the power mode setting.
     *
     * **NOTE:** does not seem to work on non-samsung watches, like the Pixel Watch.
     */
    private fun changePowerModeSetting(newSetting: Int): Boolean {
        val lowPower = setGlobalSettingIfPresent("low_power", newSetting);
        val restrictedDevicePerformance = setGlobalSettingIfPresent("restricted_device_performance", newSetting);
        val lowPowerBackDataOff = setGlobalSettingIfPresent("low_power_back_data_off", newSetting);
        val smConnectivityDisable = setSecureSettingIfPresent("sm_connectivity_disable", newSetting);

        // screen timeout should be set to 10000 also, and ambient_tilt_to_wake should be set to 0
        // but previous variable states in those 2 cases must be stored and they do not seem to stick
        // and they are not so much important tbh (ambient tilt to wake is disabled anyways)
        return lowPower && restrictedDevicePerformance
                && lowPowerBackDataOff && smConnectivityDisable
    }

    private fun vibrate() {
        val vibrator = getSystemService<Vibrator>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            vibrator?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
        } else {
            @Suppress("DEPRECATION")
            vibrator?.vibrate(500)
        }
    }

    companion object {
        private const val TAG = "DNDSyncListenerService"
        private const val DND_SYNC_MESSAGE_PATH = "/wear-dnd-sync"
        private const val THEATER_MODE_ON = "theater_mode_on"
    }
}

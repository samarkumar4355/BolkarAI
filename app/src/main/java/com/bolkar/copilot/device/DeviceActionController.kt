package com.bolkar.copilot.device

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.SmsManager
import com.bolkar.copilot.service.BolKarAccessibilityService
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ContactMatch(
    val displayName: String,
    val phoneNumber: String,
    val photoUri: String? = null,
    val source: String = "Phone contacts",
    val phoneLabel: String = "Phone"
)

class DeviceActionController(private val context: Context) {

    fun hasPermission(permission: String): Boolean {
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Looks up contacts by spoken name or direct phone number.
     * Prioritizes exact match > starts-with > contains, deduplicated by normalized phone digits.
     */
    fun findContacts(query: String): List<ContactMatch> {
        val cleaned = query.trim()
        if (cleaned.isBlank()) return emptyList()

        // If user spoke a phone number directly (7+ digits), return it immediately
        val digitsOnly = cleaned.replace(Regex("[^0-9+]"), "")
        if (digitsOnly.replace("+", "").length >= 7 && cleaned.none { it.isLetter() }) {
            return listOf(ContactMatch(displayName = cleaned, phoneNumber = digitsOnly))
        }

        if (!hasPermission(Manifest.permission.READ_CONTACTS)) {
            return emptyList()
        }

        val lowerQuery = cleaned.lowercase(Locale.ROOT)
        val exactMatches = mutableListOf<ContactMatch>()
        val prefixMatches = mutableListOf<ContactMatch>()
        val containsMatches = mutableListOf<ContactMatch>()
        val seenNumbers = mutableSetOf<String>()

        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.PHOTO_URI,
            ContactsContract.CommonDataKinds.Phone.TYPE
        )

        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val photoIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.PHOTO_URI)
                val typeIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.TYPE)
                if (nameIdx < 0 || numIdx < 0) return emptyList()

                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameIdx)?.trim() ?: continue
                    val rawNumber = cursor.getString(numIdx)?.trim() ?: continue
                    val normKey = normalizePhoneLast10(rawNumber)
                    if (normKey.isBlank() || !seenNumbers.add("${name.lowercase(Locale.ROOT)}_$normKey")) {
                        continue
                    }

                    val lowerName = name.lowercase(Locale.ROOT)
                    val photo = if (photoIdx >= 0) cursor.getString(photoIdx) else null
                    val type = if (typeIdx >= 0) cursor.getInt(typeIdx) else ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
                    val label = ContactsContract.CommonDataKinds.Phone.getTypeLabel(context.resources, type, null).toString()
                    val match = ContactMatch(name, rawNumber, photo, "Phone contacts", label)
                    when {
                        lowerName == lowerQuery -> exactMatches.add(match)
                        lowerName.startsWith(lowerQuery) || lowerName.split(" ").any { it == lowerQuery } ->
                            prefixMatches.add(match)
                        lowerName.contains(lowerQuery) -> containsMatches.add(match)
                    }
                }
            }
        } catch (_: Exception) {
        }

        return when {
            exactMatches.isNotEmpty() -> deduplicateByLast10(exactMatches)
            prefixMatches.isNotEmpty() -> deduplicateByLast10(prefixMatches)
            else -> deduplicateByLast10(containsMatches)
        }
    }

    private fun deduplicateByLast10(list: List<ContactMatch>): List<ContactMatch> {
        val seen = mutableSetOf<String>()
        return list.filter { seen.add(normalizePhoneLast10(it.phoneNumber)) }
    }

    private fun normalizePhoneLast10(raw: String): String {
        val d = raw.replace(Regex("[^0-9]"), "")
        return if (d.length > 10) d.takeLast(10) else d
    }

    fun normalizeForWhatsApp(rawNumber: String): String {
        val stripped = rawNumber.replace(Regex("[^0-9+]"), "")
        return when {
            stripped.startsWith("+") -> stripped.removePrefix("+")
            stripped.length == 10 -> "91$stripped" // Default India country code for 10-digit local numbers
            stripped.startsWith("0") && stripped.length == 11 -> "91${stripped.drop(1)}"
            else -> stripped
        }
    }

    fun placePhoneCall(phoneNumber: String): Boolean {
        return try {
            val action = Intent.ACTION_DIAL
            val intent = Intent(action, Uri.parse("tel:${Uri.encode(phoneNumber)}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Cuts / disconnects the current cellular or VoIP call using TelecomManager.endCall()
     * with an automatic Accessibility fallback to tap the on-screen End Call button (Samsung/WhatsApp).
     */
    @Suppress("DEPRECATION")
    fun endPhoneCall(): Boolean {
        var ended = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                hasPermission(Manifest.permission.ANSWER_PHONE_CALLS)
            ) {
                val tm = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                if (tm != null) {
                    ended = tm.endCall()
                }
            }
        } catch (_: Exception) {
        }
        if (!ended) {
            ended = BolKarAccessibilityService.tryClickEndCallButton()
        }
        return ended
    }

    @Suppress("DEPRECATION")
    fun answerPhoneCall(): Boolean {
        var answered = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                hasPermission(Manifest.permission.ANSWER_PHONE_CALLS)
            ) {
                val tm = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                if (tm != null) {
                    tm.acceptRingingCall()
                    answered = true
                }
            }
        } catch (_: Exception) {
        }
        if (!answered) {
            answered = BolKarAccessibilityService.tryClickAnswerCallButton()
        }
        return answered
    }

    @Suppress("DEPRECATION")
    fun setSpeakerphone(on: Boolean): Boolean {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            am.isSpeakerphoneOn = on
            true
        } catch (_: Exception) {
            false
        }
    }

    fun setMicrophoneMute(mute: Boolean): Boolean {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            am.isMicrophoneMute = mute
            true
        } catch (_: Exception) {
            false
        }
    }

    fun openWhatsAppWithMessage(phoneNumber: String, message: String): Boolean {
        return try {
            val waPhone = normalizeForWhatsApp(phoneNumber)
            val encodedText = URLEncoder.encode(message, "UTF-8")
            val uri = Uri.parse("https://api.whatsapp.com/send?phone=$waPhone&text=$encodedText")

            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                // Prefer standard WhatsApp, then WhatsApp Business
                when {
                    isPackageInstalled("com.whatsapp") -> setPackage("com.whatsapp")
                    isPackageInstalled("com.whatsapp.w4b") -> setPackage("com.whatsapp.w4b")
                }
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun sendSms(phoneNumber: String, message: String): Pair<Boolean, String> {
        return try {
            run {
                val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$phoneNumber")).apply {
                    putExtra("sms_body", message)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                true to "Opened Messages with your text ready."
            }
        } catch (e: Exception) {
            false to "Failed to send SMS: ${e.message}"
        }
    }

    fun openGoogleSearch(query: String): Boolean {
        return try {
            val encoded = URLEncoder.encode(query.trim(), "UTF-8")
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=$encoded")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun openYouTubeSearch(query: String): Boolean {
        return try {
            val encoded = URLEncoder.encode(query.trim(), "UTF-8")
            val intent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://www.youtube.com/results?search_query=$encoded")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (isPackageInstalled("com.google.android.youtube")) {
                    setPackage("com.google.android.youtube")
                }
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun openMapsNavigation(destination: String): Boolean {
        return try {
            val encoded = URLEncoder.encode(destination.trim(), "UTF-8")
            val isNearby = destination.lowercase(Locale.ROOT).contains("near")
            val uri = if (isNearby) {
                Uri.parse("geo:0,0?q=$encoded")
            } else {
                Uri.parse("google.navigation:q=$encoded")
            }
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (isPackageInstalled("com.google.android.apps.maps")) {
                    setPackage("com.google.android.apps.maps")
                }
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            // Fallback to browser Google Maps
            try {
                val encoded = URLEncoder.encode(destination.trim(), "UTF-8")
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://maps.google.com/?q=$encoded")).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    fun openAppByName(spokenName: String): String? {
        val raw = spokenName.trim().lowercase(Locale.ROOT)
        if (raw.isBlank()) return null

        // Built-in system shortcuts
        when (raw) {
            "settings", "wifi settings", "wi-fi settings" -> {
                val action = if (raw.contains("wi")) Settings.ACTION_WIFI_SETTINGS else Settings.ACTION_SETTINGS
                context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return "Settings"
            }
            "bluetooth settings", "bluetooth" -> {
                context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return "Bluetooth Settings"
            }
            "camera" -> {
                try {
                    context.startActivity(
                        Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                    return "Camera"
                } catch (_: Exception) {
                }
            }
            "phone", "dialer", "keypad" -> {
                context.startActivity(Intent(Intent.ACTION_DIAL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return "Phone"
            }
        }

        val aliases = mapOf(
            "gpay" to "google pay",
            "g pay" to "google pay",
            "yt" to "youtube",
            "you tube" to "youtube",
            "insta" to "instagram",
            "wa" to "whatsapp",
            "whats app" to "whatsapp",
            "what's app" to "whatsapp",
            "chat gpt" to "chatgpt",
            "chat cpt" to "chatgpt",
            "chat gt" to "chatgpt",
            "charge gpt" to "chatgpt",
            "gpt" to "chatgpt",
            "fb" to "facebook",
            "maps" to "maps",
            "google maps" to "maps",
            "play store" to "google play store",
            "mail" to "gmail"
        )
        val searchTerm = aliases[raw] ?: raw
        val compactSearch = searchTerm.replace(Regex("[^a-z0-9]"), "")

        val pm = context.packageManager
        // Resolve frequent apps directly instead of loading every launcher label on each turn.
        val knownPackage = mapOf(
            "youtube" to "com.google.android.youtube",
            "maps" to "com.google.android.apps.maps",
            "whatsapp" to "com.whatsapp",
            "chrome" to "com.android.chrome",
            "gmail" to "com.google.android.gm",
            "google play store" to "com.android.vending",
            "chatgpt" to "com.openai.chatgpt",
            "instagram" to "com.instagram.android"
        )[searchTerm]
        if (knownPackage != null) {
            val directIntent = pm.getLaunchIntentForPackage(knownPackage)
            if (directIntent != null) {
                context.startActivity(directIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return searchTerm.replaceFirstChar { it.titlecase(Locale.ROOT) }
            }
        }
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, 0)

        var bestLabel: String? = null
        var bestPkg: String? = null
        var bestScore = 0

        for (ri in apps) {
            val label = ri.loadLabel(pm)?.toString()?.trim() ?: continue
            val lowerLabel = label.lowercase(Locale.ROOT)
            val compactLabel = lowerLabel.replace(Regex("[^a-z0-9]"), "")
            val pkg = ri.activityInfo.packageName

            val score = when {
                lowerLabel == searchTerm || (compactSearch.isNotBlank() && compactLabel == compactSearch) -> 100
                lowerLabel.startsWith(searchTerm) || (compactSearch.isNotBlank() && compactLabel.startsWith(compactSearch)) -> 85
                lowerLabel.contains(searchTerm) || (compactSearch.isNotBlank() && compactLabel.contains(compactSearch)) -> 65
                compactSearch.isNotBlank() && pkg.lowercase(Locale.ROOT).contains(compactSearch) -> 45
                else -> 0
            }
            if (score > bestScore) {
                bestScore = score
                bestLabel = label
                bestPkg = pkg
            }
        }

        if (bestPkg != null) {
            val launchIntent = pm.getLaunchIntentForPackage(bestPkg)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (launchIntent != null) {
                context.startActivity(launchIntent)
                return bestLabel
            }
        }
        return null
    }

    fun setAlarm(hour24: Int, minute: Int, label: String = "BolKar Alarm"): Boolean {
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour24.coerceIn(0, 23))
                putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
                putExtra(AlarmClock.EXTRA_MESSAGE, label.ifBlank { "BolKar Alarm" })
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun setTimer(seconds: Int, label: String = "BolKar Timer"): Boolean {
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, seconds.coerceAtLeast(1))
                putExtra(AlarmClock.EXTRA_MESSAGE, label.ifBlank { "BolKar Timer" })
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun setFlashlight(turnOn: Boolean): Boolean {
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            for (cameraId in cm.cameraIdList) {
                val chars = cm.getCameraCharacteristics(cameraId)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val lensFacing = chars.get(CameraCharacteristics.LENS_FACING)
                if (hasFlash && lensFacing == CameraCharacteristics.LENS_FACING_BACK) {
                    cm.setTorchMode(cameraId, turnOn)
                    return true
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    fun adjustVolume(command: String): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val lower = command.lowercase(Locale.ROOT)
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)

        return when {
            lower.contains("mute") || lower.contains("silent") -> {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
                "Volume muted."
            }
            lower.contains("max") || lower.contains("full") -> {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, maxVol, AudioManager.FLAG_SHOW_UI)
                "Volume set to maximum."
            }
            lower.contains("down") || lower.contains("lower") || lower.contains("decrease") -> {
                val next = (curVol - (maxVol / 5).coerceAtLeast(1)).coerceAtLeast(0)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, next, AudioManager.FLAG_SHOW_UI)
                "Volume lowered."
            }
            else -> {
                val next = (curVol + (maxVol / 5).coerceAtLeast(1)).coerceAtMost(maxVol)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, next, AudioManager.FLAG_SHOW_UI)
                "Volume increased."
            }
        }
    }

    fun getDeviceInfoSummary(topic: String): String {
        val lower = topic.lowercase(Locale.ROOT)
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val now = Date()
        val timeStr = SimpleDateFormat("h:mm a", Locale.US).format(now)
        val dateStr = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.US).format(now)

        return when {
            lower.contains("battery") || lower.contains("charge") -> {
                if (pct >= 0) {
                    val chargeNote = if (isCharging) "and currently charging" else "and not charging"
                    "Your battery is at $pct percent $chargeNote."
                } else {
                    "Battery information is unavailable."
                }
            }
            lower.contains("time") -> "The time is $timeStr."
            lower.contains("date") || lower.contains("day") -> "Today is $dateStr."
            else -> {
                val batPart = if (pct >= 0) "Battery is $pct percent${if (isCharging) " charging" else ""}." else ""
                "It is $timeStr on $dateStr. $batPart".trim()
            }
        }
    }

    private fun isPackageInstalled(packageName: String): Boolean {
        return try {
            context.packageManager.getPackageInfo(packageName, 0)
            true
        } catch (_: Exception) {
            false
        }
    }
}

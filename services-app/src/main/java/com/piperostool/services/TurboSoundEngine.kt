package com.piperostool.services

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.audiofx.AudioEffect
import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.Virtualizer
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.piperos.services.sdk.audio.TurboSoundCatalog
import com.piperos.services.sdk.audio.TurboSoundDriver
import com.piperos.services.sdk.audio.TurboSoundTuning
import kotlin.math.ln
import kotlin.math.roundToInt

/** Owns the global audio effects. All tuning is validated again in this process. */
internal object TurboSoundEngine {
    private const val PREFS = "turbo_sound_core"
    private val main = Handler(Looper.getMainLooper())
    private var dp: DynamicsProcessing? = null
    private var eq: Equalizer? = null
    private var bass: BassBoost? = null
    private var virtualizer: Virtualizer? = null
    private var effectDriver: String? = null
    private var fallback = false
    private var bypassed = false
    private val endBypass = Runnable {
        synchronized(this) {
            if (bypassed) {
                bypassed = false
                appContext?.let { applySaved(it, true) }
            }
        }
    }
    private var lastError: String? = null
    private var audioManager: AudioManager? = null
    private var appContext: Context? = null
    private var monitoring = false
    private var lastVolume = -1
    private var lastRoute = ""
    private var applied = FloatArray(10)
    private val handlerTick = object : Runnable {
        override fun run() {
            synchronized(this@TurboSoundEngine) {
                val ctx = appContext ?: return
                if (!monitoring) return
                val volume = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
                val route = outputType()
                if (volume != lastVolume || route != lastRoute) applySaved(ctx, route != lastRoute)
                main.postDelayed(this, 3000)
            }
        }
    }
    private val routes = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = routeChanged()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = routeChanged()
    }
    private fun routeChanged() {
        synchronized(this) { appContext?.takeIf { monitoring }?.let { applySaved(it, true) } }
    }

    private fun migrate(p: SharedPreferences) {
        if (p.getInt("schema", 0) >= 2) {
            if (!p.getBoolean("feature_defaults_migrated", false)) {
                val edit = p.edit().putBoolean("feature_defaults_migrated", true)
                if (!p.contains("preset")) edit.putString("preset", "bass")
                if (!p.contains("flag_bass")) edit.putBoolean("flag_bass", true)
                if (!p.contains("flag_air")) edit.putBoolean("flag_air", true)
                edit.apply()
            }
            return
        }
        val edit = p.edit().putInt("schema", 2).putBoolean("feature_defaults_migrated", true)
        if (!p.contains("preset")) edit.putString("preset", "custom")
        if (p.contains("preset") || p.contains("bands")) {
            val old = p.getString("preset", "flat") ?: "flat"
            edit.putString("preset", when (old) { "flat" -> "custom"; "cinema" -> "movie"; else -> old })
            val oldBands = p.getString("bands", null)?.split(',')?.mapNotNull { it.toFloatOrNull() }
            setBands(edit, if (old == "flat") FloatArray(10) else FloatArray(10) { (oldBands?.getOrNull(it) ?: 0f) / 10f })
            edit.putBoolean("flag_bass", p.getBoolean("bass_enabled", false))
            edit.putBoolean("flag_air", false)
            edit.putBoolean("flag_spatial", p.getBoolean("spatial_enabled", false))
            edit.putFloat("bass_amount", p.getInt("bass_strength", 500).coerceIn(0,1000) / 1000f)
            edit.putFloat("spatial_amount", p.getInt("spatial_strength", 350).coerceIn(0,1000) / 1000f)
            if (p.getBoolean("enabled", false)) edit.putBoolean("legacy_generic", true)
        }
        edit.apply()
    }
    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun driver(context: Context, p: SharedPreferences): TurboSoundDriver =
        if (p.getString("device_mode", "auto") == "manual")
            TurboSoundCatalog.find(context, p.getString("device_id", null)) ?: TurboSoundCatalog.generic
        else TurboSoundCatalog.detect(context) ?: TurboSoundCatalog.generic
    private fun flag(p: SharedPreferences, key: String): Boolean =
        p.getBoolean("flag_" + key, false)
    private fun base(p: SharedPreferences, driver: TurboSoundDriver): FloatArray {
        val key = p.getString("preset", "custom") ?: "custom"
        if (key != "custom") return driver.presets[key] ?: driver.presets.getValue("bass")
        return p.getString("custom_bands", null)?.split(',')?.mapNotNull { it.toFloatOrNull() }
            ?.takeIf { it.size == 10 }?.toFloatArray() ?: FloatArray(10)
    }
    private fun setBands(editor: SharedPreferences.Editor, values: FloatArray) =
        editor.putString("custom_bands", values.joinToString(",") { it.coerceIn(-15f, 15f).toString() })

    @Synchronized
    fun execute(context: Context, action: String, args: Bundle): Bundle {
        val p = prefs(context)
        migrate(p)
        if (args.getInt("schema", 0) < 2 && p.getString("device_mode", "auto") == "auto" && TurboSoundCatalog.detect(context) == null) {
            p.edit().putBoolean("legacy_generic", true).apply()
        }
        val current = driver(context, p)
        if (!p.contains("flag_sub")) p.edit().putBoolean("flag_sub", current.subDefault).apply()
        when (action) {
            "health", "open", "status" -> {
                if (p.getBoolean("enabled", false) && !bypassed && !engineActive()) applySaved(context, false)
            }
            "enable" -> {
                val on = args.getBoolean("enabled")
                p.edit().putBoolean("enabled", on).apply()
                if (on) startMonitoring(context) else stopMonitoring()
                applySaved(context, true)
                if (on && !engineActive()) {
                    p.edit().putBoolean("enabled", false).apply()
                    releaseEffects()
                    stopMonitoring()
                    return failure(lastError ?: "Thiết bị không cho phép hiệu ứng âm thanh toàn hệ thống.")
                }
            }
            "preset" -> {
                val key = args.getString("preset").orEmpty().let { if (it == "cinema") "movie" else it }
                if (key !in TurboSoundCatalog.presetKeys && key != "flat") return failure("Chế độ âm thanh không hợp lệ.")
                val edit = p.edit()
                if (key == "custom") setBands(edit, base(p, current))
                if (key == "flat") setBands(edit, FloatArray(10))
                edit.putString("preset", if (key == "flat") "custom" else key).apply()
                applySaved(context, false)
            }
            "configure" -> {
                if (args.containsKey("bypass")) {
                    val requested = args.getBoolean("bypass")
                    if (requested && !p.getBoolean("enabled", false)) return failure("Turbo Sound chưa được bật.")
                    bypassed = requested
                    main.removeCallbacks(endBypass)
                    if (requested) main.postDelayed(endBypass, 30000)
                }
                val edit = p.edit()
                if (args.containsKey("device_mode")) {
                    val mode = args.getString("device_mode")
                    if (mode !in listOf("auto", "manual")) return failure("Chế độ thiết bị không hợp lệ.")
                    val id = args.getString("device_id")
                    if (mode == "manual" && TurboSoundCatalog.find(context, id) == null) return failure("Không tìm thấy driver.")
                    edit.putBoolean("legacy_generic", false)
                    edit.putString("device_mode", mode)
                    if (mode == "manual") edit.putString("device_id", id)
                }
                args.getIntArray("bands")?.let { bands ->
                    if (bands.size != 10) return failure("EQ cần đủ 10 dải.")
                    val scale = if (args.getInt("schema", 1) >= 2) 10f else 10f
                    setBands(edit, FloatArray(10) { bands[it].coerceIn(-150, 150) / scale })
                    edit.putString("preset", "custom")
                }
                TurboSoundTuning.flags.forEach { key ->
                    if (args.containsKey("flag_" + key)) edit.putBoolean("flag_" + key, args.getBoolean("flag_" + key))
                }
                if (args.containsKey("bass_enabled")) edit.putBoolean("flag_bass", args.getBoolean("bass_enabled"))
                if (args.containsKey("spatial_enabled")) edit.putBoolean("flag_spatial", args.getBoolean("spatial_enabled"))
                if (args.containsKey("bass_strength")) edit.putFloat("bass_amount", args.getInt("bass_strength").coerceIn(0,1000) / 1000f)
                if (args.containsKey("spatial_strength")) edit.putFloat("spatial_amount", args.getInt("spatial_strength").coerceIn(0,1000) / 1000f)
                val signature = args.getString("signature")
                if (signature != null) {
                    val selectedDriver = if (args.getString("device_mode") == "manual")
                        TurboSoundCatalog.find(context, args.getString("device_id")) else current
                    if (signature != "off" && (selectedDriver == null || TurboSoundTuning.signatures.none { it.key == signature && it.supports(selectedDriver) }))
                        return failure("Chất âm này không hỗ trợ driver đã chọn.")
                    edit.putString("signature", signature)
                    if (signature != "off") {
                        val profile = TurboSoundTuning.signatures.first { it.key == signature }
                        edit.putBoolean("flag_spatial", true).putFloat("spatial_amount", profile.spatial)
                        edit.putBoolean("flag_dynamic", profile.dynamic)
                    }
                }
                args.getString("engine")?.takeIf { it in listOf("bose", "qualcomm") }?.let { edit.putString("engine", it) }
                args.getString("spatial_mode")?.takeIf { it in listOf("wide", "cinema", "close") }?.let { edit.putString("spatial_mode", it) }
                if (args.containsKey("spatial_amount")) edit.putFloat("spatial_amount", args.getFloat("spatial_amount").takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: .5f)
                if (args.containsKey("preamp")) edit.putFloat("preamp", args.getFloat("preamp").takeIf { it.isFinite() }?.coerceIn(-12f, 6f) ?: 0f)
                if (args.containsKey("bass_q")) edit.putFloat("bass_q", args.getFloat("bass_q").takeIf { it.isFinite() }?.coerceIn(.5f, 4f) ?: 1.4f)
                if (args.containsKey("punch")) edit.putInt("punch", args.getInt("punch").coerceIn(0, 100))
                edit.apply()
                val selected = driver(context, p)
                if (!p.contains("flag_sub")) p.edit().putBoolean("flag_sub", selected.subDefault).apply()
                val sig = p.getString("signature", "off")
                if (sig != "off" && TurboSoundTuning.signatures.none { it.key == sig && it.supports(selected) }) {
                    p.edit().putString("signature", "off").apply()
                }
                applySaved(context, args.containsKey("device_mode") || args.containsKey("engine"))
            }
            "reset" -> {
                val edit = p.edit().putString("preset", "custom")
                setBands(edit, FloatArray(10))
                TurboSoundTuning.flags.forEach { edit.putBoolean("flag_" + it, false) }
                edit.putString("signature", "off").putFloat("preamp", 0f).putInt("punch", 60).apply()
                applySaved(context, true)
            }
            else -> return failure("Thao tác Turbo Sound không hợp lệ.")
        }
        if (p.getBoolean("enabled", false) && dp == null && eq == null) applySaved(context, true)
        return snapshot(context)
    }

    @Synchronized
    fun restore(context: Context): Boolean {
        migrate(prefs(context))
        if (!prefs(context).getBoolean("enabled", false)) return false
        startMonitoring(context)
        // The enable request may already have created a controlled effect.
        // Reuse it when the foreground service starts to avoid dropping control.
        if (!engineActive()) applySaved(context, true)
        val active = engineActive()
        if (!active) { prefs(context).edit().putBoolean("enabled", false).apply(); stopMonitoring(); releaseEffects() }
        return active
    }

    private fun startMonitoring(context: Context) {
        if (monitoring) return
        appContext = context.applicationContext
        audioManager = context.getSystemService(AudioManager::class.java)
        runCatching { audioManager?.registerAudioDeviceCallback(routes, main) }
        monitoring = true
        main.removeCallbacks(handlerTick)
        main.postDelayed(handlerTick, 3000)
    }
    private fun stopMonitoring() {
        monitoring = false
        bypassed = false
        main.removeCallbacks(endBypass)
        main.removeCallbacks(handlerTick)
        runCatching { audioManager?.unregisterAudioDeviceCallback(routes) }
        audioManager = null
        appContext = null
    }
    @Synchronized
    fun release() { stopMonitoring(); releaseEffects() }

    private fun releaseEffects() {
        runCatching { dp?.setControlStatusListener(null) }
        listOfNotNull<AudioEffect>(dp, eq, bass, virtualizer).forEach {
            runCatching { it.enabled = false }; runCatching { it.release() }
        }
        dp = null; eq = null; bass = null; virtualizer = null
        effectDriver = null; fallback = false
    }
    private fun outputType(context: Context? = appContext): String {
        // Connected devices can include inactive outputs. Query the media route where
        // available and use a conservative unknown route when Android cannot resolve it.
        val devices = runCatching {
            val am = audioManager ?: context?.getSystemService(AudioManager::class.java)
                ?: return@runCatching emptyList<AudioDeviceInfo>()
            if (Build.VERSION.SDK_INT >= 33) {
                am.getAudioDevicesForAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            } else {
                val connected = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                if (connected.all { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }) connected.toList()
                else emptyList()
            }
        }.getOrDefault(emptyList())
        return when {
            devices.isEmpty() -> "unknown"
            devices.any { it.type in setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER) } -> "bt"
            devices.any { it.type in setOf(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET) } -> "wired"
            devices.any { it.type in setOf(AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY) } -> "usb"
            devices.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } -> "speaker"
            else -> "unknown"
        }
    }
    private fun volumePercent(): Int {
        val am = audioManager ?: return 0
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return (100 * am.getStreamVolume(AudioManager.STREAM_MUSIC) / max).coerceIn(0, 100)
    }
    private fun engineActive(): Boolean = runCatching {
        (dp?.let { it.hasControl() && it.enabled } == true) ||
            (eq?.let { it.hasControl() && it.enabled } == true && fallback)
    }.getOrDefault(false)

    private fun applySaved(context: Context, rebuild: Boolean) {
        val p = prefs(context)
        val d = driver(context, p)
        if (!p.getBoolean("enabled", false) || bypassed) {
            releaseEffects()
            return
        }
        audioManager = context.getSystemService(AudioManager::class.java)
        lastVolume = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
        lastRoute = outputType()
        val engine = p.getString("engine", "bose") ?: "bose"
        val effectKey = d.id + ":" + engine
        if (rebuild || effectDriver != effectKey) releaseEffects()
        effectDriver = effectKey
        lastError = null
        val signature = p.getString("signature", "off")
        val final = TurboSoundTuning.gains(d, base(p, d), { flag(p, it) }, signature,
            p.getString("spatial_mode", "wide") ?: "wide", p.getFloat("spatial_amount", .5f),
            volumePercent(), lastRoute != "speaker", p.getFloat("preamp", 0f), p.getFloat("bass_amount", 1f))
        applied = final
        if (dp == null) {
            dp = runCatching {
                val config = DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 1, true, 10, true, 3, false, 0, true
                ).build()
                DynamicsProcessing(1000, 0, config)
            }.onFailure { lastError = it.message }.getOrNull()
            dp?.setControlStatusListener { _, _ ->
                main.post { synchronized(this) { if (prefs(context).getBoolean("enabled", false)) applySaved(context, false) } }
            }
        }
        val primary = dp?.let { effect -> runCatching {
            if (!effect.hasControl()) return@runCatching false
            for (i in 0 until 10) effect.setPreEqBandAllChannelsTo(i, DynamicsProcessing.EqBand(true, d.frequencies[i], final[i]))
            val privileged = signature != null && signature != "off"
            val post = when { privileged && engine == "bose" -> d.mbcPostGain + .5f
                privileged && engine == "qualcomm" -> (d.mbcPostGain - .5f).coerceAtLeast(1.5f)
                else -> d.mbcPostGain }
            val ratio = if (privileged && engine == "qualcomm") (d.mbcRatio - 1).coerceAtLeast(2f) else d.mbcRatio
            val release = (70f - p.getInt("punch", 60) * .33f + p.getFloat("bass_q", d.bassQ) * 2f).coerceIn(35f, 80f)
            for (i in 0 until 3) {
                val band = DynamicsProcessing.MbcBand(true, d.cutoffs[i], 1f, release, ratio,
                    d.mbcThreshold, ratio, -90f, 1f, 0f,
                    if (i == 0 && (flag(p, "dynamic") || flag(p, "sub"))) post else 0f)
                effect.setMbcBandAllChannelsTo(i, band)
            }
            val threshold = (d.limiterThreshold + if (privileged && engine == "bose") .3f else 0f).coerceAtMost(-.5f)
            effect.setLimiterAllChannelsTo(DynamicsProcessing.Limiter(true, true, 0, 1f, d.limiterRelease, 10f, threshold, 0f))
            effect.setEnabled(true) == AudioEffect.SUCCESS && effect.hasControl() && effect.enabled
        }.onFailure { lastError = it.message }.getOrDefault(false) } == true
        fallback = !primary
        if (primary) {
            releaseFallback()
        } else {
            runCatching { dp?.enabled = false }
            applyFallback(d, final, p)
        }
        applySpatial(d, p)
    }

    private fun releaseFallback() {
        runCatching { eq?.setControlStatusListener(null) }
        listOfNotNull<AudioEffect>(eq, bass).forEach { runCatching { it.enabled = false }; runCatching { it.release() } }
        eq = null; bass = null
    }
    private fun applyFallback(d: TurboSoundDriver, gains: FloatArray, p: SharedPreferences) {
        if (eq == null) {
            eq = runCatching { Equalizer(1000, 0) }.onFailure { lastError = it.message }.getOrNull()
            eq?.setControlStatusListener { _, _ ->
                main.postDelayed({ synchronized(this) { appContext?.let { if (!bypassed && monitoring) applySaved(it, false) } } }, 500)
            }
        }
        eq?.let { effect -> runCatching {
            if (!effect.hasControl()) return@runCatching
            val range = effect.bandLevelRange
            for (i in 0 until effect.numberOfBands.toInt()) {
                val hz = effect.getCenterFreq(i.toShort()) / 1000.0
                val right = d.frequencies.indexOfFirst { it >= hz }.let { if (it < 0) 9 else it }
                val left = (right - 1).coerceAtLeast(0)
                val fraction = if (right == left) 0.0 else ((ln(hz.coerceAtLeast(1.0)) - ln(d.frequencies[left].toDouble())) /
                    (ln(d.frequencies[right].toDouble()) - ln(d.frequencies[left].toDouble()))).coerceIn(0.0, 1.0)
                val db = gains[left] + (gains[right] - gains[left]) * fraction
                effect.setBandLevel(i.toShort(), (db * 100).roundToInt().coerceIn(range[0].toInt(), range[1].toInt()).toShort())
            }
            check(effect.setEnabled(true) == AudioEffect.SUCCESS && effect.hasControl() && effect.enabled) {
                "Equalizer could not acquire audio control"
            }
        }.onFailure {
            lastError = it.message ?: it.javaClass.simpleName
            runCatching { effect.enabled = false }
        } }
        if (flag(p, "dynamic") || flag(p, "sub")) {
            if (bass == null) bass = runCatching { BassBoost(1000, 0) }.getOrNull()
            runCatching { bass?.setStrength((d.mbcPostGain * 100).toInt().coerceIn(0, 1000).toShort()); bass?.enabled = true }
        } else { runCatching { bass?.enabled = false } }
    }
    private fun applySpatial(d: TurboSoundDriver, p: SharedPreferences) {
        val on = flag(p, "spatial") && d.surroundMax > 0
        if (!on) { runCatching { virtualizer?.enabled = false }; return }
        if (virtualizer == null) virtualizer = runCatching { Virtualizer(1000, 0) }.getOrNull()
        virtualizer?.let { effect -> runCatching {
            val factor = when (p.getString("spatial_mode", "wide")) { "cinema" -> .85f; "close" -> .6f; else -> 1f }
            effect.setStrength((p.getFloat("spatial_amount", .5f) * d.surroundMax * factor).toInt().coerceIn(0, 1000).toShort())
            effect.enabled = true
        }.onFailure { lastError = it.message } }
    }

    private fun snapshot(context: Context): Bundle {
        val p = prefs(context)
        val d = driver(context, p)
        val am = audioManager ?: context.getSystemService(AudioManager::class.java)
        val vol = am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
        val max = am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 0
        val base = base(p, d)
        return Bundle().apply {
            putInt("turbo_schema", 2)
            putBoolean("ok", true)
            putBoolean("supported", true)
            putBoolean("enabled", p.getBoolean("enabled", false))
            putBoolean("active", engineActive())
            putBoolean("bypassed", bypassed)
            putBoolean("fallback", fallback && engineActive())
            putInt("equalizer_band_count", 10)
            putBoolean("equalizer_available", true)
            putBoolean("bass_available", true)
            putInt("surround_max", d.surroundMax)
            putBoolean("spatial_available", d.surroundMax > 0 && (!p.getBoolean("enabled", false) || bypassed || runCatching { virtualizer?.hasControl() == true && virtualizer?.enabled == true }.getOrDefault(false)))
            putBoolean("bass_enabled", flag(p, "bass"))
            putBoolean("spatial_enabled", flag(p, "spatial"))
            putInt("bass_strength", (p.getFloat("bass_amount", 1f) * 1000).toInt())
            putInt("spatial_strength", (p.getFloat("spatial_amount", .5f) * 1000).toInt())
            putString("device_mode", p.getString("device_mode", "auto"))
            putBoolean("generic_driver", d.id == TurboSoundCatalog.generic.id)
            putString("device_id", d.id)
            putString("device_name", d.name)
            putString("device_class", d.deviceClass)
            putString("device_speaker", d.speaker)
            putString("device_chip", d.chip)
            putString("device_confidence", d.confidence)
            putString("device_calibration", d.calibration)
            putString("preset", p.getString("preset", "custom"))
            putIntArray("bands", IntArray(10) { (base[it] * 10).roundToInt() })
            putFloatArray("frequencies", d.frequencies)
            putFloatArray("effective_bands", if (p.getBoolean("enabled", false)) applied else base)
            TurboSoundTuning.flags.forEach { putBoolean("flag_" + it, flag(p, it)) }
            putString("signature", p.getString("signature", "off"))
            putString("engine", p.getString("engine", "bose"))
            putString("spatial_mode", p.getString("spatial_mode", "wide"))
            putFloat("spatial_amount", p.getFloat("spatial_amount", .5f))
            putFloat("preamp", p.getFloat("preamp", 0f))
            putFloat("bass_q", p.getFloat("bass_q", d.bassQ))
            putInt("punch", p.getInt("punch", 60))
            putInt("volume", vol); putInt("volume_max", max)
            putInt("volume_percent", if (max > 0) vol * 100 / max else 0)
            putString("sample_rate", am?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE))
            putString("frames_per_buffer", am?.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER))
            putString("output", outputType(context))
            putBoolean("dp_control", runCatching { dp?.hasControl() == true }.getOrDefault(false))
            putBoolean("dp_enabled", runCatching { dp?.enabled == true }.getOrDefault(false))
            putFloatArray("native_bands", runCatching {
                if (dp?.hasControl() == true && dp?.enabled == true) FloatArray(10) { dp!!.getPreEqBandByChannelIndex(0, it).gain }
                else FloatArray(0)
            }.getOrDefault(FloatArray(0)))
            putString("effect_detail", lastError)
        }
    }
    private fun failure(message: String) = Bundle().apply { putBoolean("ok", false); putString("error", message) }
}

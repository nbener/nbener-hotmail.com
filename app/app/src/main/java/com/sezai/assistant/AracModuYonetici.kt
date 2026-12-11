package com.sezai.assistant

import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.content.Context
import android.location.Location
import android.os.Handler
import android.os.Looper
import android.util.Log

// Araç modunu yönetir: sesli komut veya Bluetooth/GPS otomatik algılama ile açılır.
// Araç modunda: TTS sesi hep yüksek, sürekli konum izleme aktif, navigasyon öncelikli.
// Pil dostu: araç modunda değilken GPS dinlemez.
internal class AracModuYonetici(private val context: Context) {
    private val anaIs = Handler(Looper.getMainLooper())
    private val pref = context.getSharedPreferences("arac_modu", Context.MODE_PRIVATE)

    // Araç Bluetooth bağlı mı (CarAudio veya A2DP profili bağlı cihaz)
    private fun aracBluetoothBagliMi(): Boolean {
        return try {
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return false
            val adapter = bm.adapter ?: return false
            if (!adapter.isEnabled) return false
            val izin = android.content.pm.PackageManager.PERMISSION_GRANTED
            if (context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != izin) return false
            @Suppress("DEPRECATION")
            adapter.bondedDevices?.any { cihaz ->
                val sinif = cihaz.bluetoothClass ?: return@any false
                // Araç kiti: ses servisi olan ve handsfree/headset/car-audio cihaz sınıfı
                sinif.hasService(BluetoothClass.Service.AUDIO) &&
                (sinif.deviceClass == BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE ||
                 sinif.deviceClass == BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO ||
                 sinif.deviceClass == BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES ||
                 sinif.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO)
            } ?: false
        } catch (e: Exception) {
            Log.w("Sezai", "ARAC BT kontrol hata: $e"); false
        }
    }

    fun aktifMi(): Boolean = pref.getBoolean("aktif", false)

    fun etkinlestir(kaynak: String = "kullanici") {
        pref.edit().putBoolean("aktif", true).apply()
        Log.i("Sezai", "ARAC MODU açıldı (kaynak=$kaynak)")
    }

    fun devre_disi_birak(kaynak: String = "kullanici") {
        pref.edit().putBoolean("aktif", false).apply()
        Log.i("Sezai", "ARAC MODU kapandı (kaynak=$kaynak)")
    }

    // Bluetooth bağlantısına göre araç modunu otomatik günceller. MainActivity/Servis her BT değişiminde çağırır.
    fun bluetoothDegisti(baglandi: Boolean) {
        if (baglandi && aracBluetoothBagliMi()) {
            etkinlestir("bluetooth-baglanti")
        } else if (!baglandi && aktifMi() && !aracBluetoothBagliMi()) {
            // Araç Bluetooth'u kesildi ve kullanıcı elle açmadıysa kapat
            if (!pref.getBoolean("elle_acildi", false)) {
                devre_disi_birak("bluetooth-kesme")
            }
        }
    }

    // GPS hızı (km/h) değişiminde çağırılır; yüksek hız araç modunu önerir
    fun hizGuncellendi(kmSaat: Float) {
        if (kmSaat > 20f && !aktifMi()) {
            Log.i("Sezai", "ARAC MODU hız=$kmSaat km/s — otomatik etkinleştirme öneriliyor")
            // Hız bazlı otomatik açma: servis bu callback'ten uyandi() benzeri callback tetikler
            _hizKallback?.invoke(kmSaat)
        }
    }

    // Hız bildirimi callback'i — MainActivity/Servis bağlar
    var _hizKallback: ((Float) -> Unit)? = null

    // Mevcut durumu insan okunabilir biçimde döndür
    fun durumMetni(): String = if (aktifMi()) "Araç modu aktif." else "Araç modu kapalı."
}

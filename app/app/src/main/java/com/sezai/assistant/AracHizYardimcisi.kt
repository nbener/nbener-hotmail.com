package com.sezai.assistant

import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

// Araç modunda GPS hızı izler ve hız sınırı aşımını sesle uyarır.
// Pil dostu: yalnız araç modu aktifken çalışır; kapatınca GPS hemen bırakılır.
internal class AracHizYardimcisi(private val context: Context) {
    private val anaIs = Handler(Looper.getMainLooper())
    private val isci = Executors.newSingleThreadExecutor()
    private val konumYonetici = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    @Volatile private var aktif = false
    @Volatile private var sonHizKmSaat = 0f
    @Volatile private var sonHizSiniri = 0  // 0 = bilinmiyor
    @Volatile private var sonUyariZamani = 0L
    private val UYARI_ARALIK_MS = 15_000L  // aynı uyarıyı 15 sn içinde tekrarlama

    var hizCallback: ((Float) -> Unit)? = null    // hız değişimini AracModuYonetici'ye bildir
    var uyariCallback: ((String) -> Unit)? = null // TTS için uyarı metni

    private val konumDinleyici = object : LocationListener {
        override fun onLocationChanged(konum: Location) {
            if (!aktif) return
            val kmSaat = konum.speed * 3.6f  // m/s → km/h
            sonHizKmSaat = kmSaat
            hizCallback?.invoke(kmSaat)
            hizSiniriKontrolEt(konum.latitude, konum.longitude, kmSaat)
        }
        override fun onProviderDisabled(p: String) {}
        override fun onProviderEnabled(p: String) {}
    }

    fun baslat() {
        if (aktif) return
        aktif = true
        try {
            val izin = android.content.pm.PackageManager.PERMISSION_GRANTED
            if (context.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != izin) {
                Log.w("Sezai", "ARAC_HIZ konum izni yok"); return
            }
            val saglayi = listOf(LocationManager.GPS_PROVIDER, LocationManager.FUSED_PROVIDER)
                .firstOrNull { try { konumYonetici.isProviderEnabled(it) } catch (_: Exception) { false } }
            if (saglayi == null) { Log.w("Sezai", "ARAC_HIZ konum sağlayıcı yok"); return }
            konumYonetici.requestLocationUpdates(saglayi, 3000L, 10f, konumDinleyici)
            Log.i("Sezai", "ARAC_HIZ GPS izleme başladı (sağlayıcı=$saglayi)")
        } catch (e: Exception) {
            Log.w("Sezai", "ARAC_HIZ başlatma hata: $e"); aktif = false
        }
    }

    fun durdur() {
        aktif = false
        try { konumYonetici.removeUpdates(konumDinleyici) } catch (_: Exception) {}
        Log.i("Sezai", "ARAC_HIZ GPS izleme durduruldu")
    }

    fun sonHiz(): Float = sonHizKmSaat

    private fun hizSiniriKontrolEt(lat: Double, lon: Double, kmSaat: Float) {
        if (kmSaat < 5f) return  // duraklamada sorgu yapma
        isci.execute {
            try {
                val sinir = overpassHizSiniri(lat, lon)
                if (sinir > 0) {
                    sonHizSiniri = sinir
                    val fark = kmSaat - sinir
                    val simdi = System.currentTimeMillis()
                    if (fark > 10 && simdi - sonUyariZamani > UYARI_ARALIK_MS) {
                        sonUyariZamani = simdi
                        val uyari = "Dikkat, hız sınırı ${sinir}, şu an ${"%.0f".format(kmSaat)} kilometre."
                        Log.i("Sezai", "ARAC_HIZ uyarı: $uyari")
                        anaIs.post { uyariCallback?.invoke(uyari) }
                    }
                }
            } catch (e: Exception) {
                Log.w("Sezai", "ARAC_HIZ sinir sorgu hata: $e")
            }
        }
    }

    // OSM Overpass ile en yakın yolun hız sınırını çeker (0 = bulunamadı)
    private fun overpassHizSiniri(lat: Double, lon: Double): Int {
        val sorgu = """
            [out:json][timeout:5];
            way(around:30,$lat,$lon)[highway][maxspeed];
            out tags 1;
        """.trimIndent()
        val baglanti = URL("https://overpass-api.de/api/interpreter").openConnection() as HttpURLConnection
        baglanti.requestMethod = "POST"
        baglanti.connectTimeout = 5000
        baglanti.readTimeout = 8000
        baglanti.doOutput = true
        baglanti.outputStream.use { it.write("data=${URLEncoder.encode(sorgu, "UTF-8")}".toByteArray()) }
        if (baglanti.responseCode !in 200..299) return 0
        val json = JSONObject(baglanti.inputStream.bufferedReader().use { it.readText() })
        val elemanlar = json.optJSONArray("elements") ?: return 0
        for (i in 0 until elemanlar.length()) {
            val etiketler = elemanlar.optJSONObject(i)?.optJSONObject("tags") ?: continue
            val maxspeed = etiketler.optString("maxspeed")
            // "50", "50 mph", "TR:urban" gibi değerleri işle
            val sayi = Regex("\\d+").find(maxspeed)?.value?.toIntOrNull() ?: continue
            val mph = maxspeed.contains("mph", ignoreCase = true)
            return if (mph) (sayi * 1.609).toInt() else sayi
        }
        return 0
    }
}

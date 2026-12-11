package com.sezai.assistant

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.net.URL

// OSM Nominatim/Overpass ile yakındaki yer arama; anahtar gerektirmez, pil dostu (tek istek)
class YakinYerYardimcisi(private val context: Context) {
    private val anaIs = Handler(Looper.getMainLooper())

    enum class YerTuru(val anahtar: String, val overpassEtiket: String, val ad: String) {
        ECZANE("eczane", "amenity=pharmacy", "eczane"),
        NOBETCI_ECZANE("nöbetçi eczane", "amenity=pharmacy", "nöbetçi eczane"),
        HASTANE("hastane", "amenity=hospital", "hastane"),
        ACIL("acil servis", "amenity=hospital", "acil servis"),
        BENZIN("benzin istasyonu", "amenity=fuel", "benzin istasyonu"),
    }

    fun ara(tur: YerTuru, sonuc: (String) -> Unit) {
        val konum = KonumYardimcisi(context)
        if (!konum.izinVarMi()) { sonuc("Konum izni gerekiyor."); return }
        konum.al { ekran, _ ->
            val latLon = Regex("""(-?\d+\.\d+),\s*(-?\d+\.\d+)""").find(ekran)
            if (latLon == null) { sonuc("Konumunuzu alamadım, yakın ${tur.ad} bulunamıyor."); return@al }
            val lat = latLon.groupValues[1].toDouble()
            val lon = latLon.groupValues[2].toDouble()
            Thread {
                val metin = overpassAra(lat, lon, tur)
                anaIs.post { sonuc(metin) }
            }.start()
        }
    }

    private fun overpassAra(lat: Double, lon: Double, tur: YerTuru): String {
        return try {
            val yaricap = 3000 // 3 km
            val sorgu = """
                [out:json][timeout:10];
                (node[${tur.overpassEtiket}](around:$yaricap,$lat,$lon);
                 way[${tur.overpassEtiket}](around:$yaricap,$lat,$lon););
                out body center 5;
            """.trimIndent()
            val url = "https://overpass-api.de/api/interpreter"
            val baglanti = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            baglanti.requestMethod = "POST"
            baglanti.connectTimeout = 10000
            baglanti.readTimeout = 15000
            baglanti.doOutput = true
            baglanti.outputStream.use { it.write("data=${java.net.URLEncoder.encode(sorgu, "UTF-8")}".toByteArray()) }
            if (baglanti.responseCode !in 200..299) return "Yakın ${tur.ad} bilgisi alınamadı."
            val json = JSONObject(baglanti.inputStream.bufferedReader().use { it.readText() })
            val elemanlar = json.optJSONArray("elements") ?: return "Yakında ${tur.ad} bulunamadı."
            if (elemanlar.length() == 0) return "Yakın $yaricap metre içinde ${tur.ad} bulunamadı."

            val sonuclar = mutableListOf<Pair<Double, String>>()
            for (i in 0 until elemanlar.length()) {
                val e = elemanlar.optJSONObject(i) ?: continue
                val eLat = e.optDouble("lat").takeIf { !it.isNaN() }
                    ?: e.optJSONObject("center")?.optDouble("lat")?.takeIf { !it.isNaN() } ?: continue
                val eLon = e.optDouble("lon").takeIf { !it.isNaN() }
                    ?: e.optJSONObject("center")?.optDouble("lon")?.takeIf { !it.isNaN() } ?: continue
                val etiketler = e.optJSONObject("tags") ?: continue
                val isim = etiketler.optString("name").ifBlank { etiketler.optString("name:tr").ifBlank { null } } ?: continue
                val mesafe = hesaplaUzaklik(lat, lon, eLat, eLon)
                sonuclar.add(mesafe to isim)
            }

            if (sonuclar.isEmpty()) return "Yakında isimli ${tur.ad} bulunamadı."
            sonuclar.sortBy { it.first }

            val en = sonuclar.take(3)
            Log.i("Sezai", "YAKIN_YER tur=${tur.ad} bulunan=${en.size}")
            if (en.size == 1) {
                val (m, isim) = en[0]
                "En yakın ${tur.ad}: $isim, yaklaşık ${formatMesafe(m)} uzakta."
            } else {
                "En yakın ${tur.ad}lar: " + en.mapIndexed { i, (m, isim) ->
                    "${i + 1}. $isim (${formatMesafe(m)})"
                }.joinToString("; ") + "."
            }
        } catch (e: Exception) {
            Log.w("Sezai", "YAKIN_YER hata: $e")
            "Yakın ${tur.ad} bilgisi alınamadı. İnternet bağlantınızı kontrol edin."
        }
    }

    // Haversine formülü (metre cinsinden)
    private fun hesaplaUzaklik(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = Math.sin(dLat / 2).pow(2) + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLon / 2).pow(2)
        return r * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a))
    }

    private fun Double.pow(exp: Int): Double = Math.pow(this, exp.toDouble())

    private fun formatMesafe(metre: Double): String = when {
        metre < 100 -> "${metre.toInt()} metre"
        metre < 1000 -> "${(metre / 10).toInt() * 10} metre"
        else -> "${"%.1f".format(metre / 1000)} km"
    }
}

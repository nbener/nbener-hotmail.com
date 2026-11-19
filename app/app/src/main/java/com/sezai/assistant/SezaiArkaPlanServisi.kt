package com.sezai.assistant

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.ContactsContract
import android.util.Log

// Kullanıcı düğmeyle açınca "Sezai" sözcüğünü ekran kilitliyken de bekleyen mikrofon ön plan servisi.
// Kalıcı bildirim zorunludur; düğme veya bildirimdeki Kapat ile mikrofon tamamen bırakılır.
// Aşama 2: uyanınca "Buyurun" der, bir istek dinler, sohbet modeliyle yanıtlar (en çok 4 takip) ve uyanma beklemesine döner.
// Yalnız sohbet modelini kullanır; mesaj, arama, kişi gibi kişisel verilere dokunmaz (kilitliyken okunmaz).
class SezaiArkaPlanServisi : Service() {
    companion object {
        private const val KANAL = "sezai_dinleme"
        private const val BILDIRIM = 41
        const val ACIK_ISTEK = "com.sezai.assistant.ARKA_PLAN_ACIK"
        const val DURDUR = "com.sezai.assistant.ARKA_PLAN_DURDUR"
        @Volatile var calisiyor = false
            private set
        // true: sezai duyuldu ve yanıt oturumu sürüyor; onResume bu sürede servisi durdurmasın
        @Volatile var aktifKonusma = false
            private set

        // Sessiz modda ya da mikrofon izni yokken başlatılmaz: ön plana geçmeden kapanan servis Android'i çökertir
        fun baslat(context: Context) {
            if (BildirimKumanda.sessizMi(context) ||
                context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
            context.startForegroundService(Intent(context, SezaiArkaPlanServisi::class.java))
        }
        fun durdur(context: Context) { context.stopService(Intent(context, SezaiArkaPlanServisi::class.java)) }
    }

    private val anaIs = Handler(Looper.getMainLooper())
    private var uyanma: SezaiUyanma? = null
    private var konusma: AndroidKonusma? = null
    private var sherpa: SherpaMotor? = null
    private var konusmaHazir = false
    private var kapaniyor = false
    private var dinleme: AndroidDinleme? = null
    private var konusanNesil = -1
    private val sirali = SiraliSeslendirme { m, b, h -> konusma?.konus(m, b, h) }
    private var sohbet: SohbetMotoru? = null
    private var sohbetSaglayicisi: SohbetSaglayici? = null
    private var sessizOnayBekliyor = false
    private val sessizOnayTimeout = Runnable { if (sessizOnayBekliyor) { sessizOnayBekliyor = false; Log.i("Sezai", "ARKAPLAN sessiz onay zamanaşımı — iptal") } }
    private var nesil = 0 // eski geri çağrıların yeni turu bozmasını önler
    private val enFazlaTakip = 4
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    // Ekran kapandığında uyanma dinlemesinin düzgün başladığını güvence altına alır
    private val ekranAlici = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) {
                Log.i("Sezai", "ARKAPLAN ekran kapandi — uyanma kontrol")
                // Aktif konuşma sürerken dokunma; sadece boştayken uyanma dinlemesini güvence altına al
                anaIs.postDelayed({ if (!kapaniyor && !aktifKonusma) yenidenDinle(500) }, 1500)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == DURDUR) {
            // Kullanıcı kapattı: bir sonraki uygulama açılışında kendiliğinden yeniden başlamasın.
            getSharedPreferences("ses_ayari", MODE_PRIVATE).edit()
                .putBoolean("arka_plan", false).putBoolean("arka_plan_kullanici_kapatti", true).apply()
            stopSelf(); return START_NOT_STICKY
        }
        if (BildirimKumanda.sessizMi(this)) {
            // Sessiz modda mikrofon açılmaz. startForegroundService ile gelindiyse önce ön plana geçmek şart (yoksa süreç çöker)
            try { bildirimKur(); startForeground(BILDIRIM, bildirim(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) } catch (e: Exception) { Log.w("Sezai", "ARKAPLAN sessizde on plan: ${e.javaClass.simpleName}") }
            stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return START_NOT_STICKY
        }
        if (intent?.action == ACIK_ISTEK) getSharedPreferences("ses_ayari", MODE_PRIVATE).edit().putBoolean("arka_plan", true).apply()
        if (calisiyor) return START_STICKY
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w("Sezai", "ARKAPLAN mikrofon izni yok"); stopSelf(); return START_NOT_STICKY
        }
        bildirimKur()
        try {
            // Kilitliyken konum sorusu için konum türü de gerekir; yalnız konum izni verilmişse eklenir
            val konumIzni = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val kameraIzni = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            val tur = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or (if (konumIzni) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0) or
                (if (kameraIzni) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0)
            startForeground(BILDIRIM, bildirim(), tur)
        } catch (e: Exception) {
            Log.w("Sezai", "ARKAPLAN on plan baslatilamadi: ${e.javaClass.simpleName}"); stopSelf(); return START_NOT_STICKY
        }
        calisiyor = true
        // Partial wake lock: ekran kapalıyken CPU uyanık kalır, mikrofon thread'i durmuyor
        val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
        wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "sezai:arkaplan").also { it.acquire(8 * 60 * 60 * 1000L) } // en çok 8 saat
        // Android 13+ dinamik alıcılarda bayrak zorunlu; eksik olunca SecurityException → servis çöküyor
        val ekranFilter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (android.os.Build.VERSION.SDK_INT >= 33)
            registerReceiver(ekranAlici, ekranFilter, Context.RECEIVER_NOT_EXPORTED)
        else
            registerReceiver(ekranAlici, ekranFilter)
        BildirimKumanda.acikBildirimiGuncelle(this) // servis kendi panelini gösterir; eski "açık" paneli kaldırılır (çift panel olmasın)
        konusma = AndroidKonusma(this, "com.google.android.tts") { hazir ->
            anaIs.post {
                if (kapaniyor) return@post
                konusmaHazir = hazir
                getSharedPreferences("ses_ayari", MODE_PRIVATE).getString("ses_adi", null)?.let { konusma?.sesSec(it) }
            }
        }
        // Sherpa (Piper) devre dışı — Android TTS kullanılıyor
        konusma?.sozAlindi = { sozKesildi() }
        uyanma = SezaiUyanma(this) { sezaiDendi() }
        uyanma?.baslat()
        Log.i("Sezai", "ARKAPLAN servis basladi")
        return START_STICKY
    }

    private fun sezaiDendi() {
        if (kapaniyor) return
        aktifKonusma = true
        Log.i("Sezai", "ARKAPLAN sezai duyuldu")
        val ses = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (ses.mode != AudioManager.MODE_NORMAL) { yenidenDinle(3000); return }
        val yeni = ++nesil
        konus("Dinliyorum efendim.", yeni) { dinleTur(yeni, 0) }
    }

    // Konuşmayı bitirince devam eder; hata veya iptalde uyanma beklemesine döner
    private fun konus(metin: String, benim: Int, sonra: () -> Unit) {
        if (benim != nesil || kapaniyor) return
        val k = konusma
        if (k == null) { uyanmayaDon(benim, 3000); return }
        // Uygulamadaki ses çubuğu ayarı her konuşmadan önce okunur
        val yuzde = getSharedPreferences("ses_ayari", MODE_PRIVATE).getInt("tts_seviye", 100).coerceIn(10, 250)
        k.yuzdeAyarla(yuzde)
        konusanNesil = benim
        val parcalar = SiraliSeslendirme.parcalaCumle(metin)
        if (parcalar.size <= 1) {
            k.konus(metin,
                bitince = { anaIs.post {
                    if (benim == nesil && !kapaniyor) { konusanNesil = -1; sonra() }
                } },
                hata = { anaIs.post {
                    if (benim == nesil && !kapaniyor) { konusanNesil = -1; uyanmayaDon(benim, 3000) }
                } })
        } else {
            sirali.baslat(parcalar, araMs = 400,
                bitince = { anaIs.post {
                    if (benim == nesil && !kapaniyor) { konusanNesil = -1; sonra() }
                } },
                hata = { anaIs.post {
                    if (benim == nesil && !kapaniyor) { konusanNesil = -1; uyanmayaDon(benim, 3000) }
                } })
        }
    }

    // Kullanıcı yanıt okunurken "dur"/"Sezai" dedi: okumayı kes ve yeni isteği dinle
    private fun sozKesildi() {
        val eski = konusanNesil
        if (kapaniyor || eski != nesil) return
        Log.i("Sezai", "ARKAPLAN soz kesildi")
        konusanNesil = -1
        sirali.durdur(); konusma?.durdur()
        val yeni = ++nesil
        anaIs.postDelayed({ dinleTur(yeni, 0) }, 200)
    }

    private fun uyanmayaDon(benim: Int, gecikmeMs: Long) {
        if (benim != nesil || kapaniyor) return
        nesil++
        aktifKonusma = false
        sessizOnayBekliyor = false
        sirali.durdur(); dinleme?.kapat(); sohbet?.iptal()
        yenidenDinle(gecikmeMs)
    }

    private fun dinleTur(benim: Int, takip: Int) {
        if (benim != nesil || kapaniyor) return
        // konusma.durdur() kaldırıldı: SozKesme TTS bitiminden sonra da birkaç sn daha dinler
        anaIs.postDelayed({
        if (benim != nesil || kapaniyor) return@postDelayed
        val d = dinleme ?: AndroidDinleme(this).also { dinleme = it }
        if (!d.kullanilabilirMi()) { uyanmayaDon(benim, 3000); return@postDelayed }
        d.dinle(
            sonuc = { metin -> anaIs.post { if (benim == nesil && !kapaniyor) yanitla(metin, benim, takip) } },
            // Ses duyulmadı/anlaşılmadı: ilk hatada sessizce bir kez daha dene; ikincisinde uyanmaya dön
            hata = { _ -> anaIs.post {
                if (benim != nesil || kapaniyor) return@post
                if (takip == 0) dinleTur(benim, 1)  // sessizce yeniden dene
                else konus("Sizi duyamadım, tekrar Sezai diyebilirsiniz.", benim) { uyanmayaDon(benim, 1500) }
            } })
        }, 300L)
    }

    private fun aramaYap(hedef: String, benim: Int, sonra: () -> Unit) {
        if (checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            konus("Arama için telefon izni gerekiyor.", benim) { uyanmayaDon(benim, 1500) }; return
        }
        val temizNo = hedef.replace(Regex("[\\s\\-()]"), "")
        fun ara(numara: String, isim: String) {
            Log.i("Sezai", "ARKAPLAN ARAMA hedef='$isim' numara='$numara'")
            val cevap = "$isim arıyorum."
            SohbetDokumu.ortak.ekle(hedef, cevap)
            konus(cevap, benim) {
                try { startActivity(Intent(Intent.ACTION_CALL, Uri.parse("tel:$numara")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { Log.w("Sezai", "ARAMA hata: $e") }
                sonra()
            }
        }
        if (temizNo.matches(Regex("[+0-9]{6,15}"))) { ara(temizNo, hedef); return }
        val cursor = try {
            contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                arrayOf("%$hedef%"), null
            )
        } catch (e: Exception) { null }
        val (isim, numara) = cursor?.use { c ->
            if (c.moveToFirst()) c.getString(0) to c.getString(1) else null to null
        } ?: (null to null)
        if (numara != null) ara(numara, isim ?: hedef)
        else {
            val cevap = "'$hedef' kişisini rehberimde bulamadım."
            SohbetDokumu.ortak.ekle(hedef, cevap)
            konus(cevap, benim) { uyanmayaDon(benim, 1500) }
        }
    }

    // "Kamerayı aç, resim çek / ne görüyorsun": tek kare çek, sağlayıcıya yorumlat, sesle anlat
    private fun kameraBak(on: Boolean, benim: Int, sonra: () -> Unit) {
        val saglayici = SohbetSaglayici.secili(this)
        val kasa = AnahtarKasasi(this, saglayici.kasaAdi)
        val anahtarVar = try { !kasa.oku().isNullOrBlank() } catch (_: Exception) { false }
        if (!anahtarVar) { konus("Görüntüyü yorumlamak için önce uygulamadan sohbet bağlantısını kurmanız gerekiyor.", benim) { uyanmayaDon(benim, 1500) }; return }
        konus(if (on) "Ön kameraya bakıyorum." else "Tamam, bakıyorum.", benim) {
            KameraYakala(this).cek(on) { jpeg, mesaj ->
                if (benim != nesil || kapaniyor) return@cek
                if (jpeg == null) { konus(mesaj, benim) { uyanmayaDon(benim, 1500) }; return@cek }
                val ayar = getSharedPreferences("ses_ayari", MODE_PRIVATE).getString("gorsel_model", null)
                val yorum = GorselYorum(kasa, saglayici, ayar)
                yorum.yorumla(jpeg, "Bu resimde ne var? Bana anlat.",
                    sonuc = { metin -> yorum.kapat(); if (benim == nesil && !kapaniyor) konus(metin.take(1200), benim) { sonra() } },
                    hata = { m -> yorum.kapat(); if (benim == nesil && !kapaniyor) konus(m.take(250), benim) { uyanmayaDon(benim, 1500) } })
            }
        }
    }

    private fun yanitla(metin: String, benim: Int, takip: Int) {
        if (sessizOnayBekliyor) {
            sessizOnayBekliyor = false
            anaIs.removeCallbacks(sessizOnayTimeout)
            val devamEt = { if (takip < enFazlaTakip) dinleTur(benim, takip + 1) else uyanmayaDon(benim, 1500) }
            if (SessizOnayi.evetMi(metin)) {
                val cevap = KomutCalistirici(this).calistir(Komut.Sessiz(true))
                SohbetDokumu.ortak.ekle(metin, cevap)
                Log.i("Sezai", "ARKAPLAN sessiz mod onaylandi")
                konus(cevap, benim) { devamEt() }
                return
            }
            if (SessizOnayi.hayirMi(metin)) {
                Log.i("Sezai", "ARKAPLAN sessiz mod onaylanmadi")
                konus("Tamam, sessiz moda geçmedim.", benim) { devamEt() }
                return
            }
            // Başka bir söz geldi: onay iptal, cümle normal işlenir
        }
        if (SohbetKomutlari.bitirMi(metin)) {
            konus("Tamam, çağırdığınızda buradayım.", benim) { uyanmayaDon(benim, 1500) }; return
        }
        // STT "dur" veya "yeter" duyduysa sessizce bek lemesine dön (enerji kapısı yetersizken kullanıcı TTS bittikten sonra söyliyor)
        val ilkSoz = metin.trim().lowercase().split(Regex("\\s+")).firstOrNull() ?: ""
        if (ilkSoz == "dur" || ilkSoz == "yeter" || metin.trim().lowercase() == "dur" || metin.trim().lowercase() == "yeter") {
            Log.i("Sezai", "ARKAPLAN dur/yeter → uyanmaya dön")
            uyanmayaDon(benim, 500); return
        }
        // Ekran metni yalnız yerelde okunur; modele/ağa gönderilmez. Kilitliyken servis metin vermez.
        if (SohbetKomutlari.ekranInceleMi(metin)) {
            val ekran = EkranOkuyucuServisi.disEkranMetni()
            val soz = when {
                ekran == null -> "Ekranı okumak için erişilebilirlik ayarlarından Sezai ekran yardımcısını açmanız gerekiyor."
                ekran.isBlank() -> "Ekrandan okunabilir metin alamadım."
                else -> ekran.replace(Regex("\\s+"), " ").take(600)
            }
            konus(soz, benim) { if (takip < enFazlaTakip) dinleTur(benim, takip + 1) else uyanmayaDon(benim, 1500) }
            return
        }
        // Uygulamadaki gibi: konum/saat/tarih/alarm/zamanlayıcı yerelde çözülür, modele gitmez
        val komut = KomutYorumlayici.yorumla(metin)
        if (komut !is Komut.Bilinmiyor) {
            val devam = { if (takip < enFazlaTakip) dinleTur(benim, takip + 1) else uyanmayaDon(benim, 1500) }
            if (komut is Komut.AramaYap) {
                aramaYap(komut.hedef, benim) { devam() }
            } else if (komut is Komut.Kamera) {
                kameraBak(komut.on, benim) { devam() }
            } else if (komut is Komut.KonumGoster) {
                val konum = KonumYardimcisi(this)
                if (!konum.izinVarMi()) { konus("Konum izni verilmemiş. Uygulamadan izin verebilirsiniz.", benim) { uyanmayaDon(benim, 1500) }; return }
                konum.al { _, soz -> if (benim == nesil && !kapaniyor) konus(soz, benim) { devam() } }
            } else if (komut is Komut.NamazVakti) {
                NamazVaktiYardimcisi(this).al { soz ->
                    if (benim == nesil && !kapaniyor) konus(soz, benim) { devam() }
                }
            } else if (komut is Komut.HavaDurumu) {
                HavaYardimcisi(this).al(komut.yer, komut.yarinMi) { soz ->
                    if (benim == nesil && !kapaniyor) konus(soz, benim) { devam() }
                }
            } else if (komut is Komut.Sessiz && komut.ac) {
                if (takip >= enFazlaTakip) { konus("Sessiz moda geçmedim.", benim) { uyanmayaDon(benim, 1500) }; return }
                sessizOnayBekliyor = true
                anaIs.removeCallbacks(sessizOnayTimeout); anaIs.postDelayed(sessizOnayTimeout, 30_000)
                Log.i("Sezai", "ARKAPLAN sessiz mod onay istendi metin='${metin.take(40)}'")
                konus(SessizOnayi.SORU, benim) { dinleTur(benim, takip + 1) }
            } else {
                val cevap = KomutCalistirici(this).calistir(komut)
                SohbetDokumu.ortak.ekle(metin, cevap)
                Log.i("Sezai", "ARKAPLAN yerel komut -> '$cevap'")
                konus(cevap, benim) { devam() }
            }
            return
        }
        val saglayici = SohbetSaglayici.secili(this)
        val anahtarVar = try { !AnahtarKasasi(this, saglayici.kasaAdi).oku().isNullOrBlank() } catch (_: Exception) { false }
        if (!anahtarVar) {
            konus("Sohbet için önce uygulamadan bağlantıyı kurmanız gerekiyor.", benim) { uyanmayaDon(benim, 1500) }; return
        }
        if (sohbet == null || sohbetSaglayicisi != saglayici) {
            sohbet?.kapat()
            sohbet = SohbetMotoru(AnahtarKasasi(this, saglayici.kasaAdi), saglayici, { NotDefteri(applicationContext, "hafiza.txt").son(10) })
            sohbetSaglayicisi = saglayici
        }
        val webAc = WebIstegi.istendiMi(metin) || WebIstegi.gercekZamanliMi(metin)
        sohbet?.gonder(metin,
            sonuc = { yanit -> anaIs.post {
                if (benim != nesil || kapaniyor) return@post
                SohbetDokumu.ortak.ekle(metin, yanit)
                konus(yanit.take(1200), benim) { if (takip < enFazlaTakip) dinleTur(benim, takip + 1) else uyanmayaDon(benim, 1500) }
            } },
            hata = { mesaj -> anaIs.post {
                if (benim == nesil && !kapaniyor) konus(mesaj.take(200), benim) { uyanmayaDon(benim, 1500) }
            } },
            webAramasi = webAc)
    }

    // Kendi sesini "Sezai" diye duymasın diye konuşma bittikten kısa süre sonra dinlemeye döner
    private fun yenidenDinle(gecikmeMs: Long) {
        anaIs.postDelayed({ if (!kapaniyor) uyanma?.baslat() }, gecikmeMs)
    }

    private fun bildirimKur() {
        val yonetici = getSystemService(NotificationManager::class.java)
        yonetici.createNotificationChannel(NotificationChannel(KANAL, "Sezai dinleme", NotificationManager.IMPORTANCE_LOW))
    }

    // Android 12+ ön plan servisi bildirimini ~10 sn geciktirir; bu sürede panel ekranda olmazdı, bu yüzden hemen gösterilir
    private fun bildirim(): Notification = BildirimKumanda.panel(this, KANAL, true).setOngoing(true).also {
        if (android.os.Build.VERSION.SDK_INT >= 31) it.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
    }.build()

    override fun onDestroy() {
        kapaniyor = true
        aktifKonusma = false
        anaIs.removeCallbacksAndMessages(null)
        nesil++
        try { unregisterReceiver(ekranAlici) } catch (_: Exception) {}
        dinleme?.kapat(); dinleme = null
        sohbet?.kapat(); sohbet = null
        uyanma?.durdur(); uyanma = null
        konusma?.sherpa = null; sherpa = null
        konusma?.kapat(); konusma = null
        calisiyor = false
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
        // Panel, tam Çıkış yapılana kadar kalır (ana ekran kapalı olsa bile); servis durunca açık panel yeniden konur
        if (!BildirimKumanda.cikiyor) BildirimKumanda.acikBildirimiGuncelle(this)
        Log.i("Sezai", "ARKAPLAN servis durdu")
        super.onDestroy()
    }
}

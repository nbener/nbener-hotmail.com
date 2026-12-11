package com.sezai.assistant

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log

// Android konuşma tanıma; mikrofon yalnızca dinle() çağrılınca açılır (pil için sürekli dinleme yok)
class AndroidDinleme internal constructor(
    private val context: Context,
    private val oturumOlustur: () -> TanimaOturumu = { AndroidTanimaOturumu(context) }
) : DinlemeMotoru {
    private var tanici: TanimaOturumu? = null
    private val anaIs = Handler(Looper.getMainLooper())
    private val ses = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    // Google tanıma servisi başlarken kısa bir bip çalar ve kapatma ayarı yoktur: bip süresince
    // yalnız bizim sustardığımız akışlar geri açılır (zaten kapalı olana dokunulmaz).
    private val susturulan = mutableListOf<Int>()
    private val geriAc = Runnable { sesiGeriAc() }

    // Başlangıç ve bitiş bipleri dinleme boyunca susturulur; bitişten sonra kısa gecikmeyle açılır.
    // Güvenlik: bir olay kaçarsa 30 sn sonra yine de geri açılır.
    private fun sesiSustur() {
        anaIs.removeCallbacks(geriAc)
        if (susturulan.isEmpty()) {
            for (akis in intArrayOf(AudioManager.STREAM_MUSIC, AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_SYSTEM)) {
                try {
                    if (!ses.isStreamMute(akis)) { ses.adjustStreamVolume(akis, AudioManager.ADJUST_MUTE, 0); susturulan.add(akis) }
                } catch (e: Exception) { Log.w("Sezai", "BIP susturulamadi akis=$akis ${e.javaClass.simpleName}") }
            }
        }
        anaIs.postDelayed(geriAc, 30000)
    }

    private fun sesiGeriAcGecikmeli(ms: Long = 250) {
        anaIs.removeCallbacks(geriAc)
        if (susturulan.isNotEmpty()) anaIs.postDelayed(geriAc, ms)
    }

    private fun sesiGeriAc() {
        anaIs.removeCallbacks(geriAc)
        for (akis in susturulan) {
            try { ses.adjustStreamVolume(akis, AudioManager.ADJUST_UNMUTE, 0) } catch (e: Exception) { Log.w("Sezai", "BIP geri acilamadi akis=$akis ${e.javaClass.simpleName}") }
        }
        susturulan.clear()
    }

    override fun kullanilabilirMi() = SpeechRecognizer.isRecognitionAvailable(context)

    override fun dinle(sonuc: (String) -> Unit, hata: (String) -> Unit) {
        kapat()
        val r = oturumOlustur()
        tanici = r
        val dinleyici = object : RecognitionListener {
            override fun onResults(b: Bundle?) {
                if (tanici !== r) return
                val metin = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                Log.i("Sezai", "STT sonucu alındı")
                kapat()
                if (metin.isNullOrBlank()) hata("Anlayamadım") else sonuc(metin)
            }
            override fun onError(kod: Int) {
                if (tanici !== r) return
                val ad = when (kod) {
                    SpeechRecognizer.ERROR_NO_MATCH -> "NO_MATCH(7)"
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "SPEECH_TIMEOUT(6)"
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "BUSY(8)"
                    SpeechRecognizer.ERROR_NETWORK -> "NETWORK(2)"
                    else -> "KOD=$kod"
                }
                Log.w("Sezai", "STT hata $ad")
                kapat(); hata(hataMetni(kod))
            }
            override fun onReadyForSpeech(p: Bundle?) { Log.i("Sezai", "STT hazir") }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(b: Bundle?) {}
            override fun onEvent(t: Int, b: Bundle?) {}
        }
        sesiSustur()
        try {
            r.baslat(dinleyici, Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 500L)
            })
        } catch (_: SecurityException) {
            if (tanici === r) { kapat(); hata("Mikrofon izni yok") } else sesiGeriAcGecikmeli(0)
        } catch (_: Exception) {
            if (tanici === r) { kapat(); hata("Dinleme başlatılamadı") } else sesiGeriAcGecikmeli(0)
        }
    }

    private fun hataMetni(kod: Int) = when (kod) {
        SpeechRecognizer.ERROR_NO_MATCH -> "Anlayamadım"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Ses duymadım"
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "İnternet gerekiyor"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Mikrofon izni yok"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Dinleme meşgul, bir saniye bekleyin"
        SpeechRecognizer.ERROR_CLIENT -> "Dinleme başlatılamadı"
        SpeechRecognizer.ERROR_SERVER -> "Ses tanıma sunucusu yanıt vermedi"
        else -> "Ses hatası ($kod)"
    }

    override fun durdur() { tanici?.durdur() }
    override fun kapat() {
        // destroy sırasında gelen eski olaylar yeni oturumu kapatmamalı.
        val eski = tanici
        tanici = null
        sesiGeriAcGecikmeli()
        eski?.kapat()
    }
}

// Android oturumu ile test oturumu aynı geri çağrı yaşam döngüsünü kullanır.
internal interface TanimaOturumu {
    fun baslat(dinleyici: RecognitionListener, istek: Intent)
    fun durdur()
    fun kapat()
}

private class AndroidTanimaOturumu(context: Context) : TanimaOturumu {
    private val tanici = SpeechRecognizer.createSpeechRecognizer(context)
    override fun baslat(dinleyici: RecognitionListener, istek: Intent) {
        tanici.setRecognitionListener(dinleyici)
        tanici.startListening(istek)
    }
    override fun durdur() { tanici.stopListening() }
    override fun kapat() { tanici.destroy() }
}

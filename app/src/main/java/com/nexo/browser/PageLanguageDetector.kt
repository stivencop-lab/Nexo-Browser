package com.nexo.browser

import java.net.URI

/**
 * Detección local (sin red ni permisos) del idioma de una página web a partir de sus
 * etiquetas HTML (`lang`, `og:locale`, `content-language`) y una muestra corta de texto visible.
 * Sin dependencias de Android para poder probarlo directamente en la JVM.
 */
object PageLanguageDetector {
    data class Detection(
        val language: String,
        val confidence: Float,
        val fromText: Boolean
    )

    private const val MIN_UNSPACED_LETTERS = 10
    private const val MIN_ALPHABETIC_LETTERS = 32
    private val URL_OR_EMAIL = Regex("""https?://\S+|\S+@\S+\.\S+""")
    private val NON_LETTER_SPACE = Regex("""[^\p{L}]+""")

    private val LATIN_STOPWORDS: Map<String, Set<String>> = mapOf(
        "es" to setOf(
            "el", "la", "los", "las", "del", "en", "que", "para", "por", "con", "una", "uno",
            "unos", "unas", "como", "pero", "más", "mas", "está", "estan", "están", "este",
            "esta", "estos", "estas", "sobre", "también", "tambien", "entre", "desde", "hacia",
            "todo", "todos", "muy", "puede", "sin", "porque", "cuando", "donde", "años", "tiene",
            "hacer", "sido", "son", "sus", "nos", "hoy", "aquí", "aqui", "después", "despues"
        ),
        "en" to setOf(
            "the", "and", "that", "have", "for", "with", "this", "from", "they", "would",
            "there", "their", "what", "about", "which", "when", "your", "will", "into", "more",
            "other", "than", "then", "some", "could", "them", "these", "only", "were", "been",
            "are", "was", "you", "not", "its", "all", "can", "our", "out", "who", "how", "where"
        ),
        "pt" to setOf(
            "não", "nao", "para", "com", "uma", "por", "mais", "como", "mas", "foi", "são",
            "sao", "está", "isso", "pela", "pelo", "dos", "das", "nos", "nas", "entre", "também",
            "tambem", "muito", "pode", "fazer", "sobre", "depois", "você", "voce", "ainda",
            "seus", "suas", "aos", "sem", "tem", "tudo", "pelo", "pelos", "pelas", "quando", "onde"
        ),
        "fr" to setOf(
            "les", "des", "une", "que", "dans", "pour", "pas", "sur", "est", "avec", "plus",
            "sont", "mais", "par", "tout", "cette", "nous", "vous", "comme", "aussi", "bien",
            "sans", "faire", "être", "etre", "leur", "leurs", "aux", "chez", "entre", "très",
            "tres", "même", "meme", "dont", "peut", "ces", "ses", "qui", "elle", "ils", "elles"
        ),
        "de" to setOf(
            "der", "die", "das", "und", "ist", "ein", "eine", "einen", "einem", "einer", "nicht",
            "mit", "auf", "für", "fur", "von", "den", "dem", "des", "sich", "aus", "bei", "auch",
            "als", "noch", "nach", "wie", "über", "uber", "aber", "oder", "wir", "sie", "sind",
            "wird", "kann", "durch", "wenn", "nur", "zum", "zur", "haben", "werden", "oder"
        ),
        "it" to setOf(
            "che", "non", "per", "una", "con", "sono", "della", "delle", "degli", "dei", "nel",
            "nella", "anche", "come", "più", "piu", "tutto", "tutti", "questo", "questa", "questi",
            "queste", "essere", "stato", "alla", "alle", "dal", "dalla", "tra", "fra", "suoi",
            "loro", "dove", "quando", "molto", "sempre", "solo", "gli", "dopo", "prima", "fatto"
        ),
        "nl" to setOf(
            "het", "een", "van", "voor", "met", "niet", "dat", "zijn", "wordt", "naar", "ook",
            "maar", "nog", "bij", "uit", "door", "over", "aan", "deze", "dit", "haar", "hun",
            "meer", "hebben", "kunnen", "zonder", "onder", "tussen", "omdat", "waar", "altijd",
            "worden", "veel", "geen", "alleen", "wel", "toch"
        ),
        "pl" to setOf(
            "nie", "jest", "się", "sie", "jak", "ale", "dla", "oraz", "przez", "tego", "tej",
            "tym", "bardzo", "może", "moze", "tylko", "jego", "jej", "ich", "przed", "nad",
            "pod", "bez", "przy", "czy", "gdy", "już", "juz", "także", "takze", "które", "ktore",
            "który", "ktory", "będzie", "bedzie", "wszystko"
        ),
        "tr" to setOf(
            "bir", "için", "icin", "ile", "olan", "olarak", "gibi", "daha", "kadar", "ama",
            "veya", "değil", "degil", "çok", "cok", "sonra", "önce", "once", "bunu", "buna",
            "bunlar", "nasıl", "nasil", "neden", "kendi", "tüm", "tum", "her", "şey", "sey",
            "olan", "ancak", "şimdi", "simdi", "burada"
        ),
        "vi" to setOf(
            "của", "và", "các", "là", "cho", "trong", "được", "không", "với", "này", "những",
            "người", "một", "có", "để", "khi", "từ", "về", "đã", "sẽ", "cũng", "nhưng", "trên",
            "nhiều", "theo", "tại"
        ),
        "id" to setOf(
            "yang", "dan", "untuk", "dengan", "dari", "ini", "itu", "tidak", "pada", "adalah",
            "dalam", "akan", "juga", "oleh", "karena", "bisa", "atau", "lebih", "sudah", "seperti",
            "tentang", "sangat", "telah", "dapat", "semua", "hanya", "mereka"
        ),
        "sv" to setOf(
            "och", "att", "det", "som", "för", "med", "till", "inte", "har", "den", "ett",
            "vara", "från", "eller", "men", "vid", "kan", "alla", "sina", "bara", "efter",
            "mycket", "också", "andra", "över", "under", "detta", "där", "här"
        ),
        "ca" to setOf(
            "els", "les", "amb", "per", "que", "una", "dels", "com", "més", "mes", "però",
            "pero", "tot", "tots", "aquesta", "aquest", "també", "tambe", "entre", "sense",
            "sobre", "molt", "pot", "ser", "són", "son", "això", "aixo", "quan", "on", "només"
        )
    )

    private val SUPPORTED_CODES: Set<String> by lazy {
        CaptionProtocol.TARGET_LANGUAGES.map { it.code }.toSet()
    }

    fun normalizeHost(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return null
        return uri.host?.lowercase()?.removePrefix("www.")?.removePrefix("m.")?.takeIf { it.isNotBlank() }
    }

    fun normalizeLang(code: String?): String? = CaptionProtocol.normalizeLangCode(code)

    /**
     * Detecta el idioma dominante de la página combinando escritura, palabras funcionales
     * y el atributo `lang` del documento. Devuelve `null` si no hay texto suficiente.
     */
    fun detect(htmlLang: String?, textSample: String?): Detection? {
        val declared = normalizeLang(htmlLang)?.takeIf { it in SUPPORTED_CODES }
        val cleanedSample = textSample.orEmpty().replace(URL_OR_EMAIL, " ").trim()

        var kana = 0
        var han = 0
        var hangul = 0
        var cyrillic = 0
        var ukExtra = 0
        var arabic = 0
        var faExtra = 0
        var hebrew = 0
        var greek = 0
        var devanagari = 0
        var bengali = 0
        var thai = 0
        var latin = 0

        for (ch in cleanedSample) {
            val c = ch.code
            when {
                c in 0x3040..0x30FF || c in 0xFF65..0xFF9F -> kana++
                c in 0x3400..0x4DBF || c in 0x4E00..0x9FFF -> han++
                c in 0xAC00..0xD7AF || c in 0x1100..0x11FF -> hangul++
                c in 0x0400..0x04FF -> {
                    cyrillic++
                    if (ch in "єіїґЄІЇҐ") ukExtra++
                }
                c in 0x0600..0x06FF -> {
                    arabic++
                    if (ch in "پچژگک") faExtra++
                }
                c in 0x0590..0x05FF -> hebrew++
                c in 0x0370..0x03FF -> greek++
                c in 0x0900..0x097F -> devanagari++
                c in 0x0980..0x09FF -> bengali++
                c in 0x0E00..0x0E7F -> thai++
                c in 'A'.code..'Z'.code || c in 'a'.code..'z'.code || c in 0x00C0..0x024F || c in 0x1E00..0x1EFF -> latin++
            }
        }

        val unspacedTotal = kana + han + hangul + thai
        val totalLetters = unspacedTotal + cyrillic + arabic + hebrew + greek + devanagari + bengali + latin
        if (unspacedTotal < MIN_UNSPACED_LETTERS && totalLetters < MIN_ALPHABETIC_LETTERS) {
            return null
        }

        // 1. Escrituras no latinas (señal inequívoca, incluso con <html lang="en"> mal configurado).
        if (kana >= 3 && (kana + han) >= MIN_UNSPACED_LETTERS && (kana + han) * 3 >= totalLetters) {
            return Detection("ja", 0.96f, fromText = true)
        }
        if (hangul >= 8 && hangul * 3 >= totalLetters) {
            return Detection("ko", 0.96f, fromText = true)
        }
        if (han >= MIN_UNSPACED_LETTERS && kana < 2 && han * 3 >= totalLetters) {
            val lang = when (declared) {
                "ja" -> "ja"
                "zh-TW" -> "zh-TW"
                else -> "zh"
            }
            return Detection(lang, if (lang == declared) 0.94f else 0.90f, fromText = true)
        }
        if (thai >= MIN_UNSPACED_LETTERS && thai * 2 >= totalLetters) {
            return Detection("th", 0.95f, fromText = true)
        }
        if (cyrillic >= 15 && cyrillic * 2 >= totalLetters) {
            val lang = when {
                ukExtra >= 2 || declared == "uk" -> "uk"
                declared == "bg" -> "bg"
                else -> "ru"
            }
            return Detection(lang, 0.90f, fromText = true)
        }
        if (arabic >= 15 && arabic * 2 >= totalLetters) {
            val lang = if (faExtra >= 2 || declared == "fa") "fa" else "ar"
            return Detection(lang, 0.90f, fromText = true)
        }
        if (hebrew >= 15 && hebrew * 2 >= totalLetters) return Detection("he", 0.92f, fromText = true)
        if (greek >= 15 && greek * 2 >= totalLetters) return Detection("el", 0.92f, fromText = true)
        if (devanagari >= 15 && devanagari * 2 >= totalLetters) return Detection("hi", 0.92f, fromText = true)
        if (bengali >= 15 && bengali * 2 >= totalLetters) return Detection("bn", 0.92f, fromText = true)

        // 2. Escritura latina: palabras funcionales + signos/diacríticos característicos.
        if (latin >= MIN_ALPHABETIC_LETTERS) {
            val latinDetection = detectLatin(cleanedSample, declared)
            if (latinDetection != null) {
                if (declared == null || latinDetection.language == declared || latinDetection.confidence >= 0.80f) {
                    return latinDetection
                }
            }
        }

        // 3. Respaldo en `<html lang>` cuando el texto es de un idioma latino sin lista propia (cs, ro, hu, fi, etc.).
        if (declared != null && totalLetters >= MIN_ALPHABETIC_LETTERS) {
            return Detection(declared, 0.70f, fromText = false)
        }
        return null
    }

    private fun detectLatin(sample: String, declared: String?): Detection? {
        val lower = sample.lowercase()
        val tokens = lower.split(NON_LETTER_SPACE).filter { it.length >= 2 }
        if (tokens.size < 6) return null

        val scores = HashMap<String, Float>(LATIN_STOPWORDS.size)
        val rawHits = HashMap<String, Int>(LATIN_STOPWORDS.size)

        for ((lang, words) in LATIN_STOPWORDS) {
            var hits = 0
            for (tok in tokens) {
                if (tok in words) hits++
            }
            rawHits[lang] = hits
            var bonus = 0f
            when (lang) {
                "es" -> {
                    if ('ñ' in lower) bonus += 2.2f
                    if ('¿' in sample || '¡' in sample) bonus += 2.5f
                }
                "pt" -> {
                    if ('ã' in lower || 'õ' in lower) bonus += 2.5f
                    if ('ç' in lower) bonus += 0.8f
                }
                "fr" -> {
                    if ('œ' in lower) bonus += 2.2f
                    if ('è' in lower || 'ê' in lower || 'à' in lower) bonus += 0.8f
                }
                "de" -> {
                    if ('ß' in lower) bonus += 3.0f
                    if ('ä' in lower || 'ö' in lower || 'ü' in lower) bonus += 1.0f
                }
                "pl" -> {
                    if (lower.any { it in "łąęćśźżń" }) bonus += 2.8f
                }
                "tr" -> {
                    if (lower.any { it in "ğşı" } || 'İ' in sample) bonus += 2.8f
                }
                "vi" -> {
                    if (lower.any { it in "ăâđêôơư" }) bonus += 3.0f
                }
                "sv" -> {
                    if ('å' in lower) bonus += 2.5f
                }
                "ca" -> {
                    if ("l·l" in lower) bonus += 2.5f
                }
            }
            if (lang == declared) bonus += 0.75f
            scores[lang] = hits + bonus
        }

        val ranked = scores.entries.sortedByDescending { it.value }
        val top = ranked.firstOrNull() ?: return null
        val second = ranked.getOrNull(1)
        val topHits = rawHits[top.key] ?: 0
        val ratio = top.value / tokens.size.toFloat()
        val secondScore = second?.value ?: 0f

        if (topHits < 3 || top.value < 3.5f || ratio < 0.13f) return null
        val marginOk = secondScore <= 0.01f || top.value >= secondScore * 1.32f || (top.value - secondScore) >= 3.0f
        if (!marginOk) return null

        val baseConf = when {
            top.value >= secondScore * 1.8f && topHits >= 5 -> 0.92f
            top.value >= secondScore * 1.45f && topHits >= 4 -> 0.84f
            else -> 0.75f
        }
        val boosted = if (top.key == declared) (baseConf + 0.05f).coerceAtMost(0.97f) else baseConf
        return Detection(top.key, boosted, fromText = true)
    }

    /** Decide si conviene mostrar la píldora flotante de traducción automática para esta página. */
    fun shouldOffer(
        detectedLang: String?,
        targetLang: String,
        host: String?,
        autoPromptEnabled: Boolean,
        neverHosts: Set<String>,
        neverLangs: Set<String>,
        dismissedSession: Boolean = false
    ): Boolean {
        if (!autoPromptEnabled || dismissedSession) return false
        val detected = normalizeLang(detectedLang) ?: return false
        val target = normalizeLang(targetLang) ?: return false
        if (CaptionProtocol.sameLanguage(detected, target)) return false
        if (detected in neverLangs) return false
        val cleanHost = host?.lowercase()?.removePrefix("www.")?.removePrefix("m.")
        if (cleanHost != null && cleanHost in neverHosts) return false
        return true
    }
}

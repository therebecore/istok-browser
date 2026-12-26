package io.github.therebecore.istok

import android.content.Context
import android.net.Uri
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import java.io.ByteArrayInputStream
import java.util.Arrays
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Ускорение тяжёлых сайтов и кинопорталов на слабых ТВ (ADR-066).
 *
 * Объединяет три независимые меры под одним переключателем [Toggle.SPEED_MODE]:
 * 1. Отсечение рекламных, трекерных и попандер-доменов по локальной таблице 64-битных
 *    хешей FNV-1a (`res/raw/speed_hosts.bin`, собрана из StevenBlack/hosts под MIT
 *    и дополнена частыми рекламными сетями СНГ). Работает в `shouldInterceptRequest`,
 *    `ServiceWorkerClient` и на редиректах-попандерах в `shouldOverrideUrlLoading`.
 * 2. Отключение промежуточных событий наведения при движении курсора - см.
 *    [CursorController.suppressMoveHover]; точное наведение по остановке сохраняется.
 * 3. Безопасный CSS для снятия дорогих эффектов GPU (`backdrop-filter`, тени, длинные
 *    анимации) без скрытия элементов и без поломки `transitionend`/`animationend`.
 *
 * Когда режим выключен (умолчание), таблица не загружается вовсе - ноль байт в памяти
 * и ноль времени на старте. Исключения для сайтов со сломанным плеером живут только
 * в памяти процесса (`bypassedHosts`) и исчезают при выключении режима или выходе.
 */
internal object SpeedMode {

    private const val FNV_OFFSET = -3750763034362895579L // 0xcbf29ce484222325
    private const val FNV_PRIME = 1099511628211L         // 0x100000001b3

    private val EMPTY_BYTES = ByteArray(0)

    /**
     * Универсальный CSS для разгрузки слабого GPU на страницах каталогов.
     *
     * Длительность `0.001ms` вместо `none` намеренно: события `animationend`
     * и `transitionend` продолжают приходить, поэтому модальные окна и выпадающие меню,
     * ждущие конца перехода, не зависают. В чужие iframe плееров скрипт не попадает
     * по правилу same-origin.
     */
    private const val CSS_INJECT_JS =
        "(function(){try{if(document.getElementById('__istok_speed'))return;" +
            "var s=document.createElement('style');s.id='__istok_speed';" +
            "s.textContent='*,*::before,*::after{backdrop-filter:none!important;" +
            "-webkit-backdrop-filter:none!important;box-shadow:none!important;" +
            "text-shadow:none!important;scroll-behavior:auto!important;" +
            "animation-duration:0.001ms!important;animation-iteration-count:1!important;" +
            "transition-duration:0.001ms!important;}';" +
            "(document.head||document.documentElement).appendChild(s);}catch(e){}})()"

    @Volatile
    private var enabled = false

    /** Отсортированная таблица знаковых 64-битных хешей. После публикации не меняется. */
    @Volatile
    private var hashes: LongArray? = null

    /** Нормализованный хост текущей открытой страницы - для проверки исключений с IO-потока. */
    @Volatile
    private var currentMainHost: String? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var swInstalled = false

    private val bypassedHosts = CopyOnWriteArraySet<String>()
    private val loadLock = Any()

    fun isEnabled(): Boolean = enabled

    /**
     * Привести состояние в соответствие с настройкой [Toggle.SPEED_MODE].
     *
     * Вызывается на старте и при переключении из меню или настроек. Чтение бинарной
     * таблицы никогда не происходит на главном потоке: при включении запускается
     * одноразовый фоновый поток, а если запрос придёт раньше, его догрузит сам
     * сетевой поток WebView в [interceptSubresource].
     */
    fun sync(context: Context) {
        val app = context.applicationContext
        appContext = app
        val on = Settings.isOn(app, Toggle.SPEED_MODE)
        enabled = on
        if (!on) {
            bypassedHosts.clear()
            return
        }
        installServiceWorkerFilter()
        if (hashes == null) {
            Thread({ ensureLoaded() }, "istok-speed-hosts").apply {
                isDaemon = true
                start()
            }
        }
    }

    /** Запомнить хост верхнего документа (или `null` для локальных страниц). */
    fun onMainFrameUrl(url: String?) {
        currentMainHost = if (url != null && isHttpUrl(url)) {
            normalizeHost(Uri.parse(url).host)
        } else {
            null
        }
    }

    fun onMainFrameHost(host: String?) {
        currentMainHost = normalizeHost(host)
    }

    fun isHostBypassed(host: String?): Boolean {
        val h = normalizeHost(host) ?: return false
        return h in bypassedHosts
    }

    fun isActiveForHost(host: String?): Boolean {
        if (!enabled) return false
        val h = normalizeHost(host)
        return h == null || h !in bypassedHosts
    }

    /**
     * Временно отключить или вернуть Speed Mode для хоста на эту сессию.
     * Возвращает `true`, если хост добавлен в исключения (ускорение снято).
     */
    fun toggleBypass(host: String?): Boolean {
        val h = normalizeHost(host) ?: return false
        return if (h in bypassedHosts) {
            bypassedHosts.remove(h)
            false
        } else {
            bypassedHosts.add(h)
            true
        }
    }

    /**
     * Перехват подресурсов и рекламных iframe в сетевом потоке WebView и Service Worker.
     *
     * На выключенном режиме стоит ровно одно чтение volatile-поля. На горячем пути
     * совпадение по хосту и родительским меткам выполняется без выделения строк.
     */
    fun interceptSubresource(uri: Uri): WebResourceResponse? {
        if (!enabled) return null
        val main = currentMainHost
        if (main != null && main in bypassedHosts) return null
        if (!isHttpScheme(uri.scheme)) return null
        val host = uri.host ?: return null
        if (main != null && equalsNormalizedHost(host, main)) return null

        val table = hashes ?: ensureLoaded() ?: return null
        if (!isBlockedHost(host, table)) return null
        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(EMPTY_BYTES))
    }

    /**
     * Защита от рекламных редиректов и попандеров в `shouldOverrideUrlLoading`.
     *
     * Вызывается на главном потоке, поэтому таблицу с диска не читает - берёт только
     * уже загруженный снимок. Главный фрейм блокируется лишь при уходе с уже открытой
     * страницы на чужой рекламный домен (адресная строка и закладки сюда не попадают).
     */
    fun shouldBlockNavigation(uri: Uri, isForMainFrame: Boolean): Boolean {
        if (!enabled) return false
        val main = currentMainHost
        if (main != null && main in bypassedHosts) return false
        if (!isHttpScheme(uri.scheme)) return false
        val host = uri.host ?: return false
        if (isForMainFrame) {
            if (main == null || equalsNormalizedHost(host, main)) return false
        } else if (main != null && equalsNormalizedHost(host, main)) {
            return false
        }

        val table = hashes ?: return false
        return isBlockedHost(host, table)
    }

    /**
     * Вставить безопасный CSS на настоящей веб-странице.
     *
     * На локальных страницах браузера (`about:blank`, `data:`) JavaScript не запускается
     * никогда - это инвариант безопасности B-5/H-8.
     */
    fun injectCssIfNeeded(view: WebView, url: String?) {
        if (!enabled) return
        if (url == null || !isHttpUrl(url)) return
        if (!view.settings.javaScriptEnabled) return
        val host = Uri.parse(url).host
        if (isHostBypassed(host)) return
        view.evaluateJavascript(CSS_INJECT_JS, null)
    }

    /**
     * Проверка домена и всех его родительских меток в отсортированной таблице хешей.
     * Ноль аллокаций: `subads.doubleclick.net` -> `doubleclick.net`, голый TLD не сверяется.
     */
    internal fun isBlockedHost(host: String, table: LongArray): Boolean {
        var end = host.length
        while (end > 0 && host[end - 1] == '.') end--
        var start = 0
        while (start < end && host[start] == '.') start++
        if (start >= end) return false

        while (true) {
            val dot = host.indexOf('.', start)
            if (dot < 0 || dot >= end) return false
            val hash = fnv1a64LowerAscii(host, start, end)
            if (Arrays.binarySearch(table, hash) >= 0) return true
            start = dot + 1
        }
    }

    internal fun fnv1a64LowerAscii(s: String, start: Int = 0, end: Int = s.length): Long {
        var h = FNV_OFFSET
        for (i in start until end) {
            var c = s[i].code
            if (c in 'A'.code..'Z'.code) c += 32
            h = (h xor (c and 0xFF).toLong()) * FNV_PRIME
        }
        return h
    }

    private fun installServiceWorkerFilter() {
        if (swInstalled) return
        swInstalled = true
        try {
            ServiceWorkerController.getInstance().setServiceWorkerClient(
                object : ServiceWorkerClient() {
                    override fun shouldInterceptRequest(
                        request: WebResourceRequest,
                    ): WebResourceResponse? = interceptSubresource(request.url)
                },
            )
        } catch (_: Exception) {
            // System WebView может быть недоступен или обновляться - фильтр останется
            // активным в обычном WebViewClient.
        }
    }

    private fun ensureLoaded(): LongArray? {
        hashes?.let { return it }
        synchronized(loadLock) {
            hashes?.let { return it }
            val ctx = appContext ?: return null
            val loaded = try {
                loadTable(ctx)
            } catch (_: Exception) {
                return null
            }
            hashes = loaded
            return loaded
        }
    }

    private fun loadTable(context: Context): LongArray {
        val bytes = context.resources.openRawResource(R.raw.speed_hosts).use { it.readBytes() }
        val count = bytes.size / 8
        val result = LongArray(count)
        var offset = 0
        for (i in 0 until count) {
            result[i] = ((bytes[offset].toLong() and 0xFF) shl 56) or
                ((bytes[offset + 1].toLong() and 0xFF) shl 48) or
                ((bytes[offset + 2].toLong() and 0xFF) shl 40) or
                ((bytes[offset + 3].toLong() and 0xFF) shl 32) or
                ((bytes[offset + 4].toLong() and 0xFF) shl 24) or
                ((bytes[offset + 5].toLong() and 0xFF) shl 16) or
                ((bytes[offset + 6].toLong() and 0xFF) shl 8) or
                (bytes[offset + 7].toLong() and 0xFF)
            offset += 8
        }
        return result
    }

    private fun isHttpScheme(scheme: String?): Boolean =
        scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true)

    private fun isHttpUrl(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

    private fun normalizeHost(host: String?): String? {
        if (host.isNullOrEmpty()) return null
        val trimmed = host.trim('.')
        return if (trimmed.isEmpty()) null else trimmed.lowercase()
    }

    private fun equalsNormalizedHost(raw: String, normalized: String): Boolean {
        var end = raw.length
        while (end > 0 && raw[end - 1] == '.') end--
        var start = 0
        while (start < end && raw[start] == '.') start++
        if (end - start != normalized.length) return false
        for (i in 0 until normalized.length) {
            var c = raw[start + i].code
            if (c in 'A'.code..'Z'.code) c += 32
            if (c != normalized[i].code) return false
        }
        return true
    }
}

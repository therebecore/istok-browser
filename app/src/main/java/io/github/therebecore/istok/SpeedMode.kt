package io.github.therebecore.istok

import android.content.Context
import android.net.Uri
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.URL
import java.util.Arrays
import java.util.concurrent.CopyOnWriteArraySet
import javax.net.ssl.HttpsURLConnection

/**
 * Ускорение тяжёлых сайтов и фильтрация рекламы на слабых ТВ (ADR-066, ADR-067).
 *
 * Два независимых выключателя с общим движком проверки доменов и общим сессионным
 * исключением по хосту (`bypassedHosts`):
 * - [Toggle.SPEED_MODE] (ADR-066): встроенная таблица 49 436 хешей (`res/raw/speed_hosts.bin`),
 *   подавление промежуточных наведений курсора (`CursorController.suppressMoveHover`)
 *   и безопасный GPU-CSS на настоящих веб-страницах.
 * - [Toggle.ADGUARD_DNS] (ADR-067): загружаемый по требованию фильтр AdGuard DNS
 *   (`AdGuardSDNSFilter`), потоково компилируемый в локальный бинарник 64-битных
 *   хешей (`filesDir/adguard_hosts.bin`) с поддержкой исключений `@@||domain^`.
 *
 * Когда оба режима выключены (умолчание), таблицы не читаются и не занимают RAM,
 * сетевых запросов не делается.
 */
internal object SpeedMode {

    private const val FNV_OFFSET = -3750763034362895579L // 0xcbf29ce484222325
    private const val FNV_PRIME = 1099511628211L         // 0x100000001b3

    private const val ADGUARD_URL =
        "https://adguardteam.github.io/AdGuardSDNSFilter/Filters/filter.txt"
    private const val ADGUARD_FILE = "adguard_hosts.bin"
    private const val ADGUARD_MAGIC = 0x49414731 // "IAG1"
    private const val ADGUARD_MAX_BYTES = 12L * 1024L * 1024L
    private const val ADGUARD_TIMEOUT_MS = 15_000
    private const val ADGUARD_REFRESH_MS = 7L * 24L * 60L * 60L * 1000L

    private val EMPTY_BYTES = ByteArray(0)

    /**
     * Защищённые хосты, которые не должен блокировать ни один внешний фильтр:
     * обновления браузера, капчи, ключевые видеопотоки и лицензии плееров.
     */
    private val SAFELIST_HOSTS = arrayOf(
        "github.com",
        "githubusercontent.com",
        "entitlements.jwplayer.com",
        "smartlock.google.com",
        "113vod-adaptive.akamaized.net",
        "challenges.cloudflare.com",
        "hcaptcha.com",
        "recaptcha.net",
        "googlevideo.com",
        "ytimg.com",
        "duckduckgo.com",
        "ya.ru",
    )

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

    internal class AdguardTable(val block: LongArray, val allow: LongArray)

    @Volatile
    private var speedEnabled = false

    @Volatile
    private var adguardEnabled = false

    /** Отсортированная встроенная таблица Speed Mode. После публикации не меняется. */
    @Volatile
    private var hashes: LongArray? = null

    /** Отсортированные таблицы AdGuard DNS Filter (блок + исключения). */
    @Volatile
    private var adguardTable: AdguardTable? = null

    /** Нормализованный хост текущей открытой страницы - для проверки исключений с IO-потока. */
    @Volatile
    private var currentMainHost: String? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var swInstalled = false

    @Volatile
    private var adguardDownloading = false

    private val bypassedHosts = CopyOnWriteArraySet<String>()
    private val loadLock = Any()
    private val adguardLock = Any()

    fun isSpeedEnabled(): Boolean = speedEnabled

    fun isAdguardEnabled(): Boolean = adguardEnabled

    fun isAnyFilterEnabled(): Boolean = speedEnabled || adguardEnabled

    /**
     * Привести состояние в соответствие с [Toggle.SPEED_MODE] и [Toggle.ADGUARD_DNS].
     *
     * Чтение таблиц и загрузка фильтра никогда не происходят на главном потоке.
     * [onNotice] вызывается только при явном скачивании фильтра (например, при первом
     * включении тумблера в настройках), и может прийти с фонового потока.
     */
    fun sync(context: Context, onNotice: ((Int) -> Unit)? = null) {
        val app = context.applicationContext
        appContext = app
        val speedOn = Settings.isOn(app, Toggle.SPEED_MODE)
        val adguardOn = Settings.isOn(app, Toggle.ADGUARD_DNS)
        speedEnabled = speedOn
        adguardEnabled = adguardOn

        if (!speedOn && !adguardOn) {
            bypassedHosts.clear()
            adguardTable = null
            return
        }
        if (!adguardOn) {
            adguardTable = null
        }

        installServiceWorkerFilter()

        if (speedOn && hashes == null) {
            Thread({ ensureSpeedLoaded() }, "istok-speed-hosts").apply {
                isDaemon = true
                start()
            }
        }
        if (adguardOn) {
            startAdguardSync(app, onNotice)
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

    /** Активен ли именно Speed Mode (hover и GPU-CSS) для данного хоста. */
    fun isSpeedActiveForHost(host: String?): Boolean {
        if (!speedEnabled) return false
        val h = normalizeHost(host)
        return h == null || h !in bypassedHosts
    }

    /**
     * Временно отключить или вернуть фильтрацию для хоста на эту сессию.
     * Возвращает `true`, если хост добавлен в исключения.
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
     * При выключенных режимах стоит два чтения volatile-полей. Совпадение по хосту
     * и родительским меткам идёт без выделения строк.
     */
    fun interceptSubresource(uri: Uri): WebResourceResponse? {
        if (!speedEnabled && !adguardEnabled) return null
        val main = currentMainHost
        if (main != null && main in bypassedHosts) return null
        if (!isHttpScheme(uri.scheme)) return null
        val host = uri.host ?: return null
        if (main != null && equalsNormalizedHost(host, main)) return null

        if (!isDomainBlocked(host, allowDiskLoad = true)) return null
        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(EMPTY_BYTES))
    }

    /**
     * Защита от рекламных редиректов и попандеров в `shouldOverrideUrlLoading`.
     *
     * Вызывается на главном потоке, поэтому диск не читает - берёт только загруженные
     * снимки. Главный фрейм блокируется лишь при уходе с открытой страницы на чужой
     * рекламный домен (адресная строка и закладки сюда не попадают).
     */
    fun shouldBlockNavigation(uri: Uri, isForMainFrame: Boolean): Boolean {
        if (!speedEnabled && !adguardEnabled) return false
        val main = currentMainHost
        if (main != null && main in bypassedHosts) return false
        if (!isHttpScheme(uri.scheme)) return false
        val host = uri.host ?: return false
        if (isForMainFrame) {
            if (main == null || equalsNormalizedHost(host, main)) return false
        } else if (main != null && equalsNormalizedHost(host, main)) {
            return false
        }

        return isDomainBlocked(host, allowDiskLoad = false)
    }

    /**
     * Вставить безопасный CSS на настоящей веб-странице (только при активном Speed Mode).
     *
     * На локальных страницах браузера (`about:blank`, `data:`) JavaScript не запускается
     * никогда - это инвариант безопасности B-5/H-8.
     */
    fun injectCssIfNeeded(view: WebView, url: String?) {
        if (!speedEnabled) return
        if (url == null || !isHttpUrl(url)) return
        if (!view.settings.javaScriptEnabled) return
        val host = Uri.parse(url).host
        if (isHostBypassed(host)) return
        view.evaluateJavascript(CSS_INJECT_JS, null)
    }

    private fun isDomainBlocked(host: String, allowDiskLoad: Boolean): Boolean {
        if (adguardEnabled) {
            val ag = adguardTable ?: if (allowDiskLoad) ensureAdguardFromDisk() else null
            if (ag != null) {
                if (isBlockedHost(host, ag.allow)) return false
                if (isBlockedHost(host, ag.block)) return true
            }
        }
        if (speedEnabled) {
            val table = hashes ?: if (allowDiskLoad) ensureSpeedLoaded() else null
            if (table != null && isBlockedHost(host, table)) return true
        }
        return false
    }

    /**
     * Проверка домена и всех его родительских меток в отсортированной таблице хешей.
     * Ноль аллокаций: `subads.doubleclick.net` -> `doubleclick.net`, голый TLD не сверяется.
     */
    internal fun isBlockedHost(host: String, table: LongArray): Boolean {
        if (table.isEmpty()) return false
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

    /**
     * Потоковый разбор фильтра AdGuard DNS (`||domain^` и `@@||domain^`) без удержания
     * строк в памяти. Все числа кладутся прямо в примитивные `LongArray`, сортируются
     * и очищаются от дубликатов на месте.
     */
    internal fun parseAdguardFilter(reader: BufferedReader): AdguardTable {
        var blockBuf = LongArray(65_536)
        var blockCount = 0
        var allowBuf = LongArray(256)
        var allowCount = 0

        for (safe in SAFELIST_HOSTS) {
            if (allowCount == allowBuf.size) allowBuf = allowBuf.copyOf(allowBuf.size * 2)
            allowBuf[allowCount++] = fnv1a64LowerAscii(safe)
        }

        while (true) {
            val raw = reader.readLine() ?: break
            val line = raw.trim()
            if (line.isEmpty() || line[0] == '!' || line[0] == '#') continue
            if (line.contains("badfilter", ignoreCase = true)) continue

            val isAllow = line.startsWith("@@||")
            val start = when {
                isAllow -> 4
                line.startsWith("||") -> 2
                else -> continue
            }

            var end = start
            while (end < line.length) {
                val ch = line[end]
                if (ch == '^' || ch == '$' || ch == '|') break
                end++
            }
            if (end <= start) continue

            // Принимаем только чистые доменные правила (`^`, `^|`, `^$important`, `$important`
            // или конец строки). Правила с путём (`/`) и шаблонами (`*`) пропускаем.
            if (end < line.length) {
                val tailStart = if (line[end] == '^') end + 1 else end
                if (tailStart < line.length) {
                    val tail = line.substring(tailStart)
                    if (tail != "|" && tail != "\$important") continue
                }
            }

            if (!isValidHostSlice(line, start, end)) continue
            val hash = fnv1a64LowerAscii(line, start, end)

            if (isAllow) {
                if (allowCount == allowBuf.size) allowBuf = allowBuf.copyOf(allowBuf.size * 2)
                allowBuf[allowCount++] = hash
            } else {
                if (blockCount == blockBuf.size) blockBuf = blockBuf.copyOf(blockBuf.size * 2)
                blockBuf[blockCount++] = hash
            }
        }

        return AdguardTable(
            block = sortAndDedupe(blockBuf, blockCount),
            allow = sortAndDedupe(allowBuf, allowCount),
        )
    }

    private fun isValidHostSlice(s: String, start: Int, end: Int): Boolean {
        if (s[start] == '.' || s[end - 1] == '.') return false
        var hasDot = false
        var prevDot = false
        for (i in start until end) {
            val c = s[i]
            val ok = (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '-' || c == '.'
            if (!ok) return false
            if (c == '.') {
                if (prevDot) return false
                hasDot = true
                prevDot = true
            } else {
                prevDot = false
            }
        }
        return hasDot
    }

    private fun sortAndDedupe(buf: LongArray, count: Int): LongArray {
        if (count == 0) return LongArray(0)
        Arrays.sort(buf, 0, count)
        var out = 1
        for (i in 1 until count) {
            if (buf[i] != buf[i - 1]) buf[out++] = buf[i]
        }
        return buf.copyOf(out)
    }

    private fun startAdguardSync(app: Context, onNotice: ((Int) -> Unit)?) {
        val file = File(app.filesDir, ADGUARD_FILE)
        val exists = file.isFile && file.length() >= 12L
        val stale = !exists || (System.currentTimeMillis() - file.lastModified() >= ADGUARD_REFRESH_MS)

        if (exists && adguardTable == null) {
            Thread({ ensureAdguardFromDisk() }, "istok-adguard-load").apply {
                isDaemon = true
                start()
            }
        }
        if (!stale || adguardDownloading) return

        synchronized(adguardLock) {
            if (adguardDownloading) return
            adguardDownloading = true
        }
        if (!exists) onNotice?.invoke(R.string.adguard_loading)

        Thread({
            try {
                val parsed = downloadAdguardFilter()
                writeAdguardFile(file, parsed)
                if (adguardEnabled) adguardTable = parsed
                if (!exists) onNotice?.invoke(R.string.adguard_ready)
            } catch (_: Exception) {
                if (!exists) onNotice?.invoke(R.string.adguard_failed)
            } finally {
                adguardDownloading = false
            }
        }, "istok-adguard-dl").apply {
            isDaemon = true
            start()
        }
    }

    private fun downloadAdguardFilter(): AdguardTable {
        val connection = URL(ADGUARD_URL).openConnection() as? HttpsURLConnection
            ?: throw IOException()
        connection.connectTimeout = ADGUARD_TIMEOUT_MS
        connection.readTimeout = ADGUARD_TIMEOUT_MS
        connection.useCaches = false
        try {
            if (connection.responseCode != 200) throw IOException()
            if (!connection.url.protocol.equals("https", ignoreCase = true)) throw IOException()
            val limited = LimitedInputStream(connection.inputStream, ADGUARD_MAX_BYTES)
            return BufferedReader(InputStreamReader(limited, Charsets.UTF_8)).use { reader ->
                parseAdguardFilter(reader)
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun writeAdguardFile(target: File, table: AdguardTable) {
        val tmp = File(target.parentFile, "$ADGUARD_FILE.tmp")
        try {
            DataOutputStream(BufferedOutputStream(tmp.outputStream(), 16 * 1024)).use { out ->
                out.writeInt(ADGUARD_MAGIC)
                out.writeInt(table.block.size)
                out.writeInt(table.allow.size)
                for (h in table.block) out.writeLong(h)
                for (h in table.allow) out.writeLong(h)
            }
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) throw IOException()
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    private fun ensureAdguardFromDisk(): AdguardTable? {
        adguardTable?.let { return it }
        synchronized(adguardLock) {
            adguardTable?.let { return it }
            val ctx = appContext ?: return null
            val file = File(ctx.filesDir, ADGUARD_FILE)
            if (!file.isFile) return null
            val loaded = try {
                readAdguardFile(file)
            } catch (_: Exception) {
                file.delete()
                return null
            }
            if (adguardEnabled) adguardTable = loaded
            return loaded
        }
    }

    private fun readAdguardFile(file: File): AdguardTable {
        DataInputStream(BufferedInputStream(file.inputStream(), 16 * 1024)).use { input ->
            if (input.readInt() != ADGUARD_MAGIC) throw IOException()
            val blockCount = input.readInt()
            val allowCount = input.readInt()
            if (blockCount < 0 || allowCount < 0 || blockCount > 1_000_000 || allowCount > 100_000) {
                throw IOException()
            }
            val block = LongArray(blockCount) { input.readLong() }
            val allow = LongArray(allowCount) { input.readLong() }
            return AdguardTable(block, allow)
        }
    }

    private class LimitedInputStream(
        private val delegate: InputStream,
        private val limit: Long,
    ) : InputStream() {
        private var readSoFar = 0L

        override fun read(): Int {
            val v = delegate.read()
            if (v >= 0 && ++readSoFar > limit) throw IOException()
            return v
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) {
                readSoFar += n
                if (readSoFar > limit) throw IOException()
            }
            return n
        }

        override fun close() = delegate.close()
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

    private fun ensureSpeedLoaded(): LongArray? {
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

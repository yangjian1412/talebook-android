package com.talebook.app.reader

import android.content.Context
import android.util.Log
import com.talebook.app.data.api.RetrofitClient
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.readium.adapter.pdfium.document.PdfiumDocumentFactory
import org.readium.r2.shared.util.Try
import org.readium.r2.shared.util.asset.AssetRetriever
import org.readium.r2.shared.util.http.DefaultHttpClient
import org.readium.r2.shared.util.http.HttpClient
import org.readium.r2.shared.util.http.HttpError
import org.readium.r2.shared.util.http.HttpRequest
import org.readium.r2.shared.util.http.HttpResponse
import org.readium.r2.shared.util.http.HttpStreamResponse
import org.readium.r2.shared.util.http.HttpStatus
import org.readium.r2.shared.util.mediatype.MediaType
import org.readium.r2.streamer.PublicationOpener
import org.readium.r2.streamer.parser.DefaultPublicationParser

/**
 * 打开一本书就是建一套 Readium 管线。
 *
 * HTTP 客户端全进程共用一个：字节段缓存和 zip 目录索引挂在它身上。每次开书新建一个的话，
 * 重开同一本书要把目录重新解析一遍、每个条目重新首触碰一遍——大书「退出重进还是慢」就是这么来的。
 * 缓存的键里带 url，按书天然分开，共用不会串；总量也只有 [SPAN_CACHE_LIMIT_BYTES]。
 */
class ReadiumEngine(context: Context) {
    val httpClient: HttpClient = sharedReadiumHttpClient
    val assetRetriever = AssetRetriever(context.contentResolver, httpClient)
    val publicationOpener = PublicationOpener(
        publicationParser = DefaultPublicationParser(
            context = context.applicationContext,
            httpClient = httpClient,
            assetRetriever = assetRetriever,
            pdfFactory = PdfiumDocumentFactory(context.applicationContext)
        )
    )
}

private val sharedReadiumHttpClient: HttpClient by lazy { TalebookReadiumHttpClient() }

/** 诊断日志的标签：HIT / MISS / PUT 这些都在这一条上。 */
private const val HTTP_LOG_TAG = "TaleReadiumHttp"

/**
 * 为什么要这一层，以及 Readium 那侧的实际读法（都是从 readium-shared 3.4.0 的字节码里核实过的）：
 *
 * - 它的 DefaultHttpClient 是 HttpURLConnection：连接只有响应体读完或关闭以后才回池。
 *   它按块随机读远程 zip，每拿一段就把剩下的丢掉 → 每一块都是一次全新的 TCP + TLS 握手。
 *   这台服务器实测：复用连接 0.01 秒，新建连接 0.13 秒起，手机上是 0.35～0.5 秒。
 * - 它一次读的长度是 8192（StreamingZipArchiveProvider 里 `BufferedReadableChannel(channel, 8192)`），
 *   这个数写死在私有方法里，构造参数没有留口子。
 * - 文件 ≤ 5 MB（同类里 CACHE_ALL_MAX_SIZE = 5242880）它会一次读到文件末尾，把整本读进内存；
 *   更大的书只先缓存末尾 65,557 字节（CACHED_TAIL_SIZE，commons-compress 找目录记录用的窗口），
 *   之后按 8192 一块一块要。
 * - 要一条资源时，它从「本地文件头 + 26」开始要（那两个位置是名字长度和 extra 长度，读出来才知道
 *   数据从哪儿开始），要多长按目录里较大的那个数算（压缩后 / 解压后）。
 *
 * 所以这里的做法是两件事：
 * 1. 我们出去的请求一律是闭区间、并且一定读完关掉 —— 连接能复用，握手不再每次重付；
 * 2. 第一次碰到某个位置就顺手把该位置往后一大段取回内存（范围按 zip 目录算准，不多取），
 *    后面那几百次 8 KB 小读全在内存里命中。一张图版从两百条连接变成一两条。
 *
 * 下面这些常量的取值都是上面那几条事实定的，不是经验值。
 */

/** 内存「字节段」缓存的总量上限，超了先淘汰最久没用过的。只在内存里，App 退出就没了，不占磁盘。 */
private const val SPAN_CACHE_LIMIT_BYTES = 24L * 1024L * 1024L

/** 一次取回的上限：比这还长的响应不进缓存（它自己就会把缓存挤空），原样转发。 */
private const val MAX_SINGLE_FETCH_BYTES = SPAN_CACHE_LIMIT_BYTES

/**
 * 请求落在小的元数据 / 正文条目上时一次取回多少。
 * 这类条目在文件里是一条挨一条的：多取的字节就是紧接着要读的内容（这本书的正文区整片才几十 KB），
 * 不算白花，换来的是请求数掉一个量级。
 */
private const val SMALL_WINDOW_BYTES = 64 * 1024

/**
 * 请求落在大的二进制条目上（插图、封面）时用这一档：顺手把后面几条图一起带回来，
 * 一页里的几张图就只用一两条连接。有了这个就不需要另外一套预取机制了。
 * 浪费的上界就是一个窗口：跳章的时候最多白取这么多。
 */
private const val LARGE_WINDOW_BYTES = 512 * 1024

/** 条目多大算「大」：到了这个尺寸就换上面那一档。 */
private const val BIG_ENTRY_BYTES = 64 * 1024L

/**
 * 一次读到文件末尾的上限。Readium 对 ≤5 MB 的书会一次要到文件末尾（见上面 CACHE_ALL_MAX_SIZE），
 * 那种书它本来就要全部下载，我们一次取完最省：一个响应、连接读干净，也不用给短到出问题的答案。
 */
private const val WHOLE_FILE_READ_MAX_BYTES = 5L * 1024L * 1024L

/**
 * 它一次缓冲要读的长度。回答开放区间时，手里剩下的少于这个数、又还没到文件末尾，就不能这么答：
 * commons-compress 拿到比要的少就当成读到了末尾，后面的内容直接断掉（书打不开、图就是这么碎的）。
 */
private const val ZIP_READ_GRANT_BYTES = 8192

/** 找 zip 末尾目录记录（EOCD）要取回文件末尾多少字节：EOCD 落在最后 22～65,557 字节里。 */
private const val ZIP_EOCD_WINDOW_BYTES = 66 * 1024

/** 读一条资源时它起始的偏移 = 本地文件头 + 这个数（见文件上面那段说明）。 */
private const val ZIP_LOCAL_HEADER_FIELD_OFFSET = 26L

/** 上面那个长度再补的余量：字段读法不同、带数据描述符（多 16 字节）这类都吸收得掉。 */
private const val ZIP_READ_LENGTH_SLACK_BYTES = 64L

/** zip 目录里用不上的位置（条目之间的缝隙、目录本身）一次往后取多少。 */
private const val FALLBACK_READ_AHEAD_BYTES = 256 * 1024

/** zip 末尾目录记录、zip64 定位器与记录、中央目录条目的签名，文件里小端存放。 */
private const val ZIP_EOCD_SIGNATURE = 0x06054b50L
private const val ZIP_EOCD64_LOCATOR_SIGNATURE = 0x07064b50L
private const val ZIP_EOCD64_SIGNATURE = 0x06064b50L
private const val ZIP_CENTRAL_SIGNATURE = 0x02014b50L

/** 普通 EOCD 是 32 位的，装不下时那里放的是这个占位值，真值在 zip64 记录里。 */
private const val ZIP_UINT32_MAX = 0xFFFFFFFFL

private class TalebookReadiumHttpClient(
    private val delegate: HttpClient = DefaultHttpClient()
) : HttpClient {

    /** 一段已经在内存里的字节：[start] 是它在文件里的偏移，[bytes] 就是那段的原样。 */
    private class Span(
        val start: Long,
        val bytes: ByteArray,
        val headers: Map<String, List<String>>,
        val mediaType: MediaType?
    )

    /**
     * zip 中央目录里的一个条目。[headerStart] = 它的本地文件头在文件里的偏移（这个数永远准）；
     * [spanEnd] = 它在文件里占到的最后一个字节再往后一格，也就是下一条目的开头（最后一条是中央目录）。
     * 条目在文件里一个挨一个放，所以这个上界一定盖得住数据的真实末尾——本地头和目录里 extra 长度
     * 不一致（打包工具只写一边）也不用留余量。[compSize] / [uncompSize] 是目录里记的两个长度。
     */
    private class ZipEntrySpan(
        val headerStart: Long,
        val spanEnd: Long,
        val compSize: Long,
        val uncompSize: Long
    )

    /** 中央目录记录本身在文件里的位置和长度。 */
    private class ZipDirectory(val offset: Long, val size: Long)

    private data class ByteRange(val start: Long, val endInclusive: Long?)

    /** 按访问顺序淘汰的缓存。键 = "url@起始偏移"；读写都在 synchronized(spanCache) 里。 */
    private val spanCache = LinkedHashMap<String, Span>(16, 0.75f, true)
    private var cachedBytes = 0L

    /** url -> 文件总大小（从 Content-Range 或 Content-Length 学到）。 */
    private val fileSizes = ConcurrentHashMap<String, Long>()

    /** url -> 按偏移排好序的条目区间。 */
    private val zipIndexes = ConcurrentHashMap<String, List<ZipEntrySpan>>()
    private val zipIndexPending = ConcurrentHashMap.newKeySet<String>()

    /** 解析不出目录的（PDF、不是 zip 的响应）记一次，别每读一段白试两趟。 */
    private val zipIndexUnusable = ConcurrentHashMap.newKeySet<String>()

    /** 诊断用：实例指纹，看同一串读是不是同一个缓存实例在处理。 */
    private val meTag = Integer.toHexString(System.identityHashCode(this))

    override suspend fun stream(request: HttpRequest): Try<HttpStreamResponse, HttpError> {
        val adjustedRequest = request.copy {
            val cookie = RetrofitClient.cookieHeader()
            if (cookie.isNotBlank()) {
                setHeader("Cookie", cookie)
            }
        }
        val url = adjustedRequest.url.toString()
        val rangeHeader = (request.headers["Range"]?.firstOrNull() ?: request.headers["range"]?.firstOrNull()).orEmpty()
        val range = parseSingleByteRange(rangeHeader)

        // 整文件、HEAD、多样区间、后缀区间：不插手（认内容类型靠的就是这种响应），
        // 只顺手把文件大小记下来——后面要不要进缓存得知道总长。
        if (range == null) {
            val plain = delegate.stream(adjustedRequest)
            plain.onSuccess { stream -> noteFileSize(url, stream.response) }
            return plain
        }

        // 命中就把内存里那段切给它——翻章时那几百次 8 KB 小读全走这里。
        findSpan(url, range.start)?.let { span ->
            if (canAnswerFrom(url, span, range)) {
                val served = responseFor(adjustedRequest, url, span, range)
                if (served != null) {
                    Log.d(HTTP_LOG_TAG, "HIT start=${range.start} off=${range.start - span.start} given=${served.body.available()} me=$meTag")
                    return Try.success(served)
                }
            } else {
                Log.d(HTTP_LOG_TAG, "HIT-SHORT start=${range.start} left=${span.bytes.size - (range.start - span.start).toInt()} span=${span.start} me=$meTag")
            }
        }
        Log.d(HTTP_LOG_TAG, "MISS start=${range.start} cachedSpans=${spanCache.size} me=$meTag")

        // 条目的边界来自 zip 目录：没解析过就先解析一次（两次小请求，见 ensureZipIndex）。
        ensureZipIndex(adjustedRequest, url)

        val window = fetchWindow(url, range)
            ?: run {
                // 长度还不知道、或者这一段太长：原样转发，让对方的流自己往下走（慢，但不会错）。
                Log.d(HTTP_LOG_TAG, "PASS start=${range.start} me=$meTag")
                val plain = delegate.stream(adjustedRequest)
                plain.onSuccess { stream -> noteFileSize(url, stream.response) }
                return plain
            }

        val fetchRequest = adjustedRequest.copy {
            setHeader("Range", "bytes=${window.first}-${window.second}")
        }
        val result = delegate.stream(fetchRequest)
        var served: HttpStreamResponse? = null
        result
            .onSuccess { stream ->
                noteFileSize(url, stream.response)
                logResponse(url, window.first, window.second, stream.response)
                // 一次读到底并关掉：连接这才回池，下一条不用重新握手；交出去的字节也全在我们手里。
                val bytes = withContext(Dispatchers.IO) { stream.body.readBytes() }
                if (bytes.isNotEmpty()) {
                    val span = putSpan(url, window.first, bytes, stream.response.headers, stream.response.mediaType)
                    Log.d(HTTP_LOG_TAG, "PUT start=${window.first} size=${bytes.size} me=$meTag")
                    served = responseFor(adjustedRequest, url, span, range)
                }
            }
            .onFailure { error ->
                Log.w(HTTP_LOG_TAG, "url=$url range=$rangeHeader error=${error.message}")
            }
        return served?.let { Try.success(it) } ?: result
    }

    private fun logResponse(url: String, start: Long, endInclusive: Long, response: HttpResponse) {
        Log.d(
            HTTP_LOG_TAG,
            "url=$url range=bytes=$start-$endInclusive status=${response.statusCode} " +
                "contentRange=${response.header("Content-Range").orEmpty()} " +
                "length=${response.contentLength ?: -1} type=${response.mediaType}"
        )
    }

    /** 解析 "bytes=X-" / "bytes=X-Y"；多样区间、后缀区间、没有区间都返回 null（照旧透传）。 */
    private fun parseSingleByteRange(value: String): ByteRange? {
        val spec = value.substringAfter('=', "").trim()
        if (spec.isEmpty() || spec.contains(',')) return null
        val dash = spec.indexOf('-')
        if (dash <= 0) return null
        val start = spec.substring(0, dash).trim().toLongOrNull() ?: return null
        val end = spec.substring(dash + 1).trim().toLongOrNull()
        return ByteRange(start, end)
    }

    /** 手里这段能不能用来回答：见 [ZIP_READ_GRANT_BYTES] 和 [entryRegionEnd] 的说明。 */
    private fun canAnswerFrom(url: String, span: Span, range: ByteRange): Boolean {
        val offset = range.start - span.start
        if (offset < 0 || offset >= span.bytes.size) return false
        val spanEndInclusive = span.start + span.bytes.size - 1
        if (range.endInclusive != null) {
            // 闭区间：整段都在手里才给。短给等于我们把内容截了，那种情况重新取更清楚。
            return range.endInclusive <= spanEndInclusive
        }
        val total = fileSizes[url] ?: return false
        if (spanEndInclusive >= total - 1) return true // 已经到文件真末尾，短就是真的短
        if (span.bytes.size - offset < ZIP_READ_GRANT_BYTES) return false
        val entry = entryCovering(url, range.start) ?: return true
        return spanEndInclusive >= minOf(entryRegionEnd(entry), total - 1)
    }

    /**
     * 这次该取哪一段：从请求的起点往后一整段（范围见 [SMALL_WINDOW_BYTES] / [LARGE_WINDOW_BYTES]）。
     * 返回 null 表示没法判断（长度未知）或太长（整本书那种），那就原样转发。
     */
    private fun fetchWindow(url: String, range: ByteRange): Pair<Long, Long>? {
        val total = fileSizes[url] ?: return null
        val entry = entryCovering(url, range.start)
        var end = if (range.endInclusive != null) {
            // 闭区间：对方明确要多少，取到「它要的末尾」和「所在条目的末尾」里大的那个就够了。
            maxOf(entry?.let { minOf(entryRegionEnd(it), total - 1) } ?: range.endInclusive, range.endInclusive)
        } else {
            readWindowEnd(url, range.start, entry)
        }
        if (range.endInclusive == null && total - range.start <= WHOLE_FILE_READ_MAX_BYTES) {
            // 它一次要到底（Readium 对 ≤5 MB 的书就是这么读的）：那就整段取回，一次顺序下载最省。
            end = total - 1
        }
        end = minOf(end, total - 1)
        if (end < range.start) return null
        if (end - range.start + 1 > MAX_SINGLE_FETCH_BYTES) return null
        return range.start to end
    }

    /** 往下接着读（开放区间）时该取到哪儿（含末字节）：所在条目的整段，再加上往后一档的预读。 */
    private fun readWindowEnd(url: String, start: Long, entry: ZipEntrySpan?): Long {
        val tier = if (entry != null && maxOf(entry.compSize, entry.uncompSize) >= BIG_ENTRY_BYTES) {
            LARGE_WINDOW_BYTES
        } else {
            SMALL_WINDOW_BYTES
        }
        val base = maxOf(
            entry?.let { entryRegionEnd(it) } ?: (start + FALLBACK_READ_AHEAD_BYTES - 1),
            start + tier - 1L
        )
        return minOf(base, (fileSizes[url] ?: Long.MAX_VALUE) - 1)
    }

    /**
     * 一个条目在文件里占的那段该到哪儿（含末字节）：既到它在文件里真正的末尾（下一条目的开头），
     * 也盖住读的人要的那一段——它从「本地头 + 26」开始要，长度按目录里较大的那个数算。
     */
    private fun entryRegionEnd(entry: ZipEntrySpan): Long =
        maxOf(
            entry.spanEnd - 1,
            entry.headerStart + ZIP_LOCAL_HEADER_FIELD_OFFSET +
                maxOf(entry.compSize, entry.uncompSize) + ZIP_READ_LENGTH_SLACK_BYTES
        )

    /** 把手里的字节按对方要的区间切一段出去。 */
    private fun responseFor(
        request: HttpRequest,
        url: String,
        span: Span,
        range: ByteRange
    ): HttpStreamResponse? {
        val offset = range.start - span.start
        if (offset < 0 || offset >= span.bytes.size) return null
        val wanted = range.endInclusive?.let { it - range.start + 1 } ?: Long.MAX_VALUE
        val length = minOf(wanted, span.bytes.size - offset)
        if (length <= 0L) return null
        val from = range.start
        val to = range.start + length - 1
        return HttpStreamResponse(
            response = HttpResponse(
                request = request,
                url = request.url,
                statusCode = HttpStatus(206),
                headers = describeWindow(span.headers, from, to, length, fileSizes[url]),
                mediaType = span.mediaType
            ),
            // 不用复制：按偏移和长度直接读那一段（旧写法一次会话里白拷过 70 MB）。
            body = ByteArrayInputStream(span.bytes, offset.toInt(), length.toInt())
        )
    }

    /**
     * 抄下无关的头（内容类型这些），把说长度和范围的两条换成这次真正给出去的字节。
     *
     * 头必须跟字节一致：照抄缓存里那份等于把别处的窗口安在这段字节上，读的人按头算就错位；
     * 反过来只按切片编 Content-Length 而字节不够，就是把内容截了——两种都会碎图。
     */
    private fun describeWindow(
        headers: Map<String, List<String>>,
        from: Long,
        to: Long,
        length: Long,
        total: Long?
    ): Map<String, List<String>> {
        val range = if (total != null) "bytes=$from-$to/$total" else "bytes=$from-$to/*"
        val copy = LinkedHashMap<String, List<String>>(headers.size + 2)
        headers.forEach { (name, values) ->
            if (!name.equals("Content-Range", ignoreCase = true) &&
                !name.equals("Content-Length", ignoreCase = true)
            ) {
                copy[name] = values
            }
        }
        copy["Content-Range"] = listOf(range)
        copy["Content-Length"] = listOf(length.toString())
        return copy
    }

    /** 最贴近的前驱：start ≤ 请求偏移的段里挑 start 最大的一条。 */
    private fun findSpan(url: String, start: Long): Span? = synchronized(spanCache) {
        val prefix = "$url@"
        // 先把键抄下来再取：accessOrder=true 的 map 里 get() 会改结构，边迭代边取会抛并发异常。
        // 用 get() 而不是只迭代：这样「最久没用」才是真的最久没用，而不是「最早放进」。
        spanCache.keys.filter { it.startsWith(prefix) }
            .mapNotNull { spanCache[it] }
            .filter { it.start <= start }
            .maxByOrNull { it.start }
    }

    private fun putSpan(
        url: String,
        start: Long,
        bytes: ByteArray,
        headers: Map<String, List<String>>,
        mediaType: MediaType?
    ): Span = synchronized(spanCache) {
        val key = "$url@$start"
        spanCache[key]?.let { cachedBytes -= it.bytes.size }
        val span = Span(start, bytes, headers, mediaType)
        spanCache[key] = span
        cachedBytes += bytes.size
        while (cachedBytes > SPAN_CACHE_LIMIT_BYTES) {
            val oldest = spanCache.entries.iterator()
            if (!oldest.hasNext()) break
            val eldest = oldest.next()
            oldest.remove()
            cachedBytes -= eldest.value.bytes.size
        }
        span
    }

    /** 偏移 X 落在哪个条目里；条目之间的缝隙、中央目录本身都不算。 */
    private fun entryCovering(url: String, start: Long): ZipEntrySpan? {
        val index = zipIndexes[url] ?: return null
        val entry = index.lastOrNull { it.headerStart <= start } ?: return null
        return if (start < entry.spanEnd) entry else null
    }

    private fun noteFileSize(url: String, response: HttpResponse) {
        val total = response.header("Content-Range")
            ?.substringAfter('/', "")
            ?.trim()
            ?.toLongOrNull()
            ?: response.contentLength
        if (total != null && total > 0L) fileSizes[url] = total
    }

    /**
     * 解析这本书的 zip 目录，每本书一次；解析不出来（不是 zip、目录坏了）就退回按长度盲取。
     *
     * 分两步取，都不大：先取末尾 [ZIP_EOCD_WINDOW_BYTES] 找目录记录（那里只有记录和注释），
     * 再按记录里的偏移和长度精确取中央目录。原先一次取末尾 4 MB 是想「连着目录一起拿回来」，
     * 结果是开一本书白流 3.9 MB（数学卷的目录本身只有 45 KB）。
     */
    private suspend fun ensureZipIndex(request: HttpRequest, url: String) {
        if (zipIndexes.containsKey(url) || url in zipIndexUnusable) return
        if (!zipIndexPending.add(url)) return
        try {
            val total = fileSizes[url] ?: return
            val tailStart = maxOf(0L, total - ZIP_EOCD_WINDOW_BYTES)
            val tail = fetchBytes(request, tailStart, total - 1)
            val directory = tail?.let { endOfCentralDirectory(it, tailStart, total) }
            if (directory == null) {
                zipIndexUnusable.add(url)
                Log.d(HTTP_LOG_TAG, "ZIP-INDEX-FAIL total=$total me=$meTag")
                return
            }
            val central = fetchBytes(request, directory.offset, directory.offset + directory.size - 1)
            val entries = central?.let { parseCentralDirectory(it, directory.offset) }
            if (entries == null) {
                zipIndexUnusable.add(url)
                Log.d(HTTP_LOG_TAG, "ZIP-INDEX-FAIL total=$total me=$meTag")
            } else {
                zipIndexes[url] = entries
                Log.d(
                    HTTP_LOG_TAG,
                    "ZIP-INDEX entries=${entries.size} cd=${directory.offset}+${directory.size} " +
                        "tail=${tailStart}..${total - 1} me=$meTag"
                )
            }
        } finally {
            zipIndexPending.remove(url)
        }
    }

    /** 自己去要一小段字节（只为读目录），拿回来读完关掉，不进缓存。 */
    private suspend fun fetchBytes(request: HttpRequest, start: Long, endInclusive: Long): ByteArray? {
        if (endInclusive < start) return null
        return try {
            val ranged = request.copy {
                setHeader("Range", "bytes=$start-$endInclusive")
            }
            var bytes: ByteArray? = null
            delegate.stream(ranged).onSuccess { stream ->
                bytes = withContext(Dispatchers.IO) { stream.body.readBytes() }
            }
            bytes
        } catch (_: Exception) {
            null
        }
    }

    /** 从末尾那段里找目录记录：EOCD 前面可能是一大段注释，找到签名还得用注释长度校验是真记录。 */
    private fun endOfCentralDirectory(tail: ByteArray, tailStart: Long, total: Long): ZipDirectory? {
        var eocd = tail.size - 22
        while (eocd >= 0) {
            if (readU32(tail, eocd) == ZIP_EOCD_SIGNATURE) {
                val commentLen = readU16(tail, eocd + 20)
                if (tailStart + eocd + 22 + commentLen == total) break
            }
            eocd--
        }
        if (eocd < 0) return null
        var cdSize = readU32(tail, eocd + 12)
        var cdOffset = readU32(tail, eocd + 16)
        if (cdSize == ZIP_UINT32_MAX || cdOffset == ZIP_UINT32_MAX || readU16(tail, eocd + 10) == 0xFFFF) {
            // zip64（条目超过 65535 个或文件超过 4 GB）：这里放的是占位值，真值在 zip64 记录里，
            // 它前面紧挨着 20 字节的定位器，同一个末尾窗口里就能找到。
            val locator = eocd - 20
            if (locator < 0 || readU32(tail, locator) != ZIP_EOCD64_LOCATOR_SIGNATURE) return null
            val eocd64 = (readU64(tail, locator + 8) - tailStart).toInt()
            if (eocd64 < 0 || eocd64 + 56 > tail.size || readU32(tail, eocd64) != ZIP_EOCD64_SIGNATURE) return null
            cdSize = readU64(tail, eocd64 + 40)
            cdOffset = readU64(tail, eocd64 + 48)
        }
        if (cdSize <= 0L || cdOffset < 0L || cdOffset >= total) return null
        return ZipDirectory(cdOffset, cdSize)
    }

    private fun parseCentralDirectory(central: ByteArray, cdOffset: Long): List<ZipEntrySpan>? {
        val parsed = mutableListOf<ZipEntrySpan>()
        var p = 0
        while (p + 46 <= central.size && readU32(central, p) == ZIP_CENTRAL_SIGNATURE) {
            val nameLen = readU16(central, p + 28)
            val extraLen = readU16(central, p + 30)
            val commentLen = readU16(central, p + 32)
            val compSize = readU32(central, p + 20)
            val uncompSize = readU32(central, p + 24)
            val localHeaderOffset = readU32(central, p + 42)
            // zip64 的条目偏移在 extra 字段里另放，这里没解；这种书退回按长度盲取，不会错。
            if (localHeaderOffset != ZIP_UINT32_MAX) {
                parsed.add(
                    ZipEntrySpan(
                        headerStart = localHeaderOffset,
                        // 先记成「按目录算出来的数据末尾」，排完序再用下一条目的真实起点夹它。
                        spanEnd = localHeaderOffset + 30L + nameLen + extraLen + compSize,
                        compSize = compSize,
                        uncompSize = uncompSize
                    )
                )
            }
            p += 46 + nameLen + extraLen + commentLen
        }
        if (parsed.isEmpty()) return null
        val ordered = parsed.sortedBy { it.headerStart }
        val spans = ArrayList<ZipEntrySpan>(ordered.size)
        for (at in ordered.indices) {
            val entry = ordered[at]
            val nextStart = if (at + 1 < ordered.size) ordered[at + 1].headerStart else cdOffset
            val end = maxOf(entry.spanEnd, nextStart)
            if (end > entry.headerStart) {
                spans.add(ZipEntrySpan(entry.headerStart, end, entry.compSize, entry.uncompSize))
            }
        }
        return spans.ifEmpty { null }
    }

    private fun readU16(bytes: ByteArray, offset: Int): Int {
        if (offset + 1 >= bytes.size) return 0
        return (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun readU32(bytes: ByteArray, offset: Int): Long {
        if (offset + 3 >= bytes.size) return -1L
        return (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)
    }

    private fun readU64(bytes: ByteArray, offset: Int): Long {
        if (offset + 7 >= bytes.size) return -1L
        var value = 0L
        for (i in 0 until 8) {
            value = value or ((bytes[offset + i].toLong() and 0xFF) shl (8 * i))
        }
        return value
    }
}

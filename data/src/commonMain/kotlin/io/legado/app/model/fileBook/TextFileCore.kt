package io.legado.app.model.fileBook

import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.TxtTocRule
import io.legado.app.exception.EmptyFileException
import io.legado.app.exception.RegexTimeoutException
import io.legado.app.help.DefaultDataShared
import io.legado.app.help.book.isLocalModified
import io.legado.app.help.coroutine.runBlockingInScope
import io.legado.app.utils.EncodingDetect
import io.legado.app.exception.NoStackTraceException
import io.legado.app.utils.InputStream
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.RuleRegexes
import io.legado.app.utils.StringUtils
import io.legado.app.utils.TextCharsetCodec
import io.legado.app.utils.Utf8BomUtils
import io.legado.app.utils.platformGcAndFinalize
import io.legado.app.utils.textCharsetCodec
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.min

/**
 * TXT 分章算法核心 (原 jvmAndAndroidMain TextFile 实例逻辑逐行下沉 commonMain, 全平台共用)。
 *
 * 等价改写仅限平台 API 置换 (算法/常量/流程零改动):
 * - java.util.regex.Pattern/Matcher (MULTILINE) → kotlin [Regex]/[MatchResult]
 *   (jvm 端 Regex 内部即 Pattern, 行为逐字节一致; PatternSyntaxException 改捕
 *   IllegalArgumentException, 其 jvm 实际类型仍为 PatternSyntaxException 子类关系覆盖)
 * - java.nio.charset.Charset → [TextCharsetCodec] (jvm actual 即 Charset.forName 直通)
 * - runBlocking → [runBlockingInScope] (jvm actual 即 runBlocking)
 * - System.gc()/runFinalization() → [platformGcAndFinalize] (jvm actual 逐句一致)
 * - InputStream.use → [useStream] (含 addSuppressed, 与 kotlin.io.use 语义一致)
 *
 * 单例缓存/@Synchronized 留在平台壳: jvmAndAndroid TextFile companion 原样,
 * nativeMain TextFile object 以 SynchronizedObject 锁同构实现。
 */
internal class TextFileCore(var book: Book) {

    @Suppress("ConstPropertyName")
    companion object {
        // 空白显式写 [AppPattern.spaceClassBody] (含 U+3000): 各端 `\s` 定义不同,
        // native stdlib 的 `\s` 不含 U+3000 全角空格
        private val padRegex = "^[\\n${AppPattern.spaceClassBody}]+".toRegex()
        private const val txtBufferSize = 8 * 1024 * 1024

        /** TXT 目录规则的单次匹配上限 (毫秒), 与替换规则默认超时同口径。 */
        private const val TOC_RULE_TIMEOUT = 3000L
    }

    private val blank: Byte = 0x0a

    //默认从文件中获取数据的长度
    private val bufferSize = 512000

    //没有标题的时候，每个章节的最大长度
    private val maxLengthWithNoToc = 10 * 1024

    //使用正则划分目录，每个章节的最大允许长度
    private val maxLengthWithToc = 102400

    private var charset: TextCharsetCodec = txtCharsetCodec(book.charset)

    /**
     * TXT 分章场景的字符集获取: 门面"不支持"异常统一补 TXT 转码指引
     * (门面消息本身不含使用场景, TXT/网络/导出共用同一门面)。
     */
    private fun txtCharsetCodec(name: String?): TextCharsetCodec =
        try {
            textCharsetCodec(name ?: "UTF-8")
        } catch (e: NoStackTraceException) {
            throw NoStackTraceException("${e.message}, 请先将文件转码为 UTF-8 或更换支持的编码")
        }

    private var txtBuffer: ByteArray? = null
    private var bufferStart = -1L
    private var bufferEnd = -1L

    /**
     * 获取目录
     */
    fun getChapterList(charsetOverride: String? = null): ArrayList<BookChapter> {
        val modified = book.isLocalModified()
        if (charsetOverride != null) book.charset = charsetOverride
        if (book.charset.isNullOrBlank() || book.tocUrl.isBlank() || modified) {
            FileBookProviders.get().getBookInputStream(book).useStream { bis ->
                val buffer = ByteArray(bufferSize)
                val length = bis.read(buffer)
                if (length == -1) throw EmptyFileException("Unexpected Empty Txt File")
                if (book.charset.isNullOrBlank() || (modified && charsetOverride == null)) {
                    val sample = buffer.copyOf(length)
                    book.charset = EncodingDetect.getEncode(
                        if (length == buffer.size) completeTxtEncodingSample(sample) else sample
                    )
                }
                charset = txtCharsetCodec(book.charset)
                if (book.tocUrl.isBlank() || modified) {
                    val blockContent = charset.decode(buffer, 0, length)
                    book.tocUrl = getTocRule(blockContent) ?: ""
                }
            }
        } else {
            // 同一书址可复用解析器，用户指定的编码随本次重分章生效。
            charset = txtCharsetCodec(book.charset)
        }
        val (toc, wordCount) = analyze(book.tocUrl)
        book.wordCount = StringUtils.wordCountFormat(wordCount)
        toc.forEachIndexed { index, bookChapter ->
            bookChapter.index = index
            bookChapter.bookUrl = book.bookUrl
            bookChapter.url = MD5Utils.md5Encode16(book.originName + index + bookChapter.title)
        }
        return toc
    }

    fun getContent(chapter: BookChapter): String {
        val start = chapter.start!!
        val end = chapter.end!!
        if (txtBuffer == null || start > bufferEnd || end < bufferStart) {
            FileBookProviders.get().getBookInputStream(book).useStream { bis ->
                bufferStart = txtBufferSize * (start / txtBufferSize)
                txtBuffer = ByteArray(min(txtBufferSize, bis.available() - bufferStart.toInt()))
                bufferEnd = bufferStart + txtBuffer!!.size
                bis.skip(bufferStart)
                bis.read(txtBuffer!!)
            }
        }

        val count = (end - start).toInt()
        val buffer = ByteArray(count)

        @Suppress("ConvertTwoComparisonsToRangeCheck")
        if (start < bufferEnd && end > bufferEnd || start < bufferStart && end > bufferStart) {
            /** 章节内容在缓冲区交界处 */
            FileBookProviders.get().getBookInputStream(book).useStream { bis ->
                bis.skip(start)
                bis.read(buffer)
            }
        } else {
            /** 章节内容在缓冲区内 */
            txtBuffer!!.copyInto(
                buffer,
                0,
                (start - bufferStart).toInt(),
                (end - bufferStart).toInt()
            )
        }

        return charset.decode(buffer)
            .substringAfter(chapter.title)
            .replace(padRegex, "　　")
    }

    /**
     * 按规则解析目录。
     *
     * [pattern] 为模式串而非已编译 [Regex]: native 端 `kotlin.text.Regex` 的编译与匹配都递归
     * (编译无栈保护、匹配按迭代次数递归), 病态目录规则可把线程栈写穿闪退且无法中止,
     * 故编译与匹配一律交给 [RuleRegexes] 的平台实现。
     */
    private fun analyze(pattern: String?): Pair<ArrayList<BookChapter>, Int> {
        if (pattern.isNullOrEmpty()) {
            return analyze()
        }
        val toc = arrayListOf<BookChapter>()
        var bookWordCount = 0
        FileBookProviders.get().getBookInputStream(book).useStream { bis ->
            var blockContent: String
            //加载章节
            var curOffset: Long = 0
            //读取的长度
            var length: Int
            var lastChapterWordCount = 0
            val buffer = ByteArray(bufferSize)
            var bufferStart = 3
            bis.read(buffer, 0, 3)
            if (Utf8BomUtils.hasBom(buffer)) {
                bufferStart = 0
                curOffset = 3
            }
            //获取文件中的数据到buffer，直到没有数据为止
            while (bis.read(
                    buffer, bufferStart, bufferSize - bufferStart
                ).also { length = it } > 0
            ) {
                var end = bufferStart + length
                if (end == bufferSize) {
                    for (i in bufferStart + length - 1 downTo 0) {
                        if (buffer[i] == blank) {
                            end = i
                            break
                        }
                    }
                }
                //将数据转换成String, 不能超过length
                blockContent = charset.decode(buffer, 0, end)
                buffer.copyInto(buffer, 0, end, bufferStart + length)
                bufferStart = bufferStart + length - end
                length = end
                //当前Block下使过的String的指针
                var seekPos = 0
                //进行正则匹配: 经 [RuleRegexes] (带时间上限) —— 模式串是用户配置的目录规则,
                //native 端 `kotlin.text.Regex` 的匹配按迭代次数递归, 病态规则可把线程栈写穿闪退。
                //超时按“本块无匹配”处理 (匹配已中止, 取不到结果); 其余异常向上抛, 不静默降级
                val matches = try {
                    RuleRegexes.get().findAll(blockContent, pattern, multiline = true, timeout = TOC_RULE_TIMEOUT)
                } catch (_: RegexTimeoutException) {
                    emptyList()
                }
                for (matcher in matches) { //获取匹配到的字符在字符串中的起始位置
                    val chapterStart = matcher.range.first
                    //获取章节内容
                    val chapterContent = blockContent.substring(seekPos, chapterStart)
                    val chapterLength = charset.encode(chapterContent).size.toLong()
                    val lastStart = toc.lastOrNull()?.start ?: curOffset
                    if (book.config.splitLongChapter && curOffset + chapterLength - lastStart > maxLengthWithToc) {
                        toc.lastOrNull()?.let {
                            it.end = it.start
                            it.tag = null
                        }
                        //章节字数太多进行拆分
                        val lastTitle = toc.lastOrNull()?.title
                        val lastTitleLength = lastTitle?.let { charset.encode(it).size } ?: 0
                        val (chapters, wordCount) = analyze(
                            lastStart + lastTitleLength, curOffset + chapterLength
                        )
                        lastTitle?.let {
                            chapters.forEachIndexed { index, bookChapter ->
                                bookChapter.title = "$lastTitle(${index + 1})"
                            }
                        }
                        toc.addAll(chapters)
                        bookWordCount += wordCount
                        //创建当前章节
                        val curChapter = BookChapter()
                        curChapter.title = matcher.value(blockContent)
                        curChapter.start = curOffset + chapterLength
                        curChapter.end = curChapter.start
                        toc.add(curChapter)
                        lastChapterWordCount = 0
                    } else if (seekPos == 0 && chapterStart != 0) {
                        /**
                         * 如果 seekPos == 0 && chapterStart != 0 表示当前block处前面有一段内容
                         * 第一种情况一定是序章 第二种情况是上一个章节的内容
                         */
                        if (toc.isEmpty()) { //如果当前没有章节，那么就是序章
                            //加入简介
                            if (chapterContent.isNotBlank()) {
                                val qyChapter = BookChapter()
                                qyChapter.title = "前言"
                                qyChapter.start = curOffset
                                qyChapter.end = curOffset + chapterLength
                                qyChapter.wordCount =
                                    StringUtils.wordCountFormat(chapterContent.length)
                                toc.add(qyChapter)
                                book.intro = if (chapterContent.length <= 500) {
                                    chapterContent
                                } else {
                                    chapterContent.take(500)
                                }
                            }
                            //创建当前章节
                            val curChapter = BookChapter()
                            curChapter.title = matcher.value(blockContent)
                            curChapter.start = curOffset + chapterLength
                            curChapter.end = curChapter.start
                            toc.add(curChapter)
                        } else { //否则就block分割之后，上一个章节的剩余内容
                            //获取上一章节
                            val lastChapter = toc.last()
                            lastChapter.isVolume =
                                chapterContent.substringAfter(lastChapter.title).isBlank()
                            //将当前段落添加上一章去
                            lastChapter.end = lastChapter.end!! + chapterLength
                            lastChapterWordCount += chapterContent.length
                            lastChapter.wordCount =
                                StringUtils.wordCountFormat(lastChapterWordCount)
                            //创建当前章节
                            val curChapter = BookChapter()
                            curChapter.title = matcher.value(blockContent)
                            curChapter.start = lastChapter.end
                            curChapter.end = curChapter.start
                            toc.add(curChapter)
                        }
                        bookWordCount += chapterContent.length
                        lastChapterWordCount = 0
                    } else {
                        if (toc.isNotEmpty()) { //获取章节内容
                            //获取上一章节
                            val lastChapter = toc.last()
                            lastChapter.isVolume =
                                chapterContent.substringAfter(lastChapter.title).isBlank()
                            lastChapter.end =
                                lastChapter.start!! + chapterLength
                            lastChapter.wordCount =
                                StringUtils.wordCountFormat(chapterContent.length)
                            //创建当前章节
                            val curChapter = BookChapter()
                            curChapter.title = matcher.value(blockContent)
                            curChapter.start = lastChapter.end
                            curChapter.end = curChapter.start
                            toc.add(curChapter)
                        } else { //如果章节不存在则创建章节
                            val curChapter = BookChapter()
                            curChapter.title = matcher.value(blockContent)
                            curChapter.start = curOffset
                            curChapter.end = curOffset
                            curChapter.wordCount =
                                StringUtils.wordCountFormat(chapterContent.length)
                            toc.add(curChapter)
                        }
                        bookWordCount += chapterContent.length
                        lastChapterWordCount = 0
                    }
                    //设置指针偏移
                    seekPos += chapterContent.length
                }
                val wordCount = blockContent.length - seekPos
                bookWordCount += wordCount
                lastChapterWordCount += wordCount
                //block的偏移点
                curOffset += length.toLong()
                //设置上一章的结尾
                toc.lastOrNull()?.let {
                    it.end = curOffset
                    it.wordCount = StringUtils.wordCountFormat(lastChapterWordCount)
                }
            }
            toc.lastOrNull()?.let { chapter ->
                //章节字数太多进行拆分
                if (book.config.splitLongChapter && chapter.end!! - chapter.start!! > maxLengthWithToc) {
                    val end = chapter.end!!
                    chapter.end = chapter.start
                    chapter.tag = null
                    val lastTitle = chapter.title
                    val lastTitleLength = charset.encode(lastTitle).size
                    val (chapters, _) = analyze(
                        chapter.start!! + lastTitleLength, end
                    )
                    chapters.forEachIndexed { index, bookChapter ->
                        bookChapter.title = "$lastTitle(${index + 1})"
                    }
                    toc.addAll(chapters)
                }
            }
        }
        platformGcAndFinalize()
        return toc to bookWordCount
    }

    /**
     * 无规则拆分目录
     */
    private fun analyze(
        fileStart: Long = 0L, fileEnd: Long = Long.MAX_VALUE
    ): Pair<ArrayList<BookChapter>, Int> {
        val toc = arrayListOf<BookChapter>()
        var bookWordCount = 0
        FileBookProviders.get().getBookInputStream(book).useStream { bis ->
            //block的个数
            var blockPos = 0
            //加载章节
            var curOffset: Long = 0
            var chapterPos = 0
            //读取的长度
            var length = 0
            var lastChapterWordCount = 0
            val buffer = ByteArray(bufferSize)
            var bufferStart = 3
            if (fileStart == 0L) {
                bis.read(buffer, 0, 3)
                if (Utf8BomUtils.hasBom(buffer)) {
                    bufferStart = 0
                    curOffset = 3
                }
            } else {
                bis.skip(fileStart)
                curOffset = fileStart
                bufferStart = 0
            }
            //获取文件中的数据到buffer，直到没有数据为止
            while (fileEnd - curOffset - bufferStart > 0 && bis.read(
                    buffer, bufferStart, min(
                        (bufferSize - bufferStart).toLong(), fileEnd - curOffset - bufferStart
                    ).toInt()
                ).also { length = it } > 0
            ) {
                blockPos++
                //章节在buffer的偏移量
                var chapterOffset = 0
                //当前剩余可分配的长度
                length += bufferStart
                var strLength = length
                //分章的位置
                chapterPos = 0
                while (strLength > 0) {
                    chapterPos++
                    //是否长度超过一章
                    if (strLength > maxLengthWithNoToc) { //在buffer中一章的终止点
                        var end = length
                        //寻找换行符作为终止点
                        for (i in chapterOffset + maxLengthWithNoToc until length) {
                            if (buffer[i] == blank) {
                                end = i
                                break
                            }
                        }
                        val content = charset.decode(buffer, chapterOffset, end - chapterOffset)
                        bookWordCount += content.length
                        lastChapterWordCount = content.length
                        val chapter = BookChapter()
                        chapter.title = "第${blockPos}章($chapterPos)"
                        chapter.start = toc.lastOrNull()?.end ?: curOffset
                        chapter.end = chapter.start!! + end - chapterOffset
                        chapter.wordCount = StringUtils.wordCountFormat(content.length)
                        toc.add(chapter)
                        //减去已经被分配的长度
                        strLength -= (end - chapterOffset)
                        //设置偏移的位置
                        chapterOffset = end
                    } else {
                        buffer.copyInto(buffer, 0, length - strLength, length)
                        length -= strLength
                        bufferStart = strLength
                        strLength = 0
                    }
                }
                //block的偏移点
                curOffset += length.toLong()
            }
            //设置结尾章节
            val content = charset.decode(buffer, 0, bufferStart)
            bookWordCount += content.length
            if (bufferStart > 100 || toc.isEmpty()) {
                val chapter = BookChapter()
                chapter.title = "第${blockPos}章(${chapterPos})"
                chapter.start = toc.lastOrNull()?.end ?: curOffset
                chapter.end = chapter.start!! + bufferStart
                chapter.wordCount = StringUtils.wordCountFormat(content.length)
                toc.add(chapter)
            } else {
                val wordCount = lastChapterWordCount + content.length
                toc.lastOrNull()?.let {
                    it.end = it.end!! + bufferStart
                    it.wordCount = StringUtils.wordCountFormat(wordCount)
                }
            }
        }
        return toc to bookWordCount
    }

    /**
     * 获取合适的目录规则 (返回模式串)。
     */
    private fun getTocRule(content: String): String? {
        val rules = getTocRules().reversed()
        var maxNum = 1
        var tocPattern: String? = null
        for (tocRule in rules) {
            // 编译校验经 [RuleRegexes] (平台实现): native 端 `Regex(pattern)` 编译是递归下降
            // 且无栈保护, 畸形规则会直接爆栈闪退
            val error = RuleRegexes.get().validate(tocRule.rule, multiline = true)
            if (error != null) {
                AppLog.put("TXT目录规则正则语法错误:${tocRule.name}\n$error", null)
                continue
            }
            val pattern = tocRule.rule
            var start = 0
            var num = 0
            // 试算也经 [RuleRegexes] (带时间上限): 候选规则要扫整块内容, 病态规则在 native 端会爆栈。
            // 超时则跳过该候选规则 (匹配已中止, 无法统计命中数); 其余异常向上抛
            val trial = try {
                RuleRegexes.get().findAll(content, pattern, multiline = true, timeout = TOC_RULE_TIMEOUT)
            } catch (_: RegexTimeoutException) {
                AppLog.put("TXT目录规则匹配超时:${tocRule.name}", null)
                continue
            }
            for (matcher in trial) {
                if (start == 0 || matcher.range.first - start > 1000) {
                    num++
                    start = matcher.range.last + 1
                }
            }
            if (num >= maxNum) {
                maxNum = num
                tocPattern = pattern
            }
        }
        return tocPattern
    }

    /**
     * 获取启用的目录规则
     */
    private fun getTocRules(): List<TxtTocRule> {
        // Room KMP: DAO 已 suspend, 而调用链通向非 suspend 的 getChapterList, 经 runBlockingInScope 桥接
        var rules = runBlockingInScope(EmptyCoroutineContext) {
            AppDbProviders.get().txtTocRuleDao.enabled()
        }
        if (runBlockingInScope(EmptyCoroutineContext) { AppDbProviders.get().txtTocRuleDao.count() } == 0) {
            rules = DefaultDataShared.txtTocRules.apply {
                runBlockingInScope(EmptyCoroutineContext) {
                    AppDbProviders.get().txtTocRuleDao.insert(*this@apply.toTypedArray())
                }
            }.filter {
                it.enable
            }
        }
        return rules
    }

}

/** The fixed-size detection block may end inside a UTF-8 character. */
internal fun completeTxtEncodingSample(bytes: ByteArray): ByteArray {
    try {
        bytes.decodeToString(throwOnInvalidSequence = true)
        return bytes
    } catch (_: CharacterCodingException) {
        for (trim in 1..3) {
            if (bytes.size <= trim) break
            try {
                bytes.decodeToString(endIndex = bytes.size - trim, throwOnInvalidSequence = true)
                return bytes.copyOf(bytes.size - trim)
            } catch (_: CharacterCodingException) {
                // Only a valid UTF-8 prefix is trimmed; other encodings stay intact.
            }
        }
        return bytes
    }
}

/** 等价 kotlin.io.use (expect InputStream 未实现 Closeable): 异常路径 close 失败挂 suppressed。 */
private inline fun <R> InputStream.useStream(block: (InputStream) -> R): R {
    try {
        val result = block(this)
        close()
        return result
    } catch (e: Throwable) {
        try {
            close()
        } catch (closeException: Throwable) {
            e.addSuppressed(closeException)
        }
        throw e
    }
}

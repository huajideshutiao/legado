package io.legado.app.model.webBook

import io.legado.app.constant.AppConst
import io.legado.app.constant.AppPattern
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.rule.ContentRule
import io.legado.app.exception.ContentEmptyException
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.BookHelpShared
import io.legado.app.help.book.isAudio
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.book.isRss
import io.legado.app.help.book.isVideo
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.i18n.AppStringKey
import io.legado.app.help.i18n.appString
import io.legado.app.help.source.SourceDebugLoggers
import io.legado.app.model.analyzeRule.AnalyzeRuleFactories
import io.legado.app.model.analyzeRule.AnalyzeUrlFactories
import io.legado.app.utils.HtmlFormatter
import io.legado.app.utils.MixedContentCodec
import io.legado.app.utils.NetworkUtils
import io.legado.app.utils.mapAsync
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flow

/**
 * 获取正文
 *
 * 从 app 下沉到 shared jvmAndAndroidMain, 现下沉到 commonMain。
 * - appDb → AppDbProviders.get() provider 间接
 * - 标题与正文由 BookHelpShared 在同一书址锁内核验后保存
 * - AppConfig.threadCount → AppConfigProviders.get().threadCount
 * - AnalyzeRule → AnalyzeRuleFactories.create (各端注册工厂返回平台子类补全 JsExtensions 面, 未注册端裸 AnalyzeRuleCore)
 * - AnalyzeUrl → AnalyzeUrlCore (app 端 AnalyzeUrl 继承 AnalyzeUrlCore, 调用方传 AnalyzeUrl 实例向上转型)
 * - Debug.log(key, msg, state) → SourceDebugLoggers.log(key, msg, state)
 * - mapAsync 扩展已下沉到 shared FlowExtensionsShared.kt, 包名不变
 * - isVideo/isAudio/isRss 扩展已下沉到 shared BookExtensionsShared.kt, 包名不变
 *
 * 包名保持 io.legado.app.model.webBook, app 端调用方 import 零改动。
 */
object BookContent {

    @Throws(Exception::class)
    suspend fun analyzeContent(
        bookSource: BookSource,
        book: Book,
        bookChapter: BookChapter,
        baseUrl: String,
        redirectUrl: String,
        body: String?,
        nextChapterUrl: String?,
        needSave: Boolean = true,
        saveTitleOnly: Boolean = false,
    ): String {
        body ?: throw NoStackTraceException(
            appString(AppStringKey.error_get_web_content, baseUrl)
        )
        SourceDebugLoggers.log(bookSource.bookSourceUrl, "≡获取成功:${baseUrl}")
        SourceDebugLoggers.log(bookSource.bookSourceUrl, body, state = 40, showTime = false)
        val originalTitle = bookChapter.title
        val mNextChapterUrl = if (nextChapterUrl.isNullOrEmpty() && !book.isNotShelf) {
            AppDbProviders.get().bookChapterDao.getShelfChapters(
                book.bookUrl, book.origin, bookChapter.index + 1, bookChapter.index + 1,
            ).firstOrNull()?.url
        } else {
            nextChapterUrl
        }
        val contentList = arrayListOf<String>()
        val nextUrlList = arrayListOf(redirectUrl)
        val contentRule = bookSource.contentRule
        val analyzeRule = AnalyzeRuleFactories.create(book, bookSource)
        analyzeRule.setContent(body, baseUrl)
        analyzeRule.setRedirectUrl(redirectUrl)
        analyzeRule.coroutineContext = currentCoroutineContext()
        analyzeRule.chapter = bookChapter
        analyzeRule.nextChapterUrl = mNextChapterUrl
        currentCoroutineContext().ensureActive()
        val titleRule = contentRule.title
        val parsedTitle = if (titleRule.isNullOrBlank()) {
            null
        } else try {
            analyzeRule.getString(titleRule)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SourceDebugLoggers.log(bookSource.bookSourceUrl, "获取标题出错, ${e.message}")
            null
        }
        val workingChapter = parsedTitle?.takeIf { it.isNotBlank() && it != originalTitle }
            ?.let { bookChapter.copy(title = it) }
            ?: bookChapter
        if (workingChapter !== bookChapter) analyzeRule.chapter = workingChapter
        var contentData = analyzeContent(
            book, baseUrl, body, contentRule, workingChapter, bookSource, mNextChapterUrl
        )
        contentList.add(contentData.first)
        if (contentData.second.isNotEmpty() && mNextChapterUrl == null && workingChapter.index < book.totalChapterNum - 1) throw Exception(
            "未传入下一章节URL"
        )

        if (contentData.second.size == 1) {
            var nextUrl = contentData.second[0]
            while (nextUrl.isNotEmpty() && !nextUrlList.contains(nextUrl)) {
                if (!mNextChapterUrl.isNullOrEmpty() && NetworkUtils.getAbsoluteURL(
                        redirectUrl, nextUrl
                    ) == NetworkUtils.getAbsoluteURL(redirectUrl, mNextChapterUrl)
                ) break
                nextUrlList.add(nextUrl)
                currentCoroutineContext().ensureActive()
                val analyzeUrl = AnalyzeUrlFactories.create(
                    rawUrl = nextUrl,
                    source = bookSource,
                    ruleData = book,
                    coroutineContext = currentCoroutineContext()
                )
                val res = analyzeUrl.getStrResponseAwait() //控制并发访问
                res.body?.let { nextBody ->
                    contentData = analyzeContent(
                        book,
                        nextUrl,
                        nextBody,
                        contentRule,
                        workingChapter,
                        bookSource,
                        mNextChapterUrl,
                        printLog = false
                    )
                    nextUrl = if (contentData.second.isNotEmpty()) contentData.second[0] else ""
                    contentList.add(contentData.first)
                    SourceDebugLoggers.log(bookSource.bookSourceUrl, "第${contentList.size}页完成")
                }
            }
            SourceDebugLoggers.log(bookSource.bookSourceUrl, "◇本章总页数:${nextUrlList.size}")
        } else if (contentData.second.size > 1) {
            SourceDebugLoggers.log(bookSource.bookSourceUrl, "◇并发解析正文,总页数:${contentData.second.size}")
            flow {
                for (urlStr in contentData.second) {
                    emit(urlStr)
                }
            }.mapAsync(minOf(AppConfigProviders.get().threadCount, AppConst.MAX_THREAD)) { urlStr ->
                val analyzeUrl = AnalyzeUrlFactories.create(
                    rawUrl = urlStr,
                    source = bookSource,
                    ruleData = book,
                    coroutineContext = currentCoroutineContext()
                )
                val res = analyzeUrl.getStrResponseAwait() //控制并发访问
                analyzeContent(
                    book,
                    urlStr,
                    res.body!!,
                    contentRule,
                    workingChapter,
                    bookSource,
                    mNextChapterUrl,
                    getNextPageUrl = false,
                    printLog = false
                ).first
            }.collect {
                currentCoroutineContext().ensureActive()
                contentList.add(it)
            }
        }
        var contentStr = contentList.joinToString("\n")
        val keepImg = !book.isVideo && !book.isAudio && !book.isRss
        if (keepImg) contentStr = HtmlFormatter.formatKeepImg(contentStr, redirectUrl)
        //全文替换
        val replaceRegex = contentRule.replaceRegex
        if (!replaceRegex.isNullOrEmpty()) {
            contentStr = contentStr.split(AppPattern.LFRegex).joinToString("\n") { it.trim() }
            contentStr = if (keepImg) {
                analyzeRule.getString(
                    analyzeRule.splitSourceRuleCacheString(replaceRegex),
                    contentStr,
                    unescape = false
                )
            } else {
                analyzeRule.getString(replaceRegex, contentStr)
            }
            contentStr = contentStr.split(AppPattern.LFRegex).joinToString("\n") { "　　$it" }
        }
        if (keepImg) contentStr = MixedContentCodec.canonicalize(contentStr)
        SourceDebugLoggers.log(bookSource.bookSourceUrl, "┌获取章节名称")
        SourceDebugLoggers.log(bookSource.bookSourceUrl, "└${workingChapter.title}")
        SourceDebugLoggers.log(bookSource.bookSourceUrl, "┌获取正文内容")
        SourceDebugLoggers.log(bookSource.bookSourceUrl, "└\n$contentStr")
        if (!workingChapter.isVolume && contentStr.isBlank()) {
            throw ContentEmptyException("内容为空")
        }
        currentCoroutineContext().ensureActive()
        if (needSave || saveTitleOnly) {
            BookHelpShared.saveContentIfCurrentSource(
                bookSource, book, workingChapter, contentStr, originalTitle, needSave,
            )
        }
        if (workingChapter !== bookChapter) {
            bookChapter.title = workingChapter.title
            bookChapter.titleMD5 = null
            if (bookChapter.variable != workingChapter.variable) {
                bookChapter.variableMap.clear()
                bookChapter.variableMap.putAll(workingChapter.variableMap)
                bookChapter.variable = workingChapter.variable
            }
        }
        return contentStr
    }

    @Throws(Exception::class)
    private suspend fun analyzeContent(
        book: Book,
        baseUrl: String,
        body: String,
        contentRule: ContentRule,
        chapter: BookChapter,
        bookSource: BookSource,
        nextChapterUrl: String?,
        getNextPageUrl: Boolean = true,
        printLog: Boolean = true
    ): Pair<String, List<String>> {
        val analyzeRule = AnalyzeRuleFactories.create(book, bookSource)
        analyzeRule.setContent(body, baseUrl)
        analyzeRule.coroutineContext = currentCoroutineContext()
        analyzeRule.nextChapterUrl = nextChapterUrl
        val nextUrlList = arrayListOf<String>()
        analyzeRule.chapter = chapter
        //获取正文
        val content = analyzeRule.getString(contentRule.content, unescape = false)
        //获取下一页链接
        if (getNextPageUrl) {
            val nextUrlRule = contentRule.nextContentUrl
            if (!nextUrlRule.isNullOrEmpty()) {
                SourceDebugLoggers.log(bookSource.bookSourceUrl, "┌获取正文下一页链接", printLog)
                analyzeRule.getStringList(nextUrlRule, isUrl = true)?.let {
                    nextUrlList.addAll(it)
                }
                SourceDebugLoggers.log(bookSource.bookSourceUrl, "└" + nextUrlList.joinToString("，"), printLog)
            }
        }
        return Pair(content, nextUrlList)
    }
}

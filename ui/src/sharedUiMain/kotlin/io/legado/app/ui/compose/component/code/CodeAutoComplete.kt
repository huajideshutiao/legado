package io.legado.app.ui.compose.component.code

import androidx.compose.ui.text.TextRange

/**
 * 轻量自动补全 (对齐 app 端 `ui/widget/code/AutoCompleteAdapter` + `KeywordTokenizer`):
 * 词表/fuzzy 匹配/词边界 token 识别/插入逻辑均为纯函数, 不依赖 View。
 * 集成在 [CodeTextField] 内: 聚焦输入时按光标处 token 弹候选, 点击插入。
 */

/** 补全候选: [insert] 为插入文本, [label] 为列表展示文本 (方法候选展示带参数名的签名) */
internal data class CodeCompletion(val insert: String, val label: String = insert) {
    /** 方法/属性名: 用于输入完全等于方法名时隐藏候选 */
    val name: String get() = insert.substringBefore('(')
}

private fun api(name: String, params: String = "", insert: String = "$name()") =
    CodeCompletion(insert, "$name($params)")

private fun prop(name: String) = CodeCompletion(name)

/** JsExtensionsCommon 全部公开方法 */
private val CommonMethods: List<CodeCompletion> = listOf(
    api("strToBytes", "str: String, charset: String?"),
    api("bytesToStr", "bytes: ByteArray, charset: String?"),
    api("base64Decode", "str: String?, charset|flags: Any?"),
    api("base64DecodeToByteArray", "str: String?, flags: Int?"),
    api("base64Encode", "str: String, flags: Int?"),
    api("hexDecodeToByteArray", "hex: String"),
    api("hexDecodeToString", "hex: String"),
    api("hexEncodeToString", "utf8: String"),
    api("timeFormatUTC", "time: Long, format: String, sh: Int"),
    api("timeFormat", "time: Long"),
    api("encodeURI", "str: String, enc: String?"),
    api("htmlFormat", "str: String"),
    api("toURL", "url: String, baseUrl: String?"),
    api("randomUUID"),
    api("t2s", "text: String"),
    api("s2t", "text: String"),
    api("toNumChapter", "s: String?"),
    api("getSource"),
    api("md5Encode", "str: String"),
    api("md5Encode16", "str: String"),
    api("digestHex", "data: String|ByteArray, algorithm: String"),
    api("digestBase64Str", "data: String, algorithm: String"),
    api("HMacHex", "data: String, algorithm: String, key: String"),
    api("HMacBase64", "data: String, algorithm: String, key: String"),
    api("createSymmetricCrypto", "transformation: String, key: ByteArray|String, iv: ByteArray|String?"),
    api("createAsymmetricCrypto", "transformation: String"),
    api("createSign", "algorithm: String"),
    api("webView", "html: String?, url: String?, js: String?, delayTime: Long?"),
    api("webViewGetSource", "html: String?, url: String?, js: String?, sourceRegex: String, delayTime: Long?"),
    api("webViewGetOverrideUrl", "html: String?, url: String?, js: String?, overrideUrlRegex: String, delayTime: Long?"),
    api("ajax", "url: Any"),
    api("ajaxAll", "urlList: Array<String>"),
    api("strResponse", "url: String, body: String?"),
    api("connect", "urlStr: String, header: String?"),
    api("get", "urlStr: String, headers: Map<String, String>"),
    api("head", "urlStr: String, headers: Map<String, String>"),
    api("post", "urlStr: String, body: String|ByteArray, headers: Map<String, String>"),
    api("refreshUi", "target: String"),
    api("log", "msg: Any?"),
    api("logType", "any: Any?"),
    api("androidId"),
    api("toast", "msg: Any?"),
    api("longToast", "msg: Any?"),
    api("copy", "text: Any?"),
    api("getWebViewUA"),
    api("openUrl", "url: String, mimeType: String?"),
    api("openVideoPlayer", "url: String, title: String, isFloat: Boolean?"),
    api("queryBase64TTF", "data: String?"),
    api("queryTTF", "data: Any?, useCache: Boolean?"),
    api("replaceFont", "text: String, errorQueryTTF: QueryTTF?, correctQueryTTF: QueryTTF?, filter: Boolean?"),
    api("getCookie", "tag: String, key: String?"),
    api("getZipStringContent", "url: String, path: String, charsetName: String?"),
    api("getZipByteArrayContent", "url: String, path: String"),
    api("decompressBytes", "data: Any?, format: String"),
    api("decompressString", "data: Any?, format: String, charsetName: String?"),
    api("startBrowser", "url: String, title: String, asBottomSheet: Boolean?"),
    api("startBrowserAwait", "url: String, title: String, refetchAfterSuccess: Boolean?"),
    api("getVerificationCode", "imageUrl: String"),
    api("getFile", "path: String"),
    api("readFile", "path: String"),
    api("readTxtFile", "path: String, charsetName: String?"),
    api("deleteFile", "path: String"),
    api("unzipFile", "zipPath: String"),
    api("unArchiveFile", "zipPath: String"),
    api("getTxtInFolder", "path: String"),
    api("downloadFile", "url: String"),
    api("cacheFile", "urlStr: String, saveTime: Int?"),
    api("importScript", "path: String"),
)

/** AnalyzeRuleCore 公开 JS 方法 */
private val RuleMethods: List<CodeCompletion> = listOf(
    api("setContent", "content: Any?, baseUrl: String?"),
    api("setBaseUrl", "baseUrl: String?"),
    api("setRedirectUrl", "url: String"),
    api("getString", "ruleStr: String?, mContent: Any?, isUrl: Boolean?"),
    api("getStringList", "rule: String?, mContent: Any?, isUrl: Boolean?"),
    api("getElement", "ruleStr: String"),
    api("getElements", "ruleStr: String"),
    api("splitSourceRule", "ruleStr: String?, allInOne: Boolean?"),
    api("put", "key: String, value: String"),
    api("get", "key: String"),
    api("refreshTocUrl"),
)

/** AnalyzeUrlCore 公开 JS 方法 */
private val UrlMethods: List<CodeCompletion> = listOf(
    api("initUrl"),
    api("getHeaderMap"),
    api("getStrResponse", "jsStr: String?, sourceRegex: String?, allowWebView: Boolean?"),
    api("getResponse"),
)

/** RSS 拦截 JS 专属方法 (RssJsApi) */
private val RssMethods: List<CodeCompletion> = listOf(
    api("searchBook", "key: String"),
    api("addBook", "bookUrl: String"),
)

/** BaseSource 公开 JS 方法 */
private val SourceMethods: List<CodeCompletion> = listOf(
    api("getKey"),
    api("getTag"),
    api("getSourceType"),
    api("getConcurrentRate"),
    api("setConcurrentRate", "rate: String?"),
    api("getLoginUrl"),
    api("setLoginUrl", "url: String?"),
    api("getLoginUi"),
    api("setLoginUi", "ui: String?"),
    api("getHeader"),
    api("setHeader", "header: String?"),
    api("getEnabledCookieJar"),
    api("setEnabledCookieJar", "enabled: Boolean?"),
    api("getEnableDangerousApi"),
    api("setEnableDangerousApi", "enabled: Boolean?"),
    api("getJsLib"),
    api("setJsLib", "jsLib: String?"),
    prop("variable"),
    api("setVariable", "variable: String?"),
    api("getVariable"),
    api("put", "key: String, value: String"),
    api("get", "key: String"),
    api("hasLogin"),
    api("getLoginJs"),
    api("login"),
    api("loginUi"),
    api("showLoginDialog"),
    api("showSourceVariableDialog"),
    prop("loginHeader"),
    api("getLoginHeader"),
    api("getLoginHeaderMap"),
    api("getHeaderMap", "hasLoginHeader: Boolean?"),
    api("putLoginHeader", "header: String"),
    api("removeLoginHeader"),
    prop("loginInfo"),
    prop("loginInfoMap"),
    api("getLoginInfo"),
    api("getLoginInfoMap"),
    api("putLoginInfo", "info: String"),
    api("removeLoginInfo"),
    api("evalJS", "jsStr: String"),
)

/** ImageOps 公开 JS 方法 */
private val ImageMethods: List<CodeCompletion> = listOf(
    api("decode", "bytes: ByteArray | base64: String"),
    api("encode", "img: ImageRef, format: String, quality: Int"),
    api("split", "img: ImageRef, rows: Int, cols: Int"),
    api("stitch", "imgs: List<ImageRef>, direction: String"),
    api("crop", "img: ImageRef, x: Int, y: Int, w: Int, h: Int"),
    api("rotate", "img: ImageRef, deg: Int"),
    api("flip", "img: ImageRef, direction: String"),
    api("size", "img: ImageRef"),
    api("withScope", "block: () -> T"),
)

/** CookieStore 公开 JS 方法 */
private val CookieMethods: List<CodeCompletion> = listOf(
    api("getCookie", "url: String"),
    api("getKey", "url: String, key: String"),
    api("setCookie", "url: String, cookie: String?"),
    api("replaceCookie", "url: String, cookie: String"),
    api("removeCookie", "url: String"),
    api("clear"),
    api("cookieToMap", "cookie: String"),
    api("mapToCookie", "cookieMap: Map<String, String>?"),
)

/** CacheManager 公开 JS 方法 */
private val CacheMethods: List<CodeCompletion> = listOf(
    api("put", "key: String, value: Any, saveTime: Int?"),
    api("get", "key: String"),
    api("getInt", "key: String"),
    api("getLong", "key: String"),
    api("getDouble", "key: String"),
    api("getFloat", "key: String"),
    api("getByteArray", "key: String"),
    api("delete", "key: String"),
    api("putFile", "key: String, value: String, saveTime: Int?"),
    api("getFile", "key: String"),
    api("putMemory", "key: String, value: Any"),
    api("getFromMemory", "key: String"),
    api("deleteMemory", "key: String"),
)

/** `*.` 通用 JS 方法 (任意未知/局部 receiver 回落) */
private val GenericMethods: List<CodeCompletion> = listOf(
    api("map"),
    api("forEach"),
    api("toString"),
    api("test"),
    CodeCompletion("forEach(i=>{#in})"),
    api("entries"),
    api("keys"),
    api("values"),
    prop("length"),
    api("join"),
    api("push"),
    api("charAt"),
    api("charCodeAt"),
    api("endsWith"),
    api("includes"),
    api("indexOf"),
    api("lastIndexOf"),
    api("match"),
    api("repeat"),
    api("replace"),
    api("replaceAll"),
    api("slice"),
    api("split"),
    api("startsWith"),
    api("trim"),
    api("parseInt"),
)

private val JsCompletions: Map<String, List<CodeCompletion>> = mapOf(
    "*." to GenericMethods,
    "JSON." to listOf(api("parse", "text: String"), api("stringify", "value: Any")),
    "Date." to listOf(api("now"), api("parse", "dateStr: String")),
    "java." to (CommonMethods + RuleMethods + UrlMethods + RssMethods),
    "source." to (CommonMethods + SourceMethods),
    "image." to ImageMethods,
    "cookie." to CookieMethods,
    "cache." to CacheMethods,
    "book." to listOf(
        prop("bookUrl"),
        prop("tocUrl"),
        prop("origin"),
        prop("originName"),
        prop("name"),
        prop("author"),
        prop("kind"),
        prop("customTag"),
        prop("coverUrl"),
        prop("customCoverUrl"),
        prop("intro"),
        prop("customIntro"),
        prop("charset"),
        prop("type"),
        prop("group"),
        prop("latestChapterTitle"),
        prop("latestChapterTime"),
        prop("lastCheckTime"),
        prop("lastCheckCount"),
        prop("totalChapterNum"),
        prop("durChapterTitle"),
        prop("durChapterIndex"),
        prop("durChapterPos"),
        prop("durChapterTime"),
        prop("wordCount"),
        prop("canUpdate"),
        prop("order"),
        prop("originOrder"),
        prop("variable"),
        prop("syncTime"),
        api("save"),
        api("delete"),
    ),
    "chapter." to listOf(
        prop("url"),
        prop("title"),
        prop("baseUrl"),
        prop("isVolume"),
        prop("bookUrl"),
        prop("index"),
        prop("isVip"),
        prop("isPay"),
        prop("resourceUrl"),
        prop("tag"),
        prop("wordCount"),
        prop("start"),
        prop("end"),
        prop("startFragmentId"),
        prop("endFragmentId"),
        prop("variable"),
    ),
)

/** 顶层上下文变量, 无独立方法表, 可与任意属性/全局方法组合 */
private val TopBindings = setOf(
    "result", "src", "baseUrl", "title", "nextChapterUrl",
    "page", "key", "name", "author", "epubIndex", "infoMap",
)

/** 词边界识别, 1:1 移植 `KeywordTokenizer`: 这些字符截断 token */
private val tokenDelimiters = " \n(){}[]<>;=+-*/!&|?:,"

internal fun isTokenDelimiter(c: Char): Boolean = c.code < 128 && tokenDelimiters.indexOf(c) >= 0

/** 光标处 token 起点 (对齐 `KeywordTokenizer.findTokenStart` 从光标向左扫到分隔符) */
internal fun findTokenStart(text: CharSequence, cursor: Int): Int {
    var i = cursor - 1
    while (i >= 0 && !isTokenDelimiter(text[i])) i--
    return i + 1
}

/** fuzzy 匹配评分, 1:1 移植 `AutoCompleteAdapter.fuzzyMatchScore` (前缀命中分高于包含/子序列) */
internal fun fuzzyMatchScore(pattern: String, target: String): Int {
    if (pattern.isEmpty()) return 0
    val patternLength = pattern.length
    if (patternLength > target.length) return 0
    if (target.startsWith(pattern, ignoreCase = true)) {
        return when {
            target.equals(pattern, ignoreCase = true) -> 100
            target.length == patternLength + 2 && target.endsWith("()") -> 95
            else -> 90
        }
    }
    if (target.contains(pattern, ignoreCase = true)) return 70
    var patternIndex = 0
    for (i in target.indices) {
        if (patternIndex < patternLength && target[i].equals(
                pattern[patternIndex],
                ignoreCase = true
            )
        ) {
            patternIndex++
        }
    }
    return if (patternIndex == patternLength) 50 else 0
}

private val wordPattern = Regex("\\b[a-zA-Z_]\\w{0,29}\\b")

/** 当前行已出现的单词也作为候选 (对齐 `addEditorWords`: 编辑器内词联想) */
private fun addEditorWords(
    target: String,
    lineText: String,
    scoredMatches: MutableList<Pair<CodeCompletion, Int>>,
    addedLabels: MutableSet<String>,
    addedNames: MutableSet<String>,
) {
    if (lineText.isEmpty()) return
    for (m in wordPattern.findAll(lineText)) {
        val word = m.value
        if (word == target || word in addedNames) continue
        val score = fuzzyMatchScore(target, word)
        if (score > 0 && addedLabels.add(word)) {
            addedNames.add(word)
            scoredMatches.add(CodeCompletion(word) to score)
        }
    }
}

/**
 * 计算当前输入串的补全候选:
 * 含点时精确匹配 receiver 表, 任意未知/局部 receiver 回落 `*.` 通用方法;
 * 不含点时取 receiver 前缀与顶层上下文变量; 均追加编辑器行内词, 按分数降序。
 * 输入已完全等于方法名/绑定名时统一隐藏候选。
 */
internal fun findCodeCompletions(input: String, lineText: String): List<CodeCompletion> {
    if (input.isEmpty()) return emptyList()
    val scoredMatches = ArrayList<Pair<CodeCompletion, Int>>(32)
    val addedLabels = HashSet<String>(32)
    val addedNames = HashSet<String>(32)
    fun add(item: CodeCompletion, score: Int) {
        if (score > 0 && addedLabels.add(item.label)) {
            addedNames.add(item.name)
            scoredMatches.add(item to score)
        }
    }
    if (input.contains(".")) {
        val dotIndex = input.lastIndexOf(".")
        val receiverKey = input.take(dotIndex + 1)
        val suffix = input.substring(dotIndex + 1)
        if (suffix.isNotEmpty()) {
            val subCompletions = JsCompletions[receiverKey]
                ?: JsCompletions[input.take(dotIndex)]
                ?: JsCompletions["*."].orEmpty()
            for (item in subCompletions) {
                if (item.name == suffix) continue
                add(item, fuzzyMatchScore(suffix, item.name))
            }
            addEditorWords(suffix, lineText, scoredMatches, addedLabels, addedNames)
        }
    } else {
        val items = TopBindings + JsCompletions.keys
        for (item in items) {
            if (item == input) continue
            val score = fuzzyMatchScore(input, item)
            if (score > 0 && addedLabels.add(item)) {
                addedNames.add(item.removeSuffix("."))
                scoredMatches.add(CodeCompletion(item) to score)
            }
        }
        addEditorWords(input, lineText, scoredMatches, addedLabels, addedNames)
    }
    scoredMatches.sortByDescending { it.second }
    return scoredMatches.map { it.first }
}

/**
 * 在 [text] 的 [selection] 处插入补全, 1:1 移植 `CodeView.replaceText`:
 * 保留点前缀 (input 已含 "prefix."), 追加补全文本; 补全以 "()" 结尾时光标落在括号内;
 * 含 "#in" 占位符时剔除并定位到占位符起点 (对齐原版 InputFilter + setSelection)。
 * 返回 (新文本, 新选区)。
 */
internal fun applyCompletion(
    text: String,
    selection: TextRange,
    completion: String,
): Pair<String, TextRange> {
    val tokenStart = findTokenStart(text, selection.start)
    val tokenEnd = selection.end
    val originalInput = text.substring(tokenStart, tokenEnd)
    val prefixBeforeDot = if (originalInput.contains(".")) {
        originalInput.take(originalInput.lastIndexOf(".") + 1)
    } else {
        ""
    }
    val insertText = prefixBeforeDot + completion
    return if (insertText.contains("#in")) {
        val first = insertText.indexOf("#in")
        val cleaned = insertText.replace("#in", "")
        val adjusted = text.substring(0, tokenStart) + cleaned + text.substring(tokenEnd)
        adjusted to TextRange(tokenStart + first, tokenStart + first)
    } else {
        val newText = text.substring(0, tokenStart) + insertText + text.substring(tokenEnd)
        val cursor = if (completion.endsWith("()")) {
            tokenStart + insertText.length - 1
        } else {
            tokenStart + insertText.length
        }
        newText to TextRange(cursor, cursor)
    }
}

/** 光标后紧跟字母/数字/下划线时不应弹候选 (对齐 `performFiltering` 里的 dismiss 条件) */
internal fun shouldSuppressCompletion(text: String, cursor: Int): Boolean {
    if (cursor in 0 until text.length) {
        val c = text[cursor]
        if (c.isLetterOrDigit() || c == '_') return true
    }
    return false
}

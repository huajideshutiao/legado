package io.legado.app.utils

import com.github.liuyueyi.quick.transfer.Trie
import com.github.liuyueyi.quick.transfer.dictionary.BasicDictionary
import com.github.liuyueyi.quick.transfer.dictionary.DictionaryContainer
import com.github.liuyueyi.quick.transfer.dictionary.DictionaryFactory
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import java.io.File

private val T2S_EXCLUDE_LIST = listOf(
    "槃",
    "划槳", "列根", "雪梨", "雪糕", "多士", "起司", "芝士", "沙芬", "母音",
    "华乐", "民乐", "晶元", "晶片", "映像", "明覆", "明瞭", "新力", "新喻",
    "零錢", "零钱", "離線", "碟片", "模組", "桌球", "案頭", "機車", "電漿",
    "鳳梨", "魔戒", "載入", "菲林", "整合", "變數", "解碼", "散钱", "插水",
    "房屋", "房价", "快取", "德士", "建立", "常式", "席丹", "布殊", "布希",
    "巴哈", "巨集", "夜学", "向量", "半形", "加彭", "列印", "函式", "全形",
    "光碟", "介面", "乳酪", "沈船", "永珍", "演化", "牛油", "相容", "磁碟",
    "菲林", "規則", "酵素", "雷根", "饭盒",
    "路易斯", "非同步", "出租车", "周杰倫", "马铃薯", "馬鈴薯", "機械人", "電單車",
    "電扶梯", "音效卡", "飆車族", "點陣圖", "個入球", "顆進球", "沃尓沃", "晶片集",
    "斯瓦巴", "斜角巷", "战列舰", "快速面", "希特拉", "太空梭", "吐瓦魯", "吉布堤",
    "吉布地", "史太林", "南冰洋", "区域网", "波札那", "解析度", "酷洛米", "金夏沙",
    "魔獸紀元", "高空彈跳", "铁达尼号", "太空战士", "埃及妖后", "吉里巴斯", "附加元件",
    "魔鬼終結者", "純文字檔案", "奇幻魔法Melody", "列支敦斯登"
)

/**
 * 简繁词典缓存文件定位器。宿主(app)启动早期注册,注入 RemoteAssetsUtils 的 tc 缓存路径
 * (缺失即后台拉取的副作用由宿主 lambda 内置)。未注册或缓存词表不完整时 loadDict 直接放行,
 * 由 quick-transfer 懒加载自带默认词典。
 */
fun interface TcDictCachePathProvider {
    fun getPath(fileName: String): File
}

/**
 * 缓存的简繁词典文件可用判据: 是普通文件且不小于 [MIN_DICT_FILE_BYTES]。
 *
 * 加载方 ([ChineseUtils.loadDict]) 与"缓存缺失即后台拉取"的触发点共用这一条判据; 下载入口不自带
 * 判据, 由宿主 lambda 把本函数作为参数注入。判据只有一处, 不存在"加载方判不可用、下载方当有效"
 * 而永久停在坏缓存上的可能。
 *
 * 阈值只用来挡掉退化文件 (0 字节、几字节的错误响应体)——这种文件非空, 过不了朴素的非空判定,
 * 却会被当成完整词表加载成一份几乎空的词典并固定在内存里。上游同名词表最小的一份是
 * t2hk.txt (821 字节, quick-transfer-core 依赖包内的 tc/ 目录), 512 字节装不下任何一份完整词表。
 */
fun isCachedTcDictUsable(file: File): Boolean =
    file.isFile && file.length() >= MIN_DICT_FILE_BYTES

private const val MIN_DICT_FILE_BYTES = 512L

actual object ChineseUtils {

    private var fixed = false
    private val loadedSet = hashSetOf<TransType>()

    @Volatile
    private var pathProviderImpl: TcDictCachePathProvider? = null

    actual var pathProvider: Any?
        get() = pathProviderImpl
        set(value) {
            pathProviderImpl = value as? TcDictCachePathProvider
        }

    private val dictionaryMapField by lazy {
        DictionaryContainer::class.java.getDeclaredField("dictionaryMap").apply {
            isAccessible = true
        }
    }

    private val splitMethod by lazy {
        DictionaryFactory::class.java.getDeclaredMethod(
            "split", String::class.java, String::class.java
        ).apply { isAccessible = true }
    }

    @Suppress("UNCHECKED_CAST")
    private fun getDictionaryMap(): MutableMap<String, BasicDictionary> {
        return dictionaryMapField.get(DictionaryContainer.getInstance()) as MutableMap<String, BasicDictionary>
    }

    /**
     * commonMain TransType 映射到 quick-transfer TransType。
     * 用于 unLoad/loadDict/fixT2sDict 内部调用 quick-transfer API 时类型适配。
     */
    private fun TransType.toQuick(): com.github.liuyueyi.quick.transfer.constants.TransType = when (this) {
        TransType.SIMPLE_TO_TRADITIONAL -> com.github.liuyueyi.quick.transfer.constants.TransType.SIMPLE_TO_TRADITIONAL
        TransType.TRADITIONAL_TO_SIMPLE -> com.github.liuyueyi.quick.transfer.constants.TransType.TRADITIONAL_TO_SIMPLE
    }

    actual fun s2t(content: String): String {
        loadDict(TransType.SIMPLE_TO_TRADITIONAL)
        if (useEmbeddedConverter(TransType.SIMPLE_TO_TRADITIONAL)) {
            return ChineseSimplifiedConverter.s2t(content)
        }
        return com.github.liuyueyi.quick.transfer.ChineseUtils.s2t(content)
    }

    actual fun t2s(content: String): String {
        if (!fixed) fixT2sDict()
        loadDict(TransType.TRADITIONAL_TO_SIMPLE)
        if (useEmbeddedConverter(TransType.TRADITIONAL_TO_SIMPLE)) {
            return ChineseSimplifiedConverter.t2s(content)
        }
        return com.github.liuyueyi.quick.transfer.ChineseUtils.t2s(content)
    }

    /**
     * Android 安装包排除了依赖自带的简繁词表 (减体积), 缓存词表未接管时必须用内嵌单字映射:
     * 依赖加载缺资源会抛异常, 章节标题与正文都会转换失败。桌面 jar 自带词表, 照旧用依赖。
     */
    private fun useEmbeddedConverter(transType: TransType): Boolean =
        AppConst.JS_PLATFORM == "android" && !isLoaded(transType)

    actual fun unLoad(vararg transType: TransType) {
        // 与装载同序且同一把锁: 装载是"建容器 → 加标记", 卸载必须"清标记 → 卸容器"。
        // 反过来两个操作之间会留下"标记说已加载、容器已卸掉"的不一致状态。
        synchronized(loadedSet) {
            transType.forEach { loadedSet.remove(it) }
            com.github.liuyueyi.quick.transfer.ChineseUtils.unLoad(
                *transType.map { it.toQuick() }.toTypedArray()
            )
        }
    }

    actual fun fixT2sDict() {
        fixed = true
        com.github.liuyueyi.quick.transfer.ChineseUtils.loadExcludeDict(com.github.liuyueyi.quick.transfer.constants.TransType.TRADITIONAL_TO_SIMPLE, T2S_EXCLUDE_LIST)
    }

    actual fun loadDict(transType: TransType) {
        if (isLoaded(transType)) return

        // 未注册缓存定位器: 放行让 quick-transfer 懒加载自带默认词典(无缓存冷启动)
        val provider = pathProviderImpl ?: return

        val fileNames = when (transType) {
            TransType.SIMPLE_TO_TRADITIONAL -> listOf("s2t.txt")
            TransType.TRADITIONAL_TO_SIMPLE -> listOf("t2s.txt", "t2hk.txt", "t2tw.txt")
        }
        // 先把本方向所有词表的路径位一次: provider 在定位时触发缺失下载, 逐个定位才能让
        // 全部缺失词表都有机会下载, 不能第一份缺失就返回
        val files = fileNames.map { it to provider.getPath(it) }
        if (!files.all { (_, file) -> isCachedTcDictUsable(file) }) return

        // commonMain TransType 映射到 quick-transfer TransType, 用其 type 作为 map key
        val quickTransType = transType.toQuick()
        val charMap = HashMap<Char, Char>(8192)
        val trie = Trie<String>()
        var maxLen = 2

        // 每份必要词表都要实际解析出映射才接管容器: 容器命中即不再加载库自带的
        // classpath 词表, 空或残缺词典会让转换静默变成原样返回
        for ((fileName, file) in files) {
            val mapped = runCatching {
                var count = 0
                file.inputStream().bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (line.isNotEmpty() && !line.startsWith(DictionaryFactory.SHARP)) {
                            @Suppress("UNCHECKED_CAST")
                            val pair = splitMethod.invoke(
                                null,
                                line,
                                DictionaryFactory.EQUAL
                            ) as Array<String>
                            if (pair.size >= 2) {
                                val key = pair[0]
                                val value = pair[1]
                                if (key.length == 1 && value.length == 1) {
                                    charMap[key[0]] = value[0]
                                } else {
                                    trie.add(key, value)
                                    if (key.length > maxLen) maxLen = key.length
                                }
                                count++
                            }
                        }
                    }
                }
                count
            }.getOrElse { e ->
                AppLog.put("解析简繁词表失败 $fileName\n${e.message}")
                0
            }
            if (mapped <= 0) {
                AppLog.put("简繁词表无有效映射, 不接管字典: $fileName")
                return
            }
        }

        synchronized(loadedSet) {
            // 解析在锁外, 期间可能已被别的调用装好或已卸载: 锁内复查后再决定是否发布
            if (loadedSet.contains(transType)) return
            getDictionaryMap()[quickTransType.type] =
                BasicDictionary(quickTransType.type, charMap, trie, maxLen)
            loadedSet.add(transType)
        }
    }

    private fun isLoaded(transType: TransType): Boolean =
        synchronized(loadedSet) { loadedSet.contains(transType) }

}

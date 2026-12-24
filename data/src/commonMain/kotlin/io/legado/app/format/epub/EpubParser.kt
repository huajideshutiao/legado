package io.legado.app.format.epub

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Document
import com.fleeksoft.ksoup.nodes.Element
import com.fleeksoft.ksoup.parser.Parser
import io.legado.app.model.fileBook.ZipEntry
import io.legado.app.model.fileBook.ZipFileWrapper
import io.legado.app.utils.Base64Lenient
import io.legado.app.utils.isDataUrl
import io.legado.app.utils.readAllAndClose
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/** EPUB 解析器 (commonMain, 纯 Kotlin + Ksoup)。 */
object EpubParser {

    /** URI scheme 前缀 (RFC 3986 scheme = ALPHA *( ALPHA / DIGIT / "+" / "-" / "." ))。 */
    private val URI_SCHEME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")

    fun parse(
        zip: ZipFileWrapper,
        lock: SynchronizedObject = SynchronizedObject(),
        isClosed: () -> Boolean = { false },
    ): EpubBook {
        val entries = LinkedHashMap<String, ZipEntry>()
        for (entry in zip.entries()) {
            if (entry.name.endsWith("/")) continue
            entries[zip.displayName(entry) ?: entry.name] = entry
        }
        fun readEntry(href: String): ByteArray? {
            val entry = entries[href] ?: return null
            return synchronized(lock) {
                if (isClosed()) return@synchronized null
                val input = zip.getInputStream(entry)
                    ?: throw IllegalStateException("EpubParser: cannot read $href")
                input.readAllAndClose()
            }
        }
        fun readResource(href: String): ByteArray =
            readEntry(href) ?: throw IllegalStateException("EpubParser: entry not found: $href")

        val opfPath = readEntry("META-INF/container.xml")?.let(::findOpfPath)
            ?: throw IllegalStateException("EpubParser: META-INF/container.xml missing or no rootfile")
        val opfBytes = readEntry(opfPath)
            ?: throw IllegalStateException("EpubParser: OPF not found at $opfPath")
        val opfDoc = Ksoup.parse(opfBytes.decodeToString(), parser = Parser.xmlParser())

        val version = opfDoc.elementsByLocalName("package").firstOrNull()
            ?.attr("version") ?: "2.0"
        val resources = readManifest(opfDoc, opfPath, entries, ::readResource)
        val metadata = readMetadata(opfDoc)
        val spine = readSpine(opfDoc, resources)
        check(spine.isNotEmpty()) { "EpubParser: no readable spine resources" }
        val tocResource = findTocResource(opfDoc, resources, version)
        val tocDoc = tocResource?.let { Ksoup.parse(it.data.decodeToString(), parser = Parser.xmlParser()) }
        val coverDeclarations = findCoverDeclarations(
            opfDoc, opfPath, version, tocResource, tocDoc, resources
        )
        val toc = if (tocResource != null && tocDoc != null) {
            filterToc(readToc(tocDoc, tocResource, resources), tocResource.href)
        } else {
            emptyList()
        }
        val readingOrder = readingOrder(spine, toc)

        return EpubBook(
            version = version,
            opfPath = opfPath,
            metadata = metadata,
            resources = resources,
            spine = spine,
            readingOrder = readingOrder,
            toc = toc,
        ).also {
            it.entryLoader = { href -> readEntry(href) }
            it.entryExists = { href -> href in entries }
            it.coverDeclarations = coverDeclarations
        }
    }

    /** 解析 `META-INF/container.xml` 找到 OPF 路径 (rootfile@full-path)。 */
    private fun findOpfPath(containerBytes: ByteArray): String? {
        val doc = Ksoup.parse(containerBytes.decodeToString(), parser = Parser.xmlParser())
        // <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
        val rootFile = doc.elementsByLocalName("rootfile").firstOrNull() ?: return null
        val fullPath = rootFile.attr("full-path").ifBlank { return null }
        return decodeHref(fullPath)
    }

    private fun readMetadata(opfDoc: Document): EpubMetadata {
        val metadataEl = opfDoc.elementsByLocalName("metadata").firstOrNull()
        fun values(name: String): List<String> =
            metadataEl?.elementsByLocalName(name)
                ?.map { it.text().trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
        return EpubMetadata(
            titles = values("title"),
            authors = values("creator"),
            descriptions = values("description"),
            publishers = values("publisher"),
            language = values("language").firstOrNull(),
        )
    }

    /**
     * 读取 <manifest><item> 列表, 构造 href → [EpubResource] Map。
     *
     * item href 是相对 OPF 位置的路径, [resolvePath] 规范化为 zip 内绝对路径,
     * 与 entries 索引对齐。
     */
    private fun readManifest(
        opfDoc: Document,
        opfPath: String,
        entries: Map<String, ZipEntry>,
        readResource: (String) -> ByteArray,
    ): Map<String, EpubResource> {
        val manifestEl = opfDoc.elementsByLocalName("manifest").firstOrNull() ?: return emptyMap()
        val result = LinkedHashMap<String, EpubResource>()
        for (item in manifestEl.elementsByLocalName("item")) {
            val id = item.attr("id").ifBlank { continue }
            val href = item.attr("href").ifBlank { continue }
            val mediaType = item.attr("media-type").ifBlank { null }
            val properties = item.attr("properties").ifBlank { null }
            val fallbackId = item.attr("fallback").ifBlank { null }
            val resolvedHref = resolvePath(opfPath, href)
            if (resolvedHref !in entries) continue
            result[resolvedHref] = EpubResource(
                href = resolvedHref,
                id = id,
                mediaType = mediaType,
                properties = properties,
                fallbackId = fallbackId,
                loader = { readResource(resolvedHref) },
            )
        }
        return result
    }

    private fun readSpine(
        opfDoc: Document, resources: Map<String, EpubResource>
    ): List<EpubResource> {
        val byId = resources.values.associateBy { it.id }
        val spine = opfDoc.elementsByLocalName("spine").firstOrNull()
            ?.elementsByLocalName("itemref")
            ?.mapNotNull { byId[it.attr("idref")] }
            .orEmpty()
        return spine.ifEmpty {
            resources.values.filter { it.isXhtml() }
        }
    }

    /**
     * 读取封面声明，按 EPUB3: cover-image → nav landmarks → meta cover → guide cover，
     * EPUB2: meta cover → guide cover 的优先级返回；只解析声明，不读取包装页内容。
     */
    private fun findCoverDeclarations(
        opfDoc: Document,
        opfPath: String,
        version: String,
        tocResource: EpubResource?,
        tocDoc: Document?,
        resources: Map<String, EpubResource>,
    ): List<EpubCoverDeclaration> {
        val declarations = ArrayList<EpubCoverDeclaration>()
        if (version.startsWith("3.")) {
            resources.values.firstOrNull { it.hasProperty("cover-image") }?.let {
                declarations.add(EpubCoverDeclaration(it))
            }
            findNavCoverDeclaration(tocResource, tocDoc, resources)?.let(declarations::add)
        }
        findMetaCoverDeclaration(opfDoc, opfPath, resources)?.let(declarations::add)
        findGuideCoverDeclaration(opfDoc, opfPath, resources)?.let(declarations::add)
        return declarations
    }

    /** 按声明所在文档解析相对 href；用于 landmarks、guide 与 meta 的路径分支。 */
    private fun resolveHrefDeclaration(
        href: String,
        basePath: String,
        resources: Map<String, EpubResource>,
    ): EpubCoverDeclaration? {
        val hash = href.indexOf('#')
        val rawFragment = if (hash >= 0) href.substring(hash + 1).takeIf { it.isNotEmpty() } else null
        val path = resolveWithoutFragment(basePath, href)
        val resource = resources[path] ?: return null
        return EpubCoverDeclaration(resource, rawFragment)
    }

    private fun resolveWithoutFragment(basePath: String, href: String): String =
        resolvePath(basePath, href.substringBefore('#'))

    private fun findNavCoverDeclaration(
        tocResource: EpubResource?,
        tocDoc: Document?,
        resources: Map<String, EpubResource>,
    ): EpubCoverDeclaration? {
        if (tocResource == null || tocDoc == null || !tocResource.isXhtml()) return null
        for (nav in tocDoc.elementsByLocalName("nav")) {
            if (!nav.hasEpubType("landmarks")) continue
            for (a in nav.elementsByLocalName("a")) {
                if (!a.hasEpubType("cover")) continue
                val href = a.attr("href").ifBlank { continue }
                resolveHrefDeclaration(href, tocResource.href, resources)?.let { return it }
            }
        }
        return null
    }

    private fun findMetaCoverDeclaration(
        opfDoc: Document,
        opfPath: String,
        resources: Map<String, EpubResource>,
    ): EpubCoverDeclaration? {
        val metadataEl = opfDoc.elementsByLocalName("metadata").firstOrNull() ?: return null
        for (meta in metadataEl.elementsByLocalName("meta")) {
            if (meta.attr("name") != "cover") continue
            val content = meta.attr("content").ifBlank { continue }
            resources.values.firstOrNull { it.id == content }?.let {
                return EpubCoverDeclaration(it)
            }
            resolveHrefDeclaration(content, opfPath, resources)?.let { return it }
        }
        return null
    }

    private fun findGuideCoverDeclaration(
        opfDoc: Document,
        opfPath: String,
        resources: Map<String, EpubResource>,
    ): EpubCoverDeclaration? {
        val guideEl = opfDoc.elementsByLocalName("guide").firstOrNull() ?: return null
        for (ref in guideEl.elementsByLocalName("reference")) {
            if (!ref.attr("type").equals("cover", ignoreCase = true)) continue
            val href = ref.attr("href").ifBlank { continue }
            resolveHrefDeclaration(href, opfPath, resources)?.let { return it }
        }
        return null
    }

    /** 按声明优先级及 item@fallback 链逐项解析封面图片；由调用方按需迭代。 */
    internal fun coverCandidates(
        declarations: List<EpubCoverDeclaration>,
        resources: Map<String, EpubResource>,
        entryExists: (String) -> Boolean,
        entryLoader: (String) -> ByteArray?,
    ): Sequence<EpubResource> = sequence {
        val yielded = HashSet<String>()
        for (declaration in declarations) {
            val pending = ArrayDeque<Pair<EpubResource, String?>>()
            pending.addLast(declaration.resource to declaration.rawFragment)
            val visited = HashSet<String>()
            while (pending.isNotEmpty()) {
                val (resource, rawFragment) = pending.removeLast()
                if (!visited.add(resource.href)) continue
                val image = resolveCoverImage(
                    resource, rawFragment, resources, entryExists, entryLoader
                )
                val fallback = resource.fallbackId?.let { id ->
                    resources.values.firstOrNull { it.id == id }
                }
                val inner = image?.takeIf { it !== resource }
                fallback?.let { pending.addLast(it to null) }
                if (inner != null && inner.fallbackId != null) pending.addLast(inner to null)
                if (image != null && yielded.add(image.href)) {
                    yield(image)
                }
            }
        }
    }

    private fun resolveCoverImage(
        resource: EpubResource,
        rawFragment: String?,
        resources: Map<String, EpubResource>,
        entryExists: (String) -> Boolean,
        entryLoader: (String) -> ByteArray?,
    ): EpubResource? {
        val svg = resource.isSvg()
        if (rawFragment.isNullOrEmpty() && (resource.isImage() || svg)) return resource
        if (resource.isImage() && !svg) return null
        val doc = Ksoup.parse(resource.data.decodeToString(), parser = Parser.xmlParser())
        val scope = if (rawFragment.isNullOrEmpty()) {
            doc
        } else {
            findCoverElement(doc, rawFragment) ?: return null
        }
        return coverImageFromScope(scope, resource, resources, entryExists, entryLoader)
    }

    private fun findCoverElement(doc: Document, rawFragment: String): Element? =
        doc.getElementById(rawFragment)
            ?: decodeHref(rawFragment).takeIf { it != rawFragment }?.let(doc::getElementById)

    private fun coverImageFromScope(
        scope: Element,
        documentResource: EpubResource,
        resources: Map<String, EpubResource>,
        entryExists: (String) -> Boolean,
        entryLoader: (String) -> ByteArray?,
    ): EpubResource? {
        val elements = scope.getAllElements()
        val images = elements.filter { it.isImageElement() }
        val candidates = elements.filter { element ->
            element.isImageElement() ||
                (element.localName() == "svg" &&
                    images.none { it.isDescendantOf(element) } &&
                    !element.hasSvgAncestorWithin(scope))
        }
        val explicit = candidates.filter { it.hasRole("doc-cover") }
        val explicitVectors = explicit.filter { it.localName() == "svg" }
        val chosen = when {
            explicitVectors.isNotEmpty() -> explicitVectors.singleOrNull()
            explicit.isNotEmpty() -> explicit.singleOrNull()
            else -> candidates.singleOrNull()
        } ?: return null
        if (chosen.localName() == "svg") {
            if (chosen.attr("xmlns").isEmpty()) {
                chosen.attr("xmlns", SVG_NAMESPACE)
            }
            val bytes = chosen.outerHtml().encodeToByteArray()
            return EpubResource(
                href = documentResource.href,
                mediaType = "image/svg+xml",
                loader = { bytes },
            )
        }
        return resolveCoverImageElement(
            chosen, documentResource, resources, entryExists, entryLoader
        )
    }

    private fun resolveCoverImageElement(
        element: Element,
        documentResource: EpubResource,
        resources: Map<String, EpubResource>,
        entryExists: (String) -> Boolean,
        entryLoader: (String) -> ByteArray?,
    ): EpubResource? {
        val href = when (element.localName().lowercase()) {
            "img" -> element.attr("src")
            "image" -> element.attr("href").ifBlank { element.attr("xlink:href") }
            else -> return null
        }
        if (href.isBlank()) return null
        if (href.startsWith("data:image/")) return dataUriResource(href)
        val path = resolveWithoutFragment(documentResource.href, href)
        resources[path]?.let { return it.takeIf { image -> image.isImage() } }
        if (!entryExists(path)) return null
        return EpubResource(
            href = path,
            mediaType = imageMediaType(path),
            loader = {
                entryLoader(path) ?: throw IllegalStateException("EpubParser: entry not found: $path")
            },
        )
    }

    private fun Element.isImageElement(): Boolean =
        localName().lowercase() in setOf("img", "image")

    private fun Element.isDescendantOf(ancestor: Element): Boolean {
        var node = parent()
        while (node != null) {
            if (node === ancestor) return true
            node = node.parent()
        }
        return false
    }

    private fun Element.hasSvgAncestorWithin(scope: Element): Boolean {
        if (this === scope) return false
        var node = parent()
        while (node != null) {
            if (node.localName() == "svg") return true
            if (node === scope) return false
            node = node.parent()
        }
        return false
    }

    private fun Element.hasRole(role: String): Boolean {
        var node: Element? = this
        while (node != null) {
            if (node.attr("role").split(Regex("\\s+")).any { it.equals(role, ignoreCase = true) }) {
                return true
            }
            node = node.parent()
        }
        return false
    }

    /**
     * 把 data URI 包成 image 资源, 供 [EpubBook.coverImage] 下游按图片读取（`coverImage.data`）。
     * loader 必须真正解出图片字节: EpubFile 直接用 `coverImage.data` 落封面, 空字节会被当作无封面。
     */
    private fun dataUriResource(dataUri: String): EpubResource {
        val mediaType = dataUri.substringAfter("data:", "image/png").substringBefore(';')
            .ifBlank { "image/png" }
        return EpubResource(href = dataUri, mediaType = mediaType, loader = {
            val index = dataUri.indexOf(";base64,")
            if (index >= 0) {
                Base64Lenient.decode(dataUri.substring(index + 8))
            } else {
                val comma = dataUri.indexOf(',')
                if (comma >= 0) dataUri.substring(comma + 1).encodeToByteArray() else ByteArray(0)
            }
        })
    }

    private fun EpubResource.isImage(): Boolean =
        mediaType?.lowercase()?.startsWith("image/") == true

    private fun EpubResource.isSvg(): Boolean {
        val type = mediaType?.substringBefore(';')?.trim()?.lowercase()
        return if (type != null) {
            type == "image/svg+xml"
        } else {
            href.substringBefore('#').substringAfterLast('.', "").equals("svg", ignoreCase = true)
        }
    }

    private fun EpubResource?.isXhtml(): Boolean =
        this?.mediaType?.substringBefore(';')?.trim()?.equals("application/xhtml+xml", ignoreCase = true) == true

    private fun Element.hasEpubType(value: String): Boolean =
        attr("epub:type").split(Regex("\\s+")).any { it.equals(value, ignoreCase = true) }

    /**
     * 查找目录资源 (TOC)。
     *
     * - epub3: <item properties="nav">
     * - epub2: <spine toc="ncx-id"> → manifest item[id=ncx-id]
     * - 兜底: media-type="application/x-dtbncx+xml" 的第一个 item
     */
    private fun findTocResource(
        opfDoc: Document, resources: Map<String, EpubResource>, version: String
    ): EpubResource? {
        if (version.startsWith("3.")) {
            for (res in resources.values) {
                if (res.hasProperty("nav")) {
                    return res
                }
            }
        }
        val spineEl = opfDoc.elementsByLocalName("spine").firstOrNull()
        val tocId = spineEl?.attr("toc")?.ifBlank { null }
        if (tocId != null) {
            resources.values.firstOrNull { it.id == tocId }?.let { return it }
        }
        return resources.values.firstOrNull { it.mediaType == "application/x-dtbncx+xml" }
    }

    /**
     * 解析目录 (TOC) 为层级 [EpubChapter] 列表。
     */
    private fun readToc(
        doc: Document, tocResource: EpubResource, resources: Map<String, EpubResource>
    ): List<EpubChapter> {
        return if (!tocResource.isXhtml() ||
            doc.elementsByLocalName("navMap").isNotEmpty()
        ) {
            readNcxToc(doc, tocResource.href, resources)
        } else {
            readNavToc(doc, tocResource.href, resources)
        }
    }

    private fun filterToc(refs: List<EpubChapter>, tocHref: String): List<EpubChapter> =
        refs.flatMap { ref ->
            val children = filterToc(ref.children, tocHref)
            if (ref.resource?.href == tocHref) children
            else listOf(ref.copy(children = children))
        }

    /** 解析 epub3 nav 元素为层级目录。 */
    private fun readNavToc(
        doc: Document, tocHref: String, resources: Map<String, EpubResource>
    ): List<EpubChapter> {
        // 找 <nav epub:type="toc"> 或 <nav> (兜底)
        val navs = doc.elementsByLocalName("nav")
        val navEl = navs.firstOrNull { nav ->
            nav.attr("epub:type").split(Regex("\\s+")).contains("toc")
        } ?: navs.firstOrNull { !it.hasAttr("epub:type") } ?: return emptyList()
        val olEl = navEl.children().firstOrNull { it.localName() == "ol" } ?: return emptyList()
        return readNavListItems(olEl, tocHref, resources)
    }

    /** 递归解析 <ol><li> 列表。 */
    private fun readNavListItems(
        olEl: Element, tocHref: String, resources: Map<String, EpubResource>
    ): List<EpubChapter> {
        val result = ArrayList<EpubChapter>()
        for (li in olEl.children()) {
            if (li.localName() != "li") continue
            // Only direct children: a volume must not steal a descendant's chapter link.
            val label = li.children().firstOrNull { it.localName() in listOf("a", "span") }
                ?: findNestedLabel(li)
                ?: continue
            val title = label.text().trim()
            val href = label.attr("href")
            val resolved = if (href.isNotBlank()) resolvePath(tocHref, href) else ""
            val (pathHref, fragmentId) = splitFragment(resolved)
            val resource = resources[pathHref]
            val children = li.children().firstOrNull { it.localName() == "ol" }?.let {
                readNavListItems(it, tocHref, resources)
            } ?: emptyList()
            result.add(EpubChapter(
                title = title,
                completeHref = resolved,
                fragmentId = fragmentId,
                resource = resource,
                children = children,
            ))
        }
        return result
    }

    /** 直接子级无 a/span 时向内层非 ol 容器递归找标题 (如 li>div>h3>a), 不伸入嵌套 <ol>。 */
    private fun findNestedLabel(li: Element): Element? {
        for (child in li.children()) {
            if (child.localName() == "ol") continue
            if (child.localName() in listOf("a", "span")) return child
            findNestedLabel(child)?.let { return it }
        }
        return null
    }

    /** 解析 epub2 NCX <navMap><navPoint> 为层级目录。 */
    private fun readNcxToc(
        doc: Document, tocHref: String, resources: Map<String, EpubResource>
    ): List<EpubChapter> {
        val navMap = doc.elementsByLocalName("navMap").firstOrNull() ?: return emptyList()
        return readNcxNavPoints(navMap, tocHref, resources)
    }

    /** 递归解析 <navPoint> 列表。 */
    private fun readNcxNavPoints(
        parent: Element, tocHref: String, resources: Map<String, EpubResource>
    ): List<EpubChapter> {
        val result = ArrayList<EpubChapter>()
        // 直接子 navPoint (避免递归到孙子)
        for (navPoint in parent.children()) {
            if (navPoint.localName() != "navPoint") continue
            val labelEl = navPoint.elementsByLocalName("navLabel").firstOrNull()
            val textEl = labelEl?.elementsByLocalName("text")?.firstOrNull()
            val title = textEl?.text()?.trim()?.ifBlank { null } ?: ""
            val contentEl = navPoint.elementsByLocalName("content").firstOrNull() ?: continue
            val src = contentEl.attr("src").ifBlank { continue }
            val resolved = resolvePath(tocHref, src)
            val (pathHref, fragmentId) = splitFragment(resolved)
            val resource = resources[pathHref]
            val children = readNcxNavPoints(navPoint, tocHref, resources)
            result.add(EpubChapter(
                title = title,
                completeHref = resolved,
                fragmentId = fragmentId,
                resource = resource,
                children = children,
            ))
        }
        return result
    }

    private fun readingOrder(
        spine: List<EpubResource>, toc: List<EpubChapter>
    ): List<EpubResource> {
        val seen = spine.mapTo(HashSet()) { it.href }
        val extra = ArrayList<EpubResource>()
        fun collect(refs: List<EpubChapter>) {
            for (ref in refs) {
                val resource = ref.resource
                if (resource != null && seen.add(resource.href)) extra.add(resource)
                collect(ref.children)
            }
        }
        collect(toc)
        return spine + extra
    }

    /**
     * 规范化相对路径为 zip 内绝对路径 (POSIX 风格)。
     *
     * @param base 基准路径 (OPF 或 NCX 在 zip 内的绝对路径, 如 "OEBPS/content.opf")
     * @param relative 相对路径 (如 "chapter1.xhtml" 或 "../images/cover.png")
     * @return 规范化后的绝对路径 (如 "OEBPS/chapter1.xhtml" 或 "images/cover.png")
     */
    internal fun resolvePath(base: String, relative: String): String {
        if (URI_SCHEME_REGEX.containsMatchIn(relative) || relative.startsWith("//")) {
            return relative
        }
        val path = relative.substringBefore('#').substringBefore('?')
        val fragment = relative.substringAfter('#', "").takeIf { '#' in relative }
        val resolved = if (path.isEmpty()) {
            base.substringBefore('#')
        } else {
            val decoded = decodeHref(path)
            val baseDir = base.substringBefore('#').substringBeforeLast("/", "")
            val parts = if (decoded.startsWith("/") || baseDir.isEmpty()) {
                decoded.split("/")
            } else {
                baseDir.split("/") + decoded.split("/")
            }
            val result = mutableListOf<String>()
            for (part in parts) {
                when (part) {
                    "", "." -> Unit
                    ".." -> if (result.isNotEmpty()) result.removeAt(result.lastIndex)
                    else -> result.add(part)
                }
            }
            result.joinToString("/")
        }
        return resolved + (fragment?.let { "#$it" } ?: "")
    }

    /** Decode URI escapes without treating a literal '+' as a space. */
    internal fun decodeHref(href: String): String = buildString {
        var i = 0
        while (i < href.length) {
            if (href[i] != '%' || i + 2 >= href.length ||
                href[i + 1].digitToIntOrNull(16) == null || href[i + 2].digitToIntOrNull(16) == null
            ) {
                append(href[i++])
                continue
            }
            val bytes = mutableListOf<Byte>()
            while (i + 2 < href.length && href[i] == '%') {
                val high = href[i + 1].digitToIntOrNull(16) ?: break
                val low = href[i + 2].digitToIntOrNull(16) ?: break
                bytes.add(((high shl 4) or low).toByte())
                i += 3
            }
            append(bytes.toByteArray().decodeToString())
        }
    }

    private fun imageMediaType(href: String): String? =
        when (href.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            "webp" -> "image/webp"
            "svg" -> "image/svg+xml"
            "apng" -> "image/apng"
            "avif" -> "image/avif"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            else -> null
        }

    private fun Element.localName(): String = tagName().substringAfter(':')

    private fun Element.elementsByLocalName(name: String): List<Element> =
        getAllElements().filter { it.localName() == name }

    private fun EpubResource.hasProperty(property: String): Boolean =
        properties?.split(Regex("\\s+"))?.contains(property) == true

    /** 把 href 拆分为 (path, fragmentId), fragmentId 为 null 表示无 #fragment。 */
    internal fun splitFragment(href: String): Pair<String, String?> {
        val idx = href.indexOf('#')
        return if (idx < 0) href to null else href.substring(0, idx) to decodeHref(href.substring(idx + 1))
    }
}

/** 封面声明：manifest 目标资源与声明 href 中的原始片段。 */
internal class EpubCoverDeclaration(
    val resource: EpubResource,
    val rawFragment: String? = null,
)

/** EPUB 书籍数据模型。 */
data class EpubBook(
    /** EPUB 版本 ("2.0" / "3.0")。 */
    val version: String = "2.0",
    /** OPF 文件在 zip 内的绝对路径。 */
    val opfPath: String = "",
    /** 书籍元数据。 */
    val metadata: EpubMetadata = EpubMetadata(),
    /** manifest 所有资源, key 为 zip 内绝对路径。 */
    val resources: Map<String, EpubResource> = emptyMap(),
    /** spine 阅读顺序资源列表。 */
    val spine: List<EpubResource> = emptyList(),
    /** spine + 目录中引用但不在 spine 的资源 (按目录首次出现顺序)。 */
    val readingOrder: List<EpubResource> = spine,
    /** 目录 (层级)。 */
    val toc: List<EpubChapter> = emptyList(),
) {
    internal var entryLoader: ((String) -> ByteArray?)? = null

    internal var entryExists: ((String) -> Boolean)? = null

    internal var coverDeclarations: List<EpubCoverDeclaration> = emptyList()

    internal val hasCoverDeclarations: Boolean
        get() = coverDeclarations.isNotEmpty()

    /** 按声明优先级与 fallback 链按需产出封面图片资源。 */
    val coverImageCandidates: Sequence<EpubResource>
        get() = EpubParser.coverCandidates(
            coverDeclarations,
            resources,
            { href -> entryExists?.invoke(href) == true },
            { href -> entryLoader?.invoke(href) },
        )

    /** 首个可用封面资源 (可能为 null)。 */
    val coverImage: EpubResource?
        get() = coverImageCandidates.firstOrNull()

    fun imageBytes(href: String): ByteArray? {
        if (href.isDataUrl()) {
            val index = href.indexOf(";base64,")
            if (index < 0) return null
            return Base64Lenient.decode(href.substring(index + 8))
        }
        val hrefWithoutFragment = href.substringBefore('#')
        val decodedHref = EpubParser.decodeHref(hrefWithoutFragment)
        val loader = entryLoader
        if (loader != null) {
            loader(href)?.let { return it }
            if (hrefWithoutFragment != href) loader(hrefWithoutFragment)?.let { return it }
            if (decodedHref != hrefWithoutFragment && decodedHref != href) {
                loader(decodedHref)?.let { return it }
            }
            val fileName = decodedHref.substringAfterLast("/")
            val matched = if (fileName.isNotEmpty()) {
                resources.values.find { resource ->
                    val resourceHref = resource.href
                    resourceHref.equals(fileName, ignoreCase = true) ||
                        resourceHref.endsWith("/$fileName", ignoreCase = true)
                }
            } else null
            if (matched != null &&
                matched.href != href && matched.href != hrefWithoutFragment &&
                matched.href != decodedHref
            ) {
                loader(matched.href)?.let { return it }
            }
            return null
        }
        resources[href]?.let { return it.data }
        resources[hrefWithoutFragment]?.let { return it.data }
        resources[decodedHref]?.let { return it.data }
        val fileName = decodedHref.substringAfterLast("/")
        if (fileName.isEmpty()) return null
        resources.values.find { resource ->
            val resourceHref = resource.href
            resourceHref.equals(fileName, ignoreCase = true) ||
                resourceHref.endsWith("/$fileName", ignoreCase = true)
        }?.let { return it.data }
        return null
    }
}

/** EPUB 元数据 (Dublin Core 子集)。 */
data class EpubMetadata(
    val titles: List<String> = emptyList(),
    val authors: List<String> = emptyList(),
    val descriptions: List<String> = emptyList(),
    val publishers: List<String> = emptyList(),
    val language: String? = null,
) {
    /** 第一个非空 title, 无则空串。 */
    val firstTitle: String get() = titles.firstOrNull { it.isNotBlank() } ?: ""
}

private const val SVG_NAMESPACE = "http://www.w3.org/2000/svg"

/** EPUB 资源 (manifest item), 字节内容首次访问时按需读取并缓存。 */
class EpubResource(
    /** zip 内绝对路径 (entry 名)。 */
    val href: String,
    /** manifest item id。 */
    val id: String? = null,
    /** media-type (如 "application/xhtml+xml", "image/jpeg")。 */
    val mediaType: String? = null,
    /** epub3 properties (如 "nav", "cover-image", 可能空格分隔多个)。 */
    val properties: String? = null,
    /** manifest `item@fallback` 指向的替代资源 id。 */
    val fallbackId: String? = null,
    private val loader: () -> ByteArray,
) {
    /** 资源字节内容。 */
    val data: ByteArray by lazy { loader() }

    override fun equals(other: Any?): Boolean =
        this === other || (other is EpubResource && href == other.href && id == other.id)
    override fun hashCode(): Int = href.hashCode()
}

/** EPUB 目录项 (层级)。 */
data class EpubChapter(
    /** 章节标题。 */
    val title: String,
    /** 解析后的完整 href (zip 内绝对路径 + 可选 #fragment)。 */
    val completeHref: String,
    /** fragmentId (# 后部分), 无则 null。 */
    val fragmentId: String?,
    /** 引用的 [EpubResource] (按 completeHref 去掉 fragment 后查找; 找不到为 null)。 */
    val resource: EpubResource?,
    /** 子章节 (层级目录)。 */
    val children: List<EpubChapter> = emptyList(),
)

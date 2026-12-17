import { defineStore } from 'pinia'
import API from '@api'
import type {
  BaseBook,
  Book,
  BookChapter,
  BookProgress,
  BookGroup,
  SeachBook,
} from '@/book'
import type { webReadConfig } from '@/web'
import { toast } from '@/utils/toast'

export const catalogKey = (bookUrl: string, origin?: string) => `${bookUrl}\u0000${origin || ''}`
const matchesShelfBook = (
  book: { bookUrl?: string; origin?: string },
  bookUrl: string,
  origin?: string,
) => book.bookUrl === bookUrl && (book.origin || 'loc_book') === (origin || 'loc_book')
type ReadingBook = BaseBook & {
  chapterPos: number
  chapterIndex: number
  chapterUrl?: string
  isSeachBook?: boolean
  type?: number
  coverUrl?: string
  origin?: string
}

const default_config: webReadConfig = {
  theme: 0,
  font: 0,
  fontSize: 18,
  readWidth: 800,
  infiniteLoading: false,
  customFontName: '',
  jumpDuration: 1000,
  spacing: {
    paragraph: 1,
    line: 0.8,
    letter: 0,
  },
  readerMode: 'auto',
}
let webReadConfigLoadedDate: Date | undefined

export const useBookStore = defineStore('book', {
  state: () => {
    return {
      searchBooks: [] as SeachBook[],
      shelf: [] as Book[],
      groups: [] as BookGroup[],
      currentGroupId: undefined as number | string | undefined,
      shelfGroupCache: {} as Record<string, Book[]>,
      catalog: [] as BookChapter[],
      catalogIdentity: '',
      readingBook: { chapterPos: 0, chapterIndex: 0 } as ReadingBook,
      contentLoading: true,
      showContent: false,
      config: default_config,
      miniInterface: false,
      readSettingsVisible: false,
      detailBook: null as Book | SeachBook | null,
    }
  },
  getters: {
    bookProgress: (state): BookProgress | undefined => {
      const { chapterIndex, chapterPos, name, author, bookUrl, origin } = state.readingBook
      if (state.catalogIdentity !== catalogKey(bookUrl, origin)) return
      const requestedUrl = state.readingBook.chapterUrl
      const chapter = requestedUrl
        ? state.catalog.find(item => item.url === requestedUrl)
        : state.catalog[chapterIndex]
      if (!chapter?.url) return
      return {
        bookUrl,
        origin: origin || 'loc_book',
        chapterUrl: chapter.url,
        name,
        author,
        durChapterIndex: chapter.index,
        durChapterPos: chapterPos,
        durChapterTime: new Date().getTime(),
        durChapterTitle: chapter.title,
      }
    },
    theme: state => {
      return state.config.theme
    },
    isNight: state => state.config.theme == 6,
  },
  actions: {
    setDetailBook(book: Book | SeachBook | null) {
      this.detailBook = book
      if (book) {
        try {
          sessionStorage.setItem('detailBook', JSON.stringify(book))
        } catch (e) {
          console.error('[BookStore] 保存 detailBook 失败:', e)
        }
      }
    },
    async loadGroups() {
      try {
        const resp = await API.getGroups()
        const { isSuccess, data, errorMsg } = resp.data
        if (isSuccess) {
          this.groups = data
        } else {
          console.error('获取分组失败:', errorMsg)
        }
      } catch (e) {
        console.error('获取分组出错:', e)
      }
    },
    hasGroupCache(groupId?: number | string): boolean {
      const key = String(groupId ?? 'all')
      return Object.prototype.hasOwnProperty.call(this.shelfGroupCache, key)
    },
    clearShelfCache() {
      this.shelfGroupCache = {}
    },
    async loadBookShelf(groupId?: number | string, forceRefresh = false): Promise<Book[]> {
      const key = String(groupId ?? 'all')
      this.currentGroupId = groupId

      // 如果已有该分组缓存且非强制刷新，优先同步返回缓存（SWR 策略实现切换秒开）
      if (Object.prototype.hasOwnProperty.call(this.shelfGroupCache, key) && !forceRefresh) {
        this.shelf = this.shelfGroupCache[key]
        // 后台静默拉取最新数据校验更新
        this.fetchShelfData(groupId, key)
        return this.shelf
      }

      return await this.fetchShelfData(groupId, key)
    },
    async fetchShelfData(groupId: number | string | undefined, key: string): Promise<Book[]> {
      try {
        const resp = await API.getBookShelf(groupId)
        const { isSuccess, data, errorMsg } = resp.data
        if (isSuccess === true) {
          this.shelfGroupCache[key] = data
          if (String(this.currentGroupId ?? 'all') === key) {
            this.shelf = data
          }
          return data
        } else {
          if (errorMsg?.includes('还没有添加小说')) {
            this.shelfGroupCache[key] = []
            if (String(this.currentGroupId ?? 'all') === key) {
              this.shelf = []
            }
            return []
          }
          toast.error(errorMsg ?? '后端返回格式错误！')
          return this.shelfGroupCache[key] || []
        }
      } catch (e) {
        console.error('fetchShelfData error:', e)
        return this.shelfGroupCache[key] || []
      }
    },
    async loadWebCatalog(
      book: typeof this.readingBook,
    ): Promise<BookChapter[]> {
      const { bookUrl, name, chapterIndex, origin } = book
      const identity = catalogKey(bookUrl, origin)
      if (
        !book.isSeachBook &&
        identity === this.catalogIdentity &&
        this.catalog.length > 0 &&
        (book.chapterUrl
          ? this.catalog.some(chapter => chapter.url === book.chapterUrl)
          : this.catalog.length - 1 >= chapterIndex)
      ) {
        console.log(`返回书籍《${name}》当前书源的缓存目录`)
        return this.catalog
      }

      console.log(`从阅读后端获取书籍《${name}》当前书源的目录数据...`)
      const res = await API.getChapterList(book)
      const { isSuccess, data, errorMsg } = res.data
      if (!isSuccess) {
        throw new Error(errorMsg || '获取目录失败')
      }
      if (
        bookUrl !== this.readingBook.bookUrl ||
        (origin || '') !== (this.readingBook.origin || '')
      ) {
        throw new Error('目录请求已失效')
      }
      const chapters = this.acceptCatalog(bookUrl, origin, data)
      console.log(`书籍${name}: 当前书源目录已更新`)
      return chapters
    },
    acceptCatalog(
      bookUrl: string,
      origin: string | undefined,
      chapters: BookChapter[],
    ): BookChapter[] {
      const normalized = chapters.map((chapter, index) => ({
        ...chapter,
        index: chapter.index ?? index,
      }))
      this.catalog = normalized
      this.catalogIdentity = catalogKey(bookUrl, origin)
      return normalized
    },
    // 仅在服务端已释放、页面实际离开时丢弃试读，书架旧缓存不能代替本次回执。
    discardPreview(bookUrl: string, origin?: string) {
      const reading = this.readingBook
      const readingMatches = matchesShelfBook(reading, bookUrl, origin)
      if (readingMatches && reading.isSeachBook === false) return
      if (this.catalogIdentity === catalogKey(bookUrl, origin)) {
        this.catalog = []
        this.catalogIdentity = ''
      }
      if (readingMatches && reading.isSeachBook === true) {
        this.readingBook = { chapterPos: 0, chapterIndex: 0 } as ReadingBook
      }
      if (
        sessionStorage.getItem('bookUrl') === bookUrl &&
        (sessionStorage.getItem('bookOrigin') || '') === (origin || '') &&
        sessionStorage.getItem('isSeachBook') === 'true'
      ) {
        for (const key of [
          'bookUrl',
          'bookName',
          'bookAuthor',
          'chapterIndex',
          'chapterPos',
          'chapterUrl',
          'isSeachBook',
          'bookOrigin',
          'bookType',
          'bookCover',
        ]) {
          sessionStorage.removeItem(key)
        }
      }
    },
    setContentLoading(loading: boolean) {
      this.contentLoading = loading
    },
    setReadingBook(readingBook: typeof this.readingBook) {
      this.readingBook = readingBook
    },
    async loadWebConfig() {
      if (webReadConfigLoadedDate === undefined) {
        const _config = await API.getReadConfig()
        webReadConfigLoadedDate = new Date()
        console.log(
          `${this.$id}.loadWebConfig: ${webReadConfigLoadedDate.toLocaleString()}成功加载阅读配置`,
        )
        return this.setConfig(_config)
      }
      console.log(
        `${this.$id}.loadWebConfig: 已于${webReadConfigLoadedDate.toLocaleString()}成功加载`,
      )
    },
    setConfig(config?: webReadConfig) {
      this.config = Object.assign({}, this.config, config)
    },
    setReadSettingsVisible(visible: boolean) {
      this.readSettingsVisible = visible
    },
    setShowContent(visible: boolean) {
      this.showContent = visible
    },
    setMiniInterface(mini: boolean) {
      this.miniInterface = mini
    },
    async setSearchBooks(books: SeachBook[]) {
      books.forEach(book => {
        const isSeachBook = this.shelf.every(
          item => item.bookUrl !== book.bookUrl,
        )
        if (isSeachBook === true) {
          this.searchBooks.push(book)
        }
      })
    },
    clearSearchBooks() {
      this.searchBooks = []
    },
    async saveBookProgress() {
      const progress = this.bookProgress
      if (!progress) return false
      try {
        const response = await API.saveBookProgress(progress)
        if (!response.data.isSuccess) {
          toast.error(response.data.errorMsg || '保存阅读进度失败')
          return false
        }
        this.updateShelfProgress(response.data.data)
        return true
      } catch (error) {
        console.error('[BookStore] 保存阅读进度失败:', error)
        toast.error('保存阅读进度失败，请检查连接后重试')
        return false
      }
    },
    saveBookProgressWithBeacon() {
      const progress = this.bookProgress
      if (!progress) return false
      return API.saveBookProgressWithBeacon(progress)
    },
    updateShelfBooks(
      { bookUrl, origin }: Pick<Book, 'bookUrl' | 'origin'>,
      update: (book: Book) => Book | null,
    ) {
      const apply = (books: Book[]) => books.flatMap(book =>
        matchesShelfBook(book, bookUrl, origin) ? update(book) ?? [] : book,
      )
      this.shelf = apply(this.shelf)
      for (const groupKey of Object.keys(this.shelfGroupCache)) {
        this.shelfGroupCache[groupKey] = apply(this.shelfGroupCache[groupKey])
      }
    },
    updateShelfProgress(progress: BookProgress) {
      const update = (book: Book): Book => ({
        ...book,
        durChapterIndex: progress.durChapterIndex,
        durChapterPos: progress.durChapterPos,
        durChapterTime: progress.durChapterTime,
        durChapterTitle: progress.durChapterTitle,
      })
      this.updateShelfBooks(progress, update)
      const detail = this.detailBook
      if (
        detail &&
        'durChapterTime' in detail &&
        matchesShelfBook(detail, progress.bookUrl, progress.origin)
      ) {
        this.setDetailBook(update(detail))
      }
    },
  },
})

# 阅读[API](/app/src/main/java/io/legado/app/api/controller)

## 对于[Web](/app/src/main/java/io/legado/app/web/)的配置

您需要先在设置中启用"Web 服务"。

## 使用

### Web

以下说明假设您的操作在本机进行，且开放端口为1122。  
如果您要从远程计算机访问[阅读]()，请将`127.0.0.1`替换成手机IP。

#### 插入单个书源

请求BODY内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)

```
URL = http://127.0.0.1:1122/saveBookSource
Method = POST
```

#### 插入多个书源or订阅源

请求BODY内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)，**为数组格式**。

```
URL = http://127.0.0.1:1122/saveBookSources
URL = http://127.0.0.1:1122/saveRssSources
Method = POST
```

#### 获取书源

```
URL = http://127.0.0.1:1122/getBookSource?url=xxx
URL = http://127.0.0.1:1122/getRssSource?url=xxx
Method = GET
``` 

#### 获取所有书源or订阅源

```
URL = http://127.0.0.1:1122/getBookSources
URL = http://127.0.0.1:1122/getRssSources
Method = GET
```

#### 删除多个书源or订阅源

请求BODY内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)，**为数组格式**。

```
URL = http://127.0.0.1:1122/deleteBookSources
URL = http://127.0.0.1:1122/deleteRssSources
Method = POST
```

#### 调试源

key为书源搜索关键词，tag为源链接

```
URL = ws://127.0.0.1:1235/bookSourceDebug
URL = ws://127.0.0.1:1235/rssSourceDebug
Message = { key: [String], tag: [String] }
```

#### 获取替换规则

```
URL = http://127.0.0.1:1122/getReplaceRules
Method = GET
```

#### 替换规则管理

请求BODY内容为`JSON`字符串，  
替换规则参考[这个文件](/app/src/main/java/io/legado/app/data/entities/ReplaceRule.kt)。

##### 删除

```
URL = http://127.0.0.1:1122/deleteReplaceRule
Method = POST
Body = [ReplaceRule]
```
##### 插入

```
URL = http://127.0.0.1:1122/saveReplaceRule
Method = POST
Body = [ReplaceRule]
```

##### 测试

返回测试文本text替换结果

```
URL = http://127.0.0.1:1122/testReplaceRule
Method = POST
Body = { rule: [ReplaceRule], text: [String] }
```

#### 搜索在线书籍

搜索结果可直接调用 `getChapterList`/`refreshToc` 加载试读目录，无需预先插入书籍。正式书的目录响应在顶层附带 `shelfBook`，试读响应省略该字段；试读后如需保存再调用 `saveBook`（请求体携带 `isSeachBook: true`），放弃试读时调用 `deleteBook` 并携带 `isSeachBook: true` 释放临时预览。

```
URL = ws://127.0.0.1:1235/searchBook
Message = { key: [String] }
```

#### 插入书籍

请求BODY内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/Book.kt)。

```
URL = http://127.0.0.1:1122/saveBook
Method = POST
```

收藏试读时请求体携带 `isSeachBook: true`，服务端只使用同源且已就绪、目录非空的试读会话入库；试读未就绪或目录为空时返回需要重新加载目录的错误，调用方应展示该失败并在重新加载目录后重试，服务端不会改用请求体中的书入库，也不会释放该试读会话。同源已在架时幂等返回已有正式行，不同源会拒绝。成功时 `data` 仍为空字符串，顶层 `shelfBook` 返回本次正式书籍行（包含已有行）；只有新上架才触发书架变更和进度上传。非试读请求保持直接保存行为。

#### 删除书籍

```
URL = http://127.0.0.1:1122/deleteBook
Method = POST
```

请求体为标准 `Book` JSON；携带 `isSeachBook: true` 时只释放该书的临时试读会话，不删除或改变书架正式书。

#### 获取书籍

```
URL = http://127.0.0.1:1122/getBookshelf?groupId=xxx
Method = GET
```

获取APP内的指定分组的书籍，留空groupId获取所有书籍。

#### 获取所有分组

```
URL = http://127.0.0.1:1122/getGroups
Method = GET
```

获取APP内的所有分组（包含默认分组和用户创建）。

#### 获取书籍章节列表

```
URL = http://127.0.0.1:1122/getChapterList?url=xxx&origin=xxx
URL = http://127.0.0.1:1122/refreshToc?url=xxx&origin=xxx
Method = GET
```

`getChapterList` 获取已有目录，`refreshToc` 重新抓取并提交目录。`url` 为书籍地址，`origin` 为书源地址；建议始终传入 `origin`。同一书址已属于其他书源时，服务端拒绝普通目录请求，书源变更必须通过显式换源操作完成。

成功时 `data` 为章节数组；目标是正式书时，响应顶层附带本次接纳的正式书行 `shelfBook`，试读响应省略该字段。

#### 获取书籍内容

```
URL = http://127.0.0.1:1122/getBookContent?url=xxx&origin=xxx&index=1&chapterUrl=yyy
Method = GET
```

`url`、`origin`、`index`、`chapterUrl` 分别指定书籍地址、书源、目录序号和实际章址。传入 `chapterUrl` 后，服务端按章址读取；章址必须仍属于该书当前目录，失效时会拒绝请求，不会按旧序号改读其他章节。

#### 获取封面

```
URL = http://127.0.0.1:1122/cover?path=xxxxx
Method = GET
```

#### 获取正文图片

```
URL = http://127.0.0.1:1122/image?url=${bookUrl}&path=${picUrl}&origin=${origin}&width=${width}
Method = GET
```

`url` 为书籍地址，`origin` 为书源地址（临时试读书据此定位所属会话，正式书按来源核验），`path` 为图片地址，`width` 可选。

#### 保存书籍进度

```
URL = http://127.0.0.1:1122/saveBookProgress
Method = POST
```

请求 BODY 为 JSON。进度字段参考[BookProgress](/data/src/commonMain/kotlin/io/legado/app/data/entities/BookProgress.kt)，并必须附带 `bookUrl`、`origin` 和 `chapterUrl`：

```json
{
  "bookUrl": "https://example.com/book/1",
  "origin": "https://example.com/source.json",
  "chapterUrl": "https://example.com/book/1/chapter/2",
  "name": "书名",
  "author": "",
  "durChapterIndex": 1,
  "durChapterPos": 120,
  "durChapterTime": 1710000000000,
  "durChapterTitle": "第二章"
}
```

服务端以书址、书源和章址确认目标；缺少任一标识、书源已更换或章址已从目录移除时会拒绝写入。`name` 和 `author` 用于展示，不能替代身份标识；空作者应传空字符串。本地书的 `origin` 默认值为 `loc_book`，请求和响应均须保留该字段，不能因取默认值而省略。同一书址的进度按 `durChapterTime` 比较，同毫秒按提交顺序接纳，较旧请求不会覆盖已接纳进度，也不通知阅读界面；成功响应始终返回实际接纳的书、进度和当前章址，当前章址缺失时返回错误，不用请求章址补全。仅新接纳的进度会通知正在阅读的界面；正式书的云端上传在进度保存成功后进行。

成功时 `data` 返回服务端实际接纳的进度：`BookProgress` 的六个既有字段（`name`、`author`、`durChapterIndex`、`durChapterPos`、`durChapterTime`、`durChapterTitle`），并保留 Web 身份字段 `bookUrl`、`origin`、`chapterUrl`：

```json
{
  "bookUrl": "https://example.com/book/1",
  "origin": "https://example.com/source.json",
  "chapterUrl": "https://example.com/book/1/chapter/2",
  "name": "书名",
  "author": "",
  "durChapterIndex": 1,
  "durChapterPos": 120,
  "durChapterTime": 1710000000000,
  "durChapterTitle": "第二章"
}
```

若请求的 `durChapterTime` 早于当前已接纳进度，响应仍成功，但 `data` 返回当前实际接纳的进度；前端只能在成功后按响应合入序号和标题，不得用请求快照覆盖书架缓存。

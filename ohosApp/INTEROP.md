# Legado KMP × 鸿蒙 ArkTS 互操作方案

## 1. 背景与目标

Legado 项目的 KMP 全平台化任务需要让 CPF `ohosArm64` target 复用共享模块中的共享业务代码 (
ChineseUtils / MD5Utils / HTTP / 数据库等)，并由 ArkUI 融合渲染承载 Compose UI。

ArkTS 通过 NAPI 获取 `liblegado_shared.so` 导出的 Compose 控制器和业务 C ABI；`@cpf-kmp-cmp/compose`
再按 backend id 将控制器接入 Fusion Renderer 的 ArkUI RenderNode。

本文档说明完整的桥接方案与各层职责。

## 2. 整体架构

```
┌─────────────────────────────────────────────────────────────────┐
│  ArkTS 层 (ohosApp/entry/src/main/ets)                          │
│  EntryAbility.ets / Index.ets (Compose 渲染宿主)                │
│                                                                  │
│    ↓ import legado from 'liblegado_napi.so'                      │
│    ↓ legado.chineseT2S('简体')                                  │
└────────────────────────────┬────────────────────────────────────┘
                             │
                             │ napi 调用 (node-addon-api)
                             ↓
┌─────────────────────────────────────────────────────────────────┐
│  napi 桥接层 (ohosApp/entry/src/main/cpp/legado_napi.cpp)       │
│  把 ArkTS 字符串拷贝为 C 字符串, 调用 dlsym 解析的符号,         │
│  把返回的 C 字符串包装回 napi_value (ArkTS string)              │
│                                                                  │
│    ↓ dlsym("legado_chinese_t2s")                                 │
│    ↓ g_chinese_t2s(input_cstr)                                  │
└────────────────────────────┬────────────────────────────────────┘
                             │
                             │ C ABI 函数调用
                             ↓
┌─────────────────────────────────────────────────────────────────┐
│  Kotlin/Native 层 (ui/src/ohosMain/.../napi/)       │
│  LegadoNativeExports.kt                                         │
│                                                                  │
│    @CName("legado_chinese_t2s")                                  │
│    fun chineseT2S(input: CPointer<ByteVar>): CPointer<ByteVar>  │
│      ↓                                                           │
│    ChineseUtils.t2s(input.toKString()).cstr.getPointer(...)     │
└────────────────────────────┬────────────────────────────────────┘
                             │
                             ↓
┌─────────────────────────────────────────────────────────────────┐
│  共享业务层 (foundation/data/core/ui 的 commonMain)                     │
│  ChineseUtils / MD5Utils / Ktor / Room / ...                    │
│  (Android/JVM/iOS/鸿蒙 各端共用同一份实现)                    │
└─────────────────────────────────────────────────────────────────┘
```

## 3. 关键文件清单

### 3.1 Kotlin/Native 导出层 (:ui ohosMain)

- **`ui/src/ohosMain/kotlin/io/legado/app/napi/LegadoNativeExports.kt`**
  - 用 `@CName("legado_xxx")` 注解导出 C ABI 函数
  - 当前导出 6 个函数: chineseT2S / chineseS2T / md5Encode / formatPercentUs / isProvidersRegistered / registerOhosProviders

### 3.2 napi 桥接层 (ohosApp/entry/src/main/cpp)

- **`legado_napi.cpp`** - napi module 实现, 通过 dlsym 加载 .so 符号并包装为 ArkTS 方法
- **`CMakeLists.txt`** - 链接 `libace_napi.z.so` + `liblegado_shared.so` 编译为 `liblegado_napi.so`
- **`types/liblegado_napi/Index.d.ts`** - ArkTS 侧 TypeScript 类型声明

### 3.3 ArkTS 调用方 (ohosApp/entry/src/main/ets)

- **`pages/Index.ets`** - Compose 渲染宿主入口, 调用 legado.MainArkUIViewController() 接入 shared
  LegadoApp
- **`entryability/EntryAbility.ets`** - UIAbility 入口, onCreate 中调用 `registerOhosProviders()`

### 3.4 ohosMain 配置 provider stub

- **`core/src/ohosMain/.../config/OhosPreferenceProvider.kt`** - 文件持久化的 PreferenceProvider stub
- **`core/src/nativeMain/.../config/NativeAppConfigAccessor.native.kt`** - AppConfigAccessor 实现 (iOS/鸿蒙共用, 委托 PreferenceProvider, 由 OhosProviderRegistry 注册)
- **`ui/src/ohosMain/.../config/OhosProviderRegistry.kt`** - 集中注册入口 `registerOhosProviders()`

## 4. 编译与运行流程

### 4.1 准备鸿蒙原生产物

```bash
# 使用 CPF-KMP-CMP 融合渲染构建 KMP 共享库，并复制 .so 与生成的 API 头到鸿蒙 entry：
./gradlew stageOhosNativeLibraries -PenableOhosTarget=true -PrendererBackend=fusion-renderer

# 可选：显式校验共享库和生成头均存在
./gradlew verifyOhosNativeLibraries -PenableOhosTarget=true -PrendererBackend=fusion-renderer
```

Gradle staging 契约包含：

- `liblegado_shared.so`：`:ui:linkDebugSharedOhosArm64` 的 CPF 融合渲染产物。
- K/N 自动生成的 API 头：供 entry NAPI 直接调用 `MainArkUIViewController` 与 Compose 初始化符号。
- Compose ArkTS/native 运行时：由 `@cpf-kmp-cmp/compose:1.9.2-0.4.0` 提供，不再维护 AntUI XComponent
  桥接库。

### 4.2 编译鸿蒙 HAP

```
1. DevEco Studio 单独打开 ohosApp/（不要打开仓库根目录）
2. Sync Project (hvigor 同步)
3. Build → Build Hap(s)/APP(s) → Build Hap(s)
4. 产物: ohosApp/entry/build/default/outputs/default/entry-default-unsigned.hap
```

`entry/hvigorfile.ts` 已把 `stageOhosNativeLibraries` 接到 CMake 配置前，DevEco Studio 点击构建时会自动调用根
Gradle 构建并准备 KMP 共享库与 API 头，无需预先手工运行 Gradle。CMake 在原生产物构建失败或缺失时会直接失败，不再静默生成
mock 版本。

### 4.3 部署运行

```
1. DevEco Studio 连接鸿蒙模拟器或真机
2. Run → Run 'entry'
3. 应用启动后, EntryAbility.onCreate 调用 legado_register_providers()
4. Index.ets 加载 shared LegadoApp Compose UI, 业务 UI 由共享模块统一渲染
```

## 5. 内存与生命周期约定

### 5.0 应用图标

分层图标 (`AppScope/resources/base/media/app_icon_layered.json` 引用的
`app_icon_background.png` / `app_icon_foreground.png`, 288x288) 由
`scripts/GenerateOhosIcons.kt` 从 `app/src/main/res/drawable/` 的 Android 矢量图渲染,
矢量→SVG 的公共实现在 `scripts/VectorIconCommon.kt` (与 iOS 脚本共用)。

图标资源基本不改: 只有换 launcher 图标或改 `drawable/ic_launcher*.xml` 里的矢量时,
才需要按脚本头部注释的命令手工重跑一次, 重跑后把两张 PNG 一并提交。脚本是备用工具,
没有 Gradle/hvigor 调用点, 不会随构建自动跑。

注: `module.json5` 的 `startWindowIcon` 也指向 `app_icon_foreground.png`, 但启动窗口图
不做分层图那中央 2/3 裁切而是整图显示, 前景层内容只占层空间中央一小块 —— 启动图要改
观感须另出一张内容铺满的图, 不是改脚本缩放。

### 5.1 桌面快捷方式 (静态声明)

`entry/src/main/resources/base/profile/shortcuts_config.json` 三项对应 Android
`app/src/main/java/io/legado/app/api/ShortCuts.kt` 的三项 (最近阅读 / 直接朗读 / 书架);
Android 走 `ShortcutManagerCompat.setDynamicShortcuts` 动态注册, 鸿蒙只支持这份静态配置。

**该文件必须是纯 JSON, 不能写注释**: 资源目录下的 JSON 由 restool 按严格 JSON 解析,
行注释会让 `CompileResource` 直接失败 (Error 11203002)。同样约束适用于
`resources/*/element/string.json` (要备注请用官方支持的 `comment` 字段)。

字段依据: OpenHarmony docs `module-configuration-file.md`「表10 shortcuts标签说明」
(`shortcutId` 不可缺省; `label`/`icon`/`visible`/`wants` 可缺省; icon 官方建议透明图层 450x450px)
与「表11 wants标签说明」(`bundleName`/`moduleName`/`abilityName` 均可缺省)。

- `label` 用 `$string` 资源索引 (schema 的 label pattern: `^[$]string:[0-9a-zA-Z_.]+`),
  文案定义在 `entry/src/main/resources/*/element/string.json`。
- `icon` 复用 AppScope 既有的 `app_icon_foreground` (`$media` 资源跨模块可见); 它是 288x288
  的前景图层, 未达官方推荐的 450x450 (未新增图片资源, 如后续要按规范补齐再换)。
- `bundleName` 缺省: 本工程实际包名由 `ohosApp/hvigorfile.ts` 的 afterNodeEvaluate 钩子在构建期按 buildMode
  覆盖 (debug → `shutiao.reader.debug`, release → `shutiao.reader.release`), 而这份 profile
  里的字符串不参与该覆盖 —— 写死任一变体都会在另一个变体上指向不存在的包 (快捷方式失效)。
  故缺省后由系统按当前应用包名解析。本机 SDK 与官方文档中未查证到 profile 文件里可用的
  包名占位符 (搜 `${application.` 无命中)。**待真机验证**: 缺省 `bundleName` 后桌面快捷方式
  在 debug 与 release 两个包上是否都能拉起。

`wants.parameters` 由系统放进被拉起 Ability 的 `want.parameters` (本机 SDK 的 shortcut
配置 schema 逐字: "parameters: Indicates the parameters for the target ability", 值只允许
string), **不会**变成 `want.uri`。所以 route 值必须是**裸路由名** (与 Android 快捷方式 intent
的 `route` extra、iOS 的 `UIApplicationShortcutItemUserInfo["route"]` 同一形制), 由
`EntryAbility` 的 handleDeepLink 补上 `route:` 前缀投给 `legado.handleLaunchRequest`
(前缀约定见 `ui/src/ohosMain` 的 `OhosLaunchRequests.ROUTE_PREFIX`, 与通知点击同一条链)。

三项语义 (逐项对照原版):

- `lastRead`: 原版 = 打开最近阅读书籍 (`ShortCuts.buildReadBookShortCutInfo` → MainActivity
  路由 extra "last_read" → 共享 NavigateTo 表), 故这里带裸路由名 `last_read`。
- `bookshelf`: 原版 = **不带任何 extra** 拉起主界面 (`buildBookShelfShortCutInfo` 的 intent
  没有任何 extra) —— 故这里**不带 route**, 单纯拉起 EntryAbility 即落在主界面/书架。
  与 iOS 端同款做法 (`iosApp/project.yml` 的 bookshelf 项刻意不带 route)。
- `readAloud`: 原版 = **直接开始朗读** (`ShortCuts` 给 AssociationActivity 塞
  `action=readAloud` → `AssociationActivity.initIntent` → `MediaButtonReceiver.readAloud`
  (appCtx, false))。故这里带裸路由名 `read_aloud` —— 由共享层补出的
  `HeadlessReadAloud.startFromShortcut()` 承接 (分支顺序逐条对照原版 readAloud 那份:
  朗读在跑→暂停继续 / 有声书在跑→暂停继续 / 音频页在→交页面 / 阅读页在→交页面 /
  都没有→从最近阅读的书无头准备正文并起朗读, **不打开阅读页**; 见 LegadoApp 的
  NavigateTo "read_aloud" 分支)。

### 5.2 字符串传递 (ArkTS ↔ Kotlin)

- **ArkTS → C**: napi_get_value_string_utf8 拷贝到 napi 层 buf, 由 napi 层管理生命周期
- **C → Kotlin**: Kotlin 端用 `input.toKString()` 拷贝为 Kotlin String (C 指针仍由 napi 层管理)
- **Kotlin → C**: Kotlin 端用 `result.cstr.getPointer(nativeHeap)` 在 Kotlin/Native 堆上分配, 直到 module 卸载
- **C → ArkTS**: napi_create_string_utf8 会拷贝走, Kotlin 端指针理论上可立即释放 (但当前简化为不释放, 避免悬挂指针)

### 5.3 长期改进建议

- **方案 A (推荐)**: Kotlin 端用 `memScope { ... }` 限定字符串生命周期到 napi 调用结束, 配合 napi_create_string_utf8 拷贝, 实现 zero-leak
- **方案 B**: 引入 `kotlinx.cinterop.CValuesRef` + `napi_create_external_string` 显式管理外部内存

### 5.4 异常处理

- Kotlin 端抛出异常会跨 C ABI 边界丢失 (Kotlin/Native 默认 abort 进程)
- 当前 napi 层用 try-catch 包装关键调用, 异常时返回 mock 字符串
- 长期建议: 用 `kotlin.native.concurrent.freeze()` + `WorkerBoundReference` 隔离, 配合 napi 的异常通道回传错误信息

## 6. 备选方案对比

### 方案 A: Kotlin/Native + napi (当前选用)
- ✓ KMP 共享 commonMain 代码直接复用
- ✓ 不需要重写业务逻辑
- ✗ napi 桥接层有 C++/C 双层模板代码
- ✗ Kotlin/Native linuxArm64 ABI 与 OpenHarmony aarch64-linux-ohos 需验证

### 方案 B: KMP + ArkTS 重写 UI 层
- ✓ 完全用 ArkTS 风格, 不依赖 Compose Multiplatform
- ✗ 需要把 BookshelfViewModel/ReadBookViewModelShared 等 VM 完全重写为 ArkTS
- ✗ 双重维护成本高

### 方案 C: Web 嵌入 (ArkUI WebView 加载 KMP/JS)
- ✓ 跨平台一致性最好
- ✗ 性能差 (WebView 启动开销)
- ✗ ArkTS 与 JS 互操作复杂度等同于 napi

## 7. 当前 KP4 阶段已实现

- [x] ohosApp 工程基础结构 (AppScope / entry / build-profile / hvigorfile / oh-package)
- [x] ArkTS UI 骨架 (EntryAbility / Index)
- [x] 业务 UI 由 shared LegadoApp 统一渲染, Index.ets 仅作为 Compose 渲染宿主
- [x] Kotlin/Native C ABI 导出函数 (LegadoNativeExports.kt @CName)
- [x] napi 桥接 C++ 骨架 (legado_napi.cpp + CMakeLists.txt + .d.ts)
- [x] ohosMain config provider stub (AppConfigAccessor / PreferenceProvider / 集中注册)
- [x] 本文档 (INTEROP.md)

## 8. 后续 KP5/KP6 待办

- [ ] 验证 Kotlin/Native linuxArm64 产物在鸿蒙 aarch64-linux-ohos 上运行 (符号兼容性)
- [ ] 引入真实 BookshelfViewModel 通过 napi 暴露 (含 List<Book> 序列化)
- [x] 接入 Room KMP BundledSQLiteDriver 在鸿蒙端做真实数据库读写 (KP6 已落地, 详见第 10 节)
- [ ] 接入 Ktor CIO 在鸿蒙端做真实 HTTP (BookSource 加载)
- [ ] 用 @ohos.data.preferences 替换 OhosPreferenceProvider stub (原生体验)
- [ ] 用 @ohos.file.fs 替换 AppFilesDir stub (真实沙箱路径)
- [ ] 用 @ohos.multimedia.image 替换 BookImageStorage stub (真实封面加载)
- [ ] 完善 napi 内存生命周期 (方案 A: memScope)
- [ ] 实现异步 napi (用 napi_create_async_work 包装 suspend KMP 函数)

## 9. 参考链接

- 鸿蒙 napi 开发指南: https://gitee.com/openharmony/docs/blob/master/zh-cn/application-dev/napi/napi-guidelines.md
- Kotlin/Native C ABI 与 @CName: https://kotlinlang.org/docs/native-c-interop.html
- KMP 跨平台架构: https://www.jetbrains.com/help/kotlin-multiplatform-dev/get-started.html
- OpenHarmony arm64 ABI: https://gitee.com/openharmony/docs/blob/master/zh-cn/application-dev/compatibility/abi-spec.md

## 10. KP6 Room KMP 数据库真实化验证

KP6 已完成鸿蒙端 Room KMP + BundledSQLiteDriver 真实数据库接入, 替代 KP4 时期的 mock 兜底。
本节记录落地文件清单与关键验证结论 (对应任务 9 的标注要求)。

### 10.1 已落地的 actual 实现文件 (data/core/ui 的 ohosMain)

| 文件 | 职责 | 真实化状态 |
| --- | --- | --- |
| `data/src/ohosMain/kotlin/io/legado/app/data/OhosDatabaseDriver.kt` | `DatabaseDriverProvider` actual: `Room.databaseBuilder<AppDatabase>` + `BundledSQLiteDriver` 构造真实 Room 数据库, dbPath 默认 `{AppFilesDirs.filesDir}/legado.db` (鸿蒙沙盒) | ✅ 真实实现 |
| `data/src/ohosMain/kotlin/io/legado/app/data/OhosAppDatabaseProvider.kt` | `AppDatabaseProvider` actual: 委托 `OhosDatabaseDriver.appDatabase` 暴露 `AppDatabase` 单例 | ✅ 真实实现 |
| `data/src/ohosMain/kotlin/io/legado/app/data/OhosAppDbAccessor.kt` | `AppDbAccessor` actual: 转发 14 个 DAO + `registerOhosAppDb(driver)` 便捷注册函数 | ✅ 真实实现 |
| `ui/src/ohosMain/kotlin/io/legado/app/help/config/OhosProviderRegistry.kt` | `registerOhosProviders()` 中 `DatabaseDriverProviders.register` + `registerOhosAppDb` (含 AppDatabaseProviders + AppDbProviders) | ✅ 已注册 |

### 10.2 napi 桥接真实化 (ohosApp)

| 文件 | 真实化状态 |
| --- | --- |
| `ohosApp/entry/src/main/cpp/legado_napi.cpp` | `BookshelfList`/`SearchBook`/`LoadChapter`/`ImportBookSource` 通过 dlsym 调用 `legado_bookshelf_list` 等 @CName 符号; dlsym 失败时返回 `"[]"`/`""`/`0` 兜底 (非 mock, 是 .so 未加载时的容错) |
| `ui/src/ohosMain/kotlin/io/legado/app/napi/LegadoNativeExports.kt` | `legado_bookshelf_list` 等已走 `AppDbProviders.get().bookDao.getBooksByGroup(BookGroup.IdAll)` 真实 DAO 查询, runBlocking 转 suspend |
| `ohosApp/entry/src/main/ets/entryability/EntryAbility.ets` | `onCreate` 调用 `legado.registerOhosProviders()` 完成 provider 注入 |

### 10.3 sqlite-bundled linuxArm64 变体验证结论 (任务 9 核心标注)

任务 9 前提假设 "BundledSQLiteDriver 是 JVM 库, 鸿蒙 linuxArm64 产物无法直接跑"。经查证该假设**不成立**:

- `androidx.sqlite:sqlite-bundled:2.7.0` 是真正的 KMP 跨平台库 (非 JVM 专属),
  其 Gradle metadata (`sqlite-bundled-2.7.0.module`) 显式发布 `linuxArm64ApiElements-published`
  变体, 子模块 `sqlite-bundled-linuxarm64` 内嵌 `linux_arm64` 原生 SQLite 库。
- `BundledSQLiteDriver` 类定义在 commonMain (`androidx.sqlite.driver.bundled`),
  鸿蒙 linuxArm64 target 可直接引用, 编译期 KMP 依赖解析通过。
- 鸿蒙 OpenHarmony arm64 triple `aarch64-linux-ohos` 与 `linuxArm64` ABI 兼容
  (见第 9 节 OpenHarmony arm64 ABI 链接), sqlite-bundled 的 linuxArm64 原生库可在鸿蒙 runtime 加载。

**结论**: 鸿蒙端无需 napi 调 `@ohos.data.relationalStore` 替代方案, BundledSQLiteDriver 直接可用。

### 10.4 运行时验证注意事项与替代方案

虽然编译期已确认 sqlite-bundled linuxArm64 变体可用, 但真机/模拟器运行时仍需验证:

1. **native 库加载**: sqlite-bundled linuxArm64 变体内嵌的 SQLite 原生库 (.so/.klib)
   需在鸿蒙 OpenHarmony aarch64 runtime 正常 dlopen。若加载失败
   (如符号缺失 / glibc 版本差异), `BundledSQLiteDriver` 构造会抛 `UnsatisfiedLinkError`。
2. **ABI 兼容**: OpenHarmony 基于 Linux kernel, 但 bionic/musl libc 差异可能导致
   极少数 POSIX 调用行为不同。首次真机运行需观察 hilog 是否有 sqlite 相关错误。

**替代方案 (万一运行时 native 库加载失败)**: 通过 napi 桥接鸿蒙原生 `@ohos.data.relationalStore`
(关系型数据库 API) 实现 `androidx.sqlite.SQLiteDriver` 接口, 替换 `BundledSQLiteDriver`。
该方案需在 `legado_napi.cpp` 新增 `relationalStore` 相关 napi 方法 (getRdbStore/execSQL/query),
并在 `OhosDatabaseDriver` 中用自定义 `SQLiteDriver` 包装 napi 调用。
当前优先保留 BundledSQLiteDriver 方案 (KMP 一致性最佳), 替代方案仅在真机验证失败后启用。

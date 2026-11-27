package io.legado.app.exception

/**
 * 导入判重拒绝 (书已在架 / 书架已有同名同作者的另一本书)。
 *
 * 专用类型只为让批处理在"复制/写盘前预判"阶段仍按原语义停批, **不按提示文案字符串识别**;
 * 显示文案与 [NoStackTraceException] 完全相同, 既有按基类捕获的调用方行为不变。
 */
class DuplicateBookException(msg: String) : NoStackTraceException(msg)

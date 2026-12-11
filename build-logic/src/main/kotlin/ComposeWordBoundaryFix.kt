package io.legado.buildlogic

import com.android.build.api.instrumentation.AsmClassVisitorFactory
import com.android.build.api.instrumentation.ClassContext
import com.android.build.api.instrumentation.ClassData
import com.android.build.api.instrumentation.InstrumentationParameters
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * 长按选词取分词器词边界，且不把相邻标点并入选区。
 *
 * 修正目标是平台长按的方向（AOSP Editor.selectCurrentWord 只用 WordIterator 的
 * getBeginning/getEnd，不做标点分组扩张），并非逐情形等价：
 * - 边界只在 emoji 序列内部继续桥接，两侧都是字母数字不再跳过（ui-text 1.13.0 起同形）；
 * - 词首包装改用不带两词合并的口径，按点位于词首时不再回退到前一个词；
 * - 词首计算只在按点本身落在标点上时才取标点组起点，此时选中整个标点组而非单字符。
 *
 * 词尾仍用依赖原逻辑：两词共用边界时选区落到后一个词到尾，空白处落在前一个词。
 *
 * 适配 ui-text-android 1.11.2（升级到自带 emoji 桥接判定的版本后应复核并删除本修正）。
 * 修正只作用于 Android 打包的依赖字节码，不修改 Gradle 缓存或业务选区状态。
 */
abstract class ComposeWordBoundaryFix : AsmClassVisitorFactory<InstrumentationParameters.None> {

    private enum class Target { BACKWARD, FORWARD, BOUNDARY }

    override fun isInstrumentable(classData: ClassData): Boolean =
        classData.className == WORD_ITERATOR_NAME ||
            classData.className == WORD_BOUNDARY_NAME ||
            classData.className == PARAGRAPH_NAME

    override fun createClassVisitor(
        classContext: ClassContext,
        nextClassVisitor: ClassVisitor,
    ): ClassVisitor {
        // 依赖里另有稳定类，借它确认被改写的实现仍在，改名或移除时构建期失败。
        return when (classContext.currentClassData.className) {
            PARAGRAPH_NAME -> {
                check(classContext.loadClassData(WORD_ITERATOR_NAME) != null) {
                    "Compose 词边界实现已改名或移除，须复核依赖修正"
                }
                nextClassVisitor
            }
            WORD_BOUNDARY_NAME -> wordBoundaryVisitor(nextClassVisitor)
            else -> wordIteratorVisitor(nextClassVisitor)
        }
    }

    private fun wordBoundaryVisitor(next: ClassVisitor): ClassVisitor =
        object : ClassVisitor(Opcodes.ASM9, next) {
            private var matched = false

            override fun visitMethod(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                exceptions: Array<out String>?,
            ): MethodVisitor? {
                val delegate = super.visitMethod(access, name, descriptor, signature, exceptions)
                if (name != "getWordStart") return delegate
                check(descriptor == "(L$WORD_ITERATOR;I)I" && (access and Opcodes.ACC_STATIC) != 0) {
                    "Compose 词首方法签名已变化，须复核依赖修正：$descriptor"
                }
                matched = true
                return replacing(delegate, 2, 3) { emitWordStart(it) }
            }

            override fun visitEnd() {
                check(matched) { "Compose 词首方法缺失，须复核依赖修正" }
                super.visitEnd()
            }
        }

    private fun wordIteratorVisitor(next: ClassVisitor): ClassVisitor =
        object : ClassVisitor(Opcodes.ASM9, next) {
            private val fields = mutableMapOf<String, String>()
            private var hasOffsetCheck = false
            private var hasOneWordStart = false
            private val targets = mutableSetOf<Target>()

            override fun visitField(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                value: Any?,
            ): FieldVisitor? {
                fields[name] =
                    if ((access and Opcodes.ACC_STATIC) == 0) descriptor else "static:$descriptor"
                return super.visitField(access, name, descriptor, signature, value)
            }

            override fun visitMethod(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                exceptions: Array<out String>?,
            ): MethodVisitor? {
                val delegate = super.visitMethod(access, name, descriptor, signature, exceptions)
                if (name == "checkOffsetIsValid" && descriptor == "(I)V") {
                    hasOffsetCheck = (access and Opcodes.ACC_STATIC) == 0
                    return delegate
                }
                if (name == "getPrevWordBeginningOnTwoWordsBoundary") {
                    check(descriptor == "(I)I" && (access and Opcodes.ACC_STATIC) == 0) {
                        "Compose 词首包装方法签名已变化，须复核依赖修正：$descriptor"
                    }
                    checkFields()
                    hasOneWordStart = true
                    return replacing(delegate, 3, 2) { emitOneWordStart(it) }
                }
                val target = when (name) {
                    "prevBoundary" -> Target.BACKWARD
                    "nextBoundary" -> Target.FORWARD
                    "isBoundary" -> Target.BOUNDARY
                    else -> return delegate
                }
                val expected = if (target == Target.BOUNDARY) "(I)Z" else "(I)I"
                check(descriptor == expected && (access and Opcodes.ACC_STATIC) == 0) {
                    "Compose 词边界方法签名已变化，须复核依赖修正：$name$descriptor"
                }
                checkFields()
                targets += target
                val locals = if (target == Target.BOUNDARY) 2 else 3
                return replacing(delegate, 4, locals) {
                    if (target == Target.BOUNDARY) emitBoundary(it) else emitWalk(it, target == Target.BACKWARD)
                }
            }

            override fun visitEnd() {
                check(targets == Target.entries.toSet() && hasOneWordStart) {
                    "Compose 词边界方法不完整，须复核依赖修正：$targets"
                }
                check(hasOffsetCheck) { "Compose 词边界校验方法已变化，须复核依赖修正" }
                checkFields()
                super.visitEnd()
            }

            private fun checkFields() {
                check(
                    fields["charSequence"] == "Ljava/lang/CharSequence;" &&
                        fields["start"] == "I" &&
                        fields["end"] == "I" &&
                        fields["iterator"] == "Ljava/text/BreakIterator;"
                ) { "Compose 词边界字段已变化，须复核依赖修正：$fields" }
            }
        }

    /** 丢弃原方法体，写出替换实现；方法头（名称、描述符、签名、异常）仍由下游 visitor 保留。 */
    private fun replacing(
        delegate: MethodVisitor,
        maxStack: Int,
        maxLocals: Int,
        body: (MethodVisitor) -> Unit,
    ): MethodVisitor = object : MethodVisitor(Opcodes.ASM9) {
        override fun visitCode() {
            delegate.visitCode()
            body(delegate)
        }

        override fun visitMaxs(ignoredStack: Int, ignoredLocals: Int) {
            delegate.visitMaxs(maxStack, maxLocals)
        }

        override fun visitEnd() {
            delegate.visitEnd()
        }
    }

    /** 词首计算：按点落在标点上才取标点组起点，否则取词首。 */
    private fun emitWordStart(visitor: MethodVisitor) {
        val word = Label()
        val store = Label()
        val result = Label()
        visitor.visitVarInsn(Opcodes.ALOAD, 0)
        visitor.visitVarInsn(Opcodes.ILOAD, 1)
        visitor.visitMethodInsn(
            Opcodes.INVOKEVIRTUAL,
            WORD_ITERATOR,
            "isOnPunctuation",
            "(I)Z",
            false,
        )
        visitor.visitJumpInsn(Opcodes.IFEQ, word)
        visitor.visitVarInsn(Opcodes.ALOAD, 0)
        visitor.visitVarInsn(Opcodes.ILOAD, 1)
        visitor.visitMethodInsn(
            Opcodes.INVOKEVIRTUAL,
            WORD_ITERATOR,
            "getPunctuationBeginning",
            "(I)I",
            false,
        )
        visitor.visitJumpInsn(Opcodes.GOTO, store)
        visitor.visitLabel(word)
        visitor.visitVarInsn(Opcodes.ALOAD, 0)
        visitor.visitVarInsn(Opcodes.ILOAD, 1)
        visitor.visitMethodInsn(
            Opcodes.INVOKEVIRTUAL,
            WORD_ITERATOR,
            "getPrevWordBeginningOnTwoWordsBoundary",
            "(I)I",
            false,
        )
        visitor.visitLabel(store)
        visitor.visitVarInsn(Opcodes.ISTORE, 2)
        visitor.visitVarInsn(Opcodes.ILOAD, 2)
        visitor.visitInsn(Opcodes.ICONST_M1)
        visitor.visitJumpInsn(Opcodes.IF_ICMPNE, result)
        visitor.visitVarInsn(Opcodes.ILOAD, 1)
        visitor.visitInsn(Opcodes.IRETURN)
        visitor.visitLabel(result)
        visitor.visitVarInsn(Opcodes.ILOAD, 2)
        visitor.visitInsn(Opcodes.IRETURN)
    }

    /** 词首包装：按点位于词首时停在按点，不回退到相邻的前一个词。 */
    private fun emitOneWordStart(visitor: MethodVisitor) {
        visitor.visitVarInsn(Opcodes.ALOAD, 0)
        visitor.visitVarInsn(Opcodes.ILOAD, 1)
        visitor.visitInsn(Opcodes.ICONST_0)
        visitor.visitMethodInsn(
            Opcodes.INVOKESPECIAL,
            WORD_ITERATOR,
            "getBeginning",
            "(IZ)I",
            false,
        )
        visitor.visitInsn(Opcodes.IRETURN)
    }

    /** prevBoundary / nextBoundary：逐级取值，emoji 序列内部边界才继续。 */
    private fun emitWalk(visitor: MethodVisitor, backwards: Boolean) {
        visitor.visitVarInsn(Opcodes.ALOAD, 0)
        visitor.visitVarInsn(Opcodes.ILOAD, 1)
        visitor.visitMethodInsn(
            Opcodes.INVOKESPECIAL,
            WORD_ITERATOR,
            "checkOffsetIsValid",
            "(I)V",
            false,
        )
        val loop = Label()
        val done = Label()
        visitor.visitInsn(Opcodes.ICONST_M1)
        visitor.visitVarInsn(Opcodes.ISTORE, 2)
        visitor.visitLabel(loop)
        visitor.visitVarInsn(Opcodes.ALOAD, 0)
        visitor.visitFieldInsn(
            Opcodes.GETFIELD,
            WORD_ITERATOR,
            "iterator",
            "Ljava/text/BreakIterator;",
        )
        visitor.visitVarInsn(Opcodes.ILOAD, 1)
        visitor.visitMethodInsn(
            Opcodes.INVOKEVIRTUAL,
            BREAK_ITERATOR,
            if (backwards) "preceding" else "following",
            "(I)I",
            false,
        )
        visitor.visitVarInsn(Opcodes.ISTORE, 2)
        visitor.visitVarInsn(Opcodes.ILOAD, 2)
        visitor.visitInsn(Opcodes.ICONST_M1)
        visitor.visitJumpInsn(Opcodes.IF_ICMPEQ, done)
        emitShouldBridge(visitor, 2)
        visitor.visitJumpInsn(Opcodes.IFEQ, done)
        visitor.visitVarInsn(Opcodes.ILOAD, 2)
        visitor.visitVarInsn(Opcodes.ISTORE, 1)
        visitor.visitJumpInsn(Opcodes.GOTO, loop)
        visitor.visitLabel(done)
        visitor.visitVarInsn(Opcodes.ILOAD, 2)
        visitor.visitInsn(Opcodes.IRETURN)
    }

    /** isBoundary：分词器边界且不属于 emoji 序列内部。 */
    private fun emitBoundary(visitor: MethodVisitor) {
        val notBoundary = Label()
        visitor.visitVarInsn(Opcodes.ALOAD, 0)
        visitor.visitVarInsn(Opcodes.ILOAD, 1)
        visitor.visitMethodInsn(
            Opcodes.INVOKESPECIAL,
            WORD_ITERATOR,
            "checkOffsetIsValid",
            "(I)V",
            false,
        )
        visitor.visitVarInsn(Opcodes.ALOAD, 0)
        visitor.visitFieldInsn(
            Opcodes.GETFIELD,
            WORD_ITERATOR,
            "iterator",
            "Ljava/text/BreakIterator;",
        )
        visitor.visitVarInsn(Opcodes.ILOAD, 1)
        visitor.visitMethodInsn(
            Opcodes.INVOKEVIRTUAL,
            BREAK_ITERATOR,
            "isBoundary",
            "(I)Z",
            false,
        )
        visitor.visitJumpInsn(Opcodes.IFEQ, notBoundary)
        emitShouldBridge(visitor, 1)
        visitor.visitJumpInsn(Opcodes.IFNE, notBoundary)
        visitor.visitInsn(Opcodes.ICONST_1)
        visitor.visitInsn(Opcodes.IRETURN)
        visitor.visitLabel(notBoundary)
        visitor.visitInsn(Opcodes.ICONST_0)
        visitor.visitInsn(Opcodes.IRETURN)
    }

    private fun emitShouldBridge(visitor: MethodVisitor, offsetSlot: Int) {
        visitor.visitVarInsn(Opcodes.ALOAD, 0)
        visitor.visitFieldInsn(
            Opcodes.GETFIELD,
            WORD_ITERATOR,
            "charSequence",
            "Ljava/lang/CharSequence;",
        )
        visitor.visitVarInsn(Opcodes.ALOAD, 0)
        visitor.visitFieldInsn(Opcodes.GETFIELD, WORD_ITERATOR, "start", "I")
        visitor.visitVarInsn(Opcodes.ALOAD, 0)
        visitor.visitFieldInsn(Opcodes.GETFIELD, WORD_ITERATOR, "end", "I")
        visitor.visitVarInsn(Opcodes.ILOAD, offsetSlot)
        visitor.visitMethodInsn(
            Opcodes.INVOKESTATIC,
            EMOJI_BRIDGE,
            "shouldBridge",
            "(Ljava/lang/CharSequence;III)Z",
            false,
        )
    }

    private companion object {
        /** 类筛选走点分全限定名，字节码指令走斜杠内部名。 */
        const val WORD_ITERATOR_NAME = "androidx.compose.ui.text.android.selection.WordIterator"
        const val WORD_BOUNDARY_NAME = "androidx.compose.ui.text.android.selection.WordBoundary_androidKt"
        const val PARAGRAPH_NAME = "androidx.compose.ui.text.AndroidParagraph"
        const val WORD_ITERATOR = "androidx/compose/ui/text/android/selection/WordIterator"
        const val BREAK_ITERATOR = "java/text/BreakIterator"
        const val EMOJI_BRIDGE = "io/legado/app/help/ComposeWordBridge"
    }
}

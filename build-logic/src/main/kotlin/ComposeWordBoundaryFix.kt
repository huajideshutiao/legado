package io.legado.buildlogic

import com.android.build.api.instrumentation.AsmClassVisitorFactory
import com.android.build.api.instrumentation.ClassContext
import com.android.build.api.instrumentation.ClassData
import com.android.build.api.instrumentation.InstrumentationParameters
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * 长按选词取分词器词边界，且不把相邻标点并入选区。
 *
 * 修正目标是平台长按的方向（AOSP Editor.selectCurrentWord 只用 WordIterator 的
 * getBeginning/getEnd，不做标点分组扩张），仅保留两处项目差异：
 * - 词首计算只在按点本身落在标点上时才取标点组起点，此时选中整个标点组而非单字符；
 * - 词首包装改用不带两词合并的口径，按点位于词首时不再回退到前一个词。
 *
 * 词尾与 emoji 边界桥接沿用 AndroidX ui-text 1.13.0 原实现。
 * 修正只作用于 Android 打包的依赖字节码，不修改 Gradle 缓存或业务选区状态。
 */
abstract class ComposeWordBoundaryFix : AsmClassVisitorFactory<InstrumentationParameters.None> {

    override fun isInstrumentable(classData: ClassData): Boolean =
        classData.className == WORD_ITERATOR_NAME ||
            classData.className == WORD_BOUNDARY_NAME

    override fun createClassVisitor(
        classContext: ClassContext,
        nextClassVisitor: ClassVisitor,
    ): ClassVisitor = when (classContext.currentClassData.className) {
        WORD_BOUNDARY_NAME -> wordBoundaryVisitor(nextClassVisitor)
        else -> wordIteratorVisitor(nextClassVisitor)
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
            private var matched = false
            private var hasGetBeginning = false

            override fun visitMethod(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                exceptions: Array<out String>?,
            ): MethodVisitor? {
                val delegate = super.visitMethod(access, name, descriptor, signature, exceptions)
                if (name == "getPrevWordBeginningOnTwoWordsBoundary") {
                    check(descriptor == "(I)I" && (access and Opcodes.ACC_STATIC) == 0) {
                        "Compose 词首包装方法签名已变化，须复核依赖修正：$descriptor"
                    }
                    matched = true
                    return replacing(delegate, 3, 2) { emitOneWordStart(it) }
                }
                if (name == "getBeginning" && descriptor == "(IZ)I" && (access and Opcodes.ACC_STATIC) == 0) {
                    hasGetBeginning = true
                }
                return delegate
            }

            override fun visitEnd() {
                check(matched) { "Compose 词首包装方法缺失，须复核依赖修正" }
                check(hasGetBeginning) { "Compose 词首内部方法缺失，须复核依赖修正" }
                super.visitEnd()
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

    private companion object {
        /** 类筛选走点分全限定名，字节码指令走斜杠内部名。 */
        const val WORD_ITERATOR_NAME = "androidx.compose.ui.text.android.selection.WordIterator"
        const val WORD_BOUNDARY_NAME = "androidx.compose.ui.text.android.selection.WordBoundary_androidKt"
        const val WORD_ITERATOR = "androidx/compose/ui/text/android/selection/WordIterator"
    }
}

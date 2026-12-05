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
 * AndroidX ui-text 已识别的单侧词边界优先于相邻标点分组。
 * 标点组内部、空白及双词共享边界沿用依赖行为。
 *
 * 适配 ui-text-android 1.11.2 的 WordBoundary.android.kt；升级须复核方法结构及
 * AndroidParagraph 的调用关系（调用方改名或改走其他实现不在结构检查范围内）。
 * 修正只作用于 Android 打包的依赖字节码，不修改 Gradle 缓存或业务选区状态。
 */
abstract class ComposeWordBoundaryFix : AsmClassVisitorFactory<InstrumentationParameters.None> {
    override fun isInstrumentable(classData: ClassData): Boolean =
        classData.className == WORD_BOUNDARY || classData.className == ANDROID_PARAGRAPH

    override fun createClassVisitor(
        classContext: ClassContext,
        nextClassVisitor: ClassVisitor,
    ): ClassVisitor {
        if (classContext.currentClassData.className == ANDROID_PARAGRAPH) {
            check(classContext.loadClassData(WORD_BOUNDARY) != null) {
                "Compose 选词实现位置已变化，须复核依赖修正"
            }
            return nextClassVisitor
        }
        return object : ClassVisitor(Opcodes.ASM9, nextClassVisitor) {
            private var matchedMethods = 0

            override fun visitMethod(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                exceptions: Array<out String>?,
            ): MethodVisitor? {
                val delegate = super.visitMethod(access, name, descriptor, signature, exceptions)
                val calls = when (name) {
                    "getWordStart" -> listOf(
                        "prevBoundary(I)I",
                        "isOnPunctuation(I)Z",
                        "getPunctuationBeginning(I)I",
                        "getPrevWordBeginningOnTwoWordsBoundary(I)I",
                    )
                    "getWordEnd" -> listOf(
                        "nextBoundary(I)I",
                        "isAfterPunctuation(I)Z",
                        "getPunctuationEnd(I)I",
                        "getNextWordEndOnTwoWordBoundary(I)I",
                    )
                    else -> return delegate
                }
                check(descriptor == "(L$WORD_ITERATOR;I)I" && (access and Opcodes.ACC_STATIC) != 0) {
                    "Compose 选词边界签名已变化，须复核依赖修正：$name$descriptor"
                }
                matchedMethods++
                return object : MethodVisitor(Opcodes.ASM9, delegate) {
                    private val originalCalls = mutableListOf<String>()

                    override fun visitCode() {
                        super.visitCode()
                        // 只在分词器确认 offset 本身为单侧词首或词尾时返回。
                        val continueWithPunctuation = Label()
                        super.visitVarInsn(Opcodes.ALOAD, 0)
                        super.visitVarInsn(Opcodes.ILOAD, 1)
                        super.visitMethodInsn(
                            Opcodes.INVOKEVIRTUAL,
                            WORD_ITERATOR,
                            calls.last().substringBefore('('),
                            "(I)I",
                            false,
                        )
                        super.visitVarInsn(Opcodes.ILOAD, 1)
                        super.visitJumpInsn(Opcodes.IF_ICMPNE, continueWithPunctuation)
                        super.visitVarInsn(Opcodes.ILOAD, 1)
                        super.visitInsn(Opcodes.IRETURN)
                        super.visitLabel(continueWithPunctuation)
                    }

                    override fun visitMethodInsn(
                        opcode: Int,
                        owner: String,
                        name: String,
                        descriptor: String,
                        isInterface: Boolean,
                    ) {
                        if (owner == WORD_ITERATOR) originalCalls += name + descriptor
                        super.visitMethodInsn(opcode, owner, name, descriptor, isInterface)
                    }

                    override fun visitEnd() {
                        check(originalCalls == calls) {
                            "Compose 选词边界实现已变化，须复核依赖修正：$originalCalls"
                        }
                        super.visitEnd()
                    }
                }
            }

            override fun visitEnd() {
                check(matchedMethods == 2) { "Compose 词首、词尾方法不完整，须复核依赖修正" }
                super.visitEnd()
            }
        }
    }

    private companion object {
        const val WORD_BOUNDARY = "androidx.compose.ui.text.android.selection.WordBoundary_androidKt"
        const val ANDROID_PARAGRAPH = "androidx.compose.ui.text.AndroidParagraph"
        const val WORD_ITERATOR = "androidx/compose/ui/text/android/selection/WordIterator"
    }
}

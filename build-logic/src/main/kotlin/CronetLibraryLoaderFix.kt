package io.legado.buildlogic

import com.android.build.api.instrumentation.AsmClassVisitorFactory
import com.android.build.api.instrumentation.ClassContext
import com.android.build.api.instrumentation.ClassData
import com.android.build.api.instrumentation.InstrumentationParameters
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

abstract class CronetLibraryLoaderFix : AsmClassVisitorFactory<InstrumentationParameters.None> {

    override fun isInstrumentable(classData: ClassData): Boolean =
        classData.className == TARGET_CLASS_NAME

    override fun createClassVisitor(
        classContext: ClassContext,
        nextClassVisitor: ClassVisitor,
    ): ClassVisitor = object : ClassVisitor(Opcodes.ASM9, nextClassVisitor) {
        private var replacedCalls = 0

        override fun visitMethod(
            access: Int,
            name: String,
            descriptor: String,
            signature: String?,
            exceptions: Array<out String>?,
        ): MethodVisitor? {
            val delegate = super.visitMethod(access, name, descriptor, signature, exceptions)
            return object : MethodVisitor(Opcodes.ASM9, delegate) {
                override fun visitMethodInsn(
                    opcode: Int,
                    owner: String,
                    name: String,
                    descriptor: String,
                    isInterface: Boolean,
                ) {
                    if (
                        opcode == Opcodes.INVOKESTATIC &&
                        owner == SYSTEM_OWNER &&
                        name == LOAD_LIBRARY_NAME &&
                        descriptor == LOAD_LIBRARY_DESCRIPTOR
                    ) {
                        replacedCalls++
                        super.visitMethodInsn(
                            Opcodes.INVOKESTATIC,
                            CRONET_LOADER_OWNER,
                            LOAD_LIBRARY_NAME,
                            LOAD_LIBRARY_DESCRIPTOR,
                            false,
                        )
                    } else {
                        super.visitMethodInsn(opcode, owner, name, descriptor, isInterface)
                    }
                }
            }
        }

        override fun visitEnd() {
            check(replacedCalls == EXPECTED_CALL_COUNT) {
                "CronetLibraryLoader loadLibrary 调用点数量变化：期望 $EXPECTED_CALL_COUNT，实际 $replacedCalls，须复核依赖字节码"
            }
            super.visitEnd()
        }
    }

    private companion object {
        const val TARGET_CLASS_NAME = "org.chromium.net.impl.CronetLibraryLoader"
        const val SYSTEM_OWNER = "java/lang/System"
        const val LOAD_LIBRARY_NAME = "loadLibrary"
        const val LOAD_LIBRARY_DESCRIPTOR = "(Ljava/lang/String;)V"
        const val CRONET_LOADER_OWNER = "io/legado/app/lib/cronet/CronetLoader"
        const val EXPECTED_CALL_COUNT = 2
    }
}

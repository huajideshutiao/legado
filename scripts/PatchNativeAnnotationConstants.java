import org.jetbrains.org.objectweb.asm.ClassReader;
import org.jetbrains.org.objectweb.asm.ClassWriter;
import org.jetbrains.org.objectweb.asm.Opcodes;
import org.jetbrains.org.objectweb.asm.tree.AbstractInsnNode;
import org.jetbrains.org.objectweb.asm.tree.ClassNode;
import org.jetbrains.org.objectweb.asm.tree.FieldInsnNode;
import org.jetbrains.org.objectweb.asm.tree.FrameNode;
import org.jetbrains.org.objectweb.asm.tree.InsnList;
import org.jetbrains.org.objectweb.asm.tree.LineNumberNode;
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode;
import org.jetbrains.org.objectweb.asm.tree.MethodNode;
import org.jetbrains.org.objectweb.asm.tree.LabelNode;
import org.jetbrains.org.objectweb.asm.tree.TypeInsnNode;
import org.jetbrains.org.objectweb.asm.tree.VarInsnNode;

import org.jetbrains.kotlin.ir.IrElement;
import org.jetbrains.kotlin.ir.declarations.IrClass;
import org.jetbrains.kotlin.ir.expressions.IrAnnotation;
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall;
import org.jetbrains.kotlin.ir.expressions.IrExpression;
import org.jetbrains.kotlin.ir.expressions.impl.IrAnnotationImpl;
import org.jetbrains.kotlin.ir.types.IrType;
import org.jetbrains.kotlin.ir.util.IrElementConstructorIndicator;
import org.jetbrains.kotlin.ir.util.IrUtilsKt;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * 给 Kotlin/Native 编译器补回「注解类构造调用」的常量转换。
 *
 * 根因: 2.4.21 fork 的 IrBasedDescriptorsKt.toConstantValue 只把 IrAnnotation 转成
 * AnnotationValue; 而 @Entity(indices = [Index(...)]) 里嵌套的 Index(...) 在 IR 中是普通
 * IrConstructorCall, 于是 NativeSuspendFunctionsLowering 经 FunctionDescriptor
 * .isRestrictedSuspendFunction 读扩展接收者类型注解时抛 IllegalStateException,
 * :ui:linkReleaseSharedOhosArm64 失败。2.3.20 的同一方法按 IrConstructorCall 处理, 2.4.x
 * 改成 IrAnnotation 后漏掉了这一支。
 *
 * 补法 (等价恢复旧能力, 不改判据, 不 hardcode Room/Index, 不复制常量转换实现):
 *   1. 本类的 normalizeAnnotationArgument 就是补丁本体: 用当前 IR API 把「注解类的构造调用」
 *      归一化成 IrAnnotation (同 symbol/type/source, arguments 与 typeArguments 原样整表复制,
 *      因此 indexInParameters 对齐、默认参数空槽与参数顺序都不变); 其余元素原样返回。
 *   2. javac 编译本类后, 只把该方法的 MethodNode 整体搬进 IrBasedDescriptorsKt (保留 javac
 *      生成的栈帧), 并在 toConstantValue 开头插入 aload_0 / invokestatic / astore_0 三条直线指令。
 *      归一化后的元素随即被原有的 `is IrAnnotation` 分支接住, 走同一个 toAnnotationDescriptor,
 *      参数过滤与递归常量转换仍只有原实现一处; 原方法的其余字节码一行未改。
 *
 * 用法:
 *   patch &lt;kotlin-native-compiler-embeddable.jar&gt; &lt;输出目录&gt;
 *     输出: org/jetbrains/kotlin/ir/descriptors/IrBasedDescriptorsKt.class (修正后的字节码)
 *           IrBasedDescriptorsKt.class.sha256 (被读取的原 class 摘要, 供 agent 在 premain 核对)
 *
 * 输出由根 build.gradle.kts 的 prepareOhosNativeAnnotationAgent 作为资源打包进小型 agent JAR,
 * 由 -javaagent 在链接 JVM 内于目标类首次加载前替换。本工具只读取传入的 jar 并输出上述两个文件 (不写 jar,
 * 也不碰 ~/.konan 原件); 复用编译器 jar 自带的 shaded ASM 与 IR 类, 无额外依赖。
 */
public final class PatchNativeAnnotationConstants {

    static final String PATCHER_CLASS = "PatchNativeAnnotationConstants";
    static final String CLASS_NAME = "org/jetbrains/kotlin/ir/descriptors/IrBasedDescriptorsKt";
    static final String CLASS_ENTRY = CLASS_NAME + ".class";
    /** 原目标 class 的 SHA-256 元数据 (agent 在 premain 与运行时 classpath 上的同类比对) */
    static final String DIGEST_FILE = "IrBasedDescriptorsKt.class.sha256";
    static final String TO_CONSTANT_VALUE = "toConstantValue";
    static final String TO_CONSTANT_VALUE_DESC =
            "(Lorg/jetbrains/kotlin/ir/IrElement;)Lorg/jetbrains/kotlin/resolve/constants/ConstantValue;";
    static final String TO_ANNOTATION_DESC = "toAnnotationDescriptor";
    static final String TO_ANNOTATION_DESC_DESC = "(Lorg/jetbrains/kotlin/ir/expressions/IrAnnotation;)"
            + "Lorg/jetbrains/kotlin/descriptors/annotations/AnnotationDescriptor;";

    /** 搬入目标类的归一化方法: 名字与签名在补丁前后必须一致 */
    static final String HELPER = "normalizeAnnotationArgument";
    static final String HELPER_DESC =
            "(Lorg/jetbrains/kotlin/ir/IrElement;)Lorg/jetbrains/kotlin/ir/IrElement;";

    static final String IR_ANNOTATION = "org/jetbrains/kotlin/ir/expressions/IrAnnotation";
    static final String IR_CONSTRUCTOR_CALL = "org/jetbrains/kotlin/ir/expressions/IrConstructorCall";

    public static void main(String[] args) throws IOException, NoSuchAlgorithmException {
        if (args.length == 3 && "patch".equals(args[0])) {
            patch(Paths.get(args[1]), Paths.get(args[2]));
            return;
        }
        System.err.println("用法: patch <kotlin-native-compiler-embeddable.jar> <输出目录>");
        System.exit(2);
    }

    /**
     * 补丁本体: 把注解类的构造调用归一化成 IrAnnotation, 其他元素原样返回。
     *
     * 只归一化注解类, 不把任意构造调用伪装成注解: 非注解类构造调用仍返回原元素, 由
     * toConstantValue 原有的错误分支处理。真正的 IrAnnotation 直接返回, 与改动前完全一致。
     */
    static IrElement normalizeAnnotationArgument(IrElement element) {
        if (!(element instanceof IrConstructorCall)) {
            return element;
        }
        IrConstructorCall call = (IrConstructorCall) element;
        if (call instanceof IrAnnotation) {
            return element;
        }
        IrClass owner = IrUtilsKt.getParentAsClass(call.getSymbol().getOwner());
        if (!IrUtilsKt.isAnnotationClass(owner)) {
            return element;
        }
        IrAnnotationImpl annotation = new IrAnnotationImpl(
                IrElementConstructorIndicator.INSTANCE,
                call.getStartOffset(),
                call.getEndOffset(),
                call.getType(),
                call.getOrigin(),
                call.getSource(),
                call.getConstructorTypeArgumentsCount(),
                call.getSymbol());
        // 整表复制: 保持 indexInParameters 对齐、默认参数空槽与参数顺序
        List<IrExpression> arguments = annotation.getArguments();
        arguments.clear();
        arguments.addAll(call.getArguments());
        List<IrType> typeArguments = annotation.getTypeArguments();
        typeArguments.clear();
        typeArguments.addAll(call.getTypeArguments());
        return annotation;
    }

    /** 改一处调用点 + 搬入归一化方法, 写出单个 .class。 */
    static void patch(Path jarPath, Path outDir) throws IOException, NoSuchAlgorithmException {
        byte[] originalBytes = readClassBytes(jarPath);
        ClassNode target = parse(originalBytes);
        MethodNode toConstantValue = findMethod(target, TO_CONSTANT_VALUE, TO_CONSTANT_VALUE_DESC);
        check(toConstantValue != null, "未找到 " + TO_CONSTANT_VALUE + TO_CONSTANT_VALUE_DESC + " —— 编译器版本不符");
        check(findMethod(target, HELPER, HELPER_DESC) == null, "该类已包含 " + HELPER + ", 拒绝重复打补丁");
        check(findMethod(target, TO_ANNOTATION_DESC, TO_ANNOTATION_DESC_DESC) != null,
                "未找到 " + TO_ANNOTATION_DESC + TO_ANNOTATION_DESC_DESC + " —— 上游签名已变");

        // 原分支必须还在: 归一化后的 IrAnnotation 由它接住
        check(countTypeInsn(toConstantValue, Opcodes.INSTANCEOF, IR_ANNOTATION) == 1,
                TO_CONSTANT_VALUE + " 中 instanceof IrAnnotation 命中次数不为 1");
        check(countTypeInsn(toConstantValue, Opcodes.INSTANCEOF, IR_CONSTRUCTOR_CALL) == 0,
                TO_CONSTANT_VALUE + " 中已存在 instanceof IrConstructorCall, 结构已变");

        MethodNode helper = findMethod(readOwnClassNode(), HELPER, HELPER_DESC);
        check(helper != null, "补丁器自身缺少 " + HELPER + HELPER_DESC + " —— 补丁源码与工具不一致");
        checkSelfContained(helper);
        helper.access = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC;

        AbstractInsnNode entry = firstRealInsn(toConstantValue);
        check(entry != null, TO_CONSTANT_VALUE + " 没有可插入的指令");
        InsnList prologue = new InsnList();
        prologue.add(new VarInsnNode(Opcodes.ALOAD, 0));
        prologue.add(new MethodInsnNode(Opcodes.INVOKESTATIC, CLASS_NAME, HELPER, HELPER_DESC, false));
        prologue.add(new VarInsnNode(Opcodes.ASTORE, 0));
        toConstantValue.instructions.insertBefore(entry, prologue);

        target.methods.add(helper);

        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        target.accept(writer);
        Path out = outDir.resolve(CLASS_ENTRY);
        Files.createDirectories(out.getParent());
        Files.write(out, writer.toByteArray());
        // 原 class 摘要: agent 在 premain 与实际系统 classpath 上的目标类比对, 确认链接 JVM
        // 用的就是这份被读取过的编译器 (而不是仅靠构建脚本的 glob 假设)
        String originalDigest = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(originalBytes));
        Files.writeString(outDir.resolve(DIGEST_FILE), originalDigest + System.lineSeparator());
        System.out.println("[native-patch] 已搬入 " + HELPER + " 并在 " + TO_CONSTANT_VALUE
                + " 开头调用 -> " + out + " (原类 sha256=" + originalDigest + ")");
    }

    static byte[] readClassBytes(Path jarPath) throws IOException {
        byte[] data = null;
        int hits = 0;
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            for (JarEntry entry : Collections.list(jar.entries())) {
                if (!CLASS_ENTRY.equals(entry.getName())) {
                    continue;
                }
                hits++;
                try (InputStream in = jar.getInputStream(entry)) {
                    data = in.readAllBytes();
                }
            }
        }
        check(hits == 1, jarPath + " 中 " + CLASS_ENTRY + " 命中 " + hits + " 次 (期望 1)");
        return data;
    }

    static ClassNode readOwnClassNode() throws IOException {
        try (InputStream in = PatchNativeAnnotationConstants.class.getResourceAsStream(PATCHER_CLASS + ".class")) {
            check(in != null, "无法定位补丁器自身的 class, 需从编译输出目录运行");
            return parse(in.readAllBytes());
        }
    }

    static ClassNode parse(byte[] data) {
        ClassNode cn = new ClassNode();
        new ClassReader(data).accept(cn, 0);
        return cn;
    }

    static MethodNode findMethod(ClassNode cn, String name, String desc) {
        for (MethodNode method : cn.methods) {
            if (method.name.equals(name) && method.desc.equals(desc)) {
                return method;
            }
        }
        return null;
    }

    static AbstractInsnNode firstRealInsn(MethodNode method) {
        for (AbstractInsnNode node = method.instructions.getFirst(); node != null; node = node.getNext()) {
            if (!isMeta(node)) {
                return node;
            }
        }
        return null;
    }

    static boolean isMeta(AbstractInsnNode node) {
        return node instanceof LabelNode || node instanceof LineNumberNode || node instanceof FrameNode;
    }

    static int countTypeInsn(MethodNode method, int opcode, String type) {
        int hits = 0;
        for (AbstractInsnNode node = method.instructions.getFirst(); node != null; node = node.getNext()) {
            if (node.getOpcode() == opcode && node instanceof TypeInsnNode && type.equals(((TypeInsnNode) node).desc)) {
                hits++;
            }
        }
        return hits;
    }

    /**
     * 搬入的方法必须自洽: 不得引用补丁器自身。归一化只依赖目标 jar 里的 IR 类,
     * 一旦出现对补丁器的方法/字段/类型引用, 就说明补丁源码结构变了, 直接失败。
     */
    static void checkSelfContained(MethodNode method) {
        for (AbstractInsnNode node = method.instructions.getFirst(); node != null; node = node.getNext()) {
            String referenced = null;
            if (node instanceof MethodInsnNode) {
                referenced = ((MethodInsnNode) node).owner;
            } else if (node instanceof FieldInsnNode) {
                referenced = ((FieldInsnNode) node).owner;
            } else if (node instanceof TypeInsnNode) {
                referenced = ((TypeInsnNode) node).desc;
            }
            check(!PATCHER_CLASS.equals(referenced), method.name + " 引用了补丁器自身: " + referenced);
        }
    }

    static void check(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException("[native-patch] " + message);
        }
    }
}

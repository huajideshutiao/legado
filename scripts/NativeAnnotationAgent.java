import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.ProtectionDomain;
import java.util.HexFormat;

/**
 * 鸿蒙 Kotlin/Native 链接 JVM 的补丁 agent: 目标类首次 define 前把预生成字节码交回 JVM。
 *
 * 补丁的内容、根因与归一化语义见 scripts/PatchNativeAnnotationConstants.java; 本类只做替换,
 * 运行时不依赖 ASM、Kotlin IR 或生成器代码。
 *
 * 约束:
 * - premain 抛异常即终止 JVM; transform 抛出的异常按 java.lang.instrument 规范会被吞掉,
 *   不能作为失败通道, 故校验全在 premain。
 * - 补丁资源用独立文件名: 与原类同路径打包会被系统 classpath 上的原类遮蔽。
 * - 只处理首次 define (classBeingRedefined 为 null): 补丁新增了私有方法, 不能 redefine。
 * - 校验的是「同一份字节码」: 生成器记录它读到的原 class 摘要, 这里读系统 classpath 上的
 *   同名资源比对, 配置改动导致换了编译器时直接失败。
 *
 * 参数: 无 (-javaagent:<jar> 不带参数)。
 */
public final class NativeAnnotationAgent implements ClassFileTransformer {

    /** 目标类内部名 (Kotlin/Native 编译器内 IR 到 descriptor 的桥接) */
    static final String TARGET_CLASS = "org/jetbrains/kotlin/ir/descriptors/IrBasedDescriptorsKt";

    /**
     * 补丁资源刻意用独立名字: 若按原类路径打包, getResourceAsStream 可能读回系统 classpath
     * 上的原类, 而非本 jar 内的补丁字节码。
     */
    static final String PATCH_RESOURCE = "patches/IrBasedDescriptorsKt.class.bin";

    /** 生成器实际读取的原目标 class 摘要 (十六进制文本) */
    static final String DIGEST_RESOURCE = "patches/IrBasedDescriptorsKt.class.sha256";

    private final byte[] patch;

    private NativeAnnotationAgent(byte[] patch) {
        this.patch = patch;
    }

    public static void premain(String agentArgs, Instrumentation instrumentation)
            throws IOException, NoSuchAlgorithmException {
        String expectedDigest = readExpectedDigest();
        String actualDigest = sha256Hex(readClasspathTargetClass());
        if (!expectedDigest.equalsIgnoreCase(actualDigest)) {
            throw new IOException("[native-agent] 链接 JVM 上的目标类与补丁不匹配, 拒绝继续。"
                    + "\n  补丁对应: " + expectedDigest
                    + "\n  实际读取: " + actualDigest
                    + "\n  (kotlin.native.home/数据目录等配置可能改用了别的编译器)");
        }
        byte[] patch = readPatch();
        instrumentation.addTransformer(new NativeAnnotationAgent(patch));
        System.out.println("[native-agent] 已注册: 目标类摘要校验通过 (" + actualDigest
                + "), 命中 " + TARGET_CLASS + " 时替换为 " + patch.length + " 字节");
    }

    /**
     * 只替换目标类的首次定义。补丁新增了私有方法, 只适合 defineClass 前替换;
     * redefine/retransform (classBeingRedefined 非 null) 一律不处理。
     */
    @Override
    public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        if (classBeingRedefined != null || !TARGET_CLASS.equals(className)) {
            return null;
        }
        System.out.println("[native-agent] 替换 " + className + ": " + classfileBuffer.length
                + " -> " + patch.length + " 字节");
        return patch;
    }

    /** 读生成器记录的原 class 摘要。 */
    private static String readExpectedDigest() throws IOException {
        try (InputStream in = openResource(DIGEST_RESOURCE)) {
            String text = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII).trim();
            if (text.isEmpty()) {
                throw new IOException("[native-agent] 摘要资源为空: " + DIGEST_RESOURCE);
            }
            return text;
        }
    }

    /**
     * 读链接 JVM 系统 classpath 上的目标类字节码。只读资源, 不加载也不初始化该类。
     */
    private static byte[] readClasspathTargetClass() throws IOException {
        try (InputStream in = ClassLoader.getSystemResourceAsStream(TARGET_CLASS + ".class")) {
            if (in == null) {
                throw new IOException("[native-agent] 系统 classpath 上找不到 " + TARGET_CLASS
                        + ".class, agent 可能被注入到了错误的目标 JVM");
            }
            return in.readAllBytes();
        }
    }

    private static byte[] readPatch() throws IOException {
        try (InputStream in = openResource(PATCH_RESOURCE)) {
            byte[] bytes = in.readAllBytes();
            if (bytes.length == 0) {
                throw new IOException("[native-agent] 补丁资源为空: " + PATCH_RESOURCE);
            }
            return bytes;
        }
    }

    private static InputStream openResource(String name) throws IOException {
        InputStream in = NativeAnnotationAgent.class.getClassLoader().getResourceAsStream(name);
        if (in == null) {
            throw new IOException("[native-agent] agent JAR 内缺少资源 " + name);
        }
        return in;
    }

    private static String sha256Hex(byte[] data) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
}

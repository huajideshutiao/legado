package dalvik.system

/** Signature-only type: desktop extensions must be converted by the host, not execute DEX directly. */
@Suppress("UNUSED_PARAMETER")
open class DexClassLoader(
    dexPath: String?,
    optimizedDirectory: String?,
    librarySearchPath: String?,
    parent: ClassLoader?,
) : ClassLoader(parent) {
    init {
        throw UnsupportedOperationException("Desktop does not execute DEX through dalvik.system.DexClassLoader")
    }
}

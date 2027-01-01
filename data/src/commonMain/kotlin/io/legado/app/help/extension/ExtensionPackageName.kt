package io.legado.app.help.extension

/** Android 包名契约: 至少两段, 每段字母开头, 仅字母/数字/下划线。 */
private val EXTENSION_PACKAGE_NAME = Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+""")

fun isValidExtensionPackageName(pkgName: String): Boolean = EXTENSION_PACKAGE_NAME.matches(pkgName)

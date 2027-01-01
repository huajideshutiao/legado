@file:Suppress("unused")

package org.jsoup.parser

import com.fleeksoft.ksoup.parser.Tag as KsTag

public class Tag internal constructor(internal val ksoupTag: KsTag) {

    public fun normalName(): String = ksoupTag.normalName()

    public fun name(): String = ksoupTag.name()

    public fun getName(): String = ksoupTag.name()

    override fun equals(other: Any?): Boolean =
        this === other || (other is Tag && other.ksoupTag == ksoupTag)

    override fun hashCode(): Int = ksoupTag.hashCode()
}

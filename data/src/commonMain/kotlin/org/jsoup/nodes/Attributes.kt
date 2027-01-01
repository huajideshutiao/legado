@file:Suppress("unused")

package org.jsoup.nodes

import com.fleeksoft.ksoup.nodes.Attributes as KsAttributes

public open class Attributes internal constructor(
    internal val ksoupAttributes: KsAttributes,
) : Iterable<Attribute> {

    public constructor() : this(KsAttributes())

    override fun iterator(): Iterator<Attribute> = asList().iterator()

    public fun asList(): List<Attribute> = ksoupAttributes.asList().map { Attribute(it) }

    public fun size(): Int = ksoupAttributes.size()

    public fun isEmpty(): Boolean = ksoupAttributes.isEmpty()

    public operator fun get(key: String): String = ksoupAttributes.get(key)

    public fun hasKey(key: String): Boolean = ksoupAttributes.hasKey(key)

    override fun equals(other: Any?): Boolean =
        this === other || (other is Attributes && other.ksoupAttributes == ksoupAttributes)

    override fun hashCode(): Int = ksoupAttributes.hashCode()
}

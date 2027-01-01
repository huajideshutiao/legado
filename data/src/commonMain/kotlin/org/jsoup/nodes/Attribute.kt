@file:Suppress("unused")

package org.jsoup.nodes

import com.fleeksoft.ksoup.nodes.Attribute as KsAttribute

public open class Attribute internal constructor(
    internal val ksoupAttribute: KsAttribute,
) : Map.Entry<String, String> {

    public constructor(key: String, value: String) : this(KsAttribute(key, value))

    override val key: String
        get() = ksoupAttribute.key

    override val value: String
        get() = ksoupAttribute.value

    public fun setKey(key: String) {
        ksoupAttribute.setKey(key)
    }

    public fun setValue(newValue: String): String = ksoupAttribute.setValue(newValue)

    override fun equals(other: Any?): Boolean =
        this === other || (other is Attribute && other.ksoupAttribute == ksoupAttribute)

    override fun hashCode(): Int = ksoupAttribute.hashCode()

    override fun toString(): String = ksoupAttribute.toString()
}

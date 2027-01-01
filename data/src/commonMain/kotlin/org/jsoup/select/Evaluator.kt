@file:Suppress("unused")

package org.jsoup.select

import com.fleeksoft.ksoup.select.Evaluator as KsEvaluator

public open class Evaluator internal constructor(internal val ksoupEvaluator: KsEvaluator) {
    public class Tag(tagName: String) : Evaluator(KsEvaluator.Tag(tagName))

    public class Id(id: String) : Evaluator(KsEvaluator.Id(id))

    public class Class(className: String) : Evaluator(KsEvaluator.Class(className))
}

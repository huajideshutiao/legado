// SPDX-License-Identifier: GPL-3.0-only
package io.legado.app.help.compat

import io.legado.app.utils.toStringArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/** Schema 来源：FongMi/TV cdc311120b03c310f8b475ae89108b6e178a052d SpiderDialog.java。 */
data class CatVodDialogOptions(
    val title: String,
    val message: String,
    val copyable: Boolean,
    val cancelable: Boolean,
    val qrcode: String?,
    val qrcodeSize: Int,
    val image: String,
    val inputs: List<Input>,
    val buttons: List<Button>,
    val defaultButtons: Boolean,
) {
    data class Choice(val value: String, val label: String)
    data class Button(val id: String, val label: String, val close: Boolean, val fields: Set<String>, val enabled: Boolean)
    data class Validation(val kind: Kind, val limit: Int = 0) {
        enum class Kind { REQUIRED, MIN_LENGTH, MAX_LENGTH, MIN_ITEMS, MAX_ITEMS }
    }
    data class Input(
        val name: String,
        val type: String,
        val label: String,
        val helperText: String,
        val required: Boolean,
        val min: Int,
        val max: Int,
        val choices: List<Choice>,
        val enabled: Boolean,
        val value: JsonElement,
    ) {
        fun checkValue(value: JsonElement): JsonElement {
            if (type == "multiselect") {
                val checked = value as? JsonArray
                    ?: throw IllegalArgumentException("Dialog multiselect values must be string arrays")
                val ids = checked.map { it.string() }
                require(ids.all { it.isNotEmpty() } && ids.toSet().size == ids.size) {
                    "Dialog multiselect values must be unique option strings"
                }
                ids.forEach(::getChoice)
                return JsonArray(choices.filter { it.value in ids }.map { JsonPrimitive(it.value) })
            }
            val text = value.string()
            if (choices.isNotEmpty()) getChoice(text)
            return value
        }

        private fun getChoice(value: String) {
            require(value.isEmpty() || choices.any { it.value == value }) { "Unknown dialog select value: $value" }
        }

        fun validate(): Validation? {
            val multiple = type == "multiselect"
            val text = if (multiple) "" else value.string()
            val length = if (multiple) (value as JsonArray).size else text.toStringArray().size
            return when {
                required && (if (multiple) length == 0 else text.isBlank()) -> Validation(Validation.Kind.REQUIRED)
                length > 0 && length < min -> Validation(if (multiple) Validation.Kind.MIN_ITEMS else Validation.Kind.MIN_LENGTH, min)
                length > max -> Validation(if (multiple) Validation.Kind.MAX_ITEMS else Validation.Kind.MAX_LENGTH, max)
                else -> null
            }
        }
    }

    data class Update(val options: CatVodDialogOptions, val errors: Map<String, String?>, val close: Boolean)

    fun inputEvent(button: String): String = buildJsonObject {
        put("button", button)
        put("values", JsonObject(inputs.associate { it.name to it.value }))
    }.toString()

    fun withValue(name: String, value: JsonElement): CatVodDialogOptions = copy(
        inputs = inputs.map { if (it.name == name) it.copy(value = it.checkValue(value)) else it },
    )

    /** title 不在上游 callback patch 契约内；未知字段不产生额外行为。 */
    fun applyUpdate(button: Button, update: String?): Update {
        val patch = update?.let { Json.parseToJsonElement(it).obj() } ?: JsonObject(emptyMap())
        val values = patch["values"]?.obj().orEmpty()
        values.keys.forEach { name -> require(inputs.any { it.name == name }) { "Unknown dialog input: $name" } }
        val inputStates = states(patch["inputs"], "name", inputs.associate { it.name to it.enabled })
        val buttonStates = states(patch["buttons"], "id", buttons.associate { it.id to it.enabled })
        val errors = patch["errors"]?.obj().orEmpty().mapValues { (name, value) ->
            require(inputs.any { it.name == name }) { "Unknown dialog input: $name" }
            if (value == JsonNull) null else value.string()
        }
        val next = copy(
            message = patch["message"]?.string() ?: message,
            qrcode = patch["qrcode"]?.let(::qrcode) ?: qrcode,
            image = patch["image"]?.let(::image) ?: image,
            inputs = inputs.map {
                it.copy(value = values[it.name]?.let(it::checkValue) ?: it.value, enabled = inputStates[it.name] ?: it.enabled)
            },
            buttons = buttons.map { it.copy(enabled = buttonStates[it.id] ?: it.enabled) },
        )
        return Update(next, errors, patch.flag("close", button.close) && errors.values.none { !it.isNullOrEmpty() })
    }

    companion object {
        const val DEFAULT_QRCODE_SIZE = 220

        fun parse(source: String, hasCallback: Boolean): CatVodDialogOptions {
            val json = Json.parseToJsonElement(source).obj()
            val names = HashSet<String>()
            val inputs = json["inputs"]?.array()?.map { item ->
                val field = item.obj()
                val name = field.getValue("name").string()
                require(name.isNotBlank() && names.add(name)) { "Dialog input names must be nonempty and unique" }
                val type = field.optString("type", "text")
                require(type in setOf("text", "password", "phone", "number", "textarea", "select", "multiselect")) {
                    "Unsupported dialog input type: $type"
                }
                val multiple = type == "multiselect"
                val min = field.limit(if (multiple) "minItems" else "minLength", 0)
                val max = field.limit(if (multiple) "maxItems" else "maxLength", Int.MAX_VALUE)
                require(max >= min) { "Invalid dialog input limits" }
                val choiceIds = HashSet<String>()
                val choices = if (multiple || type == "select") {
                    val options = field.getValue("options").array()
                    require(options.isNotEmpty()) { "Dialog choices require at least one option" }
                    options.map { option ->
                        val choice = option.obj()
                        val value = choice.getValue("value").string()
                        val label = (choice["label"] ?: JsonPrimitive(value)).string()
                        require(value.isNotBlank() && choiceIds.add(value)) { "Dialog option values must be nonempty unique strings" }
                        require(label.isNotBlank()) { "Dialog option labels must be nonempty strings" }
                        Choice(value, label)
                    }
                } else emptyList()
                val value = field["value"] ?: if (multiple) JsonArray(emptyList()) else JsonPrimitive("")
                Input(name, type, field.optString("label", name), field.optString("helperText"), field.flag("required", false),
                    min, max, choices, field.flag("enabled", true), value).let { it.copy(value = it.checkValue(value)) }
            }.orEmpty()
            val ids = HashSet<String>()
            val buttons = if ("buttons" in json) {
                val entries = json.getValue("buttons").array()
                require(entries.size in 1..3) { "Dialog requires 1 to 3 buttons" }
                entries.map { item ->
                    val button = item.obj()
                    val id = button.getValue("id").string()
                    val label = button.getValue("label").string()
                    require(id.isNotBlank() && label.isNotBlank() && ids.add(id)) { "Dialog buttons require unique ids and nonempty labels" }
                    val close = button.flag("close", true)
                    require(close || hasCallback) { "Nonclosing dialog buttons require callback" }
                    val fields = button["validate"]?.array()?.map { it.string() }?.toSet() ?: names
                    fields.forEach { require(it in names) { "Unknown dialog input: $it" } }
                    Button(id, label, close, fields, button.flag("enabled", true))
                }
            } else listOf(Button("ok", "", true, names, true))
            val size = json.qrcodeSize(DEFAULT_QRCODE_SIZE)
            return CatVodDialogOptions(json.optString("title"), json.optString("message"), json.flag("copyable", false),
                json.flag("cancelable", true), json["qrcode"]?.let(::qrcode), size,
                json["image"]?.let(::image).orEmpty(), inputs, buttons, "buttons" !in json)
        }

        private fun states(value: JsonElement?, key: String, current: Map<String, Boolean>): Map<String, Boolean> {
            val result = LinkedHashMap<String, Boolean>()
            value?.array()?.forEach {
                val entry = it.obj()
                val id = entry.getValue(key).string()
                require(id in current) { "Unknown dialog $key: $id" }
                require(id !in result) { "Duplicate dialog $key update" }
                result[id] = entry.flag("enabled", current.getValue(id))
            }
            return result
        }

        private fun qrcode(value: JsonElement): String = value.string().also {
            require(it.isNotBlank()) { "Dialog qrcode must be a nonempty string" }
        }
        private fun image(value: JsonElement): String = value.string().also {
            require(it.isEmpty() || it.startsWith("data:image/") && it.contains(";base64,")) {
                "Dialog image requires a base64 image data URI"
            }
        }
        private fun JsonElement.obj() = this as? JsonObject ?: throw IllegalArgumentException("Dialog requires a JSON object")
        private fun JsonElement.array() = this as? JsonArray ?: throw IllegalArgumentException("Dialog requires a JSON array")
        private fun JsonElement.string(): String {
            require(this is JsonPrimitive && isString) { "Dialog values must be strings" }
            return content
        }
        private fun JsonObject.optString(key: String, fallback: String = ""): String = when (val value = this[key]) {
            null, JsonNull -> fallback
            is JsonPrimitive -> value.content
            else -> value.toString()
        }
        private fun JsonObject.flag(key: String, fallback: Boolean): Boolean {
            val value = this[key] ?: return fallback
            require(value is JsonPrimitive && !value.isString) { "Dialog $key must be a boolean" }
            return value.booleanOrNull ?: throw IllegalArgumentException("Dialog $key must be a boolean")
        }
        private fun JsonObject.qrcodeSize(fallback: Int): Int {
            val value = this["qrcodeSize"] ?: return fallback
            val number = (value as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
            require(number != null && number >= 1 && number <= DEFAULT_QRCODE_SIZE && number.toInt().toDouble() == number) {
                "Dialog qrcodeSize must be a whole number from 1 to $DEFAULT_QRCODE_SIZE"
            }
            return number.toInt()
        }

        private fun JsonObject.limit(key: String, fallback: Int): Int {
            val value = this[key] ?: return fallback
            val number = (value as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
            require(number != null && number >= 0 && number <= Int.MAX_VALUE && number.toInt().toDouble() == number) {
                "Invalid dialog input limit: $key"
            }
            return number.toInt()
        }
    }
}

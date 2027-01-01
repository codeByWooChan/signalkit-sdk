package io.github.codebywoochan.signalkit.rules

import kotlinx.serialization.json.Json

/**
 * JSON encoding of [RuleDefinition]. Unknown keys are ignored so that rules written by a newer
 * version can still be read.
 *
 * [decode] throws `kotlinx.serialization.SerializationException` (an [IllegalArgumentException])
 * for malformed input. Decoded rules are not validated; run [RuleValidator] before use.
 */
public object RuleJson {
    public const val FORMAT_VERSION: Int = 1

    internal val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        classDiscriminator = "kind"
    }

    public fun encode(definition: RuleDefinition): String = json.encodeToString(RuleDefinition.serializer(), definition)
    public fun decode(text: String): RuleDefinition = json.decodeFromString(RuleDefinition.serializer(), text)
}

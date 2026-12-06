package io.legado.app.data.repository

import kotlinx.serialization.json.Json

/**
 * 零反射 JSON 编解码（R8 安全）。所有导出包、合并快照、声线区间与归档句子
 * 统一走这里；字段名由 kotlinx.serialization 生成的描述符固化，不依赖
 * Gson/Java 反射，避免 Release 混淆后退化为短字母键或 LinkedTreeMap。
 */
internal object RaJsonCodec {

    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        isLenient = false
    }

    inline fun <reified T> encode(value: T): String = json.encodeToString(value)

    inline fun <reified T> decode(text: String): T = json.decodeFromString(text)
}

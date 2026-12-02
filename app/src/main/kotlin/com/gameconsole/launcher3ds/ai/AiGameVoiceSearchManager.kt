package com.gameconsole.launcher3ds.ai

import android.os.Handler
import android.os.Looper
import com.gameconsole.launcher3ds.model.GridSlotItem
import com.gameconsole.launcher3ds.model.PlatformType
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 🎙️ 掌机“零打字”语义搜游戏 & 语音点播引擎
 * 优先调用 DeepSeek v4.1 Flash / 兼容 API 解析自然语言点播意图；
 * 未配置 API Key 或离线时自动无缝降级为本地别名+模糊关键词引擎。
 */
object AiGameVoiceSearchManager {
    private val executor = Executors.newCachedThreadPool()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val gson = Gson()

    data class IndexedGame(
        val slot: GridSlotItem,
        val folderId: String? = null,
        val folderTitle: String? = null
    )

    data class MatchedGameItem(
        val game: IndexedGame,
        val note: String
    )

    data class SearchResult(
        val intent: String, // "launch" | "locate" | "recommend"
        val reason: String,
        val items: List<MatchedGameItem>,
        val usedAi: Boolean
    )

    interface SearchCallback {
        fun onSuccess(result: SearchResult)
        fun onError(message: String)
    }

    fun collectPlayableGames(
        rootSlots: List<GridSlotItem>,
        folderItems: List<GridSlotItem> = emptyList()
    ): List<IndexedGame> {
        val out = mutableListOf<IndexedGame>()
        val seenIds = HashSet<String>()
        val folderTitleMap = HashMap<String, String>()
        for (slot in rootSlots) {
            if (slot.type == PlatformType.FOLDER) {
                folderTitleMap[slot.id] = slot.title
            } else if (isPlayable(slot) && seenIds.add(slot.id)) {
                out.add(IndexedGame(slot))
            }
        }
        for (child in folderItems) {
            if (isPlayable(child) && seenIds.add(child.id)) {
                val fId = child.parentFolderId
                val fTitle = if (!fId.isNullOrBlank()) folderTitleMap[fId] else null
                out.add(IndexedGame(child, folderId = fId, folderTitle = fTitle))
            }
        }
        return out
    }

    private fun isPlayable(slot: GridSlotItem): Boolean {
        return slot.type != PlatformType.EMPTY &&
            slot.type != PlatformType.FOLDER &&
            slot.title.isNotBlank()
    }

    fun searchGames(
        query: String,
        rootSlots: List<GridSlotItem>,
        folderItems: List<GridSlotItem>,
        apiKey: String,
        baseUrl: String,
        modelName: String,
        callback: SearchCallback
    ) {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) {
            mainHandler.post { callback.onError("请输入或说出想找的游戏") }
            return
        }

        val allGames = collectPlayableGames(rootSlots, folderItems)
        if (allGames.isEmpty()) {
            mainHandler.post { callback.onError("当前桌面游戏库为空，请先扫描或添加游戏") }
            return
        }

        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank()) {
            val fallback = localFallbackSearch(cleanQuery, allGames, "未配置 DeepSeek Key，已使用本地极速语义匹配")
            mainHandler.post { callback.onSuccess(fallback) }
            return
        }

        executor.execute {
            try {
                val aiResult = queryDeepSeekFlash(cleanQuery, allGames, cleanKey, baseUrl, modelName)
                mainHandler.post { callback.onSuccess(aiResult) }
            } catch (t: Throwable) {
                val fallback = localFallbackSearch(
                    cleanQuery,
                    allGames,
                    "AI 通道暂不可用 (${t.message?.take(30) ?: "网络超时"})，已自动切换本地匹配"
                )
                mainHandler.post { callback.onSuccess(fallback) }
            }
        }
    }

    private fun queryDeepSeekFlash(
        query: String,
        allGames: List<IndexedGame>,
        apiKey: String,
        baseUrl: String,
        modelName: String
    ): SearchResult {
        var endpoint = baseUrl.trim().ifBlank { "https://api.deepseek.com/v1" }.removeSuffix("/")
        if (!endpoint.endsWith("/chat/completions")) {
            endpoint += "/chat/completions"
        }

        // 限制发送给模型的目录规模在 260 条以内，保证毫秒级低延迟
        val indexPool = if (allGames.size <= 260) allGames else allGames.take(260)
        val catalogArr = JsonArray()
        val idToGame = HashMap<String, IndexedGame>(indexPool.size)
        for (g in indexPool) {
            idToGame[g.slot.id] = g
            catalogArr.add(JsonObject().apply {
                addProperty("id", g.slot.id)
                addProperty("t", g.slot.title)
                addProperty("p", g.slot.platformId)
                if (!g.folderTitle.isNullOrBlank()) addProperty("f", g.folderTitle)
            })
        }

        val systemPrompt = """
            你是 Apollo 3DS 掌机的 AI 语音点播助手。
            用户会用自然语言说出想玩的游戏、别名、类型、心情或直接要求打开某个游戏。
            请严格从下方给出的游戏库 JSON 列表中挑选最匹配的 1~5 个游戏，并只输出一个合法 JSON 对象（不要 markdown 代码块，不要多余解释）：
            {
              "intent": "launch" 或 "locate" 或 "recommend",
              "reason": "一句简短自然的中文回复（不超过28字）",
              "matches": [
                { "id": "对应游戏的id", "note": "简短推荐或匹配说明（不超过18字）" }
              ]
            }
            规则：
            1. 如果用户明确包含“打开/启动/运行/玩一下/进一下”某款具体游戏，且仅命中 1 个高确定性游戏，intent 设为 "launch"。
            2. 如果用户只找某个特定游戏（没说打开），intent 设为 "locate"。
            3. 如果是按类型、风格、多人、适合睡前等模糊筛选，intent 设为 "recommend"，返回 2~5 个最贴切的。
            4. matches 中的 id 必须严格来自游戏库列表；若库里确实没有，matches 返回空数组 [] 并在 reason 说明。
        """.trimIndent()

        val userPrompt = "用户指令：$query\n\n游戏库列表：\n${gson.toJson(catalogArr)}"

        val requestObj = JsonObject().apply {
            addProperty("model", modelName.trim().ifBlank { "deepseek-chat" })
            addProperty("stream", false)
            addProperty("temperature", 0.2)
            addProperty("max_tokens", 512)
            add("messages", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "system")
                    addProperty("content", systemPrompt)
                })
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", userPrompt)
                })
            })
        }

        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Authorization", "Bearer $apiKey")
            connectTimeout = 10000
            readTimeout = 15000
            doOutput = true
        }

        try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                it.write(gson.toJson(requestObj))
                it.flush()
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }

            val root = JsonParser.parseString(body).asJsonObject
            val content = root.getAsJsonArray("choices")
                ?.get(0)?.asJsonObject
                ?.getAsJsonObject("message")
                ?.get("content")?.asString
                ?.trim()
                ?: throw IllegalStateException("Empty AI response")

            val jsonStr = extractJsonObject(content)
            val parsed = JsonParser.parseString(jsonStr).asJsonObject
            val intent = parsed.get("intent")?.asString ?: "recommend"
            val reason = parsed.get("reason")?.asString ?: "已为你匹配以下游戏"
            val matchesArr = parsed.getAsJsonArray("matches") ?: JsonArray()

            val items = mutableListOf<MatchedGameItem>()
            val added = HashSet<String>()
            for (el in matchesArr) {
                val obj = el.asJsonObject
                val id = obj.get("id")?.asString ?: continue
                val game = idToGame[id] ?: continue
                if (added.add(id)) {
                    val note = obj.get("note")?.asString?.takeIf { it.isNotBlank() } ?: game.slot.platformId
                    items.add(MatchedGameItem(game, note))
                }
            }

            return SearchResult(
                intent = intent,
                reason = reason,
                items = items,
                usedAi = true
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun extractJsonObject(raw: String): String {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        return if (start >= 0 && end > start) raw.substring(start, end + 1) else raw
    }

    private val aliasMap = mapOf(
        "mh" to listOf("怪物猎人", "monster hunter"),
        "dq" to listOf("勇者斗恶龙", "dragon quest"),
        "ff" to listOf("最终幻想", "final fantasy"),
        "fe" to listOf("火焰纹章", "fire emblem"),
        "smt" to listOf("真女神转生", "shin megami"),
        "kh" to listOf("王国之心", "kingdom hearts"),
        "pokemon" to listOf("宝可梦", "口袋妖怪", "精灵宝可梦"),
        "宝可梦" to listOf("口袋妖怪", "pokemon"),
        "马车" to listOf("马里奥赛车", "mario kart"),
        "大乱斗" to listOf("任天堂明星大乱斗", "smash"),
        "时之笛" to listOf("塞尔达", "ocarina"),
        "假面" to listOf("塞尔达", "姆祖拉", "majora"),
        "绿帽" to listOf("路易吉", "塞尔达")
    )

    private fun localFallbackSearch(
        query: String,
        allGames: List<IndexedGame>,
        prefixReason: String
    ): SearchResult {
        val wantsLaunch = listOf("打开", "启动", "运行", "进入", "玩一下", "开启").any { query.contains(it) }
        var cleaned = query
        for (verb in listOf("帮我", "我想玩", "想玩", "找一下", "找个", "打开", "启动", "运行", "玩一下", "进入")) {
            cleaned = cleaned.replace(verb, "")
        }
        cleaned = cleaned.trim().lowercase()

        val searchTerms = mutableListOf<String>()
        if (cleaned.isNotEmpty()) {
            searchTerms.add(cleaned)
            aliasMap.forEach { (k, vals) ->
                if (cleaned.contains(k)) searchTerms.addAll(vals)
            }
        }

        val scored = allGames.mapNotNull { g ->
            val hay = "${g.slot.title} ${g.slot.subtitle} ${g.slot.platformId} ${g.folderTitle ?: ""}".lowercase()
            var score = 0
            for (term in searchTerms) {
                if (hay.contains(term)) {
                    score += if (g.slot.title.lowercase() == term) 100 else 30 + term.length * 2
                } else {
                    // 字符交集弱匹配
                    val chars = term.toCharArray().distinct()
                    val hit = chars.count { !it.isWhitespace() && hay.contains(it) }
                    if (chars.isNotEmpty() && hit >= (chars.size * 2) / 3) {
                        score += hit * 3
                    }
                }
            }
            if (score > 0) Pair(g, score) else null
        }.sortedByDescending { it.second }.take(5)

        val items = scored.map {
            val plat = it.first.slot.platformId
            val dir = it.first.folderTitle?.let { f -> " · $f" } ?: ""
            MatchedGameItem(it.first, "$plat$dir")
        }

        val intent = when {
            wantsLaunch && items.size == 1 -> "launch"
            items.size == 1 -> "locate"
            else -> "recommend"
        }
        val reason = if (items.isEmpty()) "$prefixReason（未找到匹配“$cleaned”的游戏）" else prefixReason
        return SearchResult(intent = intent, reason = reason, items = items, usedAi = false)
    }
}

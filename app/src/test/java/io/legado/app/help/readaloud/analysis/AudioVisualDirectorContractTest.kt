package io.legado.app.help.readaloud.analysis

import android.app.Application
import io.legado.app.help.readaloud.audio.AudioDirectorPrompt
import io.legado.app.help.readaloud.audio.AudioPlan
import io.legado.app.help.readaloud.audio.AudioPlanItem
import io.legado.app.help.readaloud.audio.snapAnchors
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class AudioVisualDirectorContractTest {
    private val example = AudioDirectorPrompt.DEFAULT.substringAfter("\n```json\n").substringBefore("\n```")
    private fun parse(text: String, lock: Boolean = false, aspect: String = "auto") =
        AudioVisualDirectorContract.validate(text, 24, setOf("guofeng_ink"), mapOf("正式编号_1" to "uuid"),
            lock, aspect)

    @Test fun canonicalPromptMatchesBytesAndExample() {
        val bytes = requireNotNull(javaClass.classLoader?.getResourceAsStream("cardfirst/prompts/4_视听规划.txt")).use { it.readBytes() }
        assertArrayEquals(bytes, AudioDirectorPrompt.DEFAULT.encodeToByteArray())
        assertFalse(Regex("阶段|S[1-4]|CardParagraphUnits").containsMatchIn(AudioDirectorPrompt.DEFAULT))
        val outcome = parse(example)
        val result = requireNotNull(outcome.data) { outcome.failReason }
        assertEquals("guofeng_ink", result.styleUpdate?.styleCardId)
        assertEquals(listOf(1, 11, 18), result.storyboard.map { it.startLine })
        assertEquals(listOf("uuid"), result.storyboard[1].presentCharacters)
        assertEquals(listOf("scene", "cg", "cg"), result.storyboard.map { it.shotType })
        assertEquals(listOf("全景", "中景", "中近景"), result.storyboard.map { it.shotSize })
        assertEquals(listOf("平视", "仰拍", "侧拍"), result.storyboard.map { it.angle })
        assertTrue(result.storyboard[1].imagePrompt.startsWith("【中景·仰拍】"))
        assertEquals(11, result.audio.sfx.single().para)
        assertEquals(11, result.audio.bgm.single().para)
        assertEquals(14, result.audio.bgm.single().hold)
        assertEquals(1f / 6, result.audio.sfx.single().posRatio, 0.0001f)
        assertEquals(1, result.audio.ambience.single().para)
        val locked = requireNotNull(parse(example.replace("guofeng_ink", "unknown"), true, "9:16").data)
        assertNull(locked.styleUpdate)
        assertTrue(locked.storyboard.all { it.aspect == "9:16" })
    }

    private fun mutate(change: (org.json.JSONObject, List<org.json.JSONObject>) -> Unit): String {
        val root = org.json.JSONObject(example)
        val entries = root.getJSONArray("storyboard")
        change(root, List(entries.length()) { entries.getJSONObject(it) })
        return root.toString()
    }

    @Test fun allEightShotsCanCarryCastWithoutDowngradeOrSceneRegex() {
        val input = mutate { root, shots ->
            root.put("storyboard", org.json.JSONArray((0..7).map { i ->
                org.json.JSONObject(shots.first().toString()).put("shotNo", i + 1)
                    .put("startLine", 3 * i + 1).put("endLine", 3 * i + 3)
                    .put("cast", org.json.JSONArray(listOf("无效", "正式编号_1", "正式编号_1")))
                    .put("imagePrompt", "沈青在场").also { it.getJSONObject("audio").put("ambience", org.json.JSONArray()) }
            }))
        }
        val shots = requireNotNull(parse(input).data).storyboard
        assertEquals(8, shots.size)
        assertTrue(shots.all { it.shotType == "cg" && it.presentCharacters == listOf("uuid") })
        assertEquals((1..24).toList(), shots.flatMap { it.startLine..it.endLine })
        assertEquals("push_in", shots.first().camera)
        assertEquals("fade", shots.first().transition)
        assertTrue(shots.all { it.imagePrompt.endsWith("沈青在场") })
    }

    @Test fun onlyBrokenJsonEmptyStoryboardBlankPromptAndUnusableLineNumbersFailClosed() {
        val invalidInputs = listOf(
            example.replace("\"line\": 1,", "\"line\": 1, \"line\": 2,"), example.trimEnd().dropLast(1),
            """{"storyboard":[]}""", "{}", """{"storyboard":[{"startLine":"x","imagePrompt":"画"}]}""",
            mutate { _, shots -> shots[0].remove("imagePrompt") }, mutate { _, shots -> shots[1].put("imagePrompt", " ") },
            mutate { _, shots -> shots.forEach { it.remove("startLine"); it.remove("endLine") } },
        )
        invalidInputs.forEachIndexed { index, invalid -> assertNull("case $index", parse(invalid).data) }
        fun plan(text: String) = requireNotNull(parse(text).data)
        assertNull(plan(example.replace("guofeng_ink", "unknown")).styleUpdate)
        assertNull(parse(example.replace("\"line\": 11", "\"line\": 25")).data)
        assertNull(parse(example.replace("\"startLine\": 11", "\"startLine\": 14")).data)
        assertEquals(11, plan(mutate { _, shots -> shots[1].remove("startLine") }).storyboard[1].startLine)
        assertEquals("中景", plan(example.replace("\"全景\"", "\"非法景别\"")).storyboard.first().shotSize)
        assertEquals(2, plan(example.replace("\"shotNo\": 2", "\"shotNo\": 5")).storyboard[1].shotNo)
        assertEquals(1, plan(example).audio.ambience.single().para)
        assertTrue(plan(example.replace("\"line\": 1,", "\"slice\": 0,")).audio.ambience.isEmpty())
        assertNull(parse(example.replace("\"line\": 11", "\"line\": 2.2")).data)
        assertNull(parse(example.replace("\"line\": 11", "\"line\": 10")).data)
        assertEquals("平视", plan(example.replace("平视", "错误角度")).storyboard.first().angle)
        assertEquals("一二三四五六七八九十甲", plan(example.replace("古代江湖", "一二三四五六七八九十甲")).styleUpdate?.eraNote)
        assertEquals("static", plan(example.replace("push_in", "illegal")).storyboard.first().camera)
        assertEquals("fade", plan(example.replace("\"fade\"", "\"illegal\"")).storyboard.first().transition)
        assertEquals(11, plan(example.replace("\"line\": 11", "\"line\": \"11\"")).audio.sfx.single().para)
    }

    @Test fun fencesExtraKeysAndOmittedOptionalFieldsDoNotInvalidateShots() {
        val normal = requireNotNull(parse(example).data)
        assertEquals(normal, parse("好的\n```json\n$example\n```\n完成").data)
        val extra = mutate { root, shots ->
            root.put("audio", org.json.JSONArray()).put("characterVisualUpdates", org.json.JSONArray())
            root.getJSONObject("styleUpdate").put("customArtSuffix", "暖色")
            shots[0].put("shotType", "cg").getJSONObject("audio").put("other", true)
                .getJSONArray("ambience").getJSONObject(0).put("extra", true)
            shots[1].getJSONObject("audio").getJSONObject("bgm").put("anchor", "无关")
            shots[1].getJSONObject("audio").getJSONArray("sfx").getJSONObject(0).put("extra", 1)
        }
        assertEquals(normal, parse(extra).data)
        val minimal = mutate { _, shots ->
            for (key in listOf("camera", "transition", "moodColor", "cast", "angle", "shotSize", "audio", "sceneName")) shots[0].remove(key)
        }
        val first = requireNotNull(parse(minimal).data).storyboard.first()
        assertEquals(listOf("static", "fade", "#2C3E50", "scene", "平视", "中景"),
            listOf(first.camera, first.transition, first.moodColor, first.shotType, first.angle, first.shotSize))
        assertEquals("荒废古旧的山神庙内景，前景".take(12), first.sceneName)
    }

    @Test fun tenShotsStitchAndAllTracksSurviveAcrossBoundariesWithUniqueCast() {
        val text = mutate { root, shots ->
            root.put("storyboard", org.json.JSONArray((0..9).map { i ->
                val bounds = listOf(1..2,3..4,5..6,7..8,9..10,11..14,15..16,17..18,19..20,21..24)[i]
                val shot = org.json.JSONObject(shots[1].toString()).put("shotNo", "[${i + 1}]")
                    .put("startLine", bounds.first)
                    .put("endLine", if (i == 5) "[14]" else "${bounds.last}")
                    .put("cast", org.json.JSONArray(listOf("林砚", "无关")))
                    .put("camera", "zoom_in").put("angle", "微仰").put("moodColor", if (i == 0) "2A3E52" else "#123")
                    .put("aspect", "竖屏").put("transition", "闪白").put("shotSize", "大特写")
                val audio = shot.getJSONObject("audio")
                audio.put("ambience", org.json.JSONArray().put(org.json.JSONObject().put("tag", "漫长雪夜寒风呼啸").put("line", bounds.first)))
                audio.put("bgm", org.json.JSONObject().put("line", "${bounds.first}").put("theme", "????").put("desc", "舒缓的器乐"))
                if (i == 5) audio.getJSONArray("sfx").getJSONObject(0).put("line", "[14]").put("delayMs", "[500]")
                    .put("pos", "after").remove("anchor") else audio.remove("sfx")
                shot
            }))
        }
        val bad = org.json.JSONObject(text).apply {
            getJSONArray("storyboard").getJSONObject(5).getJSONObject("audio").getJSONArray("sfx").getJSONObject(0).put("line", "[15]")
        }
        assertNull(AudioVisualDirectorContract.validate(bad.toString(), 24, setOf("guofeng_ink"),
            mapOf("正式编号_1" to "internal"), uniqueNameToOfficial = mapOf("林砚" to "正式编号_1")).data)
        val result = requireNotNull(AudioVisualDirectorContract.validate(text, 24, setOf("guofeng_ink"),
            mapOf("正式编号_1" to "internal"), uniqueNameToOfficial = mapOf("林砚" to "正式编号_1")).data)
        val shots = result.storyboard
        assertEquals((1..10).toList(), shots.map { it.shotNo })
        assertEquals((1..24).toList(), shots.flatMap { it.startLine..it.endLine })
        assertEquals(11..14, shots[5].startLine..shots[5].endLine)
        assertEquals("#2A3E52", shots.first().moodColor); assertEquals("#112233", shots.last().moodColor)
        assertTrue(shots.all { it.camera == "push_in" && it.angle == "仰拍" && it.shotSize == "特写" &&
            it.aspect == "9:16" && it.transition == "flash_white" && it.presentCharacters == listOf("internal") && it.shotType == "cg" })
        val plan = result.audio.snapAnchors(List(24) { "台词" })
        assertEquals(10, plan.bgm.size); assertEquals(10, plan.ambience.size)
        assertTrue(plan.ambience.all { it.tag == "漫长雪夜寒风呼啸" && it.desc.isNotBlank() })
        assertTrue(plan.bgm.all { it.displayName == "通用·日常·平静·中速" && it.hold == 8 && it.desc.isNotEmpty() })
        val sfx = plan.sfx.single()
        assertEquals(14, sfx.para); assertEquals(500L, sfx.delayMs)
        assertEquals(io.legado.app.help.readaloud.audio.AudioPositions.ratioOf("后"), sfx.posRatio, 0f)
    }

    @Test fun ambienceMayBeEmptyAndExcessLanesOrOverlongTagsArePreserved() {
        fun lanes(n: Int, music: Int) = mutate { _, shots ->
            val ambient = shots.first().getJSONObject("audio").getJSONArray("ambience").getJSONObject(0)
            val bgm = shots[1].getJSONObject("audio").getJSONObject("bgm")
            shots.forEachIndexed { i, shot ->
                val start = shot.getInt("startLine")
                shot.getJSONObject("audio").put("ambience", org.json.JSONArray((0 until 2).filter { i * 2 + it < n }.map {
                    org.json.JSONObject(ambient.toString()).put("line", start + it)
                })).put("bgm", if (i < music) org.json.JSONObject(bgm.toString()).put("line", start) else org.json.JSONObject.NULL)
            }
        }
        val capped = requireNotNull(parse(lanes(5, 2)).data).audio
        assertEquals(5, capped.ambience.size)
        assertEquals(2, capped.bgm.size)
        assertEquals(6, requireNotNull(parse(lanes(6, 2)).data).audio.ambience.size)
        assertEquals(3, requireNotNull(parse(lanes(5, 3)).data).audio.bgm.size)
        assertEquals(3, requireNotNull(parse(mutate { _, shots ->
            val amb = shots[0].getJSONObject("audio").getJSONArray("ambience")
            for (line in 2..3) amb.put(org.json.JSONObject(amb.getJSONObject(0).toString()).put("line", line))
        }).data).audio.ambience.size)
        assertEquals(10, requireNotNull(parse(mutate { _, shots -> shots[0].put("endLine", "10") }).data).storyboard.first().endLine)
        val six = requireNotNull(parse(example.replace("踹门声", "沉重木门闷响")).data).audio.sfx.single().tag
        assertEquals(6, six.codePointCount(0, six.length))
        assertEquals("木门被猛烈推开", requireNotNull(parse(example.replace("踹门声", "木门被猛烈推开")).data).audio.sfx.single().tag)
        assertTrue(requireNotNull(parse(lanes(0, 0)).data).audio.ambience.isEmpty())
    }

    @Test fun autoAspectFlipsAreSmoothedAndKeepOneCgEdgeRun() {
        val input = mutate { _, shots -> shots[1].put("aspect", "9:16") }
        val parsed = requireNotNull(parse(input).data)
        assertEquals(listOf("16:9", "16:9", "16:9"), parsed.storyboard.map { it.aspect })
        assertEquals("cg", parsed.storyboard.last().shotType)
        val one = requireNotNull(parse(mutate { _, shots -> shots.last().put("aspect", "9:16") }).data)
        assertEquals(listOf("16:9", "16:9", "9:16"), one.storyboard.map { it.aspect })
        assertEquals("披氅夜行", parsed.storyboard.last().sceneName)
        val five = mutate { root, shots ->
            val bounds = listOf(1..5, 6..10, 11..15, 16..20, 21..24)
            val aspects = listOf("16:9", "9:16", "16:9", "9:16", "9:16")
            root.put("storyboard", org.json.JSONArray(bounds.mapIndexed { i, range ->
                org.json.JSONObject(shots[if (i == 4) 2 else 0].toString())
                    .put("shotNo", i + 1).put("startLine", range.first).put("endLine", range.last)
                    .put("aspect", aspects[i]).put("sceneName", "山门".repeat(12))
                    .also { it.getJSONObject("audio").put("ambience", org.json.JSONArray()) }
            }))
        }
        val result = requireNotNull(parse(five).data).storyboard
        assertTrue(result.zipWithNext().count { it.first.aspect != it.second.aspect } <= 1)
        assertEquals("cg", result.last().shotType)
        assertEquals(listOf("9:16", "9:16"), result.takeLast(2).map { it.aspect })
        assertEquals("山门".repeat(12), result.last().sceneName)
    }

    @Test fun snapsOnlyUniqueNearbyAnchorsAndKeepsAmbiguousAnchors() {
        val plan=io.legado.app.help.readaloud.audio.AudioPlan(
            ambience=listOf(io.legado.app.help.readaloud.audio.AudioPlanItem(1,"amb",tag="风",anchor="门被轻轻推开")),
            sfx=listOf(io.legado.app.help.readaloud.audio.AudioPlanItem(2,"sfx",tag="推门声",anchor="门被轻轻推开"),
                io.legado.app.help.readaloud.audio.AudioPlanItem(2,"sfx",tag="歧义声",anchor="木门同时出现")))
        val snapped=plan.snapAnchors(listOf("空白甲乙丙","前句甲乙丙","门被轻轻推开了","空白丁戊己"))
        assertEquals(1,snapped.ambience.single().para)
        assertEquals(plan.sfx, snapped.sfx)
        val independent = plan.copy(sfx = listOf(plan.sfx.first(), plan.sfx.last().copy(para = 1)))
            .snapAnchors(listOf("空白甲乙丙", "前句甲乙丙", "门被轻轻推开了", "空白丁戊己"))
        assertEquals(listOf(1, 3), independent.sfx.map { it.para })
        assertEquals(listOf("歧义声", "推门声"), independent.sfx.map { it.tag })
    }

    @Test fun emptyBgmAndDurationAloneAreAbsentButValidMusicKeepsDuration() {
        fun music(raw: String) = requireNotNull(AudioVisualDirectorContract.validate(
            """{"storyboard":[{"imagePrompt":"窗外","audio":{"bgm":$raw}}]}""", 2, emptySet(), emptyMap()).data).audio.bgm
        for (absent in listOf("{}", "null", "[{}]", """{"line":1,"desc":""}""", """{"line":1,"holdLines":14}""",
            """{"holdLines":14}""", """{"line":1,"misc":42}""", """{"line":1,"scene":"???"}""", """{"line":1,"theme":"????"}""")) {
            assertTrue(absent, music(absent).isEmpty())
        }
        val held = music("""{"line":1,"desc":"静静的钢琴","holdLines":14}""").single()
        assertEquals(14, held.hold)
        assertEquals("通用·日常·平静·中速", held.displayName)
        assertEquals("夜晚", music("""{"line":2,"scene":"夜晚"}""").single().scene)
    }

    @Test fun missingOptionalCueLinesNeedOnePossiblePositionAndBadExplicitOnesReject() {
        fun read(n: Int, line: String) = AudioVisualDirectorContract.validate(
            """{"storyboard":[{"imagePrompt":"窗外","audio":{"ambience":[{"tag":"风"$line}],"bgm":{"desc":"吉他"$line},
                "sfx":[{"tag":"推门"$line},{"tag":"脚步","line":1,"anchor":{}}]}}]}""", n, emptySet(), emptyMap())
        val partial = requireNotNull(read(2, "").data)
        assertEquals("scene", partial.storyboard.single().shotType)
        assertTrue(partial.audio.ambience.isEmpty()); assertTrue(partial.audio.bgm.isEmpty())
        assertEquals("脚步", partial.audio.sfx.single().tag)
        assertEquals(4, requireNotNull(read(1, "").data).audio.itemCount)
        for (invalid in listOf("3", "0", "-1", "true", "null", "1.5")) assertNull(read(2, ""","line":$invalid""").data)
    }

    @Test fun tiedEffectsNeverInvertAndOneSidedQuotesDoNotMatch() {
        val lines = (1..7).map { "第${it}声响起" }
        fun snap(rows: List<AudioPlanItem>) = AudioPlan(sfx = rows).snapAnchors(lines).sfx
        val sample = AudioPlanItem(3, "sfx", tag = "打铃", anchor = lines[1])
        assertEquals(2, snap(listOf(sample.copy(anchor = " “${lines[1]}” "))).single().para)
        for (s in listOf("“${lines[1]}", "${lines[1]}’", "「${lines[1]}”")) assertEquals(3, snap(listOf(sample.copy(anchor = s))).single().para)
        var cases = 0
        fun visit(first: Int, rows: List<AudioPlanItem>) {
            if (rows.isNotEmpty()) {
                val actual = snap(rows)
                assertEquals(rows.map { it.tag }, actual.map { it.tag })
                assertEquals(actual, snap(actual))
                assertEquals(actual.toSet(), snap(rows.reversed()).toSet())
                cases++
            }
            if (rows.size < 4) for (at in first..6) for (target in at-1..at+1) {
                visit(at, rows + sample.copy(para = at, tag = "声${rows.size}", anchor = lines[target-1]))
            }
        }
        visit(2, emptyList()); assertEquals(6765, cases)
    }

    @Test fun normalizesFourDimensionsAndClampsOutOfBoundsAndDuplicateSfx() {
        val text = example.replace("\"theme\": \"古风\"", "\"theme\": \"fantasy\"")
            .replace("\"紧张\"", "\"sad\"").replace("\"holdLines\": 14", "\"holdLines\": 60")
            .replace("\"delayMs\": 0", "\"delayMs\": 2000")
        assertEquals("日常", requireNotNull(parse(text.replace("夜晚", "unknown")).data).audio.bgm.single().scene)
        assertEquals("中速", requireNotNull(parse(text.replace("中速", "x")).data).audio.bgm.single().speed)
        val plan = requireNotNull(parse(text.replace("夜晚", "night").replace("中速", "medium")).data).audio
        assertEquals("幻想·夜晚·悲伤·中速", plan.bgm.single().displayName)
        assertEquals(60, plan.bgm.single().hold)
        assertEquals(2000L, plan.sfx.single().delayMs)
        assertEquals(11, plan.sfx.single().para)
        assertEquals(2000L, requireNotNull(parse(text.replace("2000", "2001")).data).audio.sfx.single().delayMs)
        assertEquals(60, requireNotNull(parse(text.replace("\"holdLines\": 60", "\"holdLines\": 61")).data).audio.bgm.single().hold)
        val repeated = requireNotNull(parse(mutate { _, shots ->
            val effects = shots[1].getJSONObject("audio").getJSONArray("sfx")
            effects.put(org.json.JSONObject(effects.getJSONObject(0).toString()).put("tag", "碎裂声"))
        }).data).audio.sfx
        assertEquals(listOf("踹门声", "碎裂声"), repeated.map { it.tag })
        assertEquals(listOf(11, 11), repeated.map { it.para })
    }

    @Test fun invalidCastAloneYieldsSceneEvenWithNamesFiguresIdentitiesOrActions() {
        fun checkScene(description: String, bad: Boolean = false) = parse(mutate { _, shots ->
            shots.first().put("imagePrompt", description).put("cast", org.json.JSONArray(if (bad) listOf("无效编号") else emptyList<String>()))
        })
        for (invalid in listOf("宫理", "平树", "神父身影", "女子背影", "坐在驾驶位", "站在阴影", "剪影", "人影", "尸体",
            "男子", "拾荒者", "劫匪", "干员", "行人", "人群", "坐在副驾", "在风中祈祷", "托腮", "侧目观看", "有人开车")) {
            assertNull(checkScene(invalid, true).data)
            val outcome = checkScene("纯场景无人物，$invalid")
            val shot = requireNotNull(outcome.data).storyboard.first()
            assertEquals(invalid, "scene", shot.shotType)
            assertTrue(shot.presentCharacters.isEmpty())
            assertTrue(shot.imagePrompt.endsWith(invalid))
        }
        for (valid in listOf("纯场景空镜", "雪，无人物", "不含人物", "不描绘人物", "无具体人物", "空镜无人物，无身影", "空置副驾驶座")) {
            assertNotNull(valid, checkScene(valid).data)
        }
    }

    @Test fun sceneDoesNotRejectBodyPartsOrDarkSilhouettePhrases() {
        for (word in "黑影|一袭黑衣|手部|手指|袖口|手套|翻动|扯下".split('|')) {
            assertNotNull(word, parse(example.replace("荒废古旧", "纯场景无人物，$word")).data)
            assertNotNull(word, parse(example.replace("荒废古旧", "纯场景无人物，不出现$word")).data)
        }
    }

    @Test fun storyboardRejectsGapsContradictionsBadCastAndOutOfShotCuesButKeepsEmptyBgmNull() {
        fun changed(change: (org.json.JSONObject, List<org.json.JSONObject>) -> Unit) = parse(mutate(change))
        assertNull(changed { _, shots -> shots[1].put("startLine", 12) }.data)
        assertNull(changed { _, shots -> shots[0].put("endLine", 12) }.data)
        assertNull(changed { _, shots -> shots[0].put("cast", org.json.JSONArray(listOf("陌生编号"))) }.data)
        assertNull(changed { _, shots -> shots[0].put("cast", "坏类型") }.data)
        assertNull(changed { _, shots -> shots[1].getJSONObject("audio").getJSONArray("sfx").getJSONObject(0).put("line", 10) }.data)
        val bgm = requireNotNull(changed { _, shots -> shots[1].getJSONObject("audio").put("bgm", org.json.JSONObject()) }.data)
        assertEquals(0, bgm.audio.bgm.size)
        assertEquals((1..24).toList(), bgm.storyboard.flatMap { it.startLine..it.endLine })
    }

    @Test fun snapsOnlyWholeChapterUniqueNearSfxAsOneConflictSafeBatch() {
        val plan = io.legado.app.help.readaloud.audio.AudioPlan(sfx = listOf(
            io.legado.app.help.readaloud.audio.AudioPlanItem(14, "sfx", tag = "抽屉", anchor = "抽屉发出轻响"),
            io.legado.app.help.readaloud.audio.AudioPlanItem(15, "sfx", tag = "门环", anchor = "门环晃了两下"),
            io.legado.app.help.readaloud.audio.AudioPlanItem(27, "sfx", tag = "剑刃", anchor = "剑刃交击声"),
        ))
        val lines = MutableList(30) { "其它原文" }.apply {
            this[12] = "抽屉发出轻响"
            this[13] = "门环晃了两下"
            this[26] = "剑刃交击声"
        }
        assertEquals(listOf(13, 14, 27), plan.snapAnchors(lines).sfx.map { it.para })
        lines[12] += " 抽屉发出轻响"
        assertEquals(listOf(14, 15, 27), plan.snapAnchors(lines).sfx.map { it.para })
    }
    @Test fun anchorCannotJumpFromOneShotIntoTheNext() {
        val original = requireNotNull(parse(example).data).audio
        val lines = MutableList(24) { "其它" }.apply { set(9, "庙门轰地被人推开") }
        assertEquals(10, original.snapAnchors(lines).sfx.single().para)
        val ranges = listOf(1..10, 11..17, 18..24)
        assertEquals(10, original.snapAnchors(lines, ranges).sfx.single().para)
        lines[8] = lines[9]
        assertEquals(11, original.snapAnchors(lines, ranges).sfx.single().para)
        lines[9] = "其它"
        assertEquals(11, original.snapAnchors(lines, ranges).sfx.single().para)
    }
    @Test fun anchorConflictsPropagateAndNeverDropSwapOrMatchOnlyAPrefix() {
        fun item(pos: Int, text: String) = io.legado.app.help.readaloud.audio.AudioPlanItem(pos, "sfx", tag = text, anchor = text)
        val lines = listOf("脚步声", "抽屉发出轻响", "门环晃了两下", "杯子碎了")
        fun stable(vararg effects: io.legado.app.help.readaloud.audio.AudioPlanItem) {
            for (order in listOf(effects.toList(), effects.reversed())) {
                val p = io.legado.app.help.readaloud.audio.AudioPlan(sfx = order)
                assertEquals(order.sortedBy { it.para }, p.snapAnchors(lines).sfx)
                assertEquals(p.snapAnchors(lines), p.snapAnchors(lines).snapAnchors(lines))
            }
        }
        stable(item(2,"原地"), item(3,lines[1]), item(4,lines[2]))
        stable(item(1,lines[1]), item(3,lines[1]))
        stable(item(2,lines[2]), item(3,lines[1]))
        stable(item(3,lines[1] + "后门打开"))
    }

    @Test fun fourLinesCannotTakeFiveShotsAndEachTrackRejectsItsOwnCrossShotRow() {
        fun check(vararg shots: String) = AudioVisualDirectorContract.validate(
            """{"storyboard":[${shots.joinToString(",")}]}""", 4, emptySet(), mapOf("正式编号_1" to "a"))
        fun shot(n: Int) = """{"startLine":$n,"endLine":$n,"imagePrompt":"门外"}"""
        val four = (1..4).map(::shot)
        assertNull(check(*(four + shot(4)).toTypedArray()).data)
        assertEquals((1..4).toList(), requireNotNull(check(*four.toTypedArray()).data).storyboard.map { it.endLine })
        val end = """{"startLine":3,"imagePrompt":"水面"}"""
        for (lane in listOf("ambience", "sfx", "bgm")) {
            fun first(n: Int) = """{"imagePrompt":"窗前","audio":{"$lane":{"tag":"雨声","desc":"轻快的弦乐","line":$n}}}"""
            val ok = requireNotNull(check(first(2), end).data)
            assertEquals(listOf(1..2, 3..4), ok.storyboard.map { it.startLine..it.endLine })
            assertEquals(1, ok.audio.itemCount)
            val bad = check(first(3), end)
            assertNull(lane, bad.data); assertTrue(bad.failReason.contains(lane))
        }
        for (name in listOf("不是正式编号_1", "正式编号_1或正式编号_2")) {
            fun first(cast: String) = """{"imagePrompt":"窗前","cast":[$cast]}"""
            assertNull(check(first("\"$name\""), end).data)
            assertEquals(listOf("a"), requireNotNull(check(first("\"$name\",\"正式编号_1\""), end).data).storyboard.first().presentCharacters)
        }
    }
}

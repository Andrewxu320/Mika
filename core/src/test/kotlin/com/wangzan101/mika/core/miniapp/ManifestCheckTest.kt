package com.wangzan101.mika.core.miniapp

import com.wangzan101.mika.core.miniapp.MiniAppSamples.LEDGER_JSON
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 清单检查：设计稿的账本示例通过；每类错误给出一句带路径的说明。 */
class ManifestCheckTest {
    private val ledger = parseManifest(LEDGER_JSON).getOrThrow()
    private val files = setOf("ui/index.html")
    private val entries = ledger.tables.getValue("entries")

    @Test fun ledgerSamplePasses() = assertEquals(emptyList<String>(), ManifestCheck.issues(ledger, files))

    @Test fun allSamplesPass() = listOf(LEDGER_JSON, MiniAppSamples.PRICE_WATCH_JSON, MiniAppSamples.PARCEL_JSON).forEach { json ->
        val m = parseManifest(json).getOrThrow()
        assertEquals(m.name, emptyList<String>(), ManifestCheck.issues(m, files))
    }

    @Test fun parcelRegexTakesTheCode() {
        val match = parseManifest(MiniAppSamples.PARCEL_JSON).getOrThrow().feeds.single().on.notification!!.match
        assertEquals("8-2-1034", Regex(match).find("您的快递已到，取件码 8-2-1034")?.groups?.get("code")?.value)
    }

    @Test fun ledgerSampleIsParsedAsWritten() {
        assertEquals(ColType.enum, entries.columns.getValue("category").type)
        assertEquals(JsonPrimitive("now"), entries.columns.getValue("at").default)
        assertEquals(ActionKind.aggregate, ledger.actions.getValue("summary").kind)
        assertEquals(mapOf("from" to "at >=", "to" to "at <="), ledger.actions.getValue("summary").filters)
        assertEquals("add", ledger.feeds.single().then)
    }

    @Test fun unknownKeysFailToParse() {
        assertTrue(parseManifest("""{"name":"x","colour":"red"}""").isFailure)
        assertTrue(parseManifest("not json").isFailure)
    }

    @Test fun unknownTableIsNamed() {
        val bad = ledger.copy(actions = ledger.actions + ("x" to ActionDecl("X", ActionKind.insert, table = "entry")))
        assertEquals(listOf("actions.x.table: no table \"entry\""), ManifestCheck.issues(bad, files))
    }

    @Test fun badNamesAndUsesAreRejected() {
        val bad = ledger.copy(tables = mapOf("_t" to entries), uses = setOf("camera"))
        val issues = ManifestCheck.issues(bad, files)
        assertTrue(issues.toString(), issues.any { it.startsWith("tables._t:") })
        assertTrue(issues.toString(), issues.any { it.startsWith("uses: unknown \"camera\"") })
    }

    @Test fun enumDefaultMustBeAValue() {
        val category = entries.columns.getValue("category").copy(default = JsonPrimitive("零食"))
        val bad = ledger.copy(tables = mapOf("entries" to TableDecl(entries.columns + ("category" to category))))
        assertEquals(listOf("tables.entries.columns.category.default: not one of values"), ManifestCheck.issues(bad, files))
    }

    @Test fun feedThenMustBeWriteAction() {
        val bad = ledger.copy(feeds = listOf(ledger.feeds.single().copy(then = "summary")))
        assertEquals(listOf("feeds.bank.then: not a write action"), ManifestCheck.issues(bad, files))
    }

    @Test fun scriptFileMustExistAndWritesMustBeWriteActions() {
        val script = ActionDecl("归类", ActionKind.script, file = "scripts/categorize.py", writes = listOf("summary"))
        val bad = ledger.copy(actions = ledger.actions + ("categorize" to script), uses = setOf("script"))
        assertEquals(
            listOf("actions.categorize.file: missing scripts/categorize.py", "actions.categorize.writes: \"summary\" is not a write action"),
            ManifestCheck.issues(bad, files),
        )
        assertEquals(emptyList<String>(), ManifestCheck.issues(bad.copy(actions = ledger.actions + ("categorize" to script.copy(writes = listOf("add")))), files + "scripts/categorize.py"))
    }

    @Test fun uiEntryMustExist() = assertEquals(listOf("ui: missing ui/index.html"), ManifestCheck.issues(ledger, emptySet()))

    @Test fun featureKindsNeedTheirUses() {
        val bad = ledger.copy(
            uses = emptySet(),
            actions = mapOf(
                "x" to ActionDecl("X", ActionKind.ai, prompt = "总结 {{text}}", params = listOf("text")),
                "y" to ActionDecl("Y", ActionKind.ask_mika, goal = "查一下价格"),
                "z" to ActionDecl("Z", ActionKind.script, file = "scripts/z.py"),
            ),
            feeds = emptyList(),
        )
        assertEquals(
            listOf("actions.x.kind: needs uses \"ai\"", "actions.y.kind: needs uses \"task\"", "actions.z.kind: needs uses \"script\""),
            ManifestCheck.issues(bad, files + "scripts/z.py"),
        )
    }

    @Test fun tablesAndColumnsAreChecked() {
        val bad = ledger.copy(
            tables = mapOf(
                "entries" to TableDecl(entries.columns + ("shop" to ColumnDecl(ColType.ref, ref = "shops")) + ("Kind" to ColumnDecl(ColType.enum))),
                "empty" to TableDecl(emptyMap()),
            ),
        )
        assertEquals(
            listOf(
                "tables.entries.columns.shop.ref: no table \"shops\"",
                "tables.entries.columns.Kind: bad name",
                "tables.entries.columns.Kind.values: enum needs values",
                "tables.empty.columns: no columns",
            ),
            ManifestCheck.issues(bad, files),
        )
    }

    @Test fun actionFieldsAreChecked() {
        val bad = ledger.copy(
            actions = mapOf(
                "a" to ActionDecl("A", ActionKind.query),
                "b" to ActionDecl("B", ActionKind.query, table = "entries", params = listOf("price"), filters = mapOf("p" to "price =", "q" to "at ~", "r" to "at"),
                    orderBy = "at desc", limit = 0),
                "c" to ActionDecl("C", ActionKind.aggregate, table = "entries", groupBy = listOf("day"), sum = listOf("cost"), avg = listOf("amount"), max = listOf("_created")),
                "d" to ActionDecl("D", ActionKind.query, table = "entries", orderBy = "price", limit = 1001),
                "e" to ActionDecl("E", ActionKind.ask_mika),
                "f" to ActionDecl("F", ActionKind.ai, then = "c"),
            ),
            feeds = emptyList(),
            uses = setOf("ai", "task"),
        )
        assertEquals(
            listOf(
                "actions.a.table: required for query",
                "actions.b.params: no column \"price\"",
                "actions.b.filters.p: no column \"price\"",
                "actions.b.filters.q: expected \"<column> <op>\" with op one of = != < <= > >= like",
                "actions.b.filters.r: expected \"<column> <op>\" with op one of = != < <= > >= like",
                "actions.b.limit: must be 1..1000",
                "actions.c.groupBy: no column \"day\"",
                "actions.c.sum: no column \"cost\"",
                "actions.d.orderBy: no column \"price\"",
                "actions.d.limit: must be 1..1000",
                "actions.e.goal: required for ask_mika",
                "actions.f.prompt: required for ai",
                "actions.f.then: not a write action",
            ),
            ManifestCheck.issues(bad, files),
        )
    }

    @Test fun feedsAreChecked() {
        val add = ledger.feeds.single()
        val bad = ledger.copy(
            feeds = listOf(
                add.copy(id = "none", on = FeedOn()),
                add.copy(id = "two", on = FeedOn(schedule = ScheduleOn(everyMinutes = 60), webCheck = WebCheckOn("降价", 60)), goal = "看价格"),
                add.copy(id = "sched", on = FeedOn(schedule = ScheduleOn(everyMinutes = 5, dailyAt = listOf("8:00", "21:30"), weekdays = listOf(0, 7))), goal = "看价格"),
                add.copy(id = "web", on = FeedOn(webCheck = WebCheckOn("降价", 10))),
                add.copy(id = "re", on = FeedOn(notification = NotificationOn(match = "(")), then = "nope", fill = mapOf("color" to JsonPrimitive("红"))),
                add.copy(id = "re"),
                add.copy(id = "Fill", fill = mapOf("color" to JsonPrimitive("红")), ai = true),
            ),
            uses = emptySet(),
        )
        assertEquals(
            listOf(
                "feeds.none.on: needs exactly one of schedule, webCheck, notification",
                "feeds.two.on: needs exactly one of schedule, webCheck, notification",
                "feeds.sched.on.schedule.everyMinutes: must be at least 15",
                "feeds.sched.on.schedule.dailyAt: \"8:00\" is not HH:mm",
                "feeds.sched.on.schedule.weekdays: 0 is not 1..7",
                "feeds.web.on.webCheck.everyMinutes: must be at least 15",
                "feeds.web.goal: required for webCheck",
                "feeds.re.on.notification.match: bad regex",
                "feeds.re.then: no action \"nope\"",
                "feeds.re.id: duplicate",
                "feeds.Fill.id: bad name",
                "feeds.Fill.fill: no column \"color\"",
                "feeds.Fill.ai: needs uses \"ai\"",
            ),
            ManifestCheck.issues(bad, files),
        )
    }

    @Test fun templatePlaceholdersMustBeDeclaredParams() {
        val bad = ledger.copy(
            actions = ledger.actions + mapOf(
                "ask" to ActionDecl("问", ActionKind.ask_mika, goal = "去看 {{url}} 里「{{ name }}」的价格", params = listOf("url")),
                "sum_up" to ActionDecl("总结", ActionKind.ai, prompt = "总结 {{note}}，{{note}} 里的金额"),
                "ok" to ActionDecl("归类", ActionKind.ai, prompt = "把 {{note}} 归类", params = listOf("note", "extra"), then = "add"),
            ),
            uses = setOf("ai", "task"),
        )
        assertEquals(
            listOf(
                "actions.ask.goal: placeholder {{name}} is not a declared param of ask",
                "actions.sum_up.prompt: placeholder {{note}} is not a declared param of sum_up",
            ),
            ManifestCheck.issues(bad, files),
        )
    }

    @Test fun headerFieldsAreChecked() {
        val bad = ledger.copy(schema = 2, name = " ", lib = 9)
        assertEquals(listOf("schema: unsupported 2", "name: empty", "lib: unsupported 9"), ManifestCheck.issues(bad, files))
    }
}

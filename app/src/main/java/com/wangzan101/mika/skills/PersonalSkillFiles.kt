package com.wangzan101.mika.skills

import com.wangzan101.mika.core.learn.knowledge.ScriptManifest
import com.wangzan101.mika.core.learn.skills.ImportedSkillNote
import com.wangzan101.mika.core.learn.skills.PersonalSkill
import com.wangzan101.mika.core.learn.skills.PersonalSkills
import com.wangzan101.mika.core.learn.skills.SkillDeps
import com.wangzan101.mika.core.learn.skills.SkillOrigin
import com.wangzan101.mika.core.learn.skills.SkillTree
import com.wangzan101.mika.core.learn.skills.SkillStatus
import com.wangzan101.mika.core.learn.skills.SkillRevision
import com.wangzan101.mika.core.workspace.AtomicFiles
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.util.UUID

/**
 * 个人技能 `skills/personal/<name>/`、待收下草稿 `skills/pending/<id>/`,各含 `SKILL.md` + `meta.json`,明文
 * (沉淀时已去掉个人信息,便于查看与调试)。SKILL.md 读不出或缺失时照样列出,由技能目录报「坏了」,不静默消失。
 * 导入的别家标准技能整个目录原样存在同一处(SKILL.md 之外还有 scripts/、references/ 等附件),来源写在 meta.json 的 `origin`;
 * 在用和试用的这些技能的文件经 [importedFiles] 同步进沙箱的 `/opt/mika/skills/imported/<name>/`。
 */
class PersonalSkillFiles(dir: File) : PersonalSkills {
    private val personalDir = File(dir, "skills/personal")
    private val pendingDir = File(dir, "skills/pending")
    private val archiveDir = File(dir, "skills/archive")
    private val journal = File(dir, "skills/changes.jsonl")

    @Synchronized override fun list(): List<PersonalSkill> = readAll(personalDir)

    @Synchronized override fun get(name: String): PersonalSkill? =
        if (PersonalSkills.NAME.matches(name)) read(File(personalDir, name), name) else null

    @Synchronized override fun put(s: PersonalSkill) {
        require(PersonalSkills.NAME.matches(s.name)) { "invalid skill name: ${s.name}" }
        archive(s.name, "put")
        write(File(personalDir, s.name), s)
        changed()
    }

    @Synchronized override fun update(name: String, transform: (PersonalSkill) -> PersonalSkill?): PersonalSkill? {
        val next = get(name)?.let(transform) ?: return null
        require(next.name == name) { "update must keep the name" }
        archive(name, "update")
        write(File(personalDir, name), next)
        changed()
        return next
    }

    @Synchronized override fun remove(name: String) {
        if (PersonalSkills.NAME.matches(name)) {
            archive(name, "remove")
            File(personalDir, name).deleteRecursively()
            changed()
        }
    }

    @Synchronized override fun pending(): List<PersonalSkill> = drafts().values.toList()

    @Synchronized override fun drafts(): Map<String, PersonalSkill> =
        pendingDir.listFiles { f -> f.isDirectory && ID.matches(f.name) }.orEmpty().sortedBy { it.name }
            .mapNotNull { d -> read(d, null)?.let { d.name to it.copy(status = SkillStatus.pending) } }.toMap()

    @Synchronized override fun putPending(id: String, s: PersonalSkill) {
        require(ID.matches(id)) { "invalid draft id: $id" }
        require(PersonalSkills.NAME.matches(s.name)) { "invalid skill name: ${s.name}" }
        write(File(pendingDir, id), s.copy(status = SkillStatus.pending))
    }

    @Synchronized override fun approve(id: String, editedMarkdown: String?): PersonalSkill? {
        if (!ID.matches(id)) return null
        val draftDir = File(pendingDir, id)
        val draft = read(draftDir, null) ?: return null
        // 更新草稿收下后覆盖它指向的那份已有技能
        val name = draft.replacesDraftOf?.takeIf { PersonalSkills.NAME.matches(it) } ?: draft.name
        if (draft.replacesDraftOf != null && draft.baseHash != null &&
            get(name)?.markdown?.let { PersonalSkills.fingerprint(it) } != draft.baseHash) return null
        // 头部名字跟存放的名字走:更新草稿、用户改过的全文都可能对不上;别家标准格式的原样保存,不改头部
        val text = editedMarkdown ?: draft.markdown
        val markdown = if (draft.standardImport) text else PersonalSkills.withName(text, name)
        val skill = draft.copy(name = name, markdown = markdown, status = SkillStatus.trial, replacesDraftOf = null, baseHash = null,
            origin = draft.origin?.let { o -> if (editedMarkdown != null && editedMarkdown != draft.markdown) o.copy(edited = true) else o })
        val attachments = filesOf(draftDir)
        archive(name, "approve")
        val target = File(personalDir, name)
        if (attachments.isNotEmpty() || draft.standardImport) target.deleteRecursively()
        write(target, skill)
        writeFiles(target, attachments)
        draftDir.deleteRecursively()
        changed()
        return skill
    }

    @Synchronized override fun reject(id: String) {
        if (ID.matches(id)) {
            val d = File(pendingDir, id)
            if (d.exists()) {
                val revision = UUID.randomUUID().toString()
                d.copyRecursively(File(archiveDir, revision), overwrite = true)
                log(revision, "reject", id, false)
                d.deleteRecursively()
            }
        }
    }

    /**
     * 撤销一次删除或覆盖：只接受本地改动日志中的旧版本，不从外部路径读。
     * 只列 [restore] 能恢复的行（归档目录还在）；恢复后记的「restored」行没有归档，不列，所以再恢复一次回到恢复前的那份。
     */
    @Synchronized override fun revisions(name: String): List<SkillRevision> {
        if (!PersonalSkills.NAME.matches(name)) return emptyList()
        return journal.takeIf { it.exists() }?.useLines { lines -> lines.mapNotNull { line ->
            val row = runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: return@mapNotNull null
            if ((row["name"] as? JsonPrimitive)?.contentOrNull != name || row["hadPrevious"] != JsonPrimitive(true)) return@mapNotNull null
            SkillRevision((row["revision"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null,
                (row["operation"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                (row["at"] as? JsonPrimitive)?.longOrNull ?: 0L)
        }.filter { ID.matches(it.id) && File(archiveDir, it.id).isDirectory }.toList() }?.asReversed() ?: emptyList()
    }

    @Synchronized override fun restore(revision: String): Boolean {
        if (!ID.matches(revision)) return false
        val row = journal.takeIf { it.exists() }?.useLines { lines -> lines.mapNotNull {
            runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull()
        }.firstOrNull { (it["revision"] as? JsonPrimitive)?.contentOrNull == revision } } ?: return false
        if (row["hadPrevious"] != JsonPrimitive(true)) return false
        val name = (row["name"] as? JsonPrimitive)?.contentOrNull?.takeIf(PersonalSkills.NAME::matches) ?: return false
        val before = File(archiveDir, revision)
        if (!before.isDirectory || read(before, name) == null) return false
        archive(name, "restore")
        before.copyRecursively(File(personalDir, name), overwrite = true)
        log(UUID.randomUUID().toString(), "restored", name, true)
        changed()
        return true
    }

    @Synchronized override fun files(name: String): List<String> =
        if (PersonalSkills.NAME.matches(name)) filesOf(File(personalDir, name)).keys.sorted() else emptyList()

    @Synchronized override fun readFile(name: String, rel: String): ByteArray? {
        if (!PersonalSkills.NAME.matches(name) || !SkillTree.safe(rel) || rel == SKILL_FILE || rel == META) return null
        return File(File(personalDir, name), rel).takeIf { it.isFile }?.readBytes()
    }

    @Synchronized override fun draftFiles(id: String): Map<String, ByteArray> =
        if (ID.matches(id)) filesOf(File(pendingDir, id)) else emptyMap()

    @Synchronized override fun putImported(s: PersonalSkill, files: Map<String, ByteArray>, pendingId: String?) {
        require(PersonalSkills.NAME.matches(s.name)) { "invalid skill name: ${s.name}" }
        val d = if (pendingId == null) {
            archive(s.name, "import")
            File(personalDir, s.name)
        } else {
            require(ID.matches(pendingId)) { "invalid draft id: $pendingId" }
            File(pendingDir, pendingId)
        }
        // 整份换掉:上一版多出来的附件不留
        d.deleteRecursively()
        write(d, if (pendingId == null) s else s.copy(status = SkillStatus.pending))
        writeFiles(d, files)
        changed()
    }

    @Volatile private var generation = 0L
    @Volatile private var cached: Pair<Long, Map<String, ByteArray>>? = null

    private fun changed() { generation++ }

    /**
     * 在用、试用的导入标准技能要放进沙箱的文件:`imported/<name>/<相对路径>`,再加一份按脚本和依赖生成的
     * `imported/<name>/scripts/manifest.json`(run_bundled_script 认的清单)。按改动代数缓存。
     */
    fun importedFiles(): Map<String, ByteArray> {
        val g = generation
        cached?.takeIf { it.first == g }?.let { return it.second }
        val out = synchronized(this) {
            val map = LinkedHashMap<String, ByteArray>()
            for (s in list()) {
                if (!s.standardImport || s.status == SkillStatus.suspended || s.status == SkillStatus.pending) continue
                val files = filesOf(File(personalDir, s.name))
                val base = "${ImportedSkillNote.DIR}/${s.name}"
                map["$base/$SKILL_FILE"] = s.markdown.toByteArray(Charsets.UTF_8)
                for ((rel, bytes) in files) map["$base/$rel"] = bytes
                val entries = SkillDeps.manifest(s.markdown, files)
                if (entries.isNotEmpty()) map["$base/scripts/manifest.json"] = ScriptManifest.encode(entries).toByteArray(Charsets.UTF_8)
            }
            map
        }
        cached = g to out
        return out
    }

    /** 目录里 SKILL.md、meta.json 之外的普通文件(相对路径 → 内容)。 */
    private fun filesOf(d: File): Map<String, ByteArray> {
        if (!d.isDirectory) return emptyMap()
        val base = d.toPath()
        return d.walkTopDown().filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) }
            .map { base.relativize(it.toPath()).joinToString("/") to it }
            .filter { (rel, _) -> rel != SKILL_FILE && rel != META }
            .associate { (rel, f) -> rel to f.readBytes() }
    }

    private fun writeFiles(d: File, files: Map<String, ByteArray>) {
        for ((rel, bytes) in files) {
            if (!SkillTree.safe(rel) || rel == SKILL_FILE || rel == META) continue
            val f = File(d, rel)
            f.parentFile?.mkdirs()
            f.writeBytes(bytes)
        }
    }

    private fun archive(name: String, operation: String) {
        val previous = File(personalDir, name)
        val revision = UUID.randomUUID().toString()
        val existed = previous.isDirectory
        if (existed) previous.copyRecursively(File(archiveDir, revision), overwrite = true)
        log(revision, operation, name, existed)
    }

    private fun log(revision: String, operation: String, name: String, existed: Boolean) {
        journal.parentFile.mkdirs()
        journal.appendText(buildJsonObject {
            put("revision", revision); put("at", System.currentTimeMillis()); put("operation", operation)
            put("name", name); put("hadPrevious", existed)
        }.toString() + "\n")
    }

    private fun readAll(root: File): List<PersonalSkill> =
        root.listFiles { f -> f.isDirectory }.orEmpty().sortedBy { it.name }.mapNotNull { read(it, null) }

    /** [expectedName] 为 null 时名字取 meta.json(草稿目录名是编号),缺了就用目录名。 */
    private fun read(d: File, expectedName: String?): PersonalSkill? {
        if (!d.isDirectory) return null
        val meta = try {
            File(d, META).takeIf { it.exists() }?.readText()?.let { Json.parseToJsonElement(it) as? JsonObject }
        } catch (e: SerializationException) {
            null
        }
        fun str(k: String) = (meta?.get(k) as? JsonPrimitive)?.contentOrNull
        val md = File(d, SKILL_FILE).takeIf { it.exists() }?.readText() ?: ""
        return PersonalSkill(
            name = expectedName ?: str("name") ?: d.name,
            markdown = md,
            status = str("status")?.let { s -> SkillStatus.entries.find { it.name == s } } ?: SkillStatus.active,
            learnedFrom = str("learnedFrom"),
            replacesDraftOf = str("replacesDraftOf"),
            createdAt = (meta?.get("createdAt") as? JsonPrimitive)?.longOrNull ?: 0L,
            outcomes = (meta?.get("outcomes") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList(),
            baseHash = str("baseHash"),
            source = str("source"),
            origin = meta?.get("origin")?.toString()?.let(SkillOrigin::decode),
        )
    }

    private fun write(d: File, s: PersonalSkill) {
        d.mkdirs()
        val meta = buildJsonObject {
            put("name", s.name)
            put("status", s.status.name)
            s.learnedFrom?.let { put("learnedFrom", it) }
            s.replacesDraftOf?.let { put("replacesDraftOf", it) }
            put("createdAt", s.createdAt)
            put("outcomes", JsonArray(s.outcomes.map(::JsonPrimitive)))
            s.baseHash?.let { put("baseHash", it) }
            s.source?.let { put("source", it) }
            s.origin?.let { put("origin", Json.parseToJsonElement(it.encode())) }
        }
        atomicWrite(File(d, SKILL_FILE), s.markdown)
        atomicWrite(File(d, META), meta.toString())
    }

    private fun atomicWrite(f: File, text: String) {
        AtomicFiles.write(f, text, durable = false)
    }

    private companion object {
        const val SKILL_FILE = "SKILL.md"
        const val META = "meta.json"
        val ID = Regex("[A-Za-z0-9_-]+")
    }
}

package com.jinn.inputmethod

import android.content.Context
import java.io.File

/**
 * 连续选词自造词组表（P0）。
 *
 * 词频按词面重排已有候选；本表按拼音键新增词库没有的词。
 *
 * 存储：`filesDir/user_phrases.txt`，整份 AES-256-GCM，复用 [LedgerCrypto] 的 DEK；
 * 首行 `#jinn-phrase1`，其后一行密文，明文每行 `词<TAB>拼音键<TAB>权重`。
 * 空文件 / 只有首行标识按空表处理；首行标识丢了但有密文行时照常解密（下次写盘补回）。
 * 格式认不出的非空内容移入 `ledger_orphan/` 留档后按空表继续：原文件不丢，表也不会被永久卡死。
 * 读不出 / 密钥不可用 / 解不开仍置 loadBlocked：按空表处理且不覆盖。
 * 本表生来就是密文格式，没有旧版明文要迁移。
 * 不进系统备份 / 配置包 / 诊断包；随应用卸载清除。
 *
 * 上限：词 ≤8 字、键 ≤32 字，超限直接拒；总 1000 条，超出时在入表较早的一半里淘汰权重最低者
 * （见 [offer]）；同键最多注入 2 条。
 *
 * 简繁：只存当时的显示词，不归一；查询侧先 `toSimplified` 归一到简体再展示，
 * 存量繁体词与新增数据同修。
 *
 * 开关（[Prefs.userPhraseEnabled]，默认开）：关闭时 [forPinyin] 返回空、[offer] 不写。
 *
 * 密钥不可用 / 解不开时 fail-closed：不写空表、不写明文；成词时补读一次求自愈。
 */
internal object UserPhrases {

    const val FILE_NAME = "user_phrases.txt"
    /** 加密文件首行标识（[LedgerCrypto] 的孤儿件判据也认它） */
    internal const val HEADER = "#jinn-phrase1"
    internal const val MAX_PHRASES = 1000
    private const val MAX_PHRASE_CHARS = 8

    private data class Entry(val phrase: String, val key: String, val weight: Double)

    /** 主键 = 词 + TAB + 拼音键；同一键下允许多条。 */
    private val entries = LinkedHashMap<String, Entry>()
    private var enabled = true
    private var file: File? = null
    private var loadBlocked = false
    /** 测试用：JVM 无 Keystore，注入固定 AES 密钥。 */
    private var keyForTest: javax.crypto.SecretKey? = null

    internal fun setKeyForTest(key: javax.crypto.SecretKey?) { keyForTest = key }

    fun load(context: Context, enabled: Boolean) {
        loadFromFile(File(context.filesDir, FILE_NAME), enabled)
    }
    internal fun loadFromFile(f: File, enabled: Boolean) = synchronized(this) {
        this.enabled = enabled
        file = f
        entries.clear()
        loadBlocked = false
        if (!f.isFile) return@synchronized
        // 读不出 / 认不出 = 盘上内容未知：一律置 loadBlocked。早先这两条直接 return（loadBlocked 仍为
        // false），下一次 offer 就把「1 条」整份写回，覆盖掉整张旧表（与词频 L-1409 同型）
        val raw = runCatching { f.readText() }.getOrElse {
            loadBlocked = true
            Diagnostics.w("UserPhrases", "自造词组表读取失败（${it.javaClass.simpleName}），按空表处理且不覆盖")
            return@synchronized
        }
        val lines = raw.lineSequence().map { it.trim().trimStart('\uFEFF') }
            .filter { it.isNotEmpty() && it != HEADER }.toList()
        // 空文件 / 只有首行标识 = 确实没有词，可以写
        if (lines.isEmpty()) return@synchronized
        // 首行标识丢了（外部改写 / 部分恢复）也按记录行解，与词频 decryptDoc 同口径；
        // 一条记录行都没有的非空内容不是本表写出来的，同样不许覆盖
        val records = lines.filter { it.startsWith(LedgerCrypto.RECORD_PREFIX) }
        if (records.isEmpty()) {
            val moved = quarantine(f)
            Diagnostics.w("UserPhrases", "自造词组表格式不认识，已移入孤儿目录（${if (moved) "成功" else "失败"}），按空表继续")
            return@synchronized
        }
        val key = keyForTest ?: LedgerCrypto.dataKey(f.parentFile)
        if (key == null) {
            loadBlocked = true
            Diagnostics.w("UserPhrases", "自造词组密钥不可用，按空表处理且不覆盖")
            return@synchronized
        }
        val plain = records.firstNotNullOfOrNull { LedgerCrypto.decryptLine(it, key) }
        if (plain == null) {
            loadBlocked = true
            Diagnostics.w("UserPhrases", "自造词组表解不开，按空表处理且不覆盖")
            return@synchronized
        }
        for (line in plain.lineSequence()) {
            val p = line.split('\t')
            if (p.size != 3) continue
            val w = p[2].toDoubleOrNull() ?: continue
            if (p[0].isEmpty() || p[1].isEmpty()) continue
            entries[p[0] + "\t" + p[1]] = Entry(p[0], p[1], w)
        }
    }

    /** 某拼音键下的自造词，权重高的在前；同权保持写入序。 */
    fun forPinyin(key: String): List<String> = synchronized(this) {
        if (!enabled) return@synchronized emptyList()
        entries.values
            .filter { it.key == key }
            .sortedByDescending { it.weight }
            .map { it.phrase }
            .take(2)   // 同键最多注入 2 条，防大量自造词淹没首屏
    }
    /** 即时学一个自造词；同词同键权重 +1，超出上限按下面的口径淘汰一条。 */
    fun offer(phrase: String, key: String) {
        if (!enabled) return
        val p = phrase.replace("\t", "").replace("\n", "").replace("\r", "")
        val k = key.replace("\t", "").replace("\n", "").replace("\r", "")
        if (p.isEmpty() || k.isEmpty()) return
        if (p.length > MAX_PHRASE_CHARS || k.length > 32) return
        synchronized(this) {
            // 密钥临时不可用（如开机首次解锁前）会让 load 置 loadBlocked。
            // 每次成词时补读一次：解锁后自愈，避免本会话连选全被静默丢弃。
            if (loadBlocked) {
                file?.let { loadFromFile(it, enabled) }
                if (loadBlocked) return
            }
            val id = p + "\t" + k
            val old = entries[id]
            entries[id] = Entry(p, k, (old?.weight ?: 0.0) + 1.0)
            // 淘汰只在「入表较早的一半」里挑权重最低者（同权取最早入表）。
            // 早先全表取最低：权重不衰减、新词从 1 起步，表满且全表 ≥2 之后每个新词一进来就被自己淘汰
            // （还白写一次盘）。新词落在 LinkedHashMap 队尾，至少要再进来约 500 个新词才轮到它被挑，
            // 这段时间足够它攒第二次；常用的老词靠权重留下。不改 forPinyin 的同权次序。
            while (entries.size > MAX_PHRASES) {
                val weakest = entries.entries.asSequence()
                    .take(entries.size / 2)
                    .minByOrNull { it.value.weight } ?: break
                entries.remove(weakest.key)
            }
            val f = file ?: return
            save(f)
        }
    }

    /** 格式认不出：原文件移进 `ledger_orphan/` 留档；失败也不阻断本次按空表继续。 */
    private fun quarantine(f: File): Boolean = runCatching {
        val dir = File(f.parentFile, "ledger_orphan").apply { mkdirs() }
        val target = File(dir, f.name + ".bad").let {
            if (it.exists()) File(dir, f.name + "-" + System.currentTimeMillis() + ".bad") else it
        }
        java.nio.file.Files.move(f.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        true
    }.getOrDefault(false)

    /** 立即写盘：只在成词时调用，频率低；写失败留 W，不抛。 */
    private fun save(f: File) {
        val plain = entries.values.joinToString("\n") {
            it.phrase + "\t" + it.key + "\t" + String.format(java.util.Locale.US, "%.3f", it.weight)
        }
        val key = keyForTest ?: LedgerCrypto.dataKey(f.parentFile)
        if (key == null) {
            Diagnostics.w("UserPhrases", "自造词组密钥不可用，本次不写盘")
            return
        }
        val enc = runCatching { LedgerCrypto.encryptLine(plain, key) }.getOrNull()
        if (enc == null) {
            Diagnostics.w("UserPhrases", "自造词组加密失败，本次不写盘")
            return
        }
        val tmp = File(f.parentFile, f.name + ".tmp")
        val ok = runCatching {
            tmp.writeText(HEADER + "\n" + enc + "\n")
            // 目标通常已存在：Windows 上 File.renameTo 会返回 false（写盘看似成功、内容没换）
            java.nio.file.Files.move(
                tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
            true
        }.getOrDefault(false)
        if (!ok) {
            Diagnostics.w("UserPhrases", "自造词组写盘失败或改名失败")
            tmp.delete()
        }
    }

    internal fun sizeForTest(): Int = synchronized(this) { entries.size }

}

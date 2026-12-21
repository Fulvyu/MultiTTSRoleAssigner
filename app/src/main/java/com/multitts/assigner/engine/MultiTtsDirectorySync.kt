package com.multitts.assigner.engine

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.multitts.assigner.data.db.VoiceProfileEntity
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.data.repo.OnlineEngineMeta
import java.io.FileInputStream
import java.nio.charset.StandardCharsets

/**
 * MultiTTS 目录同步与源文件管理引擎（基于 Android SAF DocumentsContract，零额外外部依赖）：
 *   1. 递归扫描用户授权的 MultiTTS 语音目录（支持 engines.yaml + config.yaml、voice_pool.yaml 及目录内 .zip 语音包）；
 *   2. 按音色 ID / 文件路径做差集对比：
 *      - 已有音色保留用户独立配置（拉黑、置顶、排序、旁白排除，以及手动重新分组的 pool/gender/isNarrator）；
 *      - 新发现的音色自动进入 NEW 待审核栏（isPendingReview = true），审核前不参与自动配音；
 *      - MultiTTS 目录中已删掉的同步音色可自动同步清理；
 *   3. 支持在排除音色时按需删除 MultiTTS 目录中对应的 config.yaml 发音人条目与关联模型文件。
 */
object MultiTtsDirectorySync {

    data class ScannedVoiceItem(
        val profile: VoiceProfile,
        val sourceRelativePath: String
    )

    data class ScanDirectoryResult(
        val scannedVoices: List<ScannedVoiceItem>,
        val engines: List<OnlineEngineMeta>,
        val voiceParams: Map<String, String>,
        val scannedFileCount: Int
    )

    data class DiffMergeResult(
        val mergedEntities: List<VoiceProfileEntity>,
        val newVoiceIds: List<String>,
        val updatedVoiceIds: List<String>,
        val removedVoiceIds: List<String>
    )

    data class MultiTtsSyncSummary(
        val totalVoices: Int,
        val newCount: Int,
        val removedCount: Int,
        val scannedFiles: Int,
        val dirName: String
    )

    data class DeleteSourceResult(
        val success: Boolean,
        val deletedConfigEntry: Boolean,
        val deletedFileNames: List<String>,
        val message: String
    )

    private data class SafFileEntry(
        val documentId: String,
        val documentUri: Uri,
        val displayName: String,
        val relativePath: String,
        val parentRelativePath: String,
        val parentDocumentId: String,
        val mimeType: String
    )

    /**
     * 解析 SAF Tree Uri 对应目录的可读名称。
     */
    fun resolveTreeDisplayName(context: Context, treeUri: Uri): String {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        if (!docId.isNullOrBlank()) {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            runCatching {
                context.contentResolver.query(
                    docUri,
                    arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val name = cursor.getString(0)?.trim()
                        if (!name.isNullOrEmpty()) return name
                    }
                }
            }
            val tail = docId.substringAfterLast(':').substringAfterLast('/').trim()
            if (tail.isNotEmpty()) return tail
        }
        return "MultiTTS 目录"
    }

    /**
     * 递归扫描已授权的 MultiTTS SAF 目录。
     */
    fun scanDirectory(context: Context, treeUri: Uri, maxDepth: Int = 5): ScanDirectoryResult {
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val files = ArrayList<SafFileEntry>()
        walkTree(
            context = context,
            treeUri = treeUri,
            parentDocId = rootDocId,
            parentRelPath = "",
            depth = 0,
            maxDepth = maxDepth,
            out = files
        )

        val scannedMap = LinkedHashMap<String, ScannedVoiceItem>()
        val enginesMap = LinkedHashMap<String, OnlineEngineMeta>()
        val voiceParams = LinkedHashMap<String, String>()
        var scannedFileCount = 0

        // 1. 收集所有 engines.yaml（按所在目录分组，根目录作为全局兜底）
        val enginesTextByDir = HashMap<String, String>()
        for (f in files) {
            if (f.displayName.equals("engines.yaml", ignoreCase = true)) {
                val text = readTextSafely(context, f.documentUri)
                if (!text.isNullOrBlank()) {
                    enginesTextByDir[f.parentRelativePath] = text
                    scannedFileCount++
                }
            }
        }
        val rootEnginesText = enginesTextByDir[""] ?: enginesTextByDir.values.firstOrNull()

        // 2. 解析目录内所有 config.yaml
        for (f in files) {
            if (f.displayName.equals("config.yaml", ignoreCase = true)) {
                val configText = readTextSafely(context, f.documentUri) ?: continue
                val localEngines = enginesTextByDir[f.parentRelativePath] ?: rootEnginesText
                val pack = runCatching { VoicePackImporter.parseYamlPairRich(localEngines, configText) }.getOrNull()
                    ?: continue
                scannedFileCount++
                for (v in pack.voices) {
                    scannedMap[v.id] = ScannedVoiceItem(v, f.relativePath)
                }
                for (e in pack.engines) enginesMap[e.engineCode] = e
                voiceParams.putAll(pack.voiceParams)
            }
        }

        // 3. 解析目录内所有 voice_pool.yaml
        for (f in files) {
            if (f.displayName.equals("voice_pool.yaml", ignoreCase = true)) {
                val text = readTextSafely(context, f.documentUri) ?: continue
                val pack = runCatching { VoicePackImporter.parseVoicePoolYamlRich(text) }.getOrNull() ?: continue
                scannedFileCount++
                for (v in pack.voices) {
                    if (v.id !in scannedMap) {
                        scannedMap[v.id] = ScannedVoiceItem(v, f.relativePath)
                    }
                }
                for (e in pack.engines) enginesMap.putIfAbsent(e.engineCode, e)
                voiceParams.putAll(pack.voiceParams)
            }
        }

        // 4. 解析目录内所有 .zip 语音包（使用 FileChannel 随机直读中央目录，不解压大语音模型）
        for (f in files) {
            if (f.displayName.lowercase().endsWith(".zip")) {
                val pack = runCatching {
                    context.contentResolver.openFileDescriptor(f.documentUri, "r")?.use { pfd ->
                        FileInputStream(pfd.fileDescriptor).channel.use { ch ->
                            VoicePackImporter.importPackFromChannelOrNull(f.displayName, ch)
                        }
                    } ?: context.contentResolver.openInputStream(f.documentUri)?.use { stream ->
                        VoicePackImporter.importPackFromStream(f.displayName, stream)
                    }
                }.getOrNull() ?: continue
                scannedFileCount++
                for (v in pack.voices) {
                    if (v.id !in scannedMap) {
                        scannedMap[v.id] = ScannedVoiceItem(v, f.relativePath)
                    }
                }
                for (e in pack.engines) enginesMap.putIfAbsent(e.engineCode, e)
                voiceParams.putAll(pack.voiceParams)
            }
        }

        return ScanDirectoryResult(
            scannedVoices = scannedMap.values.toList(),
            engines = enginesMap.values.toList(),
            voiceParams = voiceParams,
            scannedFileCount = scannedFileCount
        )
    }

    /**
     * 纯函数：按音色 ID / 源文件路径做差集合并，保留用户既有审核/排除/分组决策，新音色自动进 NEW 栏。
     *
     * @param markNewAsPending 当本地已有音色库时传 true，新出现的音色自动标记 isPendingReview=true 进入 NEW 栏；
     *                         首次初始化空库时传 false，避免第一次链接把数百个已有音色全堆在 NEW 栏。
     */
    fun diffAndMergeVoices(
        scannedVoices: List<ScannedVoiceItem>,
        existingVoices: List<VoiceProfileEntity>,
        markNewAsPending: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        strictSync: Boolean = true
    ): DiffMergeResult {
        val existingById = existingVoices.associateBy { it.id }
        val existingByPathAndCode = existingVoices
            .filter { it.sourceRelativePath.isNotBlank() }
            .associateBy { "${it.sourceRelativePath}::${it.speakerCode}" }

        val merged = ArrayList<VoiceProfileEntity>(scannedVoices.size)
        val newIds = ArrayList<String>()
        val updatedIds = ArrayList<String>()
        val scannedIds = HashSet<String>(scannedVoices.size * 2)

        for (item in scannedVoices) {
            val profile = item.profile
            scannedIds.add(profile.id)
            val old = existingById[profile.id]
                ?: existingByPathAndCode["${item.sourceRelativePath}::${profile.speakerCode}"]

            if (old != null) {
                updatedIds.add(profile.id)
                merged.add(
                    VoiceProfileEntity.fromProfile(
                        profile = profile,
                        pref = old.toPreference(),
                        existing = old,
                        isPendingReviewOverride = old.isPendingReview,
                        sourceRelativePathOverride = item.sourceRelativePath,
                        discoveredAtMsOverride = if (old.discoveredAtMs > 0L) old.discoveredAtMs else nowMs,
                        isMissingInMultiTtsOverride = false
                    )
                )
            } else {
                newIds.add(profile.id)
                merged.add(
                    VoiceProfileEntity.fromProfile(
                        profile = profile,
                        pref = null,
                        existing = null,
                        isPendingReviewOverride = markNewAsPending,
                        sourceRelativePathOverride = item.sourceRelativePath,
                        discoveredAtMsOverride = nowMs,
                        isMissingInMultiTtsOverride = false
                    )
                )
            }
        }

        // 严格同步模式：文件夹内已消失的所有音色（包含旧导入无路径残留）都会被清理；非严格模式仅清理带来源路径的条目
        val removedIds = if (strictSync) {
            existingVoices
                .filter { it.id !in scannedIds }
                .map { it.id }
        } else {
            existingVoices
                .filter { it.sourceRelativePath.isNotBlank() && it.id !in scannedIds }
                .map { it.id }
        }

        return DiffMergeResult(
            mergedEntities = merged,
            newVoiceIds = newIds,
            updatedVoiceIds = updatedIds,
            removedVoiceIds = removedIds
        )
    }

    /**
     * 尝试从已授权的 MultiTTS 目录中删除某发音人的 config.yaml 配置块，并删除同名独立模型/压缩包文件。
     */
    fun deleteVoiceFromMultiTtsDir(
        context: Context,
        treeUri: Uri,
        voice: VoiceProfileEntity
    ): DeleteSourceResult {
        val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return DeleteSourceResult(false, false, emptyList(), "MultiTTS 目录授权已失效，请重新选择目录")

        val files = ArrayList<SafFileEntry>()
        walkTree(
            context = context,
            treeUri = treeUri,
            parentDocId = rootDocId,
            parentRelPath = "",
            depth = 0,
            maxDepth = 5,
            out = files
        )

        var removedConfigEntry = false
        val deletedFileNames = ArrayList<String>()

        // 1. 定位对应 config.yaml 并移除该发音人条目
        val candidateConfigs = files.filter { f ->
            f.displayName.equals("config.yaml", ignoreCase = true) &&
                (voice.sourceRelativePath.isBlank() || f.relativePath.equals(voice.sourceRelativePath, ignoreCase = true))
        }.ifEmpty {
            files.filter { it.displayName.equals("config.yaml", ignoreCase = true) }
        }

        for (cfg in candidateConfigs) {
            val content = readTextSafely(context, cfg.documentUri) ?: continue
            val updated = removeSpeakerFromConfigYaml(content, voice.speakerCode, voice.displayName)
            if (updated != null && updated != content) {
                val written = runCatching {
                    context.contentResolver.openOutputStream(cfg.documentUri, "wt")?.use { out ->
                        out.write(updated.toByteArray(StandardCharsets.UTF_8))
                        out.flush()
                    }
                    true
                }.getOrDefault(false)
                if (written) {
                    removedConfigEntry = true
                    break
                }
            }
        }

        // 2. 若目录中存在与 speakerCode / sourceRelativePath 精确匹配的独立文件（如单发音人模型或独立包），安全删除
        val cleanCode = voice.speakerCode.trim()
        val exactSourceFile = voice.sourceRelativePath.takeIf { it.lowercase().endsWith(".zip") }
        val deletableFiles = files.filter { f ->
            val lower = f.displayName.lowercase()
            if (lower == "config.yaml" || lower == "engines.yaml" || lower == "voice_pool.yaml") {
                false
            } else if (exactSourceFile != null && f.relativePath.equals(exactSourceFile, ignoreCase = true)) {
                true
            } else if (cleanCode.length >= 3) {
                val baseName = f.displayName.substringBeforeLast('.')
                baseName.equals(cleanCode, ignoreCase = true)
            } else {
                false
            }
        }

        for (target in deletableFiles) {
            val deleted = runCatching {
                DocumentsContract.deleteDocument(context.contentResolver, target.documentUri)
            }.getOrDefault(false)
            if (deleted) {
                deletedFileNames.add(target.displayName)
            }
        }

        return when {
            removedConfigEntry && deletedFileNames.isNotEmpty() -> DeleteSourceResult(
                success = true,
                deletedConfigEntry = true,
                deletedFileNames = deletedFileNames,
                message = "已从 MultiTTS 移除配置并删除文件：${deletedFileNames.joinToString("、")}"
            )
            removedConfigEntry -> DeleteSourceResult(
                success = true,
                deletedConfigEntry = true,
                deletedFileNames = emptyList(),
                message = "已从 MultiTTS config.yaml 移除「${voice.displayName}」"
            )
            deletedFileNames.isNotEmpty() -> DeleteSourceResult(
                success = true,
                deletedConfigEntry = false,
                deletedFileNames = deletedFileNames,
                message = "已删除 MultiTTS 文件：${deletedFileNames.joinToString("、")}"
            )
            else -> DeleteSourceResult(
                success = false,
                deletedConfigEntry = false,
                deletedFileNames = emptyList(),
                message = "未在 MultiTTS 目录找到可删除的对应条目或独立文件（已在本地排除）"
            )
        }
    }

    /**
     * 纯函数：从 MultiTTS `config.yaml` 中精确删除匹配 speakerCode（或 displayName）的单个 YAML 列表项块。
     * 若未找到匹配块则返回 null。
     */
    fun removeSpeakerFromConfigYaml(
        yamlText: String,
        speakerCode: String,
        displayName: String = ""
    ): String? {
        val eol = if (yamlText.contains("\r\n")) "\r\n" else "\n"
        val normalized = yamlText.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.lines()
        if (lines.isEmpty()) return null

        val itemStartRegex = Regex("""^(\s*)-\s+(.*)$""")
        val keyValueRegex = Regex("""^\s*(?:-\s+)?([A-Za-z0-9_]+)\s*:\s*(.*)$""")

        data class Block(val start: Int, val endExclusive: Int, val indent: Int)
        val blocks = ArrayList<Block>()
        var i = 0
        while (i < lines.size) {
            val m = itemStartRegex.matchEntire(lines[i])
            if (m != null) {
                val indent = m.groupValues[1].length
                var j = i + 1
                while (j < lines.size) {
                    val line = lines[j]
                    if (line.isBlank()) {
                        j++
                        continue
                    }
                    val curIndent = line.indexOfFirst { !it.isWhitespace() }.let { if (it < 0) 0 else it }
                    val isNextItem = itemStartRegex.matches(line) && curIndent <= indent
                    val isSiblingKey = curIndent <= indent && !line.trimStart().startsWith("-")
                    if (isNextItem || isSiblingKey) break
                    j++
                }
                blocks.add(Block(i, j, indent))
                i = j
            } else {
                i++
            }
        }

        val targetCode = speakerCode.trim()
        val targetName = displayName.trim()
        var matchedBlock: Block? = null
        for (block in blocks) {
            val fields = HashMap<String, String>()
            for (k in block.start until block.endExclusive) {
                val m = keyValueRegex.matchEntire(lines[k]) ?: continue
                val key = m.groupValues[1].lowercase()
                val rawVal = m.groupValues[2].trim().trim('"', '\'')
                fields[key] = rawVal
            }
            val codeVal = fields["code"] ?: fields["id"] ?: fields["speaker"] ?: ""
            val nameVal = fields["name"] ?: ""
            val codeMatch = targetCode.isNotEmpty() && codeVal.equals(targetCode, ignoreCase = true)
            val nameMatch = targetCode.isEmpty() && targetName.isNotEmpty() && nameVal.equals(targetName, ignoreCase = true)
            if (codeMatch || nameMatch) {
                matchedBlock = block
                break
            }
        }

        if (matchedBlock == null) return null
        val kept = ArrayList<String>(lines.size)
        for (idx in lines.indices) {
            if (idx !in matchedBlock.start until matchedBlock.endExclusive) {
                kept.add(lines[idx])
            }
        }
        return kept.joinToString(eol)
    }

    private fun walkTree(
        context: Context,
        treeUri: Uri,
        parentDocId: String,
        parentRelPath: String,
        depth: Int,
        maxDepth: Int,
        out: MutableList<SafFileEntry>
    ) {
        if (depth > maxDepth) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        runCatching {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val docId = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: continue
                    val mime = cursor.getString(2) ?: ""
                    val relPath = if (parentRelPath.isEmpty()) name else "$parentRelPath/$name"
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        walkTree(context, treeUri, docId, relPath, depth + 1, maxDepth, out)
                    } else {
                        val lower = name.lowercase()
                        if (lower == "config.yaml" || lower == "engines.yaml" ||
                            lower == "voice_pool.yaml" || lower.endsWith(".zip") ||
                            lower.endsWith(".onnx") || lower.endsWith(".bin") || lower.endsWith(".pt")
                        ) {
                            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                            out.add(
                                SafFileEntry(
                                    documentId = docId,
                                    documentUri = docUri,
                                    displayName = name,
                                    relativePath = relPath,
                                    parentRelativePath = parentRelPath,
                                    parentDocumentId = parentDocId,
                                    mimeType = mime
                                )
                            )
                        }
                    }
                }
            }
        }
    }

    private fun readTextSafely(context: Context, docUri: Uri): String? {
        return runCatching {
            context.contentResolver.openInputStream(docUri)?.use { input ->
                input.readBytes().toString(StandardCharsets.UTF_8)
            }
        }.getOrNull()
    }
}

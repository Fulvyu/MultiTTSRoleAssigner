package com.multitts.assigner.proxy

import com.multitts.assigner.engine.NerModelData
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.inference.GgufCompatPatcher
import com.multitts.assigner.proxy.inference.LocalLlmBackend
import com.multitts.assigner.proxy.inference.ModelHealthState
import com.multitts.assigner.proxy.inference.ModelLifecycleManager
import com.multitts.assigner.ui.ProxyViewModel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class V802Qwen35CompatAndPowerTest {

    @Test
    fun `qwen35 fused tensors split byte-for-byte losslessly and trim orphan nextn layer`() {
        val tempDir = Files.createTempDirectory("qwen35_compat_test").toFile()
        try {
            val ggufFile = File(tempDir, "mini_qwen35.gguf")
            val ne0 = 16
            val qkvRows = 6
            val gateRows = 4
            val betaRows = 2
            val alphaRows = 2

            // 构造可精确核验字节模式的 F32 权重
            val qkvBytes = ByteArray(ne0 * qkvRows * 4) { i -> ((i * 7 + 1) and 0xFF).toByte() }
            val gateBytes = ByteArray(ne0 * gateRows * 4) { i -> ((i * 13 + 3) and 0xFF).toByte() }
            val betaBytes = ByteArray(ne0 * betaRows * 4) { i -> ((i * 17 + 5) and 0xFF).toByte() }
            val alphaBytes = ByteArray(ne0 * alphaRows * 4) { i -> ((i * 23 + 9) and 0xFF).toByte() }

            val fusedQkvGate = qkvBytes + gateBytes
            val fusedBetaAlpha = betaBytes + alphaBytes

            writeSyntheticQwen35Gguf(
                outFile = ggufFile,
                ne0 = ne0.toLong(),
                qkvGateRows = (qkvRows + gateRows).toLong(),
                betaAlphaRows = (betaRows + alphaRows).toLong(),
                ssmInnerSize = gateRows,
                ssmRank = betaRows,
                qkvGateData = fusedQkvGate,
                betaAlphaData = fusedBetaAlpha
            )

            // 1. 深度检视应准确识别 qwen35 融合张量与孤立 nextn 声明
            val before = GgufCompatPatcher.inspectDeep(ggufFile)
            assertTrue("应识别为合法 GGUF: ${before.advice}", before.isValid)
            assertEquals("qwen35", before.architecture)
            assertEquals(1, before.blockCount)
            assertTrue("应标记需要兼容适配", before.needsCompatPatch)

            // 2. 原地无损拆分适配
            val patchRes = GgufCompatPatcher.ensureEngineCompatible(ggufFile)
            assertTrue("适配应成功: ${patchRes.message}", patchRes.success)
            assertTrue("应实际执行了拆分", patchRes.patched)
            assertEquals(2, patchRes.splitTensorCount)

            // 3. 适配后复检应直接兼容且无残留临时文件
            val after = GgufCompatPatcher.inspectDeep(ggufFile)
            assertTrue(after.isValid)
            assertEquals("qwen35", after.architecture)
            assertEquals(1, after.blockCount)
            assertEquals(4L, after.tensorCount)
            assertFalse("适配后不应再需要转换", after.needsCompatPatch)
            assertFalse(File(tempDir, "mini_qwen35.gguf.compat.tmp").exists())
            assertFalse(File(tempDir, "mini_qwen35.gguf.orig.bak").exists())

            // 4. 逐字节校验拆分后的 4 个张量内容与原始切片完全一致
            val extracted = readAllGgufTensors(ggufFile)
            assertArrayEquals(qkvBytes, extracted["blk.0.attn_qkv.weight"])
            assertArrayEquals(gateBytes, extracted["blk.0.attn_gate.weight"])
            assertArrayEquals(betaBytes, extracted["blk.0.ssm_beta.weight"])
            assertArrayEquals(alphaBytes, extracted["blk.0.ssm_alpha.weight"])

            // 5. 幂等性验证
            val second = GgufCompatPatcher.ensureEngineCompatible(ggufFile)
            assertTrue(second.success)
            assertFalse(second.patched)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `model lifecycle pause blocks reloads and unload reports clean unloaded state`() {
        val mgr = ModelLifecycleManager(context = null, nerModelData = NerModelData())
        var releasedCount = 0
        var loadedInMem = true
        mgr.customLlmFactory = {
            object : LocalLlmBackend {
                override suspend fun chooseSpeaker(
                    recentAnnotatedLines: List<String>,
                    targetUtterance: String,
                    candidates: List<Pair<String, String>>,
                    currentParagraph: String?,
                    allowBlockForLock: Boolean,
                    fewShotExamples: List<com.multitts.assigner.proxy.attribution.CorrectionLearningEngine.FewShotCorrectionExample>
                ): Pair<String, String>? = null

                override suspend fun probeReady(): Boolean = loadedInMem
                override fun isModelLoadedInMemory(): Boolean = loadedInMem
                override fun release() {
                    loadedInMem = false
                    releasedCount++
                }
            }
        }

        val st = ProxySettings(ggufModelPath = "dummy.gguf", ggufModelName = "dummy.gguf")
        val backend = mgr.acquireLocalLlmOrNull(st)
        assertNotNull(backend)
        assertEquals(ModelHealthState.LOADED_READY, mgr.runtimeStatus.value.healthState)

        // 暂停应立即卸载并锁定禁止再次获取
        val pauseReport = mgr.pauseAllModels()
        assertTrue(pauseReport.hadLoadedModels)
        assertEquals(1, releasedCount)
        assertTrue(mgr.isModelPaused())
        assertEquals(ModelHealthState.PAUSED, mgr.runtimeStatus.value.healthState)
        assertFalse(mgr.runtimeStatus.value.hasAnyModelInMemory)
        assertNull("暂停状态下严禁自动重新加载模型", mgr.acquireLocalLlmOrNull(st))

        // 恢复后可重新按需加载，并可明确卸载回 UNLOADED
        loadedInMem = true
        mgr.resumeModels()
        assertFalse(mgr.isModelPaused())
        assertNotNull(mgr.acquireLocalLlmOrNull(st))

        val unloadReport = mgr.unloadAllWithReport("测试手动卸载")
        assertTrue(unloadReport.hadLoadedModels)
        assertEquals(ModelHealthState.UNLOADED, mgr.runtimeStatus.value.healthState)
        assertFalse(mgr.runtimeStatus.value.hasAnyModelInMemory)
    }

    @Test
    fun `default power settings stay idle-friendly and recommendations contain no private device model`() {
        val defaults = ProxySettings()
        assertFalse("默认不应未开代理就常驻通知保活", defaults.notificationKeepAlive)
        assertFalse("默认不应开启防休眠唤醒锁", defaults.preventCpuSleep)
        assertFalse(defaults.modelsPaused)

        val deviceModelRegex = Regex("""\b[a-z]\d{2,4}\s*(?:pro|ultra|max)\b""", RegexOption.IGNORE_CASE)
        for (item in ProxyViewModel.RECOMMENDED_GGUF_MODELS) {
            val combined = "${item.title} ${item.spec} ${item.officialUrl} ${item.mirrorUrl}"
            assertFalse("推荐文案不应包含具体手机型号: $combined", deviceModelRegex.containsMatchIn(combined))
        }
    }

    private fun writeSyntheticQwen35Gguf(
        outFile: File,
        ne0: Long,
        qkvGateRows: Long,
        betaAlphaRows: Long,
        ssmInnerSize: Int,
        ssmRank: Int,
        qkvGateData: ByteArray,
        betaAlphaData: ByteArray
    ) {
        val alignment = 32
        val hdr = ByteArrayOutputStream()
        fun intLe(v: Int) {
            hdr.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())
        }
        fun longLe(v: Long) {
            hdr.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array())
        }
        fun str(s: String) {
            val b = s.toByteArray(StandardCharsets.UTF_8)
            longLe(b.size.toLong())
            hdr.write(b)
        }
        fun kvStr(k: String, v: String) {
            str(k); intLe(8); str(v)
        }
        fun kvU32(k: String, v: Int) {
            str(k); intLe(4); intLe(v)
        }
        fun kvBool(k: String, v: Boolean) {
            str(k); intLe(7); hdr.write(if (v) 1 else 0)
        }
        fun kvBoolArray(k: String, arr: BooleanArray) {
            str(k); intLe(9); intLe(7); longLe(arr.size.toLong())
            arr.forEach { hdr.write(if (it) 1 else 0) }
        }

        hdr.write("GGUF".toByteArray(StandardCharsets.US_ASCII))
        intLe(3) // version
        longLe(2L) // 2 fused tensors
        longLe(8L) // 8 kv entries

        kvStr("general.architecture", "qwen35")
        kvStr("general.name", "MiniQwen35Test")
        kvU32("qwen35.block_count", 2) // 故意多声明 1 层模拟 nextn MTP
        kvU32("qwen35.nextn_predict_layers", 1)
        kvU32("qwen35.ssm.inner_size", ssmInnerSize)
        kvU32("qwen35.ssm.time_step_rank", ssmRank)
        kvBoolArray("qwen35.attention.recurrent_layers", booleanArrayOf(true, false))
        kvBool("tokenizer.ggml.normalizer.nfc", true)

        val off0 = 0L
        val off1 = ((qkvGateData.size + alignment - 1) / alignment) * alignment.toLong()

        // Tensor 0: 4D 末尾补 1（匹配实际 Qwen3.5 GGUF）
        str("blk.0.attn_qkv_gate.weight")
        intLe(4); longLe(ne0); longLe(qkvGateRows); longLe(1L); longLe(1L)
        intLe(0) // F32
        longLe(off0)

        // Tensor 1
        str("blk.0.ssm_beta_alpha.weight")
        intLe(4); longLe(ne0); longLe(betaAlphaRows); longLe(1L); longLe(1L)
        intLe(0) // F32
        longLe(off1)

        val padHdr = ((hdr.size() + alignment - 1) / alignment) * alignment - hdr.size()
        repeat(padHdr) { hdr.write(0) }

        outFile.outputStream().use { fos ->
            fos.write(hdr.toByteArray())
            fos.write(qkvGateData)
            val pad0 = (off1 - qkvGateData.size).toInt()
            if (pad0 > 0) fos.write(ByteArray(pad0))
            fos.write(betaAlphaData)
        }
    }

    private fun readAllGgufTensors(file: File): Map<String, ByteArray> {
        RandomAccessFile(file, "r").use { raf ->
            fun readInt(): Int {
                val b = ByteArray(4); raf.readFully(b)
                return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).int
            }
            fun readLong(): Long {
                val b = ByteArray(8); raf.readFully(b)
                return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).long
            }
            fun readStr(): String {
                val len = readLong().toInt()
                val b = ByteArray(len); raf.readFully(b)
                return String(b, StandardCharsets.UTF_8)
            }
            fun skipVal(t: Int) {
                when (t) {
                    0, 1, 7 -> raf.skipBytes(1)
                    2, 3 -> raf.skipBytes(2)
                    4, 5, 6 -> raf.skipBytes(4)
                    10, 11, 12 -> raf.skipBytes(8)
                    8 -> readStr()
                    9 -> {
                        val et = readInt(); val ln = readLong()
                        repeat(ln.toInt()) { skipVal(et) }
                    }
                    else -> error("unexpected type $t")
                }
            }
            val magic = readInt()
            assertEquals(0x46554747, magic)
            readInt() // version
            val nTensors = readLong().toInt()
            val nKv = readLong().toInt()
            repeat(nKv) {
                readStr()
                skipVal(readInt())
            }
            data class Info(val name: String, val dims: LongArray, val type: Int, val off: Long)
            val infos = List(nTensors) {
                val name = readStr()
                val nd = readInt()
                val dims = LongArray(nd) { readLong() }
                val type = readInt()
                val off = readLong()
                Info(name, dims, type, off)
            }
            val dataStart = ((raf.filePointer + 31L) / 32L) * 32L
            val out = LinkedHashMap<String, ByteArray>()
            for (info in infos) {
                val len = GgufCompatPatcher.computeTensorBytes(info.dims, info.type).toInt()
                val buf = ByteArray(len)
                raf.seek(dataStart + info.off)
                raf.readFully(buf)
                out[info.name] = buf
            }
            return out
        }
    }
}

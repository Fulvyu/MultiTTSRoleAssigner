package com.multitts.assigner.engine

import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.RoleItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.StandardOpenOption
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class MultiTtsExporterTest {

    @Test
    fun exportZipMatchesMultiTtsRoleConfigFormat() {
        val roles = listOf(
            RoleItem(
                name = "田老头",
                aliases = listOf("老田", "老田头"),
                dialogueCount = 50,
                totalCount = 80,
                speakerId = "bdetts_chenlao",
                speakerName = "BDeTTS•※👴🏻陈老"
            ),
            RoleItem(
                name = "李追远",
                dialogueCount = 120,
                totalCount = 300,
                speakerId = "microsoft_zh-CN-YunxiNeural",
                speakerName = "微软离线•云希"
            ),
            RoleItem(
                name = "误识别词",
                dialogueCount = 3,
                totalCount = 3,
                speakerId = "bdetts_qiyu",
                speakerName = "BDeTTS•🧔🏻齐玉",
                isHidden = true
            )
        )

        val zipBytes = MultiTtsExporter.buildZipBytes("捞尸人: 第一部", roles)
        val entries = LinkedHashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                entries[e.name] = zis.readBytes().toString(StandardCharsets.UTF_8)
                zis.closeEntry()
                e = zis.nextEntry
            }
        }

        // 压缩包顶层只应含一个 roles.yaml
        assertEquals(listOf("roles.yaml"), entries.keys.toList())
        val yaml = entries.getValue("roles.yaml")

        assertTrue(yaml.startsWith("!!org.nobody.multitts.tts.role.RoleConfig\nroles:\n"))
        assertTrue(yaml.contains("group: '捞尸人: 第一部'"))
        assertTrue(yaml.contains("name: 田老头"))
        assertTrue(yaml.contains("regex: (田老头|老田|老田头)"))
        assertTrue(yaml.contains("speakerId: bdetts_chenlao"))
        assertTrue(yaml.contains("speakerName: BDeTTS•※👴🏻陈老"))
        assertTrue(yaml.contains("isAbstract: false"))
        assertTrue(yaml.contains("matchAfter: true"))
        assertTrue(yaml.contains("matchBefore: true"))
        assertTrue(yaml.contains("message: null"))
        assertTrue(yaml.contains("mode: 2"))
        // 已屏蔽角色不应导出
        assertTrue(!yaml.contains("误识别词"))
    }

    @Test
    fun voicePackImporterParsesMultiTtsConfigYaml() {
        val enginesYaml = """
            !!org.nobody.multitts.tts.engine.EngineConfig
            engines:
            - code: bytedance
              name: 字节跳动
              type: inner
        """.trimIndent()

        val configYaml = """
            bytedance:
            - !!org.nobody.multitts.tts.speaker.Speaker
              code: BV119_24k
              desc: 24k
              gender: 1
              name: ★武侠男声
              sampleRate: 24000
            - !!org.nobody.multitts.tts.speaker.Speaker
              code: BV115_24k
              desc: 24k
              gender: 0
              name: 情感女声
              sampleRate: 24000
        """.trimIndent()

        val imported = VoicePackImporter.parseYamlPair(enginesYaml, configYaml)
        assertEquals(2, imported.size)
        assertEquals("bytedance_BV119_24k", imported[0].id)
        assertEquals("字节跳动•★武侠男声", imported[0].speakerName)
        assertEquals(Gender.MALE, imported[0].gender)
        assertEquals(Gender.FEMALE, imported[1].gender)
    }

    @Test
    fun voicePackImporterFastReadsZipViaFileChannelSkippingLargeModelPayload() {
        val enginesYaml = """
            !!org.nobody.multitts.tts.engine.EngineConfig
            engines:
            - code: custompack
              name: 轻测语音包
              type: inner
        """.trimIndent()

        val configYaml = """
            custompack:
            - !!org.nobody.multitts.tts.speaker.Speaker
              code: spk01
              desc: 24k · 温柔
              gender: 0
              name: 苏晚晴
              sampleRate: 24000
            - !!org.nobody.multitts.tts.speaker.Speaker
              code: spk02
              desc: 24k · 沉稳
              gender: 1
              name: ★陈墨
              sampleRate: 24000
        """.trimIndent()

        val tmpZip = File.createTempFile("mock_voicepack_", ".zip")
        try {
            ZipOutputStream(FileOutputStream(tmpZip)).use { zos ->
                // 1. 写入 512KB STORED 模拟大模型二进制，验证直读能完全跳过不扫描
                val largePayload = ByteArray(512 * 1024) { (it % 251).toByte() }
                val crc = CRC32().apply { update(largePayload) }.value
                val storedEntry = ZipEntry("models/heavy_model.onnx").apply {
                    method = ZipEntry.STORED
                    size = largePayload.size.toLong()
                    compressedSize = largePayload.size.toLong()
                    this.crc = crc
                }
                zos.putNextEntry(storedEntry)
                zos.write(largePayload)
                zos.closeEntry()

                // 2. 写入 STORED 格式的 engines.yaml
                val engBytes = enginesYaml.toByteArray(StandardCharsets.UTF_8)
                val engCrc = CRC32().apply { update(engBytes) }.value
                zos.putNextEntry(
                    ZipEntry("nested/engines.yaml").apply {
                        method = ZipEntry.STORED
                        size = engBytes.size.toLong()
                        compressedSize = engBytes.size.toLong()
                        this.crc = engCrc
                    }
                )
                zos.write(engBytes)
                zos.closeEntry()

                // 3. 写入 DEFLATED 格式的 config.yaml
                zos.putNextEntry(ZipEntry("nested/config.yaml"))
                zos.write(configYaml.toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
            }

            val fastParsed = FileChannel.open(tmpZip.toPath(), StandardOpenOption.READ).use { ch ->
                VoicePackImporter.importFromChannelOrNull("mock_voicepack.zip", ch)
            }
            val streamParsed = tmpZip.inputStream().use { ins ->
                VoicePackImporter.importFromStream("mock_voicepack.zip", ins)
            }

            assertTrue(fastParsed != null)
            assertEquals(streamParsed.size, fastParsed!!.size)
            assertEquals(streamParsed.map { it.id }, fastParsed.map { it.id })
            assertEquals(streamParsed.map { it.speakerName }, fastParsed.map { it.speakerName })
            assertEquals("custompack_spk01", fastParsed[0].id)
            assertEquals("轻测语音包•苏晚晴", fastParsed[0].speakerName)
            assertEquals(Gender.FEMALE, fastParsed[0].gender)
            assertEquals(Gender.MALE, fastParsed[1].gender)
        } finally {
            tmpZip.delete()
        }
    }
}

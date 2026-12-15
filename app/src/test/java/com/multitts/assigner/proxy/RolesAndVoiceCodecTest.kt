package com.multitts.assigner.proxy

import com.multitts.assigner.proxy.compat.Gender
import com.multitts.assigner.proxy.compat.RoleEntry
import com.multitts.assigner.proxy.compat.RolesZipCodec
import com.multitts.assigner.proxy.compat.VoicePackCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class RolesAndVoiceCodecTest {

    @Test
    fun test_parse_real_microsoft_voice_pack_zip_and_stream() {
        val cfgText = javaClass.classLoader!!.getResourceAsStream("benchmarks/ms_config.yaml")!!
            .bufferedReader(Charsets.UTF_8).readText()
        val engText = javaClass.classLoader!!.getResourceAsStream("benchmarks/ms_engines.yaml")!!
            .bufferedReader(Charsets.UTF_8).readText()

        // 验证 zip 文件通过 FileChannel EOCD 中央目录毫秒级直读
        val tempZip = File.createTempFile("ms_voice_pack", ".zip")
        try {
            ZipOutputStream(FileOutputStream(tempZip)).use { zos ->
                zos.putNextEntry(ZipEntry("engines.yaml"))
                zos.write(engText.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("config.yaml"))
                zos.write(cfgText.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("models/dummy_model.bin"))
                zos.write(ByteArray(1024))
                zos.closeEntry()
            }

            val voices = VoicePackCodec.importFromZipFile(tempZip)
            assertEquals(2, voices.size)
            assertEquals("microsoft_zh-CN-XiaoxiaoNeural", voices[0].id)
            assertEquals(Gender.FEMALE, voices[0].gender)
            assertEquals("microsoft_zh-CN-YunxiNeural", voices[1].id)
            assertEquals(Gender.MALE, voices[1].gender)
        } finally {
            tempZip.delete()
        }
    }

    @Test
    fun test_roles_zip_roundtrip_and_alias_extraction() {
        val original = listOf(
            RoleEntry(
                name = "杨间",
                group = "神秘复苏",
                aliases = listOf("杨队", "鬼眼杨间"),
                speakerId = "zh-CN-YunxiNeural",
                speakerName = "微软离线•云希",
                gender = Gender.MALE
            ),
            RoleEntry(
                name = "刘小雨",
                group = "神秘复苏",
                aliases = listOf("小雨"),
                speakerId = "zh-CN-XiaoxiaoNeural",
                speakerName = "微软离线•晓晓",
                gender = Gender.FEMALE
            )
        )

        val zipBytes = RolesZipCodec.buildRolesZipBytes("神秘复苏", original, includeMasterCast = true)
        val yamlCheck = RolesZipCodec.buildRolesYaml("神秘复苏", original, includeMasterCast = true)
        assertTrue(yamlCheck.startsWith("!!org.nobody.multitts.tts.role.RoleConfig"))

        // 导入回校验：总演员表(activate: false)必须被跳过，两个真实角色完整保留，别名无损提取
        val reimported = RolesZipCodec.importFromStream("roles.zip", ByteArrayInputStream(zipBytes))
        assertEquals(2, reimported.size)
        assertEquals("杨间", reimported[0].name)
        assertTrue(reimported[0].aliases.containsAll(listOf("杨队", "鬼眼杨间")))
        assertEquals("zh-CN-YunxiNeural", reimported[0].speakerId)
        assertEquals("刘小雨", reimported[1].name)
        assertTrue(reimported[1].aliases.contains("小雨"))

        // 兜底锚点兼容包生成校验
        val (anchorRoles, replaces) = RolesZipCodec.buildAnchorCompatPair("神秘复苏", original)
        assertTrue(anchorRoles.contains("#R001#"))
        assertTrue(replaces.contains("#R001#"))
        assertTrue(replaces.contains("replacement: ''"))
    }
}

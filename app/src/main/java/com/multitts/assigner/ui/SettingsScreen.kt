package com.multitts.assigner.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.multitts.assigner.data.model.SortMetric
import com.multitts.assigner.data.model.ThemeMode
import com.multitts.assigner.data.model.TierCutoffs
import com.multitts.assigner.data.model.VoiceSourceScope
import com.multitts.assigner.data.repo.AppSettings
import com.multitts.assigner.data.repo.SettingsStore
import com.multitts.assigner.ui.components.BentoCard
import com.multitts.assigner.ui.components.BentoExpressiveSlider
import com.multitts.assigner.ui.components.BentoNestedTile
import com.multitts.assigner.ui.components.BentoSegmentedBar
import com.multitts.assigner.ui.components.BentoSubPageScaffold
import com.multitts.assigner.ui.components.BentoToggleCard
import com.multitts.assigner.ui.components.StatusTagChip
import com.multitts.assigner.ui.components.TierCutoffsEditorContent
import com.multitts.assigner.ui.theme.LocalBentoPalette
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    settings: AppSettings,
    settingsStore: SettingsStore,
    onTestLlm: () -> Unit,
    onBack: (() -> Unit)? = null
) {
    val palette = LocalBentoPalette.current

    val body: @Composable (Modifier) -> Unit = { modifier ->
        Column(
            modifier = modifier
                .fillMaxSize()
                .background(palette.canvas)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (onBack == null) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "策略与外观设置",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
            } else {
                Spacer(modifier = Modifier.height(4.dp))
            }

        // 1. 外观主题模式（图二同款分段胶囊）
        BentoCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 22.dp) {
            Text(
                text = "应用外观风格",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = palette.textPrimary
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "支持晴朗冷灰 Bento 卡片风格与夜间深色模式",
                style = MaterialTheme.typography.bodySmall,
                color = palette.textSecondary
            )
            Spacer(modifier = Modifier.height(10.dp))
            BentoSegmentedBar(
                items = ThemeMode.entries,
                selected = settings.themeMode,
                labelProvider = { it.label },
                onSelect = { mode -> settingsStore.update { it.copy(themeMode = mode) } }
            )
        }

        // 2. 默认分配策略卡片
        BentoCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 22.dp) {
            Text(
                text = "新导入书籍默认分配策略",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = palette.textPrimary
            )
            Spacer(modifier = Modifier.height(10.dp))

            Text("默认排序口径", style = MaterialTheme.typography.labelLarge, color = palette.textSecondary)
            Spacer(modifier = Modifier.height(6.dp))
            BentoSegmentedBar(
                items = SortMetric.entries,
                selected = settings.defaultSortMetric,
                labelProvider = { it.label },
                onSelect = { metric -> settingsStore.update { it.copy(defaultSortMetric = metric) } }
            )

            Spacer(modifier = Modifier.height(10.dp))
            Text("配音音色来源范围", style = MaterialTheme.typography.labelLarge, color = palette.textSecondary)
            Spacer(modifier = Modifier.height(6.dp))
            BentoSegmentedBar(
                items = VoiceSourceScope.entries,
                selected = settings.defaultVoiceSourceScope,
                labelProvider = { it.label },
                onSelect = { scope -> settingsStore.update { it.copy(defaultVoiceSourceScope = scope) } }
            )

            Spacer(modifier = Modifier.height(12.dp))

            BentoNestedTile(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    StepperRow(
                        title = "默认龙套过滤阈值",
                        value = settings.defaultMinSpeakThreshold,
                        onDecrease = { settingsStore.update { it.copy(defaultMinSpeakThreshold = it.defaultMinSpeakThreshold - 1) } },
                        onIncrease = { settingsStore.update { it.copy(defaultMinSpeakThreshold = it.defaultMinSpeakThreshold + 1) } }
                    )
                    StepperRow(
                        title = "主角独占音色名额",
                        value = settings.defaultExclusiveHeroCount,
                        onDecrease = { settingsStore.update { it.copy(defaultExclusiveHeroCount = it.defaultExclusiveHeroCount - 1) } },
                        onIncrease = { settingsStore.update { it.copy(defaultExclusiveHeroCount = it.defaultExclusiveHeroCount + 1) } }
                    )
                }
            }
        }

        BentoToggleCard(
            icon = Icons.Default.Groups,
            title = "默认附加通用路人甲规则",
            subtitle = "导出时自动补充 老爷爷/中年男/青年女 等路人兜底规则",
            checked = settings.defaultIncludeGenericRoles,
            onCheckedChange = { v -> settingsStore.update { it.copy(defaultIncludeGenericRoles = v) } }
        )

        // 2.5 跨篇幅声音回收 + 参考图同款滑块控制卡
        BentoCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 22.dp) {
            val gapWan = (settings.recycleSafeGapChars / 10_000).coerceIn(1, 50)
            val approxChapters = (settings.recycleSafeGapChars / 3000).coerceAtLeast(1)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "跨篇幅声音区间回收",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                    Text(
                        text = "前期人物退场超安全间隔后，优质 S/A 音色可给后期角色复用",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary
                    )
                }
                Switch(
                    checked = settings.enableIntervalRecycle,
                    onCheckedChange = { v -> settingsStore.update { it.copy(enableIntervalRecycle = v) } },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = palette.accent,
                        uncheckedThumbColor = Color.White,
                        uncheckedTrackColor = palette.border,
                        uncheckedBorderColor = Color.Transparent
                    )
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            BentoNestedTile(modifier = Modifier.fillMaxWidth(), cornerRadius = 16.dp) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.Bottom,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "$gapWan 万字",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.ExtraBold,
                                color = if (settings.enableIntervalRecycle) palette.textPrimary else palette.textSecondary
                            )
                            Text(
                                text = "安全回收间隔",
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.textSecondary,
                                modifier = Modifier.padding(bottom = 2.dp)
                            )
                        }
                        StatusTagChip(
                            text = "约 $approxChapters 章",
                            containerColor = palette.accentSoft,
                            textColor = palette.accent
                        )
                    }

                    BentoExpressiveSlider(
                        value = gapWan.toFloat(),
                        valueRange = 1f..50f,
                        stepSize = 1f,
                        enabled = settings.enableIntervalRecycle,
                        onValueChange = { v ->
                            val chars = v.roundToInt().coerceIn(1, 50) * 10_000
                            settingsStore.update { it.copy(recycleSafeGapChars = chars) }
                        }
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "1万字（激进复用）",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textSecondary
                        )
                        Text(
                            text = "50万字（严格隔离）",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textSecondary
                        )
                    }

                    Text(
                        text = "前 ${settings.defaultExclusiveHeroCount} 名核心主角音色永久独占不参与回收；短篇文本会自动按篇幅柔化间隔。",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary
                    )
                }
            }
        }

        // 2.6 S/A/B/C/D 动态等级切线配置卡
        BentoCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 22.dp) {
            Text(
                text = "音色 S/A/B/C/D 等级切线",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = palette.textPrimary
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "以音色池内有效排列名次为准，拖动滑块调整 S/A/B/C 各占可用音色的累计百分比",
                style = MaterialTheme.typography.bodySmall,
                color = palette.textSecondary
            )
            Spacer(modifier = Modifier.height(12.dp))
            TierCutoffsEditorContent(
                cutoffs = settings.tierCutoffs,
                onChange = { next -> settingsStore.update { it.copy(tierCutoffs = next) } },
                onResetDefault = { settingsStore.update { it.copy(tierCutoffs = TierCutoffs()) } }
            )
        }

        // 3. 可选云端 AI 精修配置卡片
        BentoCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 22.dp) {
            Text(
                text = "可选：OpenAI 兼容 AI 精修接口",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = palette.textPrimary
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "完全可选。填入你自己的 Key 后，可在角色审核页一键合并别名、纠正生僻人名男女老少。",
                style = MaterialTheme.typography.bodySmall,
                color = palette.textSecondary
            )

            Spacer(modifier = Modifier.height(10.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TemplatePill("DeepSeek 模板") {
                    settingsStore.update {
                        it.copy(
                            llmBaseUrl = "https://api.deepseek.com/v1",
                            llmModel = "deepseek-chat"
                        )
                    }
                }
                TemplatePill("OpenAI 模板") {
                    settingsStore.update {
                        it.copy(
                            llmBaseUrl = "https://api.openai.com/v1",
                            llmModel = "gpt-4o-mini"
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            OutlinedTextField(
                value = settings.llmBaseUrl,
                onValueChange = { v -> settingsStore.update { it.copy(llmBaseUrl = v) } },
                label = { Text("Base URL") },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(8.dp))

            OutlinedTextField(
                value = settings.llmModel,
                onValueChange = { v -> settingsStore.update { it.copy(llmModel = v) } },
                label = { Text("模型名称 (Model)") },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(8.dp))

            OutlinedTextField(
                value = settings.llmApiKey,
                onValueChange = { v -> settingsStore.update { it.copy(llmApiKey = v) } },
                label = { Text("API Key（仅存本机私有目录）") },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(12.dp))

            Button(
                onClick = onTestLlm,
                enabled = settings.llmApiKey.isNotBlank() && settings.llmBaseUrl.isNotBlank(),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.accent,
                    contentColor = Color.White
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("测试 API 连通性")
            }
        }

        Spacer(modifier = Modifier.height(20.dp))
        }
    }

    if (onBack != null) {
        BentoSubPageScaffold(title = "配角策略与外观设置", onBack = onBack) { inner ->
            body(Modifier.padding(inner))
        }
    } else {
        body(Modifier)
    }
}

@Composable
private fun TemplatePill(label: String, onClick: () -> Unit) {
    val palette = LocalBentoPalette.current
    Surface(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        color = palette.accentSoft,
        border = BorderStroke(1.dp, palette.border)
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = palette.accent
        )
    }
}

@Composable
private fun StepperRow(
    title: String,
    value: Int,
    onDecrease: () -> Unit,
    onIncrease: () -> Unit
) {
    val palette = LocalBentoPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            color = palette.textPrimary,
            modifier = Modifier.weight(1f)
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onDecrease),
                shape = RoundedCornerShape(10.dp),
                color = palette.card,
                border = BorderStroke(1.dp, palette.border)
            ) {
                Text(
                    "-",
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
            }
            Text(
                value.toString(),
                fontWeight = FontWeight.Bold,
                color = palette.accent
            )
            Surface(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onIncrease),
                shape = RoundedCornerShape(10.dp),
                color = palette.card,
                border = BorderStroke(1.dp, palette.border)
            ) {
                Text(
                    "+",
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
            }
        }
    }
}

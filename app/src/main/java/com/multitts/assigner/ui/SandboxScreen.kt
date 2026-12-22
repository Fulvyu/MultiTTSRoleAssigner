package com.multitts.assigner.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.multitts.assigner.proxy.compat.SegmentType
import com.multitts.assigner.ui.components.BentoCard
import com.multitts.assigner.ui.components.BentoMiniTag
import com.multitts.assigner.ui.components.BentoSubPageScaffold
import com.multitts.assigner.ui.theme.LocalBentoPalette

private const val SAMPLE_TEST_NOVEL = """苏晴摊开旧港区失窃案的卷宗，眉头微皱，神色格外凝重。
“你是说码头监控在凌晨两点整同时黑屏……而当时仓库里其实还有第三个人？”
“没错，你从那几份值班记录里看出什么端倪了吗？”林深道。
“以前经手的几起连环案里也有过类似手法，通常要同时满足两个条件才做得到。”
“第一次是在供电箱动了手脚，而这一次真正的突破口应该是货梯的门禁卡。”
“……”林深脸色一沉。
“等、等等。”苏晴忽然想起什么，连忙出声叫住了他。
“放心，我心里有数。”林深挂断了电话。
随后他看向副驾和后排的周凯与陈涛道：“刚才的话你们都听清楚了？”
【叮！检测到关键证物更新，当前案件线索进度已刷新。】"""

@Composable
fun SandboxScreen(
    viewModel: ProxyViewModel,
    onBack: () -> Unit
) {
    val palette = LocalBentoPalette.current
    var inputText by remember { mutableStateOf(SAMPLE_TEST_NOVEL) }
    var compareEnhanced by remember { mutableStateOf(false) }
    val rows by viewModel.sandboxResults.collectAsState()
    val isTesting by viewModel.isTestingSandbox.collectAsState()
    val isAuditioning by viewModel.isAuditioning.collectAsState()

    BentoSubPageScaffold(title = "真声试听与疑难试测台", onBack = onBack) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.canvas)
                .padding(innerPadding)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            BentoCard(contentPadding = PaddingValues(14.dp)) {
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    label = { Text("粘贴小说片段（测试无“xx道/xx说”裸对话）") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(155.dp),
                    shape = RoundedCornerShape(14.dp)
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = compareEnhanced, onCheckedChange = { compareEnhanced = it })
                        Text("对比增强档", fontSize = 12.sp, color = palette.textSecondary)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            onClick = { inputText = SAMPLE_TEST_NOVEL },
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text("示例", fontSize = 12.sp)
                        }
                        FilledTonalButton(
                            enabled = !isTesting,
                            onClick = { viewModel.runSandboxComparison(inputText, compareEnhanced) },
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            if (isTesting) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            } else {
                                Text("分析归属", fontSize = 12.sp)
                            }
                        }
                        Button(
                            onClick = {
                                if (isAuditioning) viewModel.stopAudition() else viewModel.auditionCustomNovel(inputText)
                            },
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isAuditioning) palette.danger else palette.statusGreen,
                                contentColor = Color.White
                            ),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Icon(
                                imageVector = if (isAuditioning) Icons.Default.Stop else Icons.Default.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(if (isAuditioning) "停止" else "真声试听", fontSize = 12.sp)
                        }
                    }
                }
            }

            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(rows) { row ->
                    val isDialog = row.lightResult.segment.type != SegmentType.NARRATION
                    BentoCard(
                        modifier = Modifier.fillMaxWidth(),
                        borderColor = if (isDialog) palette.border else palette.nestedTile,
                        contentPadding = PaddingValues(12.dp)
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            BentoMiniTag(
                                text = row.segmentTypeLabel,
                                bgColor = if (isDialog) palette.accentSoft else palette.nestedTile,
                                textColor = if (isDialog) palette.accent else palette.textSecondary
                            )
                            if (isDialog) {
                                BentoMiniTag(
                                    text = row.lightResult.speakerDisplayName,
                                    bgColor = palette.statusGreenBg,
                                    textColor = palette.statusGreen
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(row.text, fontSize = 13.sp, color = palette.textPrimary)
                        if (isDialog) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "轻量：${row.lightResult.assignedVoiceName} · ${(row.lightResult.confidence * 100).toInt()}% · ${row.lightResult.reason}",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = palette.accent
                            )
                            val enh = row.enhancedResult
                            if (enh != null) {
                                Text(
                                    text = "增强：${enh.speakerDisplayName} (${enh.assignedVoiceName}) · ${(enh.confidence * 100).toInt()}% · ${enh.reason}",
                                    fontSize = 11.sp,
                                    color = palette.amber
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

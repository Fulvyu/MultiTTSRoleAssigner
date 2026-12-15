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

private const val SAMPLE_TEST_NOVEL = """刘小雨调来了鬼婴周正的档案，秀眉皱起，露出了十分凝重的神态。
“你是说周正肚子里跑出来的那只鬼婴在成长……这个时候已经是小孩了？”
“是的，想到什么破解的方法没有？”杨间道。
“以前的灵异档案的确有人遇到过类似情况，大部分鬼若是有着明确杀人目的一般要满足两个条件。”
“之前的敲门鬼触发条件是敲门声，鬼婴的杀人方式应该是吃，而触发的条件应该是触碰。”
“......”杨间脸一黑。
“等，等等。”刘小雨忽的想起了什么事情，急忙制止了他。
“还好，没什么问题。”杨间挂掉了电话。
然后他看着车内的王彬和王海燕道：“你们听到了？”
【叮！检测到异常状态，当前宿主任务已更新。】"""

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

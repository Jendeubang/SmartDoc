<template>
  <AppShell active="monitor">
    <div class="monitor-page">
      <header class="page-heading">
        <div>
          <h1><el-icon><DataLine /></el-icon>系统监控</h1>
        </div>
        <div class="heading-actions">
          <el-select v-model="days" style="width:128px" @change="loadAll">
            <el-option :value="1" label="最近 1 天" />
            <el-option :value="7" label="最近 7 天" />
            <el-option :value="30" label="最近 30 天" />
            <el-option :value="90" label="最近 90 天" />
          </el-select>
          <el-button :loading="loading" @click="loadAll"><el-icon><Refresh /></el-icon>刷新</el-button>
        </div>
      </header>

      <el-tabs v-model="activeTab" class="monitor-tabs" @tab-change="onTabChange">
        <!-- Tab 1: 老板 ROI 看板 & 部门预算 & 自动检索盲区 -->
        <el-tab-pane label="老板 ROI 看板" name="roi">
          <section class="metric-grid">
            <article class="metric-card">
              <div class="metric-icon green"><el-icon><CircleCheck /></el-icon></div>
              <div><span>有效解决率</span><strong>{{ roi.resolutionRate ?? 100 }}<em>%</em></strong><small>满意度 {{ roi.satisfactionRate ?? 100 }}%</small></div>
            </article>
            <article class="metric-card">
              <div class="metric-icon sage"><el-icon><ChatLineRound /></el-icon></div>
              <div><span>累计问答数</span><strong>{{ roi.totalQuestions || 0 }}</strong><small>成功 {{ roi.successCount || 0 }} · 失败 {{ roi.failedCount || 0 }}</small></div>
            </article>
            <article class="metric-card">
              <div class="metric-icon sand"><el-icon><Timer /></el-icon></div>
              <div><span>折算节省工时</span><strong>{{ roi.estimatedHoursSaved || 0 }}<em>小时</em></strong><small>按每题省 8 分钟估算</small></div>
            </article>
            <article class="metric-card">
              <div class="metric-icon lilac"><el-icon><Coin /></el-icon></div>
              <div><span>Token 与费用</span><strong>¥{{ Number(roi.totalCostCny || 0).toFixed(2) }}</strong><small>{{ roi.totalTokens || 0 }} Tokens</small></div>
            </article>
            <article class="metric-card clickable" @click="router.push('/feedback')">
              <div class="metric-icon rose"><el-icon><Warning /></el-icon></div>
              <div><span>待补检索盲区</span><strong>{{ roi.openBlindspots || 0 }}</strong><small>自动登记 {{ roi.autoBlindspots || 0 }} · 点击去处理</small></div>
            </article>
          </section>

          <div class="monitor-layout two">
            <section class="panel">
              <div class="panel-heading">
                <div><h2>部门月度 Token / 费用预算</h2></div>
              </div>
              <el-table :data="roi.deptUsage || []" size="small" empty-text="暂无部门数据">
                <el-table-column prop="deptName" label="部门" min-width="115" />
                <el-table-column prop="monthlyQuestions" label="问答" width="65" align="center" />
                <el-table-column label="本月 Token" min-width="140">
                  <template #default="{ row }">
                    <div>{{ row.monthlyTokens || 0 }} <span v-if="row.monthlyTokenLimit > 0" style="color:#8299ab">/ {{ row.monthlyTokenLimit }}</span></div>
                    <el-progress v-if="row.monthlyTokenLimit > 0" :percentage="Math.min(100, row.tokenUsagePct || 0)" :status="row.overBudget ? 'exception' : undefined" :stroke-width="5" style="margin-top:3px" />
                  </template>
                </el-table-column>
                <el-table-column label="费用(¥)" width="110">
                  <template #default="{ row }">
                    {{ Number(row.monthlyCostCny || 0).toFixed(2) }}
                    <el-tag v-if="row.overBudget" size="small" type="danger" style="margin-left:4px">超额</el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="操作" width="84" align="center">
                  <template #default="{ row }">
                    <el-button link type="primary" size="small" @click="openBudgetDialog(row)">设预算</el-button>
                  </template>
                </el-table-column>
              </el-table>
            </section>

            <section class="panel">
              <div class="panel-heading">
                <div><h2>近期检索盲区</h2></div>
                <el-button link type="primary" @click="router.push('/feedback')">前往反馈中心 →</el-button>
              </div>
              <el-table :data="roi.topBlindspots || []" size="small" empty-text="当前没有待处理检索盲区">
                <el-table-column prop="question" label="未命中 / 纠偏问题" min-width="185" show-overflow-tooltip />
                <el-table-column prop="kbName" label="知识库" width="110" show-overflow-tooltip />
                <el-table-column label="来源" width="90" align="center">
                  <template #default="{ row }">
                    <el-tag size="small" :type="row.isAuto ? 'warning' : 'danger'">{{ row.isAuto ? '自动盲区' : '员工点踩' }}</el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="渠道" width="66" align="center">
                  <template #default="{ row }">{{ row.channel === 'wecom' ? '企微' : 'Web' }}</template>
                </el-table-column>
              </el-table>
            </section>
          </div>
        </el-tab-pane>

        <!-- Tab 2: 准确率评测中心 -->
        <el-tab-pane label="准确率评测中心" name="eval">
          <section class="panel" style="margin-bottom:16px">
            <div class="eval-toolbar">
              <el-select v-model="selectedSuiteId" placeholder="选择评测题库" style="width:230px">
                <el-option v-for="s in evalSuites" :key="s.id" :label="`${s.name}（${s.caseCount}题）`" :value="s.id" />
              </el-select>
              <el-button plain @click="openSuiteDialog(null)">+ 新建题库</el-button>
              <el-button v-if="currentSuite" plain @click="openSuiteDialog(currentSuite)">编辑</el-button>
              <el-button v-if="currentSuite" plain type="danger" @click="removeSuite(currentSuite)">删除</el-button>
              <el-button v-if="currentSuite" plain @click="openScheduleDialog">定时回归</el-button>
              <el-tag v-if="currentSchedule?.enabled" size="small" :type="currentSchedule.lastStatus === 'regressed' ? 'danger' : 'success'">
                {{ currentSchedule.lastStatus === 'regressed' ? '回归退化' : `每${currentSchedule.intervalHours}h自动回归` }}
              </el-tag>

              <div class="eval-toolbar-right">
                <el-radio-group v-model="evalMode" size="small">
                  <el-radio-button label="hybrid">真实混合检索</el-radio-button>
                  <el-radio-button label="lexical">离线词法回归</el-radio-button>
                </el-radio-group>
                <el-select v-model="evalTopK" size="small" style="width:92px">
                  <el-option :value="3" label="Top 3" />
                  <el-option :value="5" label="Top 5" />
                  <el-option :value="8" label="Top 8" />
                </el-select>
                <el-button type="primary" :loading="runningEval" :disabled="!selectedSuiteId" @click="runEval">运行评测</el-button>
              </div>
            </div>

            <div v-if="activeRun" class="metric-grid" style="margin:14px 0 0">
              <article class="metric-card"><div class="metric-icon green"><el-icon><Trophy /></el-icon></div><div><span>综合通过率</span><strong>{{ activeRun.passRate }}<em>%</em></strong><small>{{ activeRun.passedCases }} / {{ activeRun.totalCases }} 题通过</small></div></article>
              <article class="metric-card"><div class="metric-icon sage"><el-icon><Document /></el-icon></div><div><span>文档召回命中率</span><strong>{{ activeRun.hitRate }}<em>%</em></strong><small>{{ activeRun.mode === 'hybrid' ? '混合检索' : '词法回归' }}</small></div></article>
              <article class="metric-card"><div class="metric-icon sand"><el-icon><Key /></el-icon></div><div><span>关键词覆盖率</span><strong>{{ activeRun.keywordRate }}<em>%</em></strong><small>正例平均覆盖</small></div></article>
              <article class="metric-card"><div class="metric-icon lilac"><el-icon><CircleCheck /></el-icon></div><div><span>越界拒答准确率</span><strong>{{ activeRun.refusalAccuracy }}<em>%</em></strong><small>防幻觉能力</small></div></article>
              <article class="metric-card"><div class="metric-icon rose"><el-icon><Timer /></el-icon></div><div><span>平均检索耗时</span><strong>{{ activeRun.avgLatencyMs }}<em>ms</em></strong><small>单题检索均值</small></div></article>
            </div>
          </section>

          <section v-if="activeRun" class="panel" style="margin-bottom:16px">
            <div class="panel-heading"><div><h2>单题评测明细（{{ activeRun.suiteName }}）</h2><p>模式：{{ activeRun.mode === 'hybrid' ? '真实混合检索 (Hybrid)' : '离线词法回归 (Lexical)' }}</p></div></div>
            <el-table :data="activeRun.results || []" size="small">
              <el-table-column prop="category" label="分类" width="95" />
              <el-table-column prop="question" label="评测问题" min-width="230" show-overflow-tooltip />
              <el-table-column label="题型" width="88" align="center">
                <template #default="{ row }"><el-tag size="small" :type="row.expectRefusal ? 'warning' : 'info'">{{ row.expectRefusal ? '应拒答' : '应命中' }}</el-tag></template>
              </el-table-column>
              <el-table-column label="结果" width="84" align="center">
                <template #default="{ row }"><el-tag size="small" :type="row.passed ? 'success' : 'danger'">{{ row.passed ? '通过' : '未通过' }}</el-tag></template>
              </el-table-column>
              <el-table-column label="关键词覆盖" width="98" align="center">
                <template #default="{ row }">{{ row.keywordRate }}%</template>
              </el-table-column>
              <el-table-column label="最高分" width="82" align="center">
                <template #default="{ row }">{{ Number(row.topScore || 0).toFixed(2) }}</template>
              </el-table-column>
              <el-table-column label="命中文档" min-width="190" show-overflow-tooltip>
                <template #default="{ row }">{{ (row.matchedDocs || []).join('、') || '（无召回）' }}</template>
              </el-table-column>
              <el-table-column label="耗时" width="82" align="right">
                <template #default="{ row }">{{ row.latencyMs }} ms</template>
              </el-table-column>
            </el-table>
          </section>

          <section class="panel">
            <div class="panel-heading"><div><h2>历史评测批次</h2></div></div>
            <el-table :data="evalRuns" size="small" empty-text="暂无评测记录，点击上方「运行评测」开始" @row-click="row => activeRun = row">
              <el-table-column prop="suiteName" label="评测题库" min-width="180" />
              <el-table-column label="模式" width="110"><template #default="{ row }">{{ row.mode === 'hybrid' ? '混合检索' : '词法回归' }}</template></el-table-column>
              <el-table-column label="通过率" width="90"><template #default="{ row }">{{ row.passRate }}%</template></el-table-column>
              <el-table-column label="命中率" width="90"><template #default="{ row }">{{ row.hitRate }}%</template></el-table-column>
              <el-table-column label="关键词覆盖" width="100"><template #default="{ row }">{{ row.keywordRate }}%</template></el-table-column>
              <el-table-column label="拒答准确" width="95"><template #default="{ row }">{{ row.refusalAccuracy }}%</template></el-table-column>
              <el-table-column label="平均耗时" width="95"><template #default="{ row }">{{ row.avgLatencyMs }} ms</template></el-table-column>
              <el-table-column label="评测时间" width="165"><template #default="{ row }">{{ formatTime(row.createdAt) }}</template></el-table-column>
            </el-table>
          </section>
        </el-tab-pane>

        <!-- Tab 3: 问答链路与监控（保留原有全部监控图表与 Trace 抽屉） -->
        <el-tab-pane label="问答链路与监控" name="monitor">
          <section class="metric-grid">
            <article class="metric-card"><div class="metric-icon green"><el-icon><ChatLineRound /></el-icon></div><div><span>问答次数</span><strong>{{ totals.traces || 0 }}</strong><small>{{ days }} 天统计</small></div></article>
            <article class="metric-card"><div class="metric-icon sage"><el-icon><CircleCheck /></el-icon></div><div><span>成功率</span><strong>{{ successRate }}<em>%</em></strong><small>成功 {{ totals.success || 0 }} · 失败 {{ totals.failed || 0 }}</small></div></article>
            <article class="metric-card"><div class="metric-icon sand"><el-icon><Timer /></el-icon></div><div><span>平均耗时</span><strong>{{ totals.avgDurationMs || 0 }}<em>ms</em></strong><small>从提问到回答完成</small></div></article>
            <article class="metric-card"><div class="metric-icon lilac"><el-icon><Coin /></el-icon></div><div><span>Token 消耗</span><strong>{{ Number(totals.promptTokens || 0) + Number(totals.completionTokens || 0) }}</strong><small>输入 {{ totals.promptTokens || 0 }} · 输出 {{ totals.completionTokens || 0 }}</small></div></article>
            <article class="metric-card"><div class="metric-icon rose"><el-icon><Monitor /></el-icon></div><div><span>AI 服务状态</span><strong class="health" :class="healthStatus">{{ healthStatus === 'UP' ? '运行中' : healthStatus }}</strong><small>实时健康检查</small></div></article>
          </section>

          <div class="monitor-layout">
            <section class="panel trend-panel">
              <div class="panel-heading"><div><h2>每日问答趋势</h2></div><div class="legend"><span class="ok">成功</span><span class="fail">失败</span></div></div>
              <div v-if="!summary.trend?.length" class="empty-chart"><el-icon><DataLine /></el-icon><span>暂无问答 Trace，到工作台向知识库提问后会出现统计数据。</span></div>
              <div v-else class="bar-chart">
                <div v-for="item in summary.trend" :key="item.day" class="bar-col" :title="`${item.day}：成功 ${item.success}，失败 ${item.failed}`">
                  <div class="bar-stack"><i class="fail-bar" :style="{ height: `${barHeight(item.failed)}%` }"></i><i class="ok-bar" :style="{ height: `${barHeight(item.success)}%` }"></i></div>
                  <span>{{ item.day }}</span>
                </div>
              </div>
            </section>

            <section class="panel distribution-panel">
              <div class="panel-heading"><div><h2>路由分布</h2></div></div>
              <div v-for="item in summary.byRoute || []" :key="item.provider" class="route-row">
                <span class="route-label"><i :class="item.provider"></i>{{ item.provider === 'local' ? '本地模型' : (item.provider === 'cloud' ? '云端模型' : item.provider) }}</span>
                <div class="route-track"><b :style="{ width: routePercent(item.traces) + '%' }" :class="item.provider"></b></div>
                <strong>{{ item.traces }}</strong>
              </div>
              <div v-if="!summary.byRoute?.length" class="empty-small">暂无路由记录</div>
              <div class="sensitivity-list">
                <span v-for="item in summary.bySensitivity || []" :key="item.level">{{ levelName(item.level) }} <b>{{ item.traces }}</b></span>
              </div>
            </section>
          </div>

          <div class="monitor-layout two">
            <section class="panel">
              <div class="panel-heading"><div><h2>按模型统计</h2></div></div>
              <el-table :data="summary.byModel || []" size="small" empty-text="暂无模型调用记录">
                <el-table-column prop="name" label="模型" min-width="160" />
                <el-table-column prop="traces" label="调用" width="72" />
                <el-table-column prop="tokens" label="Token" width="95" />
                <el-table-column label="平均耗时" width="105"><template #default="{ row }">{{ row.avgDurationMs }} ms</template></el-table-column>
              </el-table>
            </section>
            <section class="panel">
              <div class="panel-heading"><div><h2>按知识库统计</h2></div></div>
              <el-table :data="summary.byKb || []" size="small" empty-text="暂无知识库问答">
                <el-table-column prop="name" label="知识库" min-width="160" />
                <el-table-column prop="traces" label="问答" width="72" />
                <el-table-column prop="tokens" label="Token" width="95" />
                <el-table-column label="平均耗时" width="105"><template #default="{ row }">{{ row.avgDurationMs }} ms</template></el-table-column>
              </el-table>
            </section>
          </div>

          <section class="panel traces-panel">
            <div class="panel-heading"><div><h2>最近问答链路</h2></div><el-select v-model="traceLimit" style="width:120px" @change="loadTraces"><el-option :value="20" label="最近 20 条" /><el-option :value="50" label="最近 50 条" /><el-option :value="100" label="最近 100 条" /></el-select></div>
            <el-table :data="traces" row-key="traceId" size="small" empty-text="暂无 Trace" @row-click="openTrace">
              <el-table-column label="时间" width="165"><template #default="{ row }">{{ formatTime(row.createdAt) }}</template></el-table-column>
              <el-table-column label="提问人" width="105" show-overflow-tooltip><template #default="{ row }">{{ row.userName || '—' }}</template></el-table-column>
              <el-table-column label="问题" min-width="250"><template #default="{ row }"><span class="trace-question">{{ row.question || '—' }}</span></template></el-table-column>
              <el-table-column label="知识库" min-width="130" show-overflow-tooltip><template #default="{ row }">{{ row.kbName || kbName(row.knowledgeBaseId) }}</template></el-table-column>
              <el-table-column label="路由" width="95"><template #default="{ row }"><span class="route-tag" :class="row.routeProvider">{{ row.routeProvider === 'local' ? '本地' : (row.routeProvider === 'cloud' ? '云端' : row.routeProvider || '—') }}</span></template></el-table-column>
              <el-table-column prop="modelName" label="模型" width="140" show-overflow-tooltip />
              <el-table-column label="耗时" width="95"><template #default="{ row }">{{ row.durationMs }} ms</template></el-table-column>
              <el-table-column label="状态" width="82"><template #default="{ row }"><span class="trace-status" :class="row.status">{{ row.status === 'success' ? '成功' : '失败' }}</span></template></el-table-column>
            </el-table>
          </section>
        </el-tab-pane>

        <!-- Tab 4: 运维健康与数据库状态 -->
        <el-tab-pane label="运维健康" name="opsHealth">
          <section class="metric-grid" style="grid-template-columns:repeat(4, 1fr)">
            <article class="metric-card">
              <div class="metric-icon green"><el-icon><Timer /></el-icon></div>
              <div>
                <span>P95 响应耗时</span>
                <strong>{{ opsHealth.sla?.p95Ms || 0 }}<em>ms</em></strong>
                <small>P50 {{ opsHealth.sla?.p50Ms || 0 }}ms · P99 {{ opsHealth.sla?.p99Ms || 0 }}ms</small>
              </div>
            </article>
            <article class="metric-card">
              <div class="metric-icon rose"><el-icon><Warning /></el-icon></div>
              <div>
                <span>问答错误率</span>
                <strong>{{ opsHealth.sla?.errorRate ?? 0 }}<em>%</em></strong>
                <small>{{ opsHealth.sla?.errorTraces || 0 }} / {{ opsHealth.sla?.totalTraces || 0 }} 条</small>
              </div>
            </article>
            <article class="metric-card">
              <div class="metric-icon sage"><el-icon><DataAnalysis /></el-icon></div>
              <div>
                <span>数据库总容量</span>
                <strong>{{ formatBytes(opsHealth.database?.dbSizeBytes || 0) }}</strong>
                <small>MySQL · 核心表 Top {{ (opsHealth.database?.tableStats || []).length }}</small>
              </div>
            </article>
            <article class="metric-card">
              <div class="metric-icon lilac"><el-icon><Connection /></el-icon></div>
              <div>
                <span>数据库连接占用</span>
                <strong>{{ opsHealth.database?.connectionUsagePct ?? 0 }}<em>%</em></strong>
                <small>{{ opsHealth.database?.connectedThreads || 0 }} / {{ opsHealth.database?.maxConnections || 0 }} · TLS: {{ tlsLabel(opsHealth.tls) }}</small>
              </div>
            </article>
          </section>

          <div class="monitor-layout two">
            <section class="panel">
              <div class="panel-heading"><div><h2>慢链路 / 异常问答 Top 10</h2></div><el-button size="small" plain @click="loadOpsHealth">刷新</el-button></div>
              <el-table :data="opsHealth.sla?.slowTraces || []" size="small" empty-text="近周期无问答链路记录" @row-click="openTrace">
                <el-table-column prop="userName" label="提问人" width="90" show-overflow-tooltip />
                <el-table-column prop="question" label="问题" min-width="180" show-overflow-tooltip />
                <el-table-column label="耗时" width="88" align="right"><template #default="{ row }">{{ row.durationMs }} ms</template></el-table-column>
                <el-table-column label="状态" width="76" align="center"><template #default="{ row }"><span class="trace-status" :class="row.status">{{ row.status === 'success' ? '成功' : '失败' }}</span></template></el-table-column>
              </el-table>
            </section>
            <section class="panel">
              <div class="panel-heading"><div><h2>核心业务表分布</h2></div></div>
              <el-table :data="opsHealth.database?.tableStats || []" size="small" empty-text="暂无表统计信息">
                <el-table-column prop="label" label="业务表" min-width="140" />
                <el-table-column prop="tableName" label="物理表名" min-width="150" show-overflow-tooltip />
                <el-table-column prop="rowCount" label="估算行数" width="95" align="right" />
                <el-table-column label="占用空间" width="95" align="right"><template #default="{ row }">{{ formatBytes(row.totalBytes) }}</template></el-table-column>
              </el-table>
            </section>
          </div>
        </el-tab-pane>
      </el-tabs>
    </div>

    <!-- 问答链路详情抽屉 -->
    <el-drawer v-model="traceVisible" title="问答链路详情" size="620px">
      <template v-if="trace">
        <div class="trace-detail-head"><span class="trace-status" :class="trace.status">{{ trace.status === 'success' ? '成功' : '失败' }}</span><span>{{ formatTime(trace.created_at || trace.createdAt) }}</span></div>
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="Trace ID" :span="2">{{ trace.trace_id || trace.traceId }}</el-descriptions-item>
          <el-descriptions-item label="提问人">{{ trace.userName || trace.user_name || '系统' }}</el-descriptions-item>
          <el-descriptions-item label="知识库">{{ trace.kbName || trace.kb_name || kbName(trace.knowledge_base_id || trace.knowledgeBaseId) }}</el-descriptions-item>
          <el-descriptions-item label="密级">{{ levelName(trace.sensitivity_level || trace.sensitivityLevel) }}</el-descriptions-item>
          <el-descriptions-item label="路由">{{ trace.route_provider === 'local' ? '本地模型（无云端回退）' : '云端模型' }}</el-descriptions-item>
          <el-descriptions-item label="模型">{{ trace.model_name || trace.modelName }}</el-descriptions-item>
          <el-descriptions-item label="耗时">{{ trace.duration_ms || trace.durationMs }} ms</el-descriptions-item>
          <el-descriptions-item label="Token">{{ Number(trace.prompt_tokens || trace.promptTokens || 0) + Number(trace.completion_tokens || trace.completionTokens || 0) }}</el-descriptions-item>
        </el-descriptions>
        <h3>用户问题</h3><div class="trace-text">{{ trace.question || '—' }}</div>
        <h3>助手回答</h3><div class="trace-text">{{ trace.answer || '（无回答）' }}</div>
        <template v-if="trace.error_message"><h3>错误信息</h3><div class="trace-error">{{ trace.error_stage ? `[${trace.error_stage}] ` : '' }}{{ trace.error_message }}</div></template>
      </template>
    </el-drawer>

    <!-- 部门月度预算设置弹窗 -->
    <el-dialog v-model="budgetVisible" :title="`设置部门预算：${budgetForm.deptName}`" width="420px">
      <el-form label-position="top">
        <el-form-item label="月度 Token 上限（0 表示不限制）">
          <el-input-number v-model="budgetForm.monthlyTokenLimit" :min="0" :step="50000" style="width:100%" />
        </el-form-item>
        <el-form-item label="月度费用上限 ¥（0 表示不限制）">
          <el-input-number v-model="budgetForm.monthlyCostLimitCny" :min="0" :step="10" :precision="2" style="width:100%" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="budgetVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingBudget" @click="saveBudget">保存预算</el-button>
      </template>
    </el-dialog>

    <!-- 评测题库新建/编辑弹窗 -->
    <el-dialog v-model="suiteVisible" :title="suiteForm.id ? '编辑评测题库' : '新建评测题库'" width="720px" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="题库名称" required><el-input v-model="suiteForm.name" placeholder="例如：人事与财务核心制度评测集" /></el-form-item>
        <el-form-item label="说明"><el-input v-model="suiteForm.description" placeholder="说明本评测集覆盖的业务范围" /></el-form-item>
        <div class="suite-cases-head">
          <strong>评测题目（{{ suiteForm.cases.length }} 题）</strong>
          <el-button size="small" plain @click="addSuiteCase">+ 添加题目</el-button>
        </div>
        <div v-for="(c, idx) in suiteForm.cases" :key="idx" class="suite-case-card">
          <div class="suite-case-top">
            <el-input v-model="c.category" placeholder="分类" style="width:110px" size="small" />
            <el-switch v-model="c.expectRefusal" active-text="应拒答(越界)" inactive-text="应命中" size="small" />
            <el-button link type="danger" size="small" style="margin-left:auto" @click="suiteForm.cases.splice(idx, 1)">删除</el-button>
          </div>
          <el-input v-model="c.question" placeholder="输入测试问题" size="small" style="margin-top:8px" />
          <div v-if="!c.expectRefusal" style="display:grid;grid-template-columns:1fr 1fr;gap:8px;margin-top:8px">
            <el-input v-model="c.expectedDoc" placeholder="期望命中文档标题片段（可选）" size="small" />
            <el-input v-model="c.keywordsText" placeholder="期望关键词，逗号分隔（可选）" size="small" />
          </div>
        </div>
      </el-form>
      <template #footer>
        <el-button @click="suiteVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingSuite" @click="saveSuite">保存题库</el-button>
      </template>
    </el-dialog>

    <!-- 定时质量回归策略弹窗 -->
    <el-dialog v-model="scheduleVisible" :title="`定时回归策略：${currentSuite?.name || ''}`" width="460px">
      <el-form label-position="top">
        <el-form-item label="自动回归开关">
          <el-switch v-model="scheduleForm.enabled" active-text="启用" inactive-text="停用" />
        </el-form-item>
        <el-form-item label="评测模式">
          <el-radio-group v-model="scheduleForm.mode">
            <el-radio-button label="lexical">离线词法回归（零费用）</el-radio-button>
            <el-radio-button label="hybrid">真实混合检索</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <div style="display:grid;grid-template-columns:1fr 1fr 1fr;gap:10px">
          <el-form-item label="间隔(小时)"><el-input-number v-model="scheduleForm.intervalHours" :min="1" :max="720" style="width:100%" /></el-form-item>
          <el-form-item label="最低通过率(%)"><el-input-number v-model="scheduleForm.minPassRate" :min="0" :max="100" style="width:100%" /></el-form-item>
          <el-form-item label="最大回退(%)"><el-input-number v-model="scheduleForm.maxDropDelta" :min="0" :max="100" style="width:100%" /></el-form-item>
        </div>
        <el-form-item label="退化写入企微告警">
          <el-switch v-model="scheduleForm.notifyOnRegression" />
        </el-form-item>
        <div v-if="currentSchedule?.lastSummary" style="font-size:12px;color:#526a7e;padding:8px 10px;border-radius:8px;background:#f5fbfd;">
          上次结果：{{ currentSchedule.lastSummary }}
        </div>
      </el-form>
      <template #footer>
        <el-button @click="scheduleVisible = false">关闭</el-button>
        <el-button plain :loading="triggeringSchedule" @click="triggerScheduleNow">立即执行回归</el-button>
        <el-button type="primary" :loading="savingSchedule" @click="saveSchedule">保存策略</el-button>
      </template>
    </el-dialog>
  </AppShell>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import AppShell from '../../components/layout/AppShell.vue'
import { monitorApi } from '../../api/knowledge'
import { aiopsApi } from '../../api/aiops'

const router = useRouter()
const activeTab = ref('roi')
const days = ref(30)
const summary = ref({ totals: {}, trend: [], byModel: [], byKb: [], byRoute: [], bySensitivity: [] })
const roi = ref({ deptUsage: [], topBlindspots: [] })
const traces = ref([])
const traceLimit = ref(50)
const loading = ref(false)
const healthStatus = ref('UNKNOWN')
const traceVisible = ref(false)
const trace = ref(null)

const budgetVisible = ref(false)
const savingBudget = ref(false)
const budgetForm = ref({ deptId: '', deptName: '', monthlyTokenLimit: 0, monthlyCostLimitCny: 0 })

const evalSuites = ref([])
const selectedSuiteId = ref('')
const evalMode = ref('hybrid')
const evalTopK = ref(5)
const runningEval = ref(false)
const evalRuns = ref([])
const activeRun = ref(null)
const currentSuite = computed(() => evalSuites.value.find(s => s.id === selectedSuiteId.value) || null)

const suiteVisible = ref(false)
const savingSuite = ref(false)
const suiteForm = ref({ id: '', name: '', description: '', cases: [] })

const evalSchedules = ref([])
const scheduleVisible = ref(false)
const savingSchedule = ref(false)
const triggeringSchedule = ref(false)
const scheduleForm = ref({ enabled: false, mode: 'lexical', intervalHours: 168, minPassRate: 80, maxDropDelta: 3, notifyOnRegression: true })
const currentSchedule = computed(() => evalSchedules.value.find(s => s.suiteId === selectedSuiteId.value) || null)

const opsHealth = ref({ sla: { slowTraces: [] }, database: { tableStats: [] }, tls: { status: 'unconfigured' } })
const formatBytes = b => {
  const n = Number(b || 0)
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`
  return `${(n / 1024 / 1024).toFixed(2)} MB`
}
const tlsLabel = tls => {
  if (!tls || tls.status === 'unconfigured') return '未配置'
  if (tls.status === 'ok') return `剩余 ${tls.daysLeft} 天`
  if (tls.status === 'warning') return `即将过期(${tls.daysLeft}天)`
  if (tls.status === 'critical') return `紧急(${tls.daysLeft}天)`
  return '检测失败'
}

const totals = computed(() => summary.value.totals || {})
const successRate = computed(() => { const t = Number(totals.value.traces || 0); return t ? Math.round(Number(totals.value.success || 0) * 100 / t) : 0 })
const maxDay = computed(() => Math.max(1, ...(summary.value.trend || []).map(item => Number(item.success || 0) + Number(item.failed || 0))))
const barHeight = value => Math.round(Number(value || 0) * 100 / maxDay.value)
const routePercent = value => { const t = (summary.value.byRoute || []).reduce((sum, item) => sum + Number(item.traces || 0), 0); return t ? Math.max(4, Math.round(Number(value || 0) * 100 / t)) : 0 }
const levelName = level => ({ PUBLIC: '公开', INTERNAL: '内部', SENSITIVE: '敏感', RESTRICTED: '机密', unknown: '未知' }[level] || level || '未知')
const formatTime = value => value ? new Date(value).toLocaleString() : '—'
const kbName = id => summary.value.byKb?.find(k => k.knowledgeBaseId === id)?.name || id || '—'

const loadTraceData = async () => {
  const [summaryRes, traceRes] = await Promise.all([monitorApi.summary(days.value), monitorApi.traces(traceLimit.value)])
  summary.value = summaryRes.data || { totals: {}, trend: [], byModel: [], byKb: [], byRoute: [], bySensitivity: [] }
  traces.value = traceRes.data || []
}
const loadRoi = async () => {
  const res = await monitorApi.roi(days.value)
  roi.value = res.data || { deptUsage: [], topBlindspots: [] }
}
const loadEvalData = async () => {
  const [suitesRes, runsRes, schRes] = await Promise.all([
    monitorApi.evalSuites(),
    monitorApi.evalRuns({ limit: 30 }),
    monitorApi.evalSchedules().catch(() => ({ data: [] }))
  ])
  evalSuites.value = suitesRes.data || []
  evalRuns.value = runsRes.data || []
  evalSchedules.value = schRes.data || []
  if (!selectedSuiteId.value && evalSuites.value.length) selectedSuiteId.value = evalSuites.value[0].id
  if (!activeRun.value && evalRuns.value.length) activeRun.value = evalRuns.value[0]
}
const loadOpsHealth = async () => {
  try {
    const res = await monitorApi.opsHealth({ days: days.value })
    opsHealth.value = res.data || { sla: { slowTraces: [] }, database: { tableStats: [] }, tls: { status: 'unconfigured' } }
  } catch (_) { /* handled */ }
}
const loadTraces = async () => { try { traces.value = (await monitorApi.traces(traceLimit.value)).data || [] } catch (_) { /* handled */ } }
const loadAll = async () => {
  loading.value = true
  try {
    await Promise.all([
      loadRoi(),
      loadTraceData(),
      loadEvalData(),
      aiopsApi.healthCheck().then(r => { healthStatus.value = r.data?.status || 'UNKNOWN' }).catch(() => { healthStatus.value = 'DOWN' })
    ])
  } finally { loading.value = false }
}
const onTabChange = tab => {
  if (tab === 'roi') loadRoi()
  if (tab === 'eval') loadEvalData()
  if (tab === 'monitor') loadTraceData()
  if (tab === 'opsHealth') loadOpsHealth()
}
const openScheduleDialog = () => {
  const s = currentSchedule.value
  scheduleForm.value = {
    enabled: Boolean(s?.enabled),
    mode: s?.mode || 'lexical',
    intervalHours: Number(s?.intervalHours || 168),
    minPassRate: Number(s?.minPassRate ?? 80),
    maxDropDelta: Number(s?.maxDropDelta ?? 3),
    notifyOnRegression: s?.notifyOnRegression !== false
  }
  scheduleVisible.value = true
}
const saveSchedule = async () => {
  if (!selectedSuiteId.value) return
  savingSchedule.value = true
  try {
    await monitorApi.saveEvalSchedule(selectedSuiteId.value, scheduleForm.value)
    ElMessage.success('定时回归策略已保存')
    scheduleVisible.value = false
    await loadEvalData()
  } finally { savingSchedule.value = false }
}
const triggerScheduleNow = async () => {
  if (!selectedSuiteId.value) return
  triggeringSchedule.value = true
  try {
    const res = await monitorApi.triggerEvalSchedule(selectedSuiteId.value)
    const d = res.data || {}
    if (d.status === 'regressed') ElMessage.warning(`检测到回归退化：${d.summary}`)
    else ElMessage.success(`回归完成：${d.summary}`)
    await loadEvalData()
  } finally { triggeringSchedule.value = false }
}
const openTrace = async row => {
  try {
    const res = await monitorApi.trace(row.traceId)
    trace.value = res.data
    traceVisible.value = true
  } catch (_) { /* handled */ }
}

const openBudgetDialog = row => {
  budgetForm.value = {
    deptId: row.deptId,
    deptName: row.deptName,
    monthlyTokenLimit: Number(row.monthlyTokenLimit || 0),
    monthlyCostLimitCny: Number(row.monthlyCostLimitCny || 0)
  }
  budgetVisible.value = true
}
const saveBudget = async () => {
  savingBudget.value = true
  try {
    await monitorApi.saveDeptBudget(budgetForm.value.deptId, {
      monthlyTokenLimit: budgetForm.value.monthlyTokenLimit,
      monthlyCostLimitCny: budgetForm.value.monthlyCostLimitCny
    })
    ElMessage.success('部门预算已更新')
    budgetVisible.value = false
    await loadRoi()
  } finally { savingBudget.value = false }
}

const openSuiteDialog = suite => {
  if (suite) {
    suiteForm.value = {
      id: suite.id,
      name: suite.name,
      description: suite.description || '',
      cases: (suite.cases || []).map(c => ({
        id: c.id,
        category: c.category || '通用',
        question: c.question || '',
        expectedDoc: c.expectedDoc || '',
        keywordsText: (c.expectedKeywords || []).join(', '),
        expectRefusal: Boolean(c.expectRefusal)
      }))
    }
  } else {
    suiteForm.value = {
      id: '',
      name: '',
      description: '',
      cases: [{ category: '通用', question: '', expectedDoc: '', keywordsText: '', expectRefusal: false }]
    }
  }
  suiteVisible.value = true
}
const addSuiteCase = () => {
  suiteForm.value.cases.push({ category: '通用', question: '', expectedDoc: '', keywordsText: '', expectRefusal: false })
}
const saveSuite = async () => {
  if (!suiteForm.value.name.trim()) { ElMessage.warning('请填写题库名称'); return }
  const payload = {
    id: suiteForm.value.id || undefined,
    name: suiteForm.value.name.trim(),
    description: suiteForm.value.description,
    cases: suiteForm.value.cases.filter(c => c.question.trim()).map(c => ({
      id: c.id,
      category: c.category || '通用',
      question: c.question.trim(),
      expectedDoc: c.expectedDoc || '',
      expectedKeywords: String(c.keywordsText || '').split(/[,，;；\s]+/).map(s => s.trim()).filter(Boolean),
      expectRefusal: Boolean(c.expectRefusal)
    }))
  }
  if (!payload.cases.length) { ElMessage.warning('请至少填写一道有效评测问题'); return }
  savingSuite.value = true
  try {
    const res = await monitorApi.saveEvalSuite(payload)
    ElMessage.success('评测题库已保存')
    suiteVisible.value = false
    selectedSuiteId.value = res.data?.id || selectedSuiteId.value
    await loadEvalData()
  } finally { savingSuite.value = false }
}
const removeSuite = async suite => {
  try {
    await ElMessageBox.confirm(`确认删除评测题库「${suite.name}」及其历史评测记录？`, '删除确认', { type: 'warning' })
    await monitorApi.deleteEvalSuite(suite.id)
    selectedSuiteId.value = ''
    activeRun.value = null
    ElMessage.success('已删除评测题库')
    await loadEvalData()
  } catch (_) { /* cancelled */ }
}
const runEval = async () => {
  if (!selectedSuiteId.value) return
  runningEval.value = true
  try {
    const res = await monitorApi.runEvalSuite(selectedSuiteId.value, { mode: evalMode.value, topK: evalTopK.value })
    activeRun.value = res.data
    ElMessage.success(`评测完成：通过率 ${res.data?.passRate}% / 文档命中率 ${res.data?.hitRate}%`)
    await loadEvalData()
  } finally { runningEval.value = false }
}

onMounted(loadAll)
</script>

<style scoped>
.monitor-page { max-width: 1500px; margin: 0 auto; padding: 32px 40px 50px; color: var(--smartdoc-text,#102a43); }
.page-heading { display: flex; justify-content: space-between; align-items: flex-start; gap: 18px; margin-bottom: 14px; }.page-heading h1 { display: flex; align-items: center; gap: 11px; margin: 0; font-size: 28px; color: #102a43; }.page-heading h1 .el-icon { color: #3a546c; font-size: 29px; }.page-heading p { margin: 8px 0 0; color: #526a7e; font-size: 13px; }.heading-actions { display: flex; gap: 8px; align-items: center; }
.monitor-tabs :deep(.el-tabs__item) { font-size: 14px; background: transparent !important; padding: 0 18px !important; color: #3a546c; }
.monitor-tabs :deep(.el-tabs__item.is-active) { color: #0e74b8 !important; font-weight: 600; background: transparent !important; }
.monitor-tabs :deep(.el-tabs__active-bar) { background-color: #0e74b8 !important; height: 2.5px; }
.metric-grid { display: grid; grid-template-columns: repeat(5, 1fr); gap: 12px; margin: 6px 0 19px; }.metric-card { display: flex; align-items: center; gap: 12px; padding: 16px 15px; border: 1px solid #d5e8f2; border-radius: 13px; background: rgba(255, 255, 255, .68); }.metric-card.clickable { cursor: pointer; transition: .15s; }.metric-card.clickable:hover { border-color: #4d9fd1; background: #f6fbf7; }.metric-icon { width: 38px; height: 38px; flex: 0 0 38px; display: grid; place-items: center; border-radius: 11px; font-size: 18px; }.metric-icon.green { background: #e1f2fa; color: #526a7e; }.metric-icon.sage { background: #e7f0ee; color: #5f8480; }.metric-icon.sand { background: #f3ede0; color: #967f5a; }.metric-icon.lilac { background: #eee8f1; color: #7c6d90; }.metric-icon.rose { background: #f4e9e5; color: #9e6c5f; }.metric-card span,.metric-card small { display: block; color: #8299ab; font-size: 11px; }.metric-card strong { display: block; margin: 4px 0 2px; color: #1d3b55; font-size: 23px; }.metric-card strong em { font-style: normal; font-size: 11px; font-weight: 500; color: #8299ab; margin-left: 3px; }.metric-card strong.health { font-size: 20px; }.metric-card strong.health.UP { color: #0b5e96; }.metric-card strong.health.DOWN { color: #a76559; }
.monitor-layout { display: grid; grid-template-columns: minmax(0,1.55fr) minmax(280px,.8fr); gap: 16px; margin-bottom: 16px; }.monitor-layout.two { grid-template-columns: 1fr 1fr; }.panel { padding: 19px 20px; border: 1px solid #d5e8f2; border-radius: 15px; background: rgba(255, 255, 255, .72); }.panel-heading { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; margin-bottom: 14px; }.panel-heading h2 { margin: 0; color: #1d3b55; font-size: 15px; }.panel-heading p { margin: 4px 0 0; color: #8299ab; font-size: 11px; }.legend { display: flex; gap: 12px; font-size: 11px; }.legend .ok:before,.legend .fail:before { content: ''; display: inline-block; width: 7px; height: 7px; margin-right: 4px; border-radius: 2px; background: #8299ab; }.legend .fail:before { background: #d5a18c; }
.eval-toolbar { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }.eval-toolbar-right { display: flex; align-items: center; gap: 8px; margin-left: auto; flex-wrap: wrap; }
.suite-cases-head { display: flex; justify-content: space-between; align-items: center; margin: 12px 0 8px; color: #1d3b55; }.suite-case-card { padding: 10px 12px; margin-bottom: 8px; border: 1px solid #e1f2fa; border-radius: 10px; background: #f8faf7; }.suite-case-top { display: flex; align-items: center; gap: 12px; }
.empty-chart,.empty-small { display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 7px; min-height: 145px; color: #8299ab; font-size: 12px; text-align: center; }.empty-chart .el-icon { font-size: 31px; color: #9eb6c7; }.bar-chart { display: flex; align-items: flex-end; gap: 7px; height: 165px; padding-top: 12px; overflow-x: auto; }.bar-col { flex: 1; min-width: 22px; height: 100%; display: flex; flex-direction: column; align-items: center; gap: 7px; color: #8299ab; font-size: 10px; }.bar-stack { flex: 1; width: min(30px, 85%); display: flex; flex-direction: column; justify-content: flex-end; gap: 2px; }.bar-stack i { display: block; border-radius: 3px 3px 0 0; min-height: 0; }.fail-bar { background: #dca996; }.ok-bar { background: #8299ab; }
.route-row { display: flex; align-items: center; gap: 8px; margin-bottom: 10px; font-size: 12px; color: #3a546c; }.route-label { display: inline-flex; align-items: center; gap: 5px; width: 84px; }.route-label i { width: 6px; height: 6px; border-radius: 50%; background: #75a2a1; }.route-label i.local { background: #c48b74; }.route-track { flex: 1; height: 7px; border-radius: 9px; background: #e1f2fa; overflow: hidden; }.route-track b { display: block; height: 100%; border-radius: 9px; background: #84aaa7; }.route-track b.local { background: #c7907c; }.sensitivity-list { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 16px; padding-top: 13px; border-top: 1px solid #e1f2fa; }.sensitivity-list span { padding: 4px 7px; border-radius: 6px; background: #e9f5fc; color: #8299ab; font-size: 10px; }.sensitivity-list b { color: #3a546c; margin-left: 3px; }
.trace-question { color: #3a546c; font-size: 12px; }.route-tag { display: inline-block; padding: 3px 7px; border-radius: 5px; background: #e1f2fa; color: #5e8480; font-size: 11px; }.route-tag.local { background: #f4e9e2; color: #9a6d58; }.trace-status { display: inline-block; padding: 3px 7px; border-radius: 5px; background: #e1f2fa; color: #3a546c; font-size: 11px; }.trace-status.failed { background: #f6e9e4; color: #a06258; }
.trace-detail-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 14px; color: #8299ab; font-size: 12px; }.trace-detail-head ~ h3 { margin: 20px 0 8px; color: #3a546c; font-size: 14px; }.trace-text { padding: 12px 14px; border-radius: 10px; background: #f6f5ef; color: #3a546c; white-space: pre-wrap; overflow-wrap: anywhere; font-size: 12px; line-height: 1.75; }.trace-error { padding: 12px 14px; border-radius: 10px; background: #f8ebe5; color: #9b6255; white-space: pre-wrap; font-size: 12px; line-height: 1.75; }
@media(max-width:1100px){.metric-grid{grid-template-columns:repeat(3,1fr)}}@media(max-width:850px){.monitor-page{padding:22px 15px}.monitor-layout,.monitor-layout.two{grid-template-columns:1fr}.metric-grid{grid-template-columns:repeat(2,1fr)}.page-heading{flex-direction:column}.metric-card strong{font-size:19px}.eval-toolbar-right{margin-left:0}}
</style>

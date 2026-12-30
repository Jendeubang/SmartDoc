<template>
  <AppShell active="knowledge">
    <div class="kb-detail-page" v-loading="loading">
      <button type="button" class="back-link" @click="router.push('/knowledge')"><el-icon><ArrowLeft /></el-icon>返回知识库</button>
      <template v-if="kb">
        <header class="kb-detail-header">
          <div class="kb-title-block">
            <div class="kb-large-icon"><el-icon><FolderOpened /></el-icon></div>
            <div>
              <h1>{{ kb.name }}</h1>
              <p v-if="kb.description">{{ kb.description }}</p>
              <div class="kb-meta">
                <span class="meta-pill">{{ kb.kbType === 'faq' ? 'FAQ 问答专库' : '文档型知识库' }}</span>
                <span class="meta-pill">负责人：{{ kb.ownerName || '管理员' }}</span>
                <span v-if="kb.reviewerNames?.length" class="meta-pill">审核：{{ kb.reviewerNames.join('、') }}</span>
                <span v-if="kb.editorNames?.length" class="meta-pill">更新：{{ kb.editorNames.join('、') }}</span>
                <span v-if="kb.deleterNames?.length" class="meta-pill">删除：{{ kb.deleterNames.join('、') }}</span>
                <span class="meta-pill">{{ kb.permissionSummary || visibilityLabel(kb.visibility) }}</span>
                <span class="meta-pill" :class="kb.sensitivityLevel">{{ levelLabel(kb.sensitivityLevel) }}密级</span>
                <span class="meta-pill">{{ kb.reviewRequired ? '新文档需审核' : '默认自动发布' }}</span>
              </div>
            </div>
          </div>
          <div class="kb-header-actions">
            <el-button @click="askThisKb"><el-icon><ChatDotRound /></el-icon>向此知识库提问</el-button>
            <el-button @click="router.push({ path: '/governance', query: { kbId: kb.id } })"><el-icon><Stamp /></el-icon>文档治理</el-button>
            <el-button v-if="kb.canManage" @click="openRolesDialog"><el-icon><User /></el-icon>负责人与职责</el-button>
            <el-button v-if="kb.canManage" @click="openPermissions"><el-icon><UserFilled /></el-icon>部门与白名单授权</el-button>
            <el-button v-if="kb.canManage" @click="openSettings"><el-icon><Setting /></el-icon>设置</el-button>
            <el-button plain @click="urlImportVisible = true"><el-icon><Link /></el-icon>抓取网页</el-button>
            <el-button plain @click="textImportVisible = true"><el-icon><EditPen /></el-icon>在线新建</el-button>
            <el-button type="primary" :loading="uploading" @click="fileInputRef?.click()"><el-icon><Upload /></el-icon>上传文档</el-button>
            <input ref="fileInputRef" type="file" multiple class="hidden-input" accept=".pdf,.doc,.docx,.txt,.md,.ppt,.pptx,.xls,.xlsx,.jpg,.jpeg,.png,.gif,.webp" @change="onFilesSelected" />
          </div>
        </header>

        <el-alert v-if="kb.reindexRequired" type="warning" :closable="false" class="reindex-alert">
          <template #title>此知识库的密级在云端/本地路由之间发生了变化，请重建索引后再使用问答。</template>
          <el-button size="small" type="warning" plain :loading="reindexing" @click="reindexAll">重建全部索引</el-button>
        </el-alert>

        <section class="stats-strip">
          <div class="stat-box"><span>知识库文档</span><strong>{{ docs.length }}</strong><small>当前账号可访问</small></div>
          <div class="stat-box"><span>已建索引</span><strong>{{ indexedCount }}</strong><small>{{ stats.segmentCount || 0 }} 个分段</small></div>
          <div class="stat-box"><span>待审核</span><strong>{{ pendingCount }}</strong><small>草稿或审核中</small></div>
          <div class="stat-box"><span>可检索</span><strong>{{ retrievableCount }}</strong><small>已发布且在有效期</small></div>
        </section>

        <!-- Item 7: 上传 SHA-256 去重与实时异步解析流水线进度 -->
        <section v-if="uploadTasks.length" class="upload-pipeline-card">
          <div class="pipeline-head">
            <div>
              <strong>📤 文档入库流水线（SHA-256 去重 · 解析 · 父子分段索引）</strong>
              <small>自动拦截同库内容完全相同的重复文件，实时追踪每个处理阶段</small>
            </div>
            <el-button text size="small" :disabled="uploading" @click="uploadTasks = []">清空记录</el-button>
          </div>
          <div v-for="task in uploadTasks" :key="task.id" class="pipeline-item">
            <div class="pipeline-row">
              <div class="pipeline-name">
                <strong>{{ task.fileName }}</strong>
                <span v-if="task.hashShort" class="hash-badge">SHA-256: {{ task.hashShort }}</span>
              </div>
              <el-tag
                size="small"
                :type="task.status === 'success' ? 'success' : task.status === 'skipped' ? 'warning' : task.status === 'error' ? 'danger' : 'primary'"
              >
                {{ task.stage }}
              </el-tag>
            </div>
            <el-progress
              :percentage="task.percent"
              :status="task.status === 'success' ? 'success' : task.status === 'skipped' ? 'warning' : task.status === 'error' ? 'exception' : undefined"
              :stroke-width="6"
              style="margin:6px 0 4px"
            />
            <div class="pipeline-detail">{{ task.detail }}</div>
          </div>
        </section>

        <section class="doc-section">
          <el-tabs v-model="activeDetailTab">
            <el-tab-pane :label="`知识库文档 (${docs.length})`" name="docs">
              <div class="folder-docs-layout">
                <!-- 左侧：知识库文件夹目录树与独立权限 -->
                <aside class="folder-sidebar">
                  <div class="folder-sb-head">
                    <strong>目录 <span class="folder-total-hint">共 {{ docs.length }} 篇</span></strong>
                    <el-button
                      v-if="kb.canManage"
                      size="small"
                      type="primary"
                      plain
                      @click="openFolderDialog(null, activeFolderObj ? activeFolderObj.id : null)"
                    >＋ 新建</el-button>
                  </div>
                  <button
                    type="button"
                    class="folder-item"
                    :class="{ active: selectedFolderId === '__ALL__' }"
                    @click="selectedFolderId = '__ALL__'"
                  >
                    <span class="folder-item-left"><el-icon><Collection /></el-icon><span>全部文档</span></span>
                    <span class="folder-cnt">{{ docs.length }}</span>
                  </button>
                  <button
                    type="button"
                    class="folder-item"
                    :class="{ active: selectedFolderId === '__ROOT__' }"
                    @click="selectedFolderId = '__ROOT__'"
                  >
                    <span class="folder-item-left"><el-icon><Document /></el-icon><span>根目录（未分组）</span></span>
                    <span class="folder-cnt">{{ rootDocCount }}</span>
                  </button>

                  <div class="folder-tree-list">
                    <div
                      v-for="f in visibleTreeFolders"
                      :key="f.id"
                      class="folder-item"
                      :class="{ active: selectedFolderId === f.id }"
                      :style="{ paddingLeft: `${8 + f.depth * 16}px` }"
                      @click="selectedFolderId = f.id"
                    >
                      <span class="folder-item-left" :title="`${f.name} · 权限：${f.permissionSummary}`">
                        <button
                          v-if="f.hasChildren"
                          type="button"
                          class="tree-caret-btn"
                          @click.stop="toggleFolderExpand(f.id)"
                        >
                          <el-icon><ArrowRight v-if="collapsedFolderIds.has(f.id)" /><ArrowDown v-else /></el-icon>
                        </button>
                        <span v-else class="tree-caret-placeholder" />
                        <el-icon class="folder-tree-icon"><FolderOpened v-if="f.hasChildren && !collapsedFolderIds.has(f.id)" /><Folder v-else /></el-icon>
                        <span class="folder-name-text">{{ f.name }}</span>
                      </span>
                      <span class="folder-item-right">
                        <span
                          v-if="f.permissionMode !== 'INHERIT'"
                          class="folder-lock-tag"
                          :class="f.permissionMode"
                          :title="f.permissionSummary"
                        >{{ folderModeShort(f.permissionMode) }}</span>
                        <span v-if="f.approvalRequired" class="folder-lock-tag CUSTOM" title="上传与删除需审批（Owner与管理员豁免）">审</span>
                        <span class="folder-cnt">{{ f.documentCount || 0 }}</span>
                        <button
                          v-if="kb.canManage"
                          type="button"
                          class="folder-add-sub-btn"
                          title="在此文件夹下新建子文件夹"
                          @click.stop="openFolderDialog(null, f.id)"
                        >＋</button>
                        <el-dropdown v-if="kb.canManage" trigger="click" @command="cmd => handleFolderCmd(cmd, f)">
                          <button type="button" class="folder-more-btn" title="文件夹操作与权限" @click.stop><el-icon><MoreFilled /></el-icon></button>
                          <template #dropdown>
                            <el-dropdown-menu>
                              <el-dropdown-item command="sub">新建子文件夹</el-dropdown-item>
                              <el-dropdown-item command="perm">设置权限</el-dropdown-item>
                              <el-dropdown-item command="rename">重命名</el-dropdown-item>
                              <el-dropdown-item command="delete" divided>删除文件夹</el-dropdown-item>
                            </el-dropdown-menu>
                          </template>
                        </el-dropdown>
                      </span>
                    </div>
                  </div>
                </aside>

                <!-- 右侧：当前目录子文件夹与文档表格 -->
                <div class="folder-docs-main">
                  <div class="section-heading">
                    <div>
                      <div class="current-folder-title">
                        <h2>{{ currentFolderBreadcrumb }}</h2>
                        <span class="folder-summary-count">{{ visibleDocs.length }} 个文档 / {{ currentChildFolders.length }} 个子文件夹</span>
                        <el-tag v-if="activeFolderObj" size="small" :type="activeFolderObj.permissionMode === 'INHERIT' ? 'info' : activeFolderObj.permissionMode === 'ADMIN_ONLY' ? 'danger' : 'success'">
                          权限：{{ activeFolderObj.permissionSummary }}
                        </el-tag>
                      </div>
                    </div>
                    <div style="display:flex;gap:8px;align-items:center;flex-wrap:wrap;">
                      <el-button
                        v-if="kb.canManage"
                        size="small"
                        type="success"
                        plain
                        @click="openFolderDialog(null, activeFolderObj ? activeFolderObj.id : null)"
                      >＋ {{ activeFolderObj ? '新建子文件夹' : '新建文件夹' }}</el-button>
                      <el-button v-if="activeFolderObj && kb.canManage" size="small" type="primary" plain @click="openFolderPermDialog(activeFolderObj)">设置本文件夹权限</el-button>
                      <el-button text @click="loadAll"><el-icon><Refresh /></el-icon>刷新</el-button>
                    </div>
                  </div>

                  <!-- 当前目录下的子文件夹网格（支持逐级进入） -->
                  <div v-if="currentChildFolders.length" class="child-folders-strip">
                    <button
                      v-for="cf in currentChildFolders"
                      :key="cf.id"
                      type="button"
                      class="child-folder-chip"
                      @click="enterChildFolder(cf)"
                    >
                      <el-icon class="cf-icon"><Folder /></el-icon>
                      <span class="cf-name">{{ cf.name }}</span>
                      <span class="cf-meta">{{ cf.documentCount || 0 }} 篇</span>
                    </button>
                  </div>
                  <div v-if="!visibleDocs.length" class="doc-empty">
                    <el-icon><DocumentAdd /></el-icon><h3>当前目录还没有文档</h3>
                    <p>点击右上角“上传文档”或“在线新建”，把资料放进{{ activeFolderObj ? `「${activeFolderObj.name}」` : '这个知识库' }}。</p>
                  </div>
                  <el-table v-else :data="visibleDocs" row-key="id" class="doc-table">
                    <el-table-column label="文档" min-width="240">
                      <template #default="{ row }">
                        <button type="button" class="doc-title-link" @click="openDoc(row)">
                          <span class="doc-icon"><el-icon><Document /></el-icon></span>
                          <span>
                            <strong>{{ row.title || '未命名文档' }}</strong>
                            <small>
                              {{ row.docNo || '—' }} · {{ row.docVersion || 'A/0' }}
                              <span v-if="folderNameOf(row.folderId)" class="folder-pill"> · 📁 {{ folderNameOf(row.folderId) }}</span>
                              <span v-if="row.sourceUrl" class="source-url-pill" :title="row.sourceUrl"> · 🌐 网页抓取</span>
                            </small>
                          </span>
                        </button>
                      </template>
                    </el-table-column>
                    <el-table-column label="治理状态" width="100">
                      <template #default="{ row }"><span class="status-tag" :class="row.lifecycleStatus">{{ stateLabel(row.lifecycleStatus) }}</span></template>
                    </el-table-column>
                    <el-table-column label="可检索" width="80">
                      <template #default="{ row }"><span class="retrieval-dot" :class="{ on: row.retrievable }">{{ row.retrievable ? '是' : '否' }}</span></template>
                    </el-table-column>
                    <el-table-column label="索引" width="85">
                      <template #default="{ row }"><span class="retrieval-dot" :class="{ on: row.segments > 0 }">{{ row.segments > 0 ? `${row.segments} 段` : '未索引' }}</span></template>
                    </el-table-column>
                    <el-table-column label="更新时间" width="155">
                      <template #default="{ row }">{{ formatTime(row.updateTime) }}</template>
                    </el-table-column>
                    <el-table-column label="操作" width="335" fixed="right">
                      <template #default="{ row }">
                        <el-button text size="small" @click="openDoc(row)">查看</el-button>
                        <el-button v-if="kb.canManage && folders.length" text size="small" @click="openMoveDocDialog(row)">移目录</el-button>
                        <el-button text size="small" type="primary" @click="openChunkDrawer(row)">切片</el-button>
                        <el-button text size="small" type="warning" @click="openVersionDrawer(row)">版本</el-button>
                        <el-button text size="small" :loading="indexingId === row.id" @click="reindexDoc(row)">重建索引</el-button>
                      </template>
                    </el-table-column>
                  </el-table>
                </div>
              </div>
            </el-tab-pane>

            <!-- Item 4: 独立 FAQ 问答专库（标准问 + 相似问 + 负例问 + 批量导入 + 零幻觉直出） -->
            <el-tab-pane :label="`FAQ 专库 (${faqEntries.length})`" name="faq">
              <div class="section-heading">
                <div>
                  <h2>FAQ 标准问答</h2>
                </div>
                <div style="display:flex;gap:8px;">
                  <el-button v-if="kb.canManage" size="small" plain @click="faqImportVisible = true">批量导入</el-button>
                  <el-button v-if="kb.canManage" size="small" type="primary" @click="openFaqDialog(null)">＋ 新增 FAQ</el-button>
                </div>
              </div>
              <el-table :data="faqEntries" size="small" empty-text="暂无 FAQ 条目，点击「新增 FAQ」或「批量导入」">
                <el-table-column prop="standardQuestion" label="标准问题" min-width="200" />
                <el-table-column label="相似问" min-width="180">
                  <template #default="{ row }">
                    <el-tag v-for="(sq, i) in (row.similarQuestions || []).slice(0, 3)" :key="i" size="small" style="margin:2px">{{ sq }}</el-tag>
                    <span v-if="!(row.similarQuestions || []).length" class="muted-small">—</span>
                  </template>
                </el-table-column>
                <el-table-column label="负例防误触" min-width="160">
                  <template #default="{ row }">
                    <el-tag v-for="(nq, i) in (row.negativeQuestions || []).slice(0, 2)" :key="i" size="small" type="danger" style="margin:2px">{{ nq }}</el-tag>
                    <span v-if="!(row.negativeQuestions || []).length" class="muted-small">—</span>
                  </template>
                </el-table-column>
                <el-table-column prop="hitCount" label="直出命中" width="85" />
                <el-table-column label="直出开关" width="90">
                  <template #default="{ row }">
                    <el-tag :type="row.directHitEnabled ? 'success' : 'info'" size="small">{{ row.directHitEnabled ? '直出' : '关闭' }}</el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="操作" width="120" v-if="kb.canManage">
                  <template #default="{ row }">
                    <el-button link size="small" type="primary" @click="openFaqDialog(row)">编辑</el-button>
                    <el-button link size="small" type="danger" @click="removeFaqEntry(row)">删除</el-button>
                  </template>
                </el-table-column>
              </el-table>
            </el-tab-pane>

            <!-- Item 5: 检索命中测试台 (Hit Testing) -->
            <el-tab-pane label="🎯 命中测试台" name="hittest">
              <div class="section-heading">
                <div>
                  <h2>检索命中测试</h2>
                </div>
              </div>
              <div class="hit-bar">
                <el-input v-model="hitQuery" placeholder="输入测试问题，例如：年假怎么休？ 或 微服务架构有什么优点？" @keyup.enter="runHitTest" />
                <el-select v-model="hitTopK" style="width:110px">
                  <el-option :value="3" label="Top 3" />
                  <el-option :value="5" label="Top 5" />
                  <el-option :value="8" label="Top 8" />
                </el-select>
                <el-button type="primary" :loading="hitTesting" @click="runHitTest">开始召回测试</el-button>
              </div>

              <div v-if="hitResult" class="hit-result-wrap">
                <div class="hit-meta-strip">
                  <el-tag size="small" :type="hitResult.localOnly ? 'danger' : 'success'">{{ hitResult.routeMode }}</el-tag>
                  <span>耗时 <b>{{ hitResult.durationMs }} ms</b></span>
                  <span>命中 <b>{{ (hitResult.hits || []).length }}</b> 条</span>
                  <span v-if="hitResult.expandedKeywords?.length">扩展词：<el-tag v-for="(kw, i) in hitResult.expandedKeywords" :key="i" size="small" type="info" style="margin-right:4px">{{ kw }}</el-tag></span>
                </div>

                <el-alert
                  v-if="hitResult.faqDirectHit"
                  type="success"
                  :closable="false"
                  show-icon
                  style="margin-bottom:12px"
                  :title="`⚡ 触发 FAQ 零幻觉直出（置信度 ${Math.round((hitResult.faqDirectHit.score || 0) * 100)}%）：${hitResult.faqDirectHit.standardQuestion}`"
                  :description="hitResult.faqDirectHit.answer"
                />

                <div v-if="!(hitResult.hits || []).length" class="chunk-empty">未召回任何文档片段（请确认文档已发布且已重建索引）。</div>
                <div v-for="h in (hitResult.hits || [])" :key="`${h.rank}-${h.segmentId}`" class="chunk-card" style="margin-bottom:10px">
                  <div class="chunk-card-head">
                    <div class="chunk-head-left">
                      <span class="chunk-idx">Rank #{{ h.rank }}</span>
                      <strong class="chunk-title">《{{ h.title }}》</strong>
                      <el-tag v-if="h.parentTitle" size="small" type="info">{{ h.parentTitle }}</el-tag>
                      <el-tag v-if="h.parentExpanded" size="small" type="success">父子分段还原</el-tag>
                    </div>
                    <div class="chunk-head-right">
                      <el-tag size="small" type="warning">综合分 {{ Number(h.score || 0).toFixed(4) }}</el-tag>
                      <el-tag v-if="h.bm25Score != null" size="small">BM25 {{ Number(h.bm25Score).toFixed(4) }}</el-tag>
                      <el-tag v-if="h.vectorScore != null" size="small" type="success">向量 {{ Number(h.vectorScore).toFixed(4) }}</el-tag>
                    </div>
                  </div>
                  <div v-if="h.matchedChildSnippet" style="font-size:12px;color:#526a7e;margin-bottom:6px">
                    <b>精准命中子段：</b>{{ h.matchedChildSnippet }}
                  </div>
                  <pre class="chunk-content">{{ h.content }}</pre>
                </div>
              </div>
            </el-tab-pane>

            <!-- Item 12: 轻量级知识图谱（Lightweight GraphRAG，MySQL两表 + SVG 三栏语义交互可视化） -->
            <el-tab-pane :label="`知识图谱 (${graphData.entityCount || 0})`" name="graph">
              <div class="section-heading">
                <div>
                  <h2>知识图谱</h2>
                </div>
                <div style="display:flex;gap:8px;align-items:center;">
                  <el-input v-model="graphKeyword" size="small" placeholder="按实体名过滤" clearable style="width:160px" />
                  <el-button size="small" type="primary" :loading="buildingGraph" @click="buildKnowledgeGraph">抽取并构建图谱</el-button>
                </div>
              </div>

              <div class="graph-legend">
                <span><i class="dot dept"></i>部门 (DEPT)</span>
                <span><i class="dot policy"></i>制度/规范 (POLICY)</span>
                <span><i class="dot role"></i>角色 (ROLE)</span>
                <span><i class="dot system"></i>系统/平台 (SYSTEM)</span>
                <span><i class="dot concept"></i>核心主题 (CONCEPT)</span>
                <span style="margin-left:auto;color:#526a7e">共 <b>{{ graphData.entityCount || 0 }}</b> 个实体 · <b>{{ graphData.relationCount || 0 }}</b> 条关系</span>
              </div>
              <div class="graph-tip">悬停或点击任意节点可高亮关联网络，并联动筛选下方关系依据表。</div>

              <div v-if="!(graphData.nodes || []).length" class="chunk-empty">
                当前知识库尚未构建知识图谱，点击右上角「抽取并构建图谱」即可自动从全部文档中提取实体与关系网络。
              </div>

              <template v-else>
                <div class="graph-canvas-wrap">
                  <svg class="graph-svg" :viewBox="`0 0 960 ${graphLayout.height}`" :style="{ height: `${graphLayout.height}px` }" role="img" aria-label="知识图谱可视化">
                    <text x="160" y="28" class="col-header">制度与规范</text>
                    <text x="480" y="28" class="col-header">部门与角色</text>
                    <text x="800" y="28" class="col-header">核心主题与系统</text>

                    <g v-for="e in graphLayout.edges" :key="e.id" :style="{ opacity: edgeOpacity(e) }">
                      <path
                        :d="e.path"
                        fill="none"
                        :stroke="isEdgeHighlighted(e) ? '#0e74b8' : '#c0d8e8'"
                        :stroke-width="isEdgeHighlighted(e) ? 2.2 : 1.25"
                        stroke-linecap="round"
                      />
                    </g>

                    <g
                      v-for="n in graphLayout.nodes"
                      :key="n.name"
                      class="graph-node"
                      :class="{ selected: activeGraphNode === n.name }"
                      :style="{ opacity: nodeOpacity(n) }"
                      @mouseenter="hoveredGraphNode = n.name"
                      @mouseleave="hoveredGraphNode = ''"
                      @click="selectedGraphNode = selectedGraphNode === n.name ? '' : n.name"
                    >
                      <title>{{ n.name }} ({{ n.entityType }})</title>
                      <rect
                        :x="n.x - n.w / 2"
                        :y="n.y - 16"
                        :width="n.w"
                        height="32"
                        rx="16"
                        :fill="activeGraphNode === n.name ? '#edf7fc' : '#ffffff'"
                        :stroke="activeGraphNode === n.name ? '#0e74b8' : nodeColor(n.entityType)"
                        :stroke-width="activeGraphNode === n.name ? 2.2 : 1.4"
                      />
                      <circle :cx="n.x - n.w / 2 + 15" :cy="n.y" r="4.8" :fill="nodeColor(n.entityType)" />
                      <text :x="n.x + 6" :y="n.y + 4" class="node-label">{{ n.shortName }}</text>
                    </g>

                    <g v-for="e in graphLayout.activeEdges" :key="`lbl-${e.id}`" pointer-events="none">
                      <rect
                        :x="e.mx - 28"
                        :y="e.my - 10"
                        width="56"
                        height="20"
                        rx="10"
                        fill="#ffffff"
                        stroke="#0e74b8"
                        stroke-width="1"
                      />
                      <text :x="e.mx" :y="e.my + 4" class="edge-label active">{{ e.relation }}</text>
                    </g>
                  </svg>
                </div>

                <div v-if="selectedGraphNode" class="selected-node-bar">
                  <span>当前聚焦实体：<b>{{ selectedGraphNode }}</b></span>
                  <el-button link size="small" @click="selectedGraphNode = ''">清除聚焦</el-button>
                </div>

                <el-table :data="filteredGraphEdges" size="small" max-height="260" style="margin-top:12px">
                  <el-table-column prop="source" label="源实体" width="180" show-overflow-tooltip />
                  <el-table-column label="关系" width="105">
                    <template #default="{ row }"><el-tag size="small" type="success">{{ row.relation }}</el-tag></template>
                  </el-table-column>
                  <el-table-column prop="target" label="目标实体" width="160" show-overflow-tooltip />
                  <el-table-column prop="evidence" label="原文依据摘录" min-width="260" show-overflow-tooltip />
                </el-table>
              </template>
            </el-tab-pane>
          </el-tabs>
        </section>
      </template>
    </div>

    <el-dialog v-model="settingsVisible" title="知识库设置" width="540px" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="名称" required><el-input v-model="settingsForm.name" maxlength="128" /></el-form-item>
        <el-form-item label="简介"><el-input v-model="settingsForm.description" type="textarea" :rows="3" maxlength="500" /></el-form-item>
        <div class="settings-grid">
          <el-form-item label="可见范围"><el-select v-model="settingsForm.visibility" style="width:100%"><el-option label="仅自己可见" value="PRIVATE" /><el-option label="指定部门/白名单可见" value="DEPARTMENT" /><el-option label="所有登录用户可见" value="ORGANIZATION" /></el-select></el-form-item>
          <el-form-item label="密级"><el-select v-model="settingsForm.sensitivityLevel" style="width:100%"><el-option label="公开" value="PUBLIC" /><el-option label="内部" value="INTERNAL" /><el-option label="敏感（仅本地）" value="SENSITIVE" /><el-option label="机密（仅本地）" value="RESTRICTED" /></el-select></el-form-item>
        </div>
        <div class="setting-switch"><div><strong>新文档需要审核后发布</strong><small>开启：新文档进入草稿；关闭：自动发布。</small></div><el-switch v-model="settingsForm.reviewRequired" /></div>
        <el-alert v-if="settingsForm.sensitivityLevel !== kb?.sensitivityLevel" type="warning" :closable="false" title="修改密级后可能需要重新索引，尤其是云端/本地路由之间的切换。" />
      </el-form>
      <template #footer><el-button @click="settingsVisible = false">取消</el-button><el-button type="primary" :loading="savingSettings" @click="saveSettings">保存</el-button></template>
    </el-dialog>

    <!-- 知识库负责人（Owner）与管理 / 审核 / 更新 / 删除职责分工弹窗 -->
    <el-dialog v-model="rolesVisible" title="设置知识库负责人（Owner）与职责分工" width="580px" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="知识库负责人（Owner · 拥有本库最高权限，含管理/审核/更新/删除）">
          <el-select v-model="rolesForm.ownerUserId" filterable placeholder="选择知识库负责人" style="width:100%">
            <el-option v-for="u in enterpriseUsers" :key="u.id" :label="`${u.nickname || u.username}${u.deptName ? ' · ' + u.deptName : ''}`" :value="Number(u.id)" />
          </el-select>
        </el-form-item>
        <el-form-item label="谁负责管理（修改知识库设置、维护目录树、分配访问授权）">
          <el-select v-model="rolesForm.managerUserIds" multiple filterable placeholder="选择管理负责人（留空则仅 Owner 与系统管理员）" style="width:100%">
            <el-option v-for="u in enterpriseUsers" :key="u.id" :label="`${u.nickname || u.username}${u.deptName ? ' · ' + u.deptName : ''}`" :value="Number(u.id)" />
          </el-select>
        </el-form-item>
        <el-form-item label="谁负责审核（审核通过发布、驳回、停用与归档治理）">
          <el-select v-model="rolesForm.reviewerUserIds" multiple filterable placeholder="选择文档审核人（留空则由 Owner 与系统管理员审核）" style="width:100%">
            <el-option v-for="u in enterpriseUsers" :key="u.id" :label="`${u.nickname || u.username}${u.deptName ? ' · ' + u.deptName : ''}`" :value="Number(u.id)" />
          </el-select>
        </el-form-item>
        <el-form-item label="谁负责更新（上传新文档、编辑正文、更新版本与回滚）">
          <el-select v-model="rolesForm.editorUserIds" multiple filterable placeholder="选择内容更新维护人" style="width:100%">
            <el-option v-for="u in enterpriseUsers" :key="u.id" :label="`${u.nickname || u.username}${u.deptName ? ' · ' + u.deptName : ''}`" :value="Number(u.id)" />
          </el-select>
        </el-form-item>
        <el-form-item label="谁负责删除（删除库内文档或删除本知识库）">
          <el-select v-model="rolesForm.deleterUserIds" multiple filterable placeholder="选择删除权限人（留空默认仅 Owner 与系统管理员可删除）" style="width:100%">
            <el-option v-for="u in enterpriseUsers" :key="u.id" :label="`${u.nickname || u.username}${u.deptName ? ' · ' + u.deptName : ''}`" :value="Number(u.id)" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="rolesVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingRoles" @click="saveRoles">保存职责设置</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="permVisible" title="部门与白名单授权管理" width="640px" destroy-on-close>
      <div style="display:flex;gap:8px;margin-bottom:14px;flex-wrap:wrap;">
        <el-select v-model="permForm.subjectType" style="width:120px" @change="permForm.subjectId = ''">
          <el-option label="按部门" value="DEPT" />
          <el-option label="个人白名单" value="USER" />
        </el-select>
        <el-select v-if="permForm.subjectType === 'DEPT'" v-model="permForm.subjectId" filterable placeholder="选择部门" style="flex:1;min-width:180px">
          <el-option v-for="d in departments" :key="d.id" :label="d.name" :value="d.id" />
        </el-select>
        <el-select v-else v-model="permForm.subjectId" filterable placeholder="选择成员" style="flex:1;min-width:180px">
          <el-option v-for="u in enterpriseUsers" :key="u.id" :label="`${u.nickname || u.username} (${u.deptName || '未分配部门'})`" :value="String(u.id)" />
        </el-select>
        <el-select v-model="permForm.role" style="width:110px">
          <el-option label="只读检索" value="viewer" />
          <el-option label="编辑维护" value="editor" />
          <el-option label="库管理员" value="admin" />
        </el-select>
        <el-button type="primary" :loading="savingPerm" @click="addPermission">添加授权</el-button>
      </div>
      <el-table :data="permissions" size="small" empty-text="暂未配置部门或个人白名单授权">
        <el-table-column label="类型" width="100"><template #default="{ row }">{{ row.subjectType === 'DEPT' ? '部门' : '个人' }}</template></el-table-column>
        <el-table-column label="授权主体" prop="subjectName" min-width="180" />
        <el-table-column label="角色" width="100"><template #default="{ row }">{{ row.role }}</template></el-table-column>
        <el-table-column label="操作" width="80"><template #default="{ row }"><el-button text type="danger" size="small" @click="removePermission(row)">移除</el-button></template></el-table-column>
      </el-table>
    </el-dialog>

    <!-- P1: 文档切片可视化与手工修剪抽屉 -->
    <el-drawer v-model="chunkDrawerVisible" :title="`文档切片可视化与修剪 · ${activeChunkDoc?.title || ''}`" size="700px" destroy-on-close>
      <div class="chunk-drawer-body" v-loading="loadingChunks">
        <div class="chunk-summary-bar">
          <div class="chunk-stats">
            <span>共 <b>{{ chunks.length }}</b> 个切片</span>
            <span>约 <b>{{ totalChunkTokens }}</b> Tokens</span>
            <el-tag size="small" type="success">支持父子分段 & 手工修剪</el-tag>
          </div>
          <div class="chunk-actions">
            <el-button size="small" plain :loading="indexingId === activeChunkDoc?.id" @click="reindexWithParentChild">按父子分段重建</el-button>
            <el-button size="small" type="primary" @click="showFaqForm = !showFaqForm">＋ 补充 FAQ 切片</el-button>
          </div>
        </div>

        <div v-if="showFaqForm" class="faq-add-box">
          <div class="faq-box-title">手工补充标准 FAQ 切片（即时写入 BM25 & 向量检索，无需重建整篇文档）</div>
          <el-input v-model="faqForm.question" placeholder="标准问题，例如：新员工年假怎么计算？" style="margin-bottom:8px" />
          <el-input v-model="faqForm.answer" type="textarea" :rows="3" placeholder="标准答案口径" style="margin-bottom:8px" />
          <div style="display:flex;justify-content:flex-end;gap:8px">
            <el-button size="small" @click="showFaqForm = false">取消</el-button>
            <el-button size="small" type="primary" :loading="savingFaq" @click="submitFaqChunk">写入索引</el-button>
          </div>
        </div>

        <div v-if="!loadingChunks && !chunks.length" class="chunk-empty">
          该文档尚未切分索引，可点击上方「按父子分段重建」立即生成父子分段切片。
        </div>

        <div v-for="(seg, idx) in chunks" :key="seg.segmentId" class="chunk-card">
          <div class="chunk-card-head">
            <div class="chunk-head-left">
              <span class="chunk-idx">#{{ idx + 1 }}</span>
              <strong class="chunk-title">{{ seg.parentTitle || seg.title || `分段 ${idx + 1}` }}</strong>
              <el-tag v-if="seg.sourceType === 'manual_faq'" size="small" type="warning">手工 FAQ</el-tag>
              <el-tag v-else-if="seg.sourceType === 'edited'" size="small" type="info">已修剪</el-tag>
              <el-tag v-else-if="seg.parentId" size="small" type="success">父子分段</el-tag>
            </div>
            <div class="chunk-head-right">
              <span class="chunk-len">{{ seg.charCount || (seg.content || '').length }} 字 · ~{{ seg.estimatedTokens || 1 }} tok</span>
              <el-button v-if="kb?.canManage && editingChunkId !== seg.segmentId" link size="small" type="primary" @click="startEditChunk(seg)">编辑</el-button>
              <el-button v-if="kb?.canManage" link size="small" type="danger" @click="removeChunk(seg)">删除</el-button>
            </div>
          </div>

          <div v-if="editingChunkId === seg.segmentId" class="chunk-edit-area">
            <el-input v-model="chunkEditForm.title" size="small" placeholder="分段标题" style="margin-bottom:6px" />
            <el-input v-model="chunkEditForm.content" type="textarea" :rows="4" />
            <div style="display:flex;justify-content:flex-end;gap:8px;margin-top:8px">
              <el-button size="small" @click="editingChunkId = ''">取消</el-button>
              <el-button size="small" type="primary" :loading="savingChunk" @click="saveChunkEdit(seg)">保存修剪</el-button>
            </div>
          </div>
          <pre v-else class="chunk-content">{{ seg.content }}</pre>
        </div>
      </div>
    </el-drawer>

    <!-- Item 4: 新增/编辑 FAQ 对话框 -->
    <el-dialog v-model="faqDialogVisible" :title="editingFaqId ? '编辑 FAQ 条目' : '新增 FAQ 条目'" width="560px" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="标准问题" required>
          <el-input v-model="faqEntryForm.standardQuestion" placeholder="例如：新员工年假怎么申请？" />
        </el-form-item>
        <el-form-item label="相似问（每行一条，扩大同义问法命中）">
          <el-input v-model="faqEntryForm.similarText" type="textarea" :rows="3" placeholder="怎么请年假&#10;年假在哪提交申请" />
        </el-form-item>
        <el-form-item label="负例问（每行一条，防止把相近但不同的问题误匹配到本条）">
          <el-input v-model="faqEntryForm.negativeText" type="textarea" :rows="2" placeholder="病假怎么申请&#10;婚假怎么请" />
        </el-form-item>
        <el-form-item label="标准答案" required>
          <el-input v-model="faqEntryForm.answer" type="textarea" :rows="4" placeholder="填写权威标准口径" />
        </el-form-item>
        <el-form-item label="高置信零幻觉直出（命中后不经大模型改写，0 Token 直接返回）">
          <el-switch v-model="faqEntryForm.directHitEnabled" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="faqDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingFaqEntry" @click="saveFaqEntry">保存</el-button>
      </template>
    </el-dialog>

    <!-- Item 4: FAQ 批量导入对话框 -->
    <el-dialog v-model="faqImportVisible" title="批量导入 FAQ（JSON 数组或 CSV：问题,答案）" width="560px" destroy-on-close>
      <el-input
        v-model="faqImportText"
        type="textarea"
        :rows="8"
        placeholder='支持每行 "问题,答案" 或 JSON 数组，例如：&#10;年假怎么申请,提前3天在企微OA提交&#10;差旅住宿标准,一线城市600元/晚'
      />
      <template #footer>
        <el-button @click="faqImportVisible = false">取消</el-button>
        <el-button type="primary" :loading="importingFaq" @click="submitFaqImport">开始导入</el-button>
      </template>
    </el-dialog>

    <!-- Item 6: 网页 URL 一键抓取入库对话框 -->
    <el-dialog v-model="urlImportVisible" title="网页 URL 一键抓取入库" width="540px" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="公网网页地址（支持 http/https，内置 SSRF 内网地址防护）" required>
          <el-input v-model="urlImportForm.url" placeholder="https://example.com/article" />
        </el-form-item>
        <el-form-item label="自定义文档标题（留空则自动提取网页 title）">
          <el-input v-model="urlImportForm.title" placeholder="可选，留空自动提取" maxlength="120" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="urlImportVisible = false">取消</el-button>
        <el-button type="primary" :loading="importingUrl" @click="submitUrlImport">抓取并自动索引</el-button>
      </template>
    </el-dialog>

    <!-- Item 6: 在线新建纯文本 / Markdown 文档对话框 -->
    <el-dialog v-model="textImportVisible" title="在线新建纯文本 / Markdown 文档" width="640px" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="文档标题" required>
          <el-input v-model="textImportForm.title" placeholder="例如：2026 差旅报销补充规定" maxlength="120" />
        </el-form-item>
        <el-form-item label="正文内容（支持 Markdown 标题结构，将自动按父子分段建索引）" required>
          <el-input v-model="textImportForm.content" type="textarea" :rows="10" placeholder="# 一、适用范围&#10;本规定适用于公司全体在职员工..." />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="textImportVisible = false">取消</el-button>
        <el-button type="primary" :loading="importingText" @click="submitTextImport">创建并自动索引</el-button>
      </template>
    </el-dialog>

    <!-- Item 8: 受控文档版本对比（Diff）与一键回滚抽屉 -->
    <el-drawer v-model="versionDrawerVisible" :title="`版本历史对比与一键回滚 · ${activeVersionDoc?.title || ''}`" size="780px" destroy-on-close>
      <div class="version-drawer-body" v-loading="loadingVersions">
        <div v-if="docVersions.length >= 2" class="diff-controls">
          <div class="diff-pickers">
            <span>基准版本</span>
            <el-select v-model="diffFromVer" size="small" style="width:140px" @change="loadVersionDiff">
              <el-option v-for="v in docVersions" :key="v.versionNumber" :label="`v${v.versionNumber} · ${v.changeLog || '快照'}`" :value="v.versionNumber" />
            </el-select>
            <span>对比目标</span>
            <el-select v-model="diffToVer" size="small" style="width:140px" @change="loadVersionDiff">
              <el-option v-for="v in docVersions" :key="v.versionNumber" :label="`v${v.versionNumber} · ${v.changeLog || '快照'}`" :value="v.versionNumber" />
            </el-select>
            <el-button size="small" type="primary" plain :loading="loadingDiff" @click="loadVersionDiff">对比差异</el-button>
          </div>
          <div v-if="versionDiffData" class="diff-summary">
            <el-tag size="small" type="success">+{{ versionDiffData.addedLines }} 行新增</el-tag>
            <el-tag size="small" type="danger">-{{ versionDiffData.removedLines }} 行删除</el-tag>
          </div>
        </div>

        <div v-if="versionDiffData" class="diff-viewer" v-loading="loadingDiff">
          <div v-for="(line, idx) in (versionDiffData.changes || [])" :key="idx" class="diff-line" :class="line.type">
            <span class="diff-ln">{{ line.oldLine ?? '' }}</span>
            <span class="diff-ln">{{ line.newLine ?? '' }}</span>
            <span class="diff-prefix">{{ line.type === 'added' ? '+' : line.type === 'removed' ? '-' : ' ' }}</span>
            <span class="diff-text">{{ line.content }}</span>
          </div>
        </div>
        <div v-else-if="!loadingVersions && docVersions.length < 2" class="chunk-empty" style="padding:18px 0">
          当前文档仅有 {{ docVersions.length }} 个历史版本，编辑更新后即可进行逐行 Diff 对比。
        </div>

        <div class="version-list-title">历史快照列表（点击「回滚并重建索引」将写入新版本并立即同步 RAG 向量/BM25 索引）</div>
        <el-table :data="docVersions" size="small" empty-text="暂无历史版本快照">
          <el-table-column label="版本号" width="85">
            <template #default="{ row }"><el-tag size="small" :type="row.versionNumber === activeVersionDoc?.version ? 'success' : 'info'">v{{ row.versionNumber }}</el-tag></template>
          </el-table-column>
          <el-table-column prop="title" label="标题快照" min-width="160" />
          <el-table-column prop="changeLog" label="变更说明" min-width="150">
            <template #default="{ row }">{{ row.changeLog || '版本快照' }}</template>
          </el-table-column>
          <el-table-column label="时间" width="155">
            <template #default="{ row }">{{ formatTime(row.createTime) }}</template>
          </el-table-column>
          <el-table-column label="操作" width="145" fixed="right">
            <template #default="{ row }">
              <el-button
                size="small"
                type="warning"
                plain
                :loading="rollingBackVer === row.versionNumber"
                @click="rollbackToVersion(row)"
              >回滚并重建索引</el-button>
            </template>
          </el-table-column>
        </el-table>
      </div>
    </el-drawer>

    <!-- 新建 / 重命名文件夹弹窗 -->
    <el-dialog v-model="folderDialogVisible" :title="folderForm.id ? '重命名文件夹' : '新建文件夹'" width="440px" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="文件夹名称" required>
          <el-input v-model="folderForm.name" maxlength="128" placeholder="例如：考勤制度、薪酬方案、研发规范" @keyup.enter="saveFolder" />
        </el-form-item>
        <el-form-item v-if="!folderForm.id" label="上级文件夹（可选）">
          <el-select v-model="folderForm.parentId" clearable placeholder="放在根目录" style="width:100%">
            <el-option v-for="f in flattenedFolders" :key="f.id" :label="`${'　'.repeat(f.depth)}${f.name}`" :value="f.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="文件夹审批控制">
          <div style="display:flex;justify-content:space-between;align-items:center;width:100%;gap:12px;">
            <span style="font-size:12px;color:#526a7e;">开启后，普通成员在此上传或删除文档须经审批（Owner 与管理员自动豁免）</span>
            <el-switch v-model="folderForm.approvalRequired" />
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="folderDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingFolder" @click="saveFolder">确定</el-button>
      </template>
    </el-dialog>

    <!-- 文件夹独立权限弹窗（企微部门 / 指定成员） -->
    <el-dialog v-model="folderPermVisible" :title="`文件夹权限设置：${activePermFolder?.name || ''}`" width="540px" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="本文件夹访问权限">
          <el-radio-group v-model="folderPermForm.permissionMode" style="width:100%">
            <el-radio-button label="INHERIT">继承知识库</el-radio-button>
            <el-radio-button label="ALL">全员可见</el-radio-button>
            <el-radio-button label="CUSTOM">指定部门/成员</el-radio-button>
            <el-radio-button label="ADMIN_ONLY">仅管理员</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <div v-if="folderPermForm.permissionMode === 'CUSTOM'" class="dept-perm-box">
          <el-form-item label="允许访问的企微部门">
            <el-select v-model="folderPermForm.deptIds" multiple filterable placeholder="勾选部门（如总裁办、生产部）" style="width:100%">
              <el-option v-for="d in departments" :key="d.id" :label="`${d.name}（${d.memberCount || 0}人）`" :value="d.id" />
            </el-select>
          </el-form-item>
          <el-form-item label="允许访问的指定成员（可选）">
            <el-select v-model="folderPermForm.userIds" multiple filterable placeholder="选择指定员工" style="width:100%">
              <el-option v-for="u in enterpriseUsers" :key="u.id" :label="`${u.nickname || u.username}${u.deptName ? ' · ' + u.deptName : ''}`" :value="String(u.id)" />
            </el-select>
          </el-form-item>
          <el-form-item label="授权角色">
            <el-radio-group v-model="folderPermForm.role" size="small">
              <el-radio-button label="viewer">只读查看 & AI 问答</el-radio-button>
              <el-radio-button label="editor">可编辑</el-radio-button>
            </el-radio-group>
          </el-form-item>
        </div>
        <el-alert type="info" :closable="false" title="未获得本文件夹权限的员工，既看不到该文件夹与文档，提问时 AI 也不会检索或引用其中内容。" />
      </el-form>
      <template #footer>
        <el-button @click="folderPermVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingFolderPerm" @click="saveFolderPermissions">保存权限</el-button>
      </template>
    </el-dialog>

    <!-- 移动文档到文件夹弹窗 -->
    <el-dialog v-model="moveDocVisible" :title="`移动文档目录：${movingDoc?.title || ''}`" width="420px" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="目标文件夹">
          <el-select v-model="moveTargetFolderId" clearable placeholder="根目录（未分组）" style="width:100%">
            <el-option label="根目录（未分组）" value="" />
            <el-option v-for="f in flattenedFolders" :key="f.id" :label="`${'　'.repeat(f.depth)}${f.name}（${f.permissionSummary}）`" :value="f.id" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="moveDocVisible = false">取消</el-button>
        <el-button type="primary" :loading="movingDocLoading" @click="confirmMoveDoc">确定移动</el-button>
      </template>
    </el-dialog>
  </AppShell>
</template>

<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import AppShell from '../../components/layout/AppShell.vue'
import { deptApi, hybridApi, kbApi, kbFolderApi } from '../../api/knowledge'
import { faqApi, graphApi } from '../../api/wecom'
import { docApi } from '../../api/document'
import { fileApi } from '../../api/file'
import { aiApi } from '../../api/ai'
import { computeFileSha256 } from '../../utils/fileHash'

const route = useRoute()
const router = useRouter()
const kb = ref(null)
const docs = ref([])
const folders = ref([])
const selectedFolderId = ref('__ALL__')
const folderDialogVisible = ref(false)
const savingFolder = ref(false)
const folderForm = ref({ id: '', name: '', parentId: '', approvalRequired: false })
const folderPermVisible = ref(false)
const savingFolderPerm = ref(false)
const activePermFolder = ref(null)
const folderPermForm = ref({ permissionMode: 'INHERIT', deptIds: [], userIds: [], role: 'viewer' })
const moveDocVisible = ref(false)
const movingDoc = ref(null)
const moveTargetFolderId = ref('')
const movingDocLoading = ref(false)
const stats = ref({ documentCount: 0, segmentCount: 0 })
const loading = ref(false)
const uploading = ref(false)
const reindexing = ref(false)
const indexingId = ref('')
const fileInputRef = ref(null)
const settingsVisible = ref(false)
const savingSettings = ref(false)
const settingsForm = ref({ name: '', description: '', visibility: 'PRIVATE', sensitivityLevel: 'INTERNAL', reviewRequired: false })
const permVisible = ref(false)
const savingPerm = ref(false)
const permissions = ref([])
const departments = ref([])
const enterpriseUsers = ref([])
const permForm = ref({ subjectType: 'DEPT', subjectId: '', role: 'viewer' })
const chunkDrawerVisible = ref(false)
const activeChunkDoc = ref(null)
const chunks = ref([])
const loadingChunks = ref(false)
const showFaqForm = ref(false)
const savingFaq = ref(false)
const faqForm = ref({ question: '', answer: '' })
const editingChunkId = ref('')
const savingChunk = ref(false)
const chunkEditForm = ref({ title: '', content: '' })
const totalChunkTokens = computed(() => chunks.value.reduce((acc, s) => acc + (Number(s.estimatedTokens) || Math.max(1, Math.ceil((s.content || '').length / 2))), 0))
const activeDetailTab = ref('docs')
const faqEntries = ref([])
const faqDialogVisible = ref(false)
const editingFaqId = ref('')
const savingFaqEntry = ref(false)
const faqEntryForm = ref({ standardQuestion: '', similarText: '', negativeText: '', answer: '', directHitEnabled: true })
const faqImportVisible = ref(false)
const faqImportText = ref('')
const importingFaq = ref(false)
const hitQuery = ref('')
const hitTopK = ref(5)
const hitTesting = ref(false)
const hitResult = ref(null)
const urlImportVisible = ref(false)
const importingUrl = ref(false)
const urlImportForm = ref({ url: '', title: '' })
const textImportVisible = ref(false)
const importingText = ref(false)
const textImportForm = ref({ title: '', content: '' })
const uploadTasks = ref([])
const versionDrawerVisible = ref(false)
const activeVersionDoc = ref(null)
const docVersions = ref([])
const loadingVersions = ref(false)
const diffFromVer = ref(null)
const diffToVer = ref(null)
const loadingDiff = ref(false)
const versionDiffData = ref(null)
const rollingBackVer = ref(null)
const graphData = ref({ entityCount: 0, relationCount: 0, nodes: [], edges: [] })
const buildingGraph = ref(false)
const graphKeyword = ref('')
const selectedGraphNode = ref('')
const hoveredGraphNode = ref('')
const activeGraphNode = computed(() => selectedGraphNode.value || hoveredGraphNode.value)

const nodeColor = type => ({
  DEPT: '#0e74b8',
  POLICY: '#8879a4',
  ROLE: '#c88b4b',
  SYSTEM: '#06b6d4',
  CONCEPT: '#526a7e'
}[type] || '#526a7e')

const estimatePillWidth = text => {
  const len = [...(text || '')].reduce((s, ch) => s + (ch.charCodeAt(0) > 127 ? 12.2 : 7.4), 0)
  return Math.max(92, Math.min(220, Math.round(len + 36)))
}

const graphLayout = computed(() => {
  const kw = graphKeyword.value.trim().toLowerCase()
  const rawNodes = (graphData.value.nodes || [])
    .filter(n => !kw || (n.name || '').toLowerCase().includes(kw))
    .slice(0, 36)

  const colPolicy = rawNodes.filter(n => n.entityType === 'POLICY')
  const colActors = rawNodes.filter(n => n.entityType === 'DEPT' || n.entityType === 'ROLE')
  const colTopics = rawNodes.filter(n => !['POLICY', 'DEPT', 'ROLE'].includes(n.entityType))
  const cols = [
    { x: 160, items: colPolicy },
    { x: 480, items: colActors },
    { x: 800, items: colTopics }
  ]
  const maxRows = Math.max(1, colPolicy.length, colActors.length, colTopics.length)
  const height = Math.max(380, maxRows * 50 + 76)
  const topY = 62
  const usableH = height - topY - 26

  const placed = []
  const posMap = new Map()
  cols.forEach((col, colIdx) => {
    const count = col.items.length
    col.items.forEach((n, idx) => {
      const y = count === 1
        ? Math.round(topY + usableH / 2)
        : Math.round(topY + (idx * usableH) / (count - 1))
      const rawName = n.name || ''
      const shortName = rawName.length > 13 ? `${rawName.slice(0, 12)}…` : rawName
      const w = estimatePillWidth(shortName)
      const item = { ...n, col: colIdx, x: col.x, y, w, shortName }
      placed.push(item)
      posMap.set(n.name, item)
    })
  })

  const edges = (graphData.value.edges || [])
    .filter(e => posMap.has(e.source) && posMap.has(e.target))
    .slice(0, 90)
    .map(e => {
      const a = posMap.get(e.source)
      const b = posMap.get(e.target)
      let x1 = a.x, y1 = a.y, x2 = b.x, y2 = b.y, path = '', mx = 0, my = 0
      if (a.col < b.col) {
        x1 = a.x + a.w / 2
        x2 = b.x - b.w / 2
        const dx = Math.max(48, (x2 - x1) * 0.45)
        path = `M ${x1} ${y1} C ${x1 + dx} ${y1}, ${x2 - dx} ${y2}, ${x2} ${y2}`
        mx = Math.round((x1 + x2) / 2)
        my = Math.round((y1 + y2) / 2)
      } else if (a.col > b.col) {
        x1 = a.x - a.w / 2
        x2 = b.x + b.w / 2
        const dx = Math.max(48, (x1 - x2) * 0.45)
        path = `M ${x1} ${y1} C ${x1 - dx} ${y1}, ${x2 + dx} ${y2}, ${x2} ${y2}`
        mx = Math.round((x1 + x2) / 2)
        my = Math.round((y1 + y2) / 2)
      } else {
        const side = a.col === 2 ? -1 : 1
        x1 = a.x + side * (a.w / 2)
        x2 = b.x + side * (b.w / 2)
        const bend = side * 46
        path = `M ${x1} ${y1} C ${x1 + bend} ${y1}, ${x2 + bend} ${y2}, ${x2} ${y2}`
        mx = Math.round((x1 + x2) / 2 + bend * 0.7)
        my = Math.round((y1 + y2) / 2)
      }
      return { ...e, x1, y1, x2, y2, path, mx, my }
    })

  const focus = activeGraphNode.value
  const activeEdges = focus ? edges.filter(e => e.source === focus || e.target === focus) : []
  return { height, nodes: placed, edges, activeEdges }
})

const connectedNeighbors = computed(() => {
  const focus = activeGraphNode.value
  if (!focus) return new Set()
  const set = new Set([focus])
  for (const e of (graphLayout.value.edges || [])) {
    if (e.source === focus) set.add(e.target)
    if (e.target === focus) set.add(e.source)
  }
  return set
})

const filteredGraphEdges = computed(() => {
  const kw = graphKeyword.value.trim().toLowerCase()
  const focus = activeGraphNode.value
  return (graphData.value.edges || []).filter(e => {
    if (focus && e.source !== focus && e.target !== focus) return false
    if (kw) {
      return `${e.source} ${e.relation} ${e.target} ${e.evidence || ''}`.toLowerCase().includes(kw)
    }
    return true
  })
})

const isEdgeHighlighted = e => {
  const focus = activeGraphNode.value
  return Boolean(focus) && (e.source === focus || e.target === focus)
}
const edgeOpacity = e => {
  if (!activeGraphNode.value) return 0.72
  return isEdgeHighlighted(e) ? 1 : 0.12
}
const nodeOpacity = n => {
  if (!activeGraphNode.value) return 1
  return connectedNeighbors.value.has(n.name) ? 1 : 0.22
}

const labels = { draft: '草稿', in_review: '待审核', published: '已发布', expired: '已过期', superseded: '已被替代', archived: '已归档' }
const levelMap = { PUBLIC: '公开', INTERNAL: '内部', SENSITIVE: '敏感', RESTRICTED: '机密' }
const visMap = { PRIVATE: '仅自己可见', DEPARTMENT: '指定部门/白名单可见', ORGANIZATION: '所有登录用户可见' }
const stateLabel = value => labels[value] || value || '已发布'
const levelLabel = level => levelMap[level] || '内部'
const visibilityLabel = v => visMap[v] || '仅自己可见'
const formatTime = value => value ? new Date(value).toLocaleString() : '—'
const indexedCount = computed(() => docs.value.filter(d => d.segments > 0).length)
const pendingCount = computed(() => docs.value.filter(d => ['draft', 'in_review'].includes(d.lifecycleStatus)).length)
const retrievableCount = computed(() => docs.value.filter(d => d.retrievable).length)

const collapsedFolderIds = ref(new Set())
const toggleFolderExpand = id => {
  const next = new Set(collapsedFolderIds.value)
  if (next.has(id)) next.delete(id)
  else next.add(id)
  collapsedFolderIds.value = next
}

const flattenedFolders = computed(() => {
  const byParent = new Map()
  const ids = new Set(folders.value.map(f => f.id))
  for (const f of folders.value) {
    const p = f.parentId && ids.has(f.parentId) ? f.parentId : ''
    if (!byParent.has(p)) byParent.set(p, [])
    byParent.get(p).push(f)
  }
  const out = []
  const walk = (pid, depth) => {
    for (const f of (byParent.get(pid) || [])) {
      const children = byParent.get(f.id) || []
      out.push({ ...f, depth, hasChildren: children.length > 0 })
      walk(f.id, depth + 1)
    }
  }
  walk('', 0)
  return out
})

const visibleTreeFolders = computed(() => {
  const byParent = new Map()
  const ids = new Set(folders.value.map(f => f.id))
  for (const f of folders.value) {
    const p = f.parentId && ids.has(f.parentId) ? f.parentId : ''
    if (!byParent.has(p)) byParent.set(p, [])
    byParent.get(p).push(f)
  }
  const out = []
  const walk = (pid, depth) => {
    for (const f of (byParent.get(pid) || [])) {
      const children = byParent.get(f.id) || []
      out.push({ ...f, depth, hasChildren: children.length > 0 })
      if (children.length > 0 && !collapsedFolderIds.value.has(f.id)) {
        walk(f.id, depth + 1)
      }
    }
  }
  walk('', 0)
  return out
})

const rootDocCount = computed(() => docs.value.filter(d => !d.folderId).length)
const activeFolderObj = computed(() => folders.value.find(f => f.id === selectedFolderId.value) || null)
const currentFolderLabel = computed(() => {
  if (selectedFolderId.value === '__ALL__') return '全部文档'
  if (selectedFolderId.value === '__ROOT__') return '根目录（未分组）'
  return activeFolderObj.value ? activeFolderObj.value.name : '全部文档'
})
const currentFolderBreadcrumb = computed(() => {
  if (!activeFolderObj.value) return currentFolderLabel.value
  const map = new Map(folders.value.map(f => [f.id, f]))
  const parts = []
  let cur = activeFolderObj.value
  let guard = 0
  while (cur && guard < 10) {
    parts.unshift(cur.name)
    cur = cur.parentId ? map.get(cur.parentId) : null
    guard++
  }
  return parts.join(' / ')
})
const currentChildFolders = computed(() => {
  if (selectedFolderId.value === '__ALL__' || selectedFolderId.value === '__ROOT__') {
    const ids = new Set(folders.value.map(f => f.id))
    return folders.value.filter(f => !f.parentId || !ids.has(f.parentId))
  }
  return folders.value.filter(f => f.parentId === selectedFolderId.value)
})
const enterChildFolder = cf => {
  if (cf.parentId && collapsedFolderIds.value.has(cf.parentId)) {
    const next = new Set(collapsedFolderIds.value)
    next.delete(cf.parentId)
    collapsedFolderIds.value = next
  }
  selectedFolderId.value = cf.id
}
const visibleDocs = computed(() => {
  if (selectedFolderId.value === '__ALL__') return docs.value
  if (selectedFolderId.value === '__ROOT__') return docs.value.filter(d => !d.folderId)
  return docs.value.filter(d => d.folderId === selectedFolderId.value)
})
const folderNameOf = fid => {
  if (!fid) return ''
  const hit = folders.value.find(f => f.id === fid)
  return hit ? hit.name : ''
}
const folderModeShort = mode => ({ ALL: '全员', CUSTOM: '限定', ADMIN_ONLY: '管理员' }[mode] || '')

const loadAll = async () => {
  loading.value = true
  try {
    const [kbRes, docsRes, foldersRes, faqRes, graphRes] = await Promise.all([
      kbApi.get(route.params.id),
      kbApi.documents(route.params.id),
      kbFolderApi.list(route.params.id).catch(() => ({ data: [] })),
      faqApi.list(route.params.id).catch(() => ({ data: [] })),
      graphApi.get(route.params.id).catch(() => ({ data: { entityCount: 0, relationCount: 0, nodes: [], edges: [] } }))
    ])
    kb.value = kbRes.data
    folders.value = foldersRes.data || []
    if (!['__ALL__', '__ROOT__'].includes(selectedFolderId.value) && !folders.value.some(f => f.id === selectedFolderId.value)) {
      selectedFolderId.value = '__ALL__'
    }
    faqEntries.value = faqRes.data || []
    graphData.value = graphRes.data || { entityCount: 0, relationCount: 0, nodes: [], edges: [] }
    if (kb.value?.kbType === 'faq' && activeDetailTab.value === 'docs') activeDetailTab.value = 'faq'
    docs.value = (docsRes.data || []).map(d => ({ ...d, segments: 0 }))
    const docStats = docs.value.map(async d => {
      try { const r = await aiApi.getDocumentSegments(d.id); d.segments = (r.data || []).length } catch (_) { d.segments = 0 }
    })
    const statsRequest = aiApi.getRagStatistics({ params: { knowledgeBaseId: route.params.id } }).catch(() => ({ data: null }))
    const [, statsRes] = await Promise.all([Promise.all(docStats), statsRequest])
    stats.value = statsRes?.data || { documentCount: indexedCount.value, segmentCount: 0 }
  } catch (e) {
    ElMessage.error(e?.message || '加载知识库失败')
  } finally { loading.value = false }
}

const openFolderDialog = (folder, parentId) => {
  if (folder) {
    folderForm.value = { id: folder.id, name: folder.name, parentId: folder.parentId || '', approvalRequired: Boolean(folder.approvalRequired) }
  } else {
    folderForm.value = { id: '', name: '', parentId: parentId || (activeFolderObj.value ? activeFolderObj.value.id : ''), approvalRequired: false }
  }
  folderDialogVisible.value = true
}

const saveFolder = async () => {
  if (!folderForm.value.name.trim()) { ElMessage.warning('请输入文件夹名称'); return }
  savingFolder.value = true
  try {
    if (folderForm.value.id) {
      await kbFolderApi.update(kb.value.id, folderForm.value.id, {
        name: folderForm.value.name.trim(),
        approvalRequired: folderForm.value.approvalRequired
      })
      ElMessage.success('文件夹设置已更新')
    } else {
      const res = await kbFolderApi.create(kb.value.id, {
        name: folderForm.value.name.trim(),
        parentId: folderForm.value.parentId || null,
        permissionMode: 'INHERIT',
        approvalRequired: folderForm.value.approvalRequired
      })
      ElMessage.success('文件夹已创建')
      if (res?.data?.id) selectedFolderId.value = res.data.id
    }
    folderDialogVisible.value = false
    await loadAll()
  } finally { savingFolder.value = false }
}

const openFolderPermDialog = async folder => {
  activePermFolder.value = folder
  if (!departments.value.length || !enterpriseUsers.value.length) {
    const [dRes, uRes] = await Promise.all([
      deptApi.list().catch(() => ({ data: [] })),
      deptApi.users().catch(() => ({ data: [] }))
    ])
    departments.value = dRes.data || []
    enterpriseUsers.value = (uRes.data || []).filter(u => u.status === 1)
  }
  const perms = folder.permissions || []
  folderPermForm.value = {
    permissionMode: folder.permissionMode || 'INHERIT',
    deptIds: perms.filter(p => p.subjectType === 'DEPT').map(p => String(p.subjectId)),
    userIds: perms.filter(p => p.subjectType === 'USER').map(p => String(p.subjectId)),
    role: perms.some(p => p.role === 'editor') ? 'editor' : 'viewer'
  }
  folderPermVisible.value = true
}

const saveFolderPermissions = async () => {
  if (!activePermFolder.value) return
  if (folderPermForm.value.permissionMode === 'CUSTOM'
    && !folderPermForm.value.deptIds.length
    && !folderPermForm.value.userIds.length) {
    ElMessage.warning('请至少勾选一个部门或成员')
    return
  }
  savingFolderPerm.value = true
  try {
    const permissions = [
      ...folderPermForm.value.deptIds.map(id => ({ subjectType: 'DEPT', subjectId: id, role: folderPermForm.value.role })),
      ...folderPermForm.value.userIds.map(id => ({ subjectType: 'USER', subjectId: id, role: folderPermForm.value.role }))
    ]
    await kbFolderApi.savePermissionsBatch(kb.value.id, activePermFolder.value.id, {
      permissionMode: folderPermForm.value.permissionMode,
      permissions
    })
    ElMessage.success('文件夹权限已保存并立即生效')
    folderPermVisible.value = false
    await loadAll()
  } finally { savingFolderPerm.value = false }
}

const handleFolderCmd = async (cmd, folder) => {
  if (cmd === 'perm') return openFolderPermDialog(folder)
  if (cmd === 'sub') return openFolderDialog(null, folder.id)
  if (cmd === 'rename') return openFolderDialog(folder, null)
  if (cmd === 'delete') {
    try {
      await ElMessageBox.confirm(`删除文件夹“${folder.name}”？其中的文档不会删除，会自动移回上级目录。`, '删除文件夹', { type: 'warning' })
      await kbFolderApi.remove(kb.value.id, folder.id)
      if (selectedFolderId.value === folder.id) selectedFolderId.value = '__ALL__'
      ElMessage.success('文件夹已删除')
      await loadAll()
    } catch (_) { /* cancelled */ }
  }
}

const openMoveDocDialog = row => {
  movingDoc.value = row
  moveTargetFolderId.value = row.folderId || ''
  moveDocVisible.value = true
}

const confirmMoveDoc = async () => {
  if (!movingDoc.value) return
  movingDocLoading.value = true
  try {
    await kbFolderApi.moveDocument(kb.value.id, movingDoc.value.id, moveTargetFolderId.value)
    ElMessage.success('文档目录已更新')
    moveDocVisible.value = false
    await loadAll()
  } finally { movingDocLoading.value = false }
}
onMounted(loadAll)

const openDoc = row => router.push(`/editor/${row.id}`)
const askThisKb = () => {
  localStorage.setItem('smartdoc_last_kb', kb.value.id)
  router.push('/dashboard')
}

const reindexDoc = async (row, strategy = 'PARENT_CHILD') => {
  indexingId.value = row.id
  try {
    const detailRes = await docApi.getDocDetail(row.id)
    const content = detailRes?.data?.content || ''
    if (!content.trim()) { ElMessage.warning('这份文档还没有可索引的正文'); return }
    await aiApi.removeIndexedDocument(row.id).catch(() => {})
    await aiApi.indexWithSegment(row.id, content, strategy)
    ElMessage.success(`已按 ${strategy === 'PARENT_CHILD' ? '父子分段' : strategy} 提交重建索引任务`)
  } finally { indexingId.value = '' }
}

const openChunkDrawer = async row => {
  activeChunkDoc.value = row
  chunkDrawerVisible.value = true
  showFaqForm.value = false
  editingChunkId.value = ''
  await loadChunks()
}

const loadChunks = async () => {
  if (!activeChunkDoc.value) return
  loadingChunks.value = true
  try {
    const res = await aiApi.getDocumentSegments(activeChunkDoc.value.id)
    chunks.value = res.data || []
    activeChunkDoc.value.segments = chunks.value.length
  } catch (e) {
    chunks.value = []
    ElMessage.error(e?.message || '读取切片列表失败')
  } finally { loadingChunks.value = false }
}

const reindexWithParentChild = async () => {
  if (!activeChunkDoc.value) return
  await reindexDoc(activeChunkDoc.value, 'PARENT_CHILD')
  setTimeout(loadChunks, 1200)
}

const startEditChunk = seg => {
  editingChunkId.value = seg.segmentId
  chunkEditForm.value = { title: seg.title || seg.parentTitle || '', content: seg.content || '' }
}

const saveChunkEdit = async seg => {
  if (!chunkEditForm.value.content.trim()) return ElMessage.warning('切片内容不能为空')
  savingChunk.value = true
  try {
    await aiApi.updateDocumentSegment(activeChunkDoc.value.id, seg.segmentId, chunkEditForm.value)
    ElMessage.success('切片已更新并同步至检索索引')
    editingChunkId.value = ''
    await loadChunks()
  } finally { savingChunk.value = false }
}

const removeChunk = async seg => {
  try {
    await ElMessageBox.confirm('确认删除该脏切片？删除后将立即从问答召回中移除。', '删除切片', { type: 'warning' })
    await aiApi.deleteDocumentSegment(activeChunkDoc.value.id, seg.segmentId)
    ElMessage.success('已删除该切片')
    await loadChunks()
  } catch (_) { /* cancelled */ }
}

const submitFaqChunk = async () => {
  if (!faqForm.value.question.trim() || !faqForm.value.answer.trim()) {
    return ElMessage.warning('请填写标准问题和答案')
  }
  savingFaq.value = true
  try {
    await aiApi.addFaqSegment(activeChunkDoc.value.id, {
      question: faqForm.value.question,
      answer: faqForm.value.answer,
      knowledgeBaseId: kb.value?.id || 'default'
    })
    ElMessage.success('FAQ 切片已写入索引并即时生效')
    faqForm.value = { question: '', answer: '' }
    showFaqForm.value = false
    await loadChunks()
  } finally { savingFaq.value = false }
}

const reindexAll = async () => {
  reindexing.value = true
  try {
    if (['SENSITIVE', 'RESTRICTED'].includes(kb.value?.sensitivityLevel)) {
      await hybridApi.purgeCloud(kb.value.id).catch(() => {})
    }
    for (const d of docs.value) {
      await reindexDoc(d)
    }
    await kbApi.markReindexed(kb.value.id)
    kb.value.reindexRequired = false
    ElMessage.success('已完成云端清理与全部索引重建')
  } finally { reindexing.value = false }
}

const openPermissions = async () => {
  permVisible.value = true
  try {
    const [pRes, dRes, uRes] = await Promise.all([
      kbApi.permissions(kb.value.id),
      deptApi.list().catch(() => ({ data: [] })),
      deptApi.users().catch(() => ({ data: [] }))
    ])
    permissions.value = pRes.data || []
    departments.value = dRes.data || []
    enterpriseUsers.value = uRes.data || []
  } catch (e) {
    ElMessage.error(e?.message || '加载授权列表失败')
  }
}

const addPermission = async () => {
  if (!permForm.value.subjectId) { ElMessage.warning('请选择授权主体'); return }
  savingPerm.value = true
  try {
    await kbApi.grantPermission(kb.value.id, permForm.value)
    ElMessage.success('授权已保存')
    permForm.value.subjectId = ''
    await openPermissions()
    await loadAll()
  } finally { savingPerm.value = false }
}

const removePermission = async row => {
  await kbApi.revokePermission(kb.value.id, row.id)
  ElMessage.success('已移除授权')
  await openPermissions()
}

const rolesVisible = ref(false)
const savingRoles = ref(false)
const rolesForm = ref({
  ownerUserId: null,
  managerUserIds: [],
  reviewerUserIds: [],
  editorUserIds: [],
  deleterUserIds: []
})

const openRolesDialog = async () => {
  if (!enterpriseUsers.value.length) {
    const uRes = await deptApi.users().catch(() => ({ data: [] }))
    enterpriseUsers.value = (uRes.data || []).filter(u => u.status === 1)
  }
  rolesForm.value = {
    ownerUserId: kb.value?.ownerUserId ? Number(kb.value.ownerUserId) : null,
    managerUserIds: (kb.value?.managerUserIds || []).map(Number),
    reviewerUserIds: (kb.value?.reviewerUserIds || []).map(Number),
    editorUserIds: (kb.value?.editorUserIds || []).map(Number),
    deleterUserIds: (kb.value?.deleterUserIds || []).map(Number)
  }
  rolesVisible.value = true
}

const saveRoles = async () => {
  savingRoles.value = true
  try {
    await kbApi.updateRoles(kb.value.id, rolesForm.value)
    ElMessage.success('知识库负责人与职责分工已保存')
    rolesVisible.value = false
    await loadAll()
  } finally { savingRoles.value = false }
}

const onFilesSelected = async event => {
  const files = Array.from(event.target.files || [])
  event.target.value = ''
  if (!files.length) return
  uploading.value = true
  let success = 0
  let skipped = 0
  const failed = []
  const batchTasks = files.map((f, idx) => ({
    id: `${Date.now()}-${idx}`,
    fileName: f.name,
    stage: '等待处理',
    percent: 5,
    status: 'running',
    detail: '准备计算 SHA-256 指纹...',
    hashShort: ''
  }))
  uploadTasks.value = [...batchTasks, ...uploadTasks.value].slice(0, 12)
  try {
    for (let i = 0; i < files.length; i++) {
      const rawFile = files[i]
      const task = uploadTasks.value[i]
      try {
        // Stage 1: SHA-256 指纹计算与去重预检
        task.stage = '1/4 SHA-256 去重校验'
        task.percent = 18
        task.detail = '正在计算本地文件 SHA-256 指纹...'
        const contentHash = await computeFileSha256(rawFile).catch(() => '')
        if (contentHash) task.hashShort = contentHash.slice(0, 12)
        if (contentHash) {
          const dupRes = await docApi.checkDuplicate({
            knowledgeBaseId: route.params.id,
            contentHash,
            title: rawFile.name
          }).catch(() => null)
          if (dupRes?.data?.duplicate && dupRes?.data?.matchType === 'hash') {
            task.stage = '已去重跳过'
            task.percent = 100
            task.status = 'skipped'
            task.detail = `内容指纹与已有文档《${dupRes.data.existingTitle}》完全一致，已自动拦截重复入库`
            skipped++
            continue
          }
        }

        // Stage 2: 上传原始文件至 MinIO
        task.stage = '2/4 上传原始文件'
        task.percent = 42
        task.detail = '正在将原始文件写入对象存储...'
        const fileRes = await fileApi.upload(rawFile)
        const fileId = fileRes?.data?.fileId || fileRes?.data?.id
        if (!fileId) throw new Error('文件上传未返回 fileId')

        // Stage 3: 文档正文解析与治理登记
        task.stage = '3/4 正文解析与入库'
        task.percent = 70
        task.detail = '正在提取文档正文并初始化生命周期治理...'
        const docRes = await docApi.createDoc({
          title: rawFile.name,
          fileId,
          knowledgeBaseId: route.params.id,
          folderId: activeFolderObj.value ? activeFolderObj.value.id : undefined,
          contentHash
        })
        const doc = docRes?.data
        const detail = doc?.id ? await docApi.getDocDetail(doc.id).catch(() => null) : null
        const content = detail?.data?.content || doc?.content || ''

        // Stage 4: 父子分段切分与混合检索建索
        task.stage = '4/4 父子分段索引'
        task.percent = 90
        task.detail = '正在切分父子分段并写入 BM25/向量检索索引...'
        if (doc?.id && content.trim()) {
          await aiApi.indexWithSegment(doc.id, content, 'PARENT_CHILD').catch(() => {})
        }

        task.stage = '入库完成'
        task.percent = 100
        task.status = 'success'
        task.detail = content.trim()
          ? `已完成正文解析（${content.length} 字）并提交父子分段索引`
          : '已上传并登记文档元数据'
        success++
      } catch (e) {
        task.stage = '处理失败'
        task.percent = 100
        task.status = 'error'
        task.detail = e?.message || '上传或解析失败'
        failed.push(rawFile.name)
      }
    }
    if (success) ElMessage.success(`已入库 ${success} 份文档${skipped ? `（跳过重复 ${skipped} 份）` : ''}${kb.value.reviewRequired ? '，请到文档治理提交审核' : ''}`)
    else if (skipped) ElMessage.warning(`检测到 ${skipped} 份重复文档（SHA-256 一致），已自动跳过`)
    if (failed.length) ElMessage.error(`处理失败：${failed.slice(0, 3).join('、')}${failed.length > 3 ? '…' : ''}`)
    await loadAll()
  } finally { uploading.value = false }
}

const openSettings = () => {
  settingsForm.value = {
    name: kb.value.name || '', description: kb.value.description || '',
    visibility: kb.value.visibility || 'PRIVATE', sensitivityLevel: kb.value.sensitivityLevel || 'INTERNAL',
    reviewRequired: Boolean(kb.value.reviewRequired)
  }
  settingsVisible.value = true
}
const saveSettings = async () => {
  if (!settingsForm.value.name.trim()) { ElMessage.warning('请填写名称'); return }
  savingSettings.value = true
  try {
    await kbApi.update(kb.value.id, settingsForm.value)
    ElMessage.success('知识库设置已保存')
    settingsVisible.value = false
    await loadAll()
  } finally { savingSettings.value = false }
}

const openFaqDialog = row => {
  editingFaqId.value = row?.id || ''
  faqEntryForm.value = {
    standardQuestion: row?.standardQuestion || '',
    similarText: (row?.similarQuestions || []).join('\n'),
    negativeText: (row?.negativeQuestions || []).join('\n'),
    answer: row?.answer || '',
    directHitEnabled: row ? Boolean(row.directHitEnabled) : true
  }
  faqDialogVisible.value = true
}

const saveFaqEntry = async () => {
  if (!faqEntryForm.value.standardQuestion.trim() || !faqEntryForm.value.answer.trim()) {
    return ElMessage.warning('请填写标准问题和标准答案')
  }
  savingFaqEntry.value = true
  try {
    const payload = {
      knowledgeBaseId: kb.value.id,
      standardQuestion: faqEntryForm.value.standardQuestion.trim(),
      similarQuestions: faqEntryForm.value.similarText.split(/\r?\n/).map(s => s.trim()).filter(Boolean),
      negativeQuestions: faqEntryForm.value.negativeText.split(/\r?\n/).map(s => s.trim()).filter(Boolean),
      answer: faqEntryForm.value.answer.trim(),
      directHitEnabled: faqEntryForm.value.directHitEnabled
    }
    if (editingFaqId.value) await faqApi.update(editingFaqId.value, payload)
    else await faqApi.create(payload)
    ElMessage.success('FAQ 条目已保存')
    faqDialogVisible.value = false
    const r = await faqApi.list(kb.value.id).catch(() => ({ data: [] }))
    faqEntries.value = r.data || []
  } finally { savingFaqEntry.value = false }
}

const removeFaqEntry = async row => {
  await ElMessageBox.confirm(`删除 FAQ「${row.standardQuestion}」？`, '删除 FAQ', { type: 'warning' })
  await faqApi.remove(row.id)
  ElMessage.success('已删除 FAQ')
  const r = await faqApi.list(kb.value.id).catch(() => ({ data: [] }))
  faqEntries.value = r.data || []
}

const submitFaqImport = async () => {
  const raw = faqImportText.value.trim()
  if (!raw) return ElMessage.warning('请粘贴导入内容')
  let items = []
  if (raw.startsWith('[')) {
    try { items = JSON.parse(raw) } catch (_) { return ElMessage.error('JSON 格式无效') }
  } else {
    items = raw.split(/\r?\n/).map(line => {
      const parts = line.split(/[,，\t]/)
      if (parts.length < 2) return null
      return { standardQuestion: parts[0].trim(), answer: parts.slice(1).join(',').trim() }
    }).filter(Boolean)
  }
  if (!items.length) return ElMessage.warning('未解析出有效问答条目')
  importingFaq.value = true
  try {
    const res = await faqApi.batchImport(kb.value.id, items)
    ElMessage.success(`已导入 ${res.data?.imported || 0} 条 FAQ`)
    faqImportVisible.value = false
    faqImportText.value = ''
    const r = await faqApi.list(kb.value.id).catch(() => ({ data: [] }))
    faqEntries.value = r.data || []
  } finally { importingFaq.value = false }
}

const runHitTest = async () => {
  if (!hitQuery.value.trim()) return ElMessage.warning('请输入测试问题')
  hitTesting.value = true
  try {
    const res = await aiApi.hitTest({
      query: hitQuery.value.trim(),
      knowledgeBaseId: kb.value.id,
      topK: hitTopK.value
    })
    hitResult.value = res.data || null
  } finally { hitTesting.value = false }
}

const submitUrlImport = async () => {
  if (!urlImportForm.value.url.trim()) return ElMessage.warning('请输入网页 URL')
  importingUrl.value = true
  try {
    const res = await docApi.importUrl({
      url: urlImportForm.value.url.trim(),
      title: urlImportForm.value.title.trim(),
      knowledgeBaseId: kb.value.id,
      folderId: activeFolderObj.value ? activeFolderObj.value.id : undefined
    })
    const doc = res?.data
    if (doc?.id && doc?.content) {
      await aiApi.indexWithSegment(doc.id, doc.content, 'PARENT_CHILD').catch(() => {})
    }
    ElMessage.success(`已抓取网页《${doc?.title || '网页文档'}》并提交父子分段索引`)
    urlImportVisible.value = false
    urlImportForm.value = { url: '', title: '' }
    await loadAll()
  } finally { importingUrl.value = false }
}

const submitTextImport = async () => {
  if (!textImportForm.value.title.trim() || !textImportForm.value.content.trim()) {
    return ElMessage.warning('请填写文档标题和正文')
  }
  importingText.value = true
  try {
    const res = await docApi.importText({
      title: textImportForm.value.title.trim(),
      content: textImportForm.value.content.trim(),
      knowledgeBaseId: kb.value.id,
      folderId: activeFolderObj.value ? activeFolderObj.value.id : undefined
    })
    const doc = res?.data
    if (doc?.id) {
      await aiApi.indexWithSegment(doc.id, textImportForm.value.content.trim(), 'PARENT_CHILD').catch(() => {})
    }
    ElMessage.success(`已创建《${doc?.title || textImportForm.value.title}》并提交父子分段索引`)
    textImportVisible.value = false
    textImportForm.value = { title: '', content: '' }
    await loadAll()
  } finally { importingText.value = false }
}

const openVersionDrawer = async row => {
  activeVersionDoc.value = row
  versionDrawerVisible.value = true
  versionDiffData.value = null
  loadingVersions.value = true
  try {
    const res = await docApi.getVersions(row.id)
    docVersions.value = res.data || []
    if (docVersions.value.length >= 2) {
      diffToVer.value = docVersions.value[0].versionNumber
      diffFromVer.value = docVersions.value[1].versionNumber
      await loadVersionDiff()
    }
  } catch (e) {
    docVersions.value = []
    ElMessage.error(e?.message || '读取文档版本历史失败')
  } finally { loadingVersions.value = false }
}

const loadVersionDiff = async () => {
  if (!activeVersionDoc.value || diffFromVer.value == null || diffToVer.value == null) return
  loadingDiff.value = true
  try {
    const res = await docApi.getVersionDiff(activeVersionDoc.value.id, diffFromVer.value, diffToVer.value)
    versionDiffData.value = res.data || null
  } catch (e) {
    versionDiffData.value = null
    ElMessage.error(e?.message || '计算版本差异失败')
  } finally { loadingDiff.value = false }
}

const rollbackToVersion = async verRow => {
  if (!activeVersionDoc.value) return
  try {
    await ElMessageBox.confirm(
      `确认将《${activeVersionDoc.value.title}》回滚至版本 v${verRow.versionNumber}，并自动清理旧索引、重建父子分段 RAG 索引？`,
      '确认版本回滚',
      { type: 'warning' }
    )
  } catch (_) { return }
  rollingBackVer.value = verRow.versionNumber
  try {
    const res = await docApi.restoreVersion(activeVersionDoc.value.id, verRow.versionNumber)
    const restored = res?.data
    const newContent = restored?.content || ''
    await aiApi.removeIndexedDocument(activeVersionDoc.value.id).catch(() => {})
    if (newContent.trim()) {
      await aiApi.indexWithSegment(activeVersionDoc.value.id, newContent, 'PARENT_CHILD').catch(() => {})
    }
    ElMessage.success(`已回滚至 v${verRow.versionNumber}（生成新版本 v${restored?.version}）并触发 RAG 索引重建`)
    await loadAll()
    const updatedDoc = docs.value.find(d => d.id === activeVersionDoc.value.id)
    if (updatedDoc) activeVersionDoc.value = updatedDoc
    await openVersionDrawer(activeVersionDoc.value)
  } finally { rollingBackVer.value = null }
}

const buildKnowledgeGraph = async () => {
  buildingGraph.value = true
  try {
    const res = await graphApi.build(kb.value.id)
    graphData.value = res.data || { entityCount: 0, relationCount: 0, nodes: [], edges: [] }
    selectedGraphNode.value = ''
    ElMessage.success(`知识图谱构建完成：抽取 ${graphData.value.entityCount || 0} 个实体、${graphData.value.relationCount || 0} 条关系`)
  } finally { buildingGraph.value = false }
}
</script>

<style scoped>
.kb-detail-page { max-width: 1400px; margin: 0 auto; padding: 30px 40px 50px; color: var(--smartdoc-text,#102a43); }
.back-link { display: inline-flex; align-items: center; gap: 5px; margin-bottom: 18px; border: 0; background: transparent; color: #526a7e; font: inherit; font-size: 13px; cursor: pointer; }
.back-link:hover { color: #3a546c; }
.kb-detail-header { display: flex; flex-wrap: wrap; align-items: flex-start; justify-content: space-between; gap: 20px; margin-bottom: 25px; }
.kb-title-block { display: flex; align-items: flex-start; gap: 15px; min-width: 360px; max-width: 760px; }
.kb-large-icon { width: 52px; height: 52px; flex: 0 0 52px; display: grid; place-items: center; border-radius: 15px; background: #e1f2fa; color: #3a546c; font-size: 27px; }
.kb-title-block h1 { margin: 0; color: #102a43; font-size: 25px; }.kb-title-block p { margin: 7px 0 10px; color: #526a7e; font-size: 13px; line-height: 1.5; }
.kb-meta { display: flex; flex-wrap: wrap; gap: 7px; }.meta-pill { padding: 4px 8px; border-radius: 6px; background: #e9f5fc; color: #526a7e; font-size: 11px; }.meta-pill.SENSITIVE,.meta-pill.RESTRICTED { background: #f5e9e4; color: #9a6657; }
.kb-header-actions { display: flex; flex-wrap: wrap; gap: 8px; justify-content: flex-end; }
.hidden-input { display: none; }
.reindex-alert { margin-bottom: 18px; }
.stats-strip { display: grid; grid-template-columns: repeat(4, 1fr); gap: 13px; margin-bottom: 28px; }
.stat-box { padding: 17px 18px; border: 1px solid #d5e8f2; border-radius: 13px; background: rgba(255, 255, 255, .65); }.stat-box span,.stat-box small { display: block; color: #8299ab; font-size: 12px; }.stat-box strong { display: block; margin: 8px 0 4px; color: #1d3b55; font-size: 25px; }.stat-box small { font-size: 11px; color: #8299ab; }
.doc-section { padding: 22px 24px 16px; border: 1px solid #d5e8f2; border-radius: 15px; background: rgba(255, 255, 255, .7); }
.section-heading { display: flex; align-items: flex-start; justify-content: space-between; margin-bottom: 15px; }.section-heading h2 { margin: 0; color: #1d3b55; font-size: 16px; }.section-heading p { margin: 5px 0 0; color: #8299ab; font-size: 12px; }
.doc-empty { padding: 55px 20px; text-align: center; color: #8299ab; }.doc-empty > .el-icon { font-size: 38px; }.doc-empty h3 { margin: 10px 0 5px; color: #3a546c; }.doc-empty p { margin: 0; font-size: 13px; }
.doc-title-link { display: flex; align-items: center; gap: 10px; border: 0; background: transparent; color: inherit; text-align: left; font: inherit; cursor: pointer; }.doc-title-link:hover strong { color: #3a546c; }.doc-icon { width: 30px; height: 30px; display: grid; place-items: center; border-radius: 8px; background: #e9f5fc; color: #526a7e; }.doc-title-link strong,.doc-title-link small { display: block; }.doc-title-link strong { color: #1d3b55; font-size: 13px; }.doc-title-link small { margin-top: 3px; color: #8299ab; font-size: 11px; }
.status-tag { display: inline-block; padding: 4px 8px; border-radius: 6px; background: #e9f5fc; color: #3a546c; font-size: 11px; }.status-tag.draft { background: #f3f0e9; color: #8e8063; }.status-tag.in_review { background: #f6eddc; color: #9a7740; }.status-tag.expired,.status-tag.superseded,.status-tag.archived { background: #f1e9e8; color: #98706c; }
.retrieval-dot { color: #9a958e; font-size: 12px; }.retrieval-dot.on { color: #3a546c; }
.settings-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 13px; }.setting-switch { display: flex; align-items: center; justify-content: space-between; gap: 16px; padding: 12px 14px; margin-bottom: 14px; border-radius: 10px; background: #f6f5ee; }.setting-switch strong,.setting-switch small { display: block; }.setting-switch strong { color: #3a546c; font-size: 13px; }.setting-switch small { margin-top: 4px; color: #8299ab; font-size: 11px; }
.chunk-drawer-body { display: flex; flex-direction: column; gap: 12px; }
.chunk-summary-bar { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; padding: 10px 12px; border-radius: 10px; background: #e9f5fc; border: 1px solid #e1f2fa; }
.chunk-stats { display: flex; align-items: center; gap: 12px; font-size: 13px; color: #1d3b55; }
.chunk-actions { display: flex; gap: 8px; }
.faq-add-box { padding: 12px; border-radius: 10px; background: #faf8f2; border: 1px solid #e4dfc9; }
.faq-box-title { font-size: 12px; font-weight: 600; color: #71643c; margin-bottom: 8px; }
.chunk-empty { padding: 36px 16px; text-align: center; color: #8299ab; font-size: 13px; }
.chunk-card { padding: 12px 14px; border-radius: 10px; border: 1px solid #e1f2fa; background: #ffffff; }
.chunk-card-head { display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-bottom: 8px; flex-wrap: wrap; }
.chunk-head-left, .chunk-head-right { display: flex; align-items: center; gap: 8px; }
.chunk-idx { font-size: 11px; font-weight: 700; padding: 2px 6px; border-radius: 5px; background: #e1f2fa; color: #3a546c; }
.chunk-title { font-size: 13px; color: #1d3b55; }
.chunk-len { font-size: 11px; color: #8299ab; }
.chunk-content { margin: 0; white-space: pre-wrap; word-break: break-word; font-family: inherit; font-size: 12.5px; line-height: 1.65; color: #1d3b55; background: #f8faf6; padding: 10px; border-radius: 8px; }
.hit-bar { display: flex; gap: 10px; margin-bottom: 14px; }
.hit-meta-strip { display: flex; align-items: center; flex-wrap: wrap; gap: 12px; padding: 10px 12px; margin-bottom: 12px; border-radius: 10px; background: #e9f5fc; font-size: 12.5px; color: #1d3b55; }
.source-url-pill { color: #3a546c; font-weight: 500; }
.upload-pipeline-card { margin-bottom: 18px; padding: 14px 18px; border-radius: 13px; border: 1px solid #cce6f4; background: rgba(248, 251, 246, 0.92); }
.pipeline-head { display: flex; justify-content: space-between; align-items: center; gap: 10px; margin-bottom: 10px; }
.pipeline-head strong { display: block; font-size: 13.5px; color: #1d3b55; }
.pipeline-head small { display: block; font-size: 11.5px; color: #526a7e; margin-top: 2px; }
.pipeline-item { padding: 9px 12px; border-radius: 9px; background: #ffffff; border: 1px solid #e1f2fa; margin-bottom: 8px; }
.pipeline-item:last-child { margin-bottom: 0; }
.pipeline-row { display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap; }
.pipeline-name { display: flex; align-items: center; gap: 8px; font-size: 13px; color: #102a43; }
.hash-badge { font-family: ui-monospace, SFMono-Regular, monospace; font-size: 11px; padding: 1px 6px; border-radius: 4px; background: #e9f5fc; color: #3a546c; }
.pipeline-detail { font-size: 11.5px; color: #526a7e; }
.version-drawer-body { display: flex; flex-direction: column; gap: 14px; }
.diff-controls { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; padding: 10px 12px; border-radius: 10px; background: #e9f5fc; border: 1px solid #e1f2fa; }
.diff-pickers, .diff-summary { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 12.5px; color: #1d3b55; }
.diff-viewer { max-height: 320px; overflow: auto; border: 1px solid #e1f2fa; border-radius: 10px; background: #fafcf9; font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12px; }
.diff-line { display: grid; grid-template-columns: 38px 38px 18px 1fr; padding: 2px 8px; border-bottom: 1px solid rgba(0,0,0,0.03); white-space: pre-wrap; word-break: break-word; }
.diff-line.added { background: #e9f5fc; color: #0d4772; }
.diff-line.removed { background: #fdecea; color: #8c2620; }
.diff-ln { color: #8299ab; text-align: right; padding-right: 6px; user-select: none; }
.diff-prefix { font-weight: 700; text-align: center; }
.version-list-title { font-size: 12.5px; font-weight: 600; color: #1d3b55; }
.graph-legend { display: flex; flex-wrap: wrap; align-items: center; gap: 14px; font-size: 12px; color: #3a546c; margin-bottom: 10px; }
.graph-legend .dot { display: inline-block; width: 10px; height: 10px; border-radius: 50%; margin-right: 5px; vertical-align: middle; }
.graph-legend .dot.dept { background: #0e74b8; }
.graph-legend .dot.policy { background: #8879a4; }
.graph-legend .dot.role { background: #c88b4b; }
.graph-legend .dot.system { background: #4e83a6; }
.graph-legend .dot.concept { background: #526a7e; }
.graph-canvas-wrap { border: 1px solid #cce6f4; border-radius: 12px; background: linear-gradient(180deg, #fafdff, #eef7fc); overflow: auto; padding: 6px 8px; }
.graph-svg { width: 100%; min-width: 780px; display: block; }
.col-header { font-size: 12.5px; font-weight: 700; fill: #355873; text-anchor: middle; letter-spacing: 0.5px; user-select: none; }
.graph-tip { font-size: 12px; color: #6c8396; margin: -4px 0 10px; }
.graph-node { cursor: pointer; transition: opacity 0.18s ease; }
.graph-node:hover rect { filter: drop-shadow(0 2px 6px rgba(14, 116, 184, 0.2)); }
.node-label { font-size: 12px; fill: #1d3b55; text-anchor: middle; font-weight: 500; user-select: none; }
.edge-label { font-size: 10.5px; fill: #526a7e; text-anchor: middle; user-select: none; }
.edge-label.active { fill: #0d4772; font-weight: 700; }
.selected-node-bar { display: flex; align-items: center; justify-content: space-between; margin-top: 8px; padding: 6px 12px; border-radius: 8px; background: #e9f5fc; color: #1d3b55; font-size: 12.5px; }
.folder-docs-layout { display: grid; grid-template-columns: 250px minmax(0, 1fr); gap: 18px; align-items: start; }
.folder-sidebar { padding: 12px; border: 1px solid #e1f2fa; border-radius: 12px; background: rgba(248, 250, 246, .85); }
.folder-sb-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 10px; font-size: 13px; color: #1d3b55; }
.folder-tree-list { margin-top: 6px; padding-top: 6px; border-top: 1px dashed #e3eef4; }
.folder-item {
  width: 100%; display: flex; align-items: center; justify-content: space-between; gap: 6px;
  padding: 8px 10px; margin-bottom: 3px; border: 0; border-radius: 8px; background: transparent;
  color: #1d3b55; font: inherit; font-size: 13px; cursor: pointer; text-align: left; box-sizing: border-box;
  transition: background .15s ease;
}
.folder-item:hover { background: #e9f5fc; }
.folder-item.active { background: #e1f2fa; color: #102a43; font-weight: 700; }
.folder-item-left { display: inline-flex; align-items: center; gap: 6px; min-width: 0; flex: 1; }
.folder-name-text { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.folder-item-right { display: inline-flex; align-items: center; gap: 4px; flex: none; }
.folder-cnt { min-width: 18px; padding: 0 5px; border-radius: 999px; background: rgba(14, 116, 184, .14); color: #3a546c; font-size: 11px; text-align: center; }
.folder-lock-tag { padding: 1px 5px; border-radius: 4px; font-size: 10px; background: #e8f1fa; color: #365e84; }
.folder-lock-tag.ALL { background: #e9f5fc; color: #0d4772; }
.folder-lock-tag.ADMIN_ONLY { background: #f8e9e8; color: #9c4a45; }
.folder-more-btn { border: 0; background: transparent; color: #8299ab; padding: 2px; cursor: pointer; display: inline-grid; place-items: center; }
.folder-more-btn:hover { color: #1d3b55; }
.folder-total-hint { font-weight: 400; font-size: 11.5px; color: #526a7e; margin-left: 4px; }
.tree-caret-btn { border: 0; background: transparent; color: #526a7e; width: 16px; height: 16px; padding: 0; display: inline-flex; align-items: center; justify-content: center; cursor: pointer; flex: none; font-size: 11px; }
.tree-caret-btn:hover { color: #102a43; }
.tree-caret-placeholder { width: 16px; flex: none; display: inline-block; }
.folder-tree-icon { color: #0e74b8; flex: none; }
.folder-add-sub-btn {
  border: 0; background: transparent; color: #526a7e; width: 20px; height: 20px; border-radius: 5px;
  font-size: 13px; font-weight: 700; display: inline-flex; align-items: center; justify-content: center;
  opacity: 0; cursor: pointer; transition: opacity .14s ease, background .14s ease, color .14s ease;
}
.folder-item:hover .folder-add-sub-btn,
.folder-item.active .folder-add-sub-btn { opacity: 1; }
.folder-add-sub-btn:hover { background: #d2ebf7; color: #0b5e96; }
.folder-summary-count { font-size: 12.5px; color: #526a7e; font-weight: 500; }
.child-folders-strip { display: flex; flex-wrap: wrap; gap: 10px; margin-bottom: 14px; }
.child-folder-chip {
  display: inline-flex; align-items: center; gap: 8px;
  padding: 8px 14px; border: 1px solid #e1f2fa; border-radius: 10px;
  background: #ffffff; color: #102a43; font: inherit; font-size: 13px; font-weight: 500;
  cursor: pointer; transition: border-color .15s ease, background .15s ease, transform .15s ease;
}
.child-folder-chip:hover { border-color: #4d9fd1; background: #f6fafc; transform: translateY(-1px); }
.child-folder-chip .cf-icon { color: #0e74b8; font-size: 16px; }
.child-folder-chip .cf-meta { font-size: 11.5px; color: #526a7e; }
.folder-docs-main { min-width: 0; }
.current-folder-title { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.folder-pill { color: #3a546c; }
.dept-perm-box { padding: 12px 14px 4px; margin-bottom: 12px; border-radius: 10px; background: #f6fafc; border: 1px solid #e1f2fa; }
@media(max-width:980px){.folder-docs-layout{grid-template-columns:1fr}}
@media(max-width:900px){.kb-detail-page{padding:24px 18px}.stats-strip{grid-template-columns:repeat(2,1fr)}.kb-detail-header{flex-direction:column}.kb-header-actions{justify-content:flex-start}}@media(max-width:600px){.stats-strip{grid-template-columns:1fr}.settings-grid{grid-template-columns:1fr}}
</style>

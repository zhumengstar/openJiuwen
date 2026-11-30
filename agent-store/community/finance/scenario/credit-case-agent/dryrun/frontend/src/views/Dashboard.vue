<template>
  <div class="tab-page">
    <div class="dash-row">
      <div class="stat-card">
        <div class="stat-value">{{ cases.length }}</div>
        <div class="stat-label">在库案件</div>
      </div>
      <div class="stat-card">
        <div class="stat-value" style="color: #f56c6c">{{ highCount }}</div>
        <div class="stat-label">高风险</div>
      </div>
      <div class="stat-card">
        <div class="stat-value" style="color: #e6a23c">{{ mediumCount }}</div>
        <div class="stat-label">中风险</div>
      </div>
      <div class="stat-card">
        <div class="stat-value" style="color: #67c23a">{{ lowCount }}</div>
        <div class="stat-label">低风险</div>
      </div>
      <div class="stat-card">
        <div class="stat-value">{{ pendingInboxTotal }}</div>
        <div class="stat-label">待处理事件</div>
      </div>
      <div class="stat-card">
        <div class="stat-value" style="color: #409eff">{{ runningCount }}</div>
        <div class="stat-label">Agent 任务进行中</div>
      </div>
    </div>

    <div class="panel-card" style="margin-top: 12px">
      <div class="panel-title">案件全景看板</div>
      <div class="panel-body">
        <el-table :data="cases" size="small" @row-click="goCase" class="clickable">
          <el-table-column prop="caseId" label="案件号" width="115" />
          <el-table-column prop="borrower" label="借款人" min-width="170" show-overflow-tooltip />
          <el-table-column prop="industry" label="行业" width="130" show-overflow-tooltip />
          <el-table-column label="金额" width="100">
            <template #default="{ row }">{{ fmtAmount(row.amount) }}</template>
          </el-table-column>
          <el-table-column label="阶段" width="90">
            <template #default="{ row }">
              <el-tag size="small" type="info">{{ stageText(row.stage) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="风险" width="90">
            <template #default="{ row }">
              <el-tag :type="riskTagType(row.riskLevel)" size="small">{{ riskText(row.riskLevel) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="版本" width="60">
            <template #default="{ row }">V{{ row.version }}</template>
          </el-table-column>
          <el-table-column label="任务" width="90">
            <template #default="{ row }">
              <span v-if="row.activeTask && ['queued','running','paused'].includes(row.activeTask.status)" class="running">
                {{ { queued: '排队', running: '进行', paused: '暂停' }[row.activeTask.status] }}
              </span>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
          <el-table-column label="待办" width="60">
            <template #default="{ row }">
              <el-badge v-if="row.pendingInboxCount" :value="row.pendingInboxCount" type="danger" />
              <span v-else class="muted">0</span>
            </template>
          </el-table-column>
        </el-table>
      </div>
    </div>

    <div class="panel-card" style="margin-top: 12px">
      <div class="panel-title">风险分布</div>
      <div class="panel-body bar-wrap">
        <div class="bar-item">
          <span class="bar-label">高</span>
          <div class="bar"><div class="bar-fill" style="background: #f56c6c" :style="{ width: pct(highCount) }"></div></div>
          <span class="bar-num">{{ highCount }}</span>
        </div>
        <div class="bar-item">
          <span class="bar-label">中</span>
          <div class="bar"><div class="bar-fill" style="background: #e6a23c" :style="{ width: pct(mediumCount) }"></div></div>
          <span class="bar-num">{{ mediumCount }}</span>
        </div>
        <div class="bar-item">
          <span class="bar-label">低</span>
          <div class="bar"><div class="bar-fill" style="background: #67c23a" :style="{ width: pct(lowCount) }"></div></div>
          <span class="bar-num">{{ lowCount }}</span>
        </div>
        <div class="bar-item">
          <span class="bar-label">未评</span>
          <div class="bar"><div class="bar-fill" style="background: #c0c4cc" :style="{ width: pct(unknownCount) }"></div></div>
          <span class="bar-num">{{ unknownCount }}</span>
        </div>
      </div>
    </div>

    <div class="panel-card" style="margin-top: 12px">
      <div class="head-row">
        <div class="panel-title">六类异常处置表（实时聚合）</div>
        <!-- REQ-0036/R4 + R13/B1：演示评测入口仅演示学习空间展示 -->
        <el-button v-if="isPresentation" size="small" type="primary" plain @click="openEvaluation">演示评测</el-button>
      </div>
      <div class="panel-body">
        <div v-if="loadError" class="empty-hint">六类异常数据加载失败：{{ loadError }}</div>
        <div v-else-if="!hasAnomalies" class="empty-hint">当前无待处置异常</div>
        <div v-else class="six-grid">
          <div v-for="cat in sixCategories" :key="cat.key" class="six-cell">
            <div class="six-head">
              <span class="six-title">{{ cat.label }}</span>
              <el-badge v-if="cat.rows.length" :value="cat.rows.length" :type="cat.badge" />
            </div>
            <div v-if="!cat.rows.length" class="six-empty">无</div>
            <div v-for="(row, i) in cat.rows.slice(0, 5)" :key="i"
                 class="six-row" :title="`点击前往${cat.tabName}`"
                 @click="goCaseTab(row.caseId, cat.tab)">
              <div class="six-line">
                <span class="six-main">{{ cat.text(row) }}</span>
                <el-tag
                  v-if="row.disposition" size="small" effect="plain"
                  :type="dispTag(row.disposition.status)"
                >{{ dispText(row.disposition.status) }}</el-tag>
                <el-button
                  size="small" text type="primary"
                  @click.stop="openDisposition(cat, row)"
                >处置</el-button>
              </div>
              <span class="six-meta">
                {{ row.caseId }}
                <span v-if="row.disposition"> · {{ row.disposition.owner }}（{{ row.disposition.updatedAt?.slice(5, 16) }}）</span>
              </span>
            </div>
            <div v-if="cat.rows.length > 5" class="six-more">… 共 {{ cat.rows.length }} 条</div>
            <!-- G16/R4：窗口外未来计划不进处置列表，仅提示数量与最早到期 -->
            <div v-if="cat.key === 'dueSoon' && upcomingPlans.length" class="six-upcoming">
              另有 {{ upcomingPlans.length }} 项未来计划（{{ dueSoonWindowDays }} 天窗口外<template v-if="earliestUpcoming">，最早 {{ earliestUpcoming }}</template>）
            </div>
          </div>
        </div>
      </div>
    </div>

    <!-- G13（R3）+ REQ-0043：Playbook 三类来源目录（内置模板/本案沉淀/组织共享） -->
    <div class="panel-card" style="margin-top: 12px">
      <div class="head-row">
        <div class="panel-title">Playbook 目录（{{ playbooks.length }} 个 · 三类来源）</div>
        <el-button size="small" type="primary" plain @click="openDistill">从案件沉淀新 Playbook</el-button>
      </div>
      <div class="panel-body">
        <el-tabs v-model="playbookTab">
          <el-tab-pane :label="`内置模板（${builtinPlaybooks.length}）`" name="builtin">
            <div v-if="!builtinPlaybooks.length" class="empty-hint">暂无内置模板</div>
            <el-table v-else :data="builtinPlaybooks" size="small">
              <el-table-column prop="name" label="名称" min-width="180" show-overflow-tooltip />
              <el-table-column label="版本来源" width="130">
                <template #default="{ row }">
                  <el-tag size="small" type="info" effect="plain">内置 v{{ row.version }}</el-tag>
                </template>
              </el-table-column>
              <el-table-column label="步骤" width="60">
                <template #default="{ row }">{{ (row.steps || []).length }}</template>
              </el-table-column>
              <el-table-column label="工具" width="220" show-overflow-tooltip>
                <template #default="{ row }">{{ (row.usedTools || []).map(toolText).join('、') || '—' }}</template>
              </el-table-column>
              <el-table-column prop="applicable" label="适用" min-width="160" show-overflow-tooltip />
              <el-table-column label="采用状态" width="120">
                <template #default="{ row }">
                  <el-tag size="small" :type="applyStatus(row).type" :title="applyStatus(row).title">
                    {{ applyStatus(row).text }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column label="操作" width="200">
                <template #default="{ row }">
                  <el-button size="small" text type="primary" @click="openDetail(row)">详情</el-button>
                  <el-button size="small" text type="primary" @click="openApply(row, 'adopt')">采用到案件</el-button>
                  <el-button size="small" text type="warning" @click="openApply(row, 'reject')">拒绝</el-button>
                </template>
              </el-table-column>
            </el-table>
            <div class="origin-note">内置模板随系统提供，不可被覆盖或删除；可整体采用到案件作为调查计划起点。</div>
          </el-tab-pane>
          <el-tab-pane :label="`本案沉淀（${distilledPlaybooks.length}）`" name="distilled">
            <div v-if="!distilledPlaybooks.length" class="empty-hint">暂无本案沉淀；可在调查完成后从案件周期沉淀</div>
            <el-table v-else :data="distilledPlaybooks" size="small">
              <el-table-column prop="name" label="名称" min-width="160" show-overflow-tooltip />
              <el-table-column label="来源案" width="120">
                <template #default="{ row }">{{ row.sourceCaseId || '—' }}</template>
              </el-table-column>
              <el-table-column label="版本来源" width="130">
                <template #default="{ row }">
                  <el-tag size="small" type="success" effect="plain">沉淀 v{{ row.version }}</el-tag>
                </template>
              </el-table-column>
              <el-table-column label="步骤" width="60">
                <template #default="{ row }">{{ (row.steps || []).length }}</template>
              </el-table-column>
              <el-table-column label="工具" width="200" show-overflow-tooltip>
                <template #default="{ row }">{{ (row.usedTools || []).map(toolText).join('、') || '—' }}</template>
              </el-table-column>
              <el-table-column prop="applicable" label="适用" min-width="140" show-overflow-tooltip />
              <el-table-column label="采用状态" width="120">
                <template #default="{ row }">
                  <el-tag size="small" :type="applyStatus(row).type" :title="applyStatus(row).title">
                    {{ applyStatus(row).text }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column label="操作" width="200">
                <template #default="{ row }">
                  <el-button size="small" text type="primary" @click="openDetail(row)">详情</el-button>
                  <el-button size="small" text type="primary" @click="openApply(row, 'adopt')">采用到案件</el-button>
                  <el-button size="small" text type="warning" @click="openApply(row, 'reject')">拒绝</el-button>
                </template>
              </el-table-column>
            </el-table>
            <div class="origin-note">沉淀自真实调查周期：仅收录该周期对象（排除 chat 轨迹）；采用时经验只作参考线索，不复制为事实。</div>
          </el-tab-pane>
          <el-tab-pane :label="`组织共享（${sharedPlaybooks.length}）`" name="shared">
            <div v-if="!sharedPlaybooks.length" class="empty-hint">暂无组织共享 Playbook（跨空间共享不在本版范围）</div>
            <el-table v-else :data="sharedPlaybooks" size="small">
              <el-table-column prop="name" label="名称" min-width="160" show-overflow-tooltip />
              <el-table-column prop="sourceCaseId" label="来源案" width="120" />
              <el-table-column label="版本来源" width="130">
                <template #default="{ row }">
                  <el-tag size="small" type="warning" effect="plain">共享 v{{ row.version }}</el-tag>
                </template>
              </el-table-column>
              <el-table-column label="步骤" width="60">
                <template #default="{ row }">{{ (row.steps || []).length }}</template>
              </el-table-column>
              <el-table-column label="工具" width="200" show-overflow-tooltip>
                <template #default="{ row }">{{ (row.usedTools || []).map(toolText).join('、') || '—' }}</template>
              </el-table-column>
              <el-table-column prop="applicable" label="适用" min-width="140" show-overflow-tooltip />
              <el-table-column label="采用状态" width="120">
                <template #default="{ row }">
                  <el-tag size="small" :type="applyStatus(row).type" :title="applyStatus(row).title">
                    {{ applyStatus(row).text }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column label="操作" width="200">
                <template #default="{ row }">
                  <el-button size="small" text type="primary" @click="openDetail(row)">详情</el-button>
                  <el-button size="small" text type="primary" @click="openApply(row, 'adopt')">采用到案件</el-button>
                  <el-button size="small" text type="warning" @click="openApply(row, 'reject')">拒绝</el-button>
                </template>
              </el-table-column>
            </el-table>
            <div class="origin-note">组织共享目录：由机构内审定的跨案经验（本版预留分类，可展示共享来源 Playbook）。</div>
          </el-tab-pane>
        </el-tabs>
        <!-- R14/REQ0043 余项：Playbook 详情抽屉（步骤/动作类型/责任/证据要求/完成标准） -->
        <el-drawer v-model="detailDlg.visible" :title="`Playbook 详情：${detailDlg.name || ''}`" size="520px">
          <div v-if="detailDlg.row" class="pb-detail">
            <div class="pb-meta">
              <div class="pb-meta-line">
                <span class="pb-k">来源</span>
                <span class="pb-v">
                  <el-tag size="small" type="info" effect="plain">
                    {{ originText(detailDlg.row.origin) }} v{{ detailDlg.row.version }}
                  </el-tag>
                  <span v-if="detailDlg.row.sourceCaseId" class="pb-muted"> · 源案 {{ detailDlg.row.sourceCaseId }}</span>
                  <span v-else-if="detailDlg.row.origin === 'builtin'" class="pb-muted"> · 系统内置模板</span>
                </span>
              </div>
              <div class="pb-meta-line">
                <span class="pb-k">适用</span>
                <span class="pb-v">{{ detailDlg.row.applicable || '—' }}</span>
              </div>
              <div class="pb-meta-line">
                <span class="pb-k">工具</span>
                <span class="pb-v">{{ (detailDlg.row.usedTools || []).map(toolText).join('、') || '—' }}</span>
              </div>
              <div class="pb-meta-line">
                <span class="pb-k">发布时点</span>
                <span class="pb-v">{{ detailDlg.row.createdAt || '—' }}</span>
              </div>
            </div>
            <div class="pb-steps-title">步骤详情（工具 / 人工 / 系统动作 · 责任 · 证据要求 · 完成标准）</div>
            <div v-if="!detailGroups.length" class="empty-hint">该 Playbook 无结构化步骤</div>
            <div v-for="g in detailGroups" :key="g.title" class="pb-step-group">
              <div class="pb-group-title">{{ g.title }}</div>
              <div v-for="(it, i) in g.items" :key="i" class="pb-step-item">
                <div class="pb-step-line1">
                  <el-tag size="small" :type="it.isSystem ? 'info' : (it.isManual ? 'warning' : 'success')" effect="plain">
                    {{ it.isSystem ? '系统' : it.isManual ? '人工' : it.skill ? '工具' : '系统' }}
                  </el-tag>
                  <span class="pb-goal">{{ it.goal }}</span>
                </div>
                <div v-if="it.skill" class="pb-step-sub">工具：{{ toolText(it.skill) }}</div>
                <div v-if="it.owner" class="pb-step-sub">责任：{{ it.owner }}</div>
                <div v-if="it.requiredEvidence" class="pb-step-sub">所需证据：{{ it.requiredEvidence }}</div>
                <div v-if="it.precondition" class="pb-step-sub">前置条件：{{ it.precondition }}</div>
                <div v-if="it.doneCriteria" class="pb-step-sub">完成标准：{{ it.doneCriteria }}</div>
                <div v-if="it.manualNote" class="pb-step-sub">说明：{{ it.manualNote }}</div>
              </div>
            </div>
            <div v-if="flatSteps.length" class="pb-step-group">
              <div class="pb-group-title">执行步骤（沉淀路径）</div>
              <div v-for="(s, i) in flatSteps" :key="`f${i}`" class="pb-step-item">
                <div class="pb-step-line1">
                  <el-tag size="small" type="success" effect="plain">工具</el-tag>
                  <span class="pb-goal">{{ s.description }}</span>
                </div>
                <div v-if="s.requiredEvidence" class="pb-step-sub">所需证据：{{ s.requiredEvidence }}</div>
                <div v-if="s.doneCriteria" class="pb-step-sub">完成标准：{{ s.doneCriteria }}</div>
                <div v-if="(s.expectedTools || []).length" class="pb-step-sub">工具：{{ s.expectedTools.map(toolText).join('、') }}</div>
              </div>
            </div>
          </div>
        </el-drawer>
        <div v-if="applications.length" class="apply-block">
          <div class="apply-title">采用 / 拒绝记录（{{ applications.length }} 条 · 经验为参考线索，不冒充目标案事实）</div>
          <el-table :data="applications" size="small">
            <el-table-column label="决定" width="80">
              <template #default="{ row }">
                <el-tag size="small" :type="row.decision === 'adopt' ? 'success' : 'info'">
                  {{ row.decision === 'adopt' ? '采用' : '拒绝' }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="playbookId" label="Playbook" width="130" />
            <el-table-column prop="targetCaseId" label="目标案" width="115" />
            <el-table-column prop="reason" label="理由" show-overflow-tooltip />
            <el-table-column label="生成计划" width="130">
              <template #default="{ row }">
                <span v-if="row.planId" class="mono">{{ String(row.planId).slice(0, 12) }}</span>
                <span v-else class="muted">—</span>
              </template>
            </el-table-column>
            <el-table-column prop="createdAt" label="时间" width="165" />
          </el-table>
        </div>
      </div>
    </div>

    <!-- G16：处置登记对话框 -->
    <el-dialog v-model="dispDlg.visible" title="事项处置登记" width="480px">
      <p class="dlg-target">{{ dispDlg.title }}</p>
      <el-form label-position="top" size="small">
        <el-form-item label="处置状态">
          <el-radio-group v-model="dispDlg.status">
            <el-radio value="open">待处理</el-radio>
            <el-radio value="in_progress">处置中</el-radio>
            <el-radio value="closed">已关闭</el-radio>
          </el-radio-group>
        </el-form-item>
        <div class="dlg-row">
          <el-form-item label="负责人" style="width: 180px">
            <el-input v-model="dispDlg.owner" />
          </el-form-item>
          <el-form-item label="实际截止" style="width: 160px">
            <el-input v-model="dispDlg.dueAt" placeholder="YYYY-MM-DD" />
          </el-form-item>
        </div>
        <el-form-item v-if="dispDlg.status === 'closed'" label="关闭理由（必填；关闭为管理动作，不等于证据核实或授信批准）" required>
          <el-input v-model="dispDlg.closeReason" type="textarea" :rows="2" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button size="small" @click="dispDlg.visible = false">取消</el-button>
        <el-button
          size="small" type="primary" :loading="dispDlg.submitting"
          :disabled="dispDlg.status === 'closed' && !dispDlg.closeReason.trim()"
          @click="doDisposition"
        >保存处置</el-button>
      </template>
    </el-dialog>

    <!-- G13：沉淀对话框 -->
    <el-dialog v-model="distillDlg.visible" title="从案件沉淀 Playbook（最近调查周期）" width="460px">
      <el-form label-position="top" size="small">
        <el-form-item label="来源案件" required>
          <el-select v-model="distillDlg.caseId" style="width: 100%">
            <el-option v-for="c in cases" :key="c.caseId" :value="c.caseId"
                       :label="`${c.caseId}（${c.borrower}）`" />
          </el-select>
        </el-form-item>
        <el-form-item label="名称（留空自动生成）">
          <el-input v-model="distillDlg.name" placeholder="如：收入真实性存疑核实路径" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button size="small" @click="distillDlg.visible = false">取消</el-button>
        <el-button size="small" type="primary" :loading="distillDlg.submitting" @click="doDistill">沉淀</el-button>
      </template>
    </el-dialog>

    <!-- G13：采用/拒绝对话框 -->
    <el-dialog v-model="applyDlg.visible" :title="applyDlg.decision === 'adopt' ? '采用 Playbook 到目标案件' : '拒绝该 Playbook'" width="480px">
      <p class="dlg-target">{{ applyDlg.name }}（来源案 {{ applyDlg.sourceCaseId }}）</p>
      <el-form label-position="top" size="small">
        <!-- G13/R4：拒绝同样显式选择目标案（后端两路径均要求有效目标案） -->
        <el-form-item label="目标案件（不能与来源案相同；拒绝决定同样记录在目标案审计链）" required>
          <el-select v-model="applyDlg.targetCaseId" style="width: 100%">
            <el-option
              v-for="c in cases.filter((x) => x.caseId !== applyDlg.sourceCaseId)"
              :key="c.caseId" :value="c.caseId"
              :label="`${c.caseId}（${c.borrower}）`" />
          </el-select>
        </el-form-item>
        <el-form-item label="理由（必填，进入审计链）" required>
          <el-input
            v-model="applyDlg.reason" type="textarea" :rows="3"
            :placeholder="applyDlg.decision === 'adopt'
              ? '如：目标案出现同类流水异常，参照源案核实路径调查（经验为参考线索）'
              : '如：目标案行业与风险成因不同，该路径不适用'" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button size="small" @click="applyDlg.visible = false">取消</el-button>
        <el-button
          size="small" :type="applyDlg.decision === 'adopt' ? 'primary' : 'warning'"
          :loading="applyDlg.submitting"
          :disabled="!applyDlg.reason.trim() || !applyDlg.targetCaseId"
          @click="doApply"
        >{{ applyDlg.decision === 'adopt' ? '确认采用' : '确认拒绝' }}</el-button>
      </template>
    </el-dialog>

    <!-- REQ-0036/R4：演示评测抽屉（四维度三态 / 断言明细 / 负例 / 夹具自检 / 版本身份） -->
    <el-drawer v-model="evalDlg.visible" title="演示评测报告（REQ-0036）" size="480px">
      <div v-if="evalDlg.loading" class="empty-hint">评测运行中（负例夹具自检使用独立临时库）…</div>
      <template v-else-if="evalReport">
        <div class="eval-block">
          <div class="eval-overall">
            <el-tag size="large" :type="overallTag(evalReport.summary.overall)">
              {{ overallText(evalReport.summary.overall) }}
            </el-tag>
            <span class="eval-reason">{{ evalReport.summary.overallReason }}</span>
          </div>
          <div class="eval-line">
            报告 {{ evalReport.evaluationId }} · {{ String(evalReport.generatedAt || '').replace('T', ' ').slice(0, 19) }}
          </div>
          <div class="eval-line">
            版本身份：应用 {{ evalReport.versions.appVersion }} · 种子数据 {{ evalReport.versions.seedVersion }} · 黄金数据 {{ evalReport.versions.goldenVersion }}
            <el-tag size="small" :type="evalReport.trusted ? 'success' : 'danger'">
              {{ evalReport.trusted ? '身份一致' : '身份不一致' }}
            </el-tag>
          </div>
          <div v-for="m in evalReport.trustMismatches || []" :key="m" class="eval-warn">{{ m }}</div>
        </div>
        <div class="eval-block">
          <div class="eval-sub">四维度结论（fail > pass > untested，未测维度如实展示）</div>
          <div v-for="(st, dim) in evalReport.summary.dimensions" :key="dim" class="eval-line">
            <el-tag size="small" :type="triTag(st)">{{ dimText(dim) }}：{{ triText(st) }}</el-tag>
          </div>
        </div>
        <div class="eval-block">
          <div class="eval-sub">五组断言（含语义支持对象数）</div>
          <div v-for="g in evalReport.assertions" :key="g.key" class="eval-line">
            <el-tag size="small" :type="g.pass ? 'success' : 'danger'">{{ g.pass ? '通过' : '未通过' }}</el-tag>
            <span>{{ g.name }}（检查 {{ g.checked }} · 违规 {{ g.violations }}）</span>
            <div v-if="g.note" class="muted">{{ g.note }}</div>
            <div v-if="g.scopeNote" class="muted eval-scope">{{ g.scopeNote }}</div>
            <div v-for="c in (g.checks || []).filter((x) => !x.pass)" :key="c.check" class="eval-warn">
              {{ c.scope }}：{{ c.detail }}
            </div>
          </div>
        </div>
        <div class="eval-block">
          <div class="eval-sub">负例检测器（主库应全部为 0）</div>
          <div v-for="d in evalReport.negativeDetectors" :key="d.key" class="eval-line">
            <el-tag size="small" :type="d.count ? 'danger' : 'success'">{{ d.count }}</el-tag>
            <span>{{ d.name }}</span>
          </div>
        </div>
        <div class="eval-block">
          <div class="eval-sub">负例夹具自检（独立临时库，应全部检出）</div>
          <div class="eval-line">
            {{ evalReport.summary.negativeFixturesDetected }} / {{ evalReport.summary.negativeFixturesTotal }} 检出
            <el-tag size="small" :type="evalReport.negativeFixtures.passed ? 'success' : 'danger'">
              {{ evalReport.negativeFixtures.passed ? '全部检出' : '存在漏检' }}
            </el-tag>
          </div>
          <div v-for="s in evalReport.negativeFixtures.scenarios || []" :key="s.scenario" class="eval-line">
            <el-tag size="small" :type="s.detected ? 'success' : 'danger'">{{ s.detected ? '检出' : '漏检' }}</el-tag>
            <span>{{ s.name }}</span>
          </div>
        </div>
        <div class="eval-block">
          <div class="eval-sub">计时（真实任务起止，无数据记未验证）</div>
          <!-- R7-C2-3：三个度量分开命名——Agent耗时 / 相对人工发现提前量 / 事件→版本耗时，避免把演示假设当成实测提前量 -->
          <div class="eval-line muted">
            Agent 平均 {{ fmtSeconds(evalReport.summary.avgAgentMinutes != null ? evalReport.summary.avgAgentMinutes * 60 : null) }}
            （{{ evalReport.summary.agentTimingStatus === 'measured' ? '实测' : '未验证' }}）
            · 事件接收→版本落地 {{ fmtSeconds(evalReport.summary.avgEventToVersionSeconds) }}
            （{{ evalReport.summary.eventToVersionStatus === 'measured' ? '实测' : '未验证' }}）
          </div>
          <div class="eval-line muted">
            相对人工发现提前量 {{ evalReport.summary.avgLeadTimeMinutes ?? '—' }} 分钟
            （{{ evalReport.summary.leadTimeStatus === 'measured' ? '实测·人工基线为演示假设，非生产统计' : '未验证' }}）
          </div>
          <div class="eval-line muted">{{ evalReport.note }}</div>
        </div>
      </template>
      <div v-else class="empty-hint">尚未运行评测</div>
    </el-drawer>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { api, getWorkspace } from '@/api'
import { riskText, riskTagType, stageText, fmtAmount, toolText, taskKindText, stepText, bizText } from '@/composables'

// R13/B1（REQ-0038/0028@r3）：演示评测入口仅演示学习空间展示（响应式跟随工作空间切换）
const isPresentation = ref(getWorkspace() === 'presentation')

const cases = ref([])
const anomalyData = ref(null)
const loadError = ref('')
const playbooks = ref([])
const applications = ref([])
// REQ-0043：Playbook 三类来源分组
const playbookTab = ref('builtin')
const builtinPlaybooks = computed(() => playbooks.value.filter((p) => p.origin === 'builtin'))
const distilledPlaybooks = computed(() => playbooks.value.filter((p) => p.origin !== 'builtin' && p.origin !== 'shared'))
const sharedPlaybooks = computed(() => playbooks.value.filter((p) => p.origin === 'shared'))
/** R16：Playbook 采用状态聚合（可读/已采用/已拒绝；执行态不在本批范围） */
const applyStats = computed(() => {
  const byPb = {}
  applications.value.forEach((a) => {
    if (!a.playbookId) return
    const cur = byPb[a.playbookId] || { adopt: 0, reject: 0, targets: [] }
    if (a.decision === 'adopt') {
      cur.adopt += 1
      if (a.targetCaseId && !cur.targets.includes(a.targetCaseId)) cur.targets.push(a.targetCaseId)
    } else if (a.decision === 'reject') {
      cur.reject += 1
    }
    byPb[a.playbookId] = cur
  })
  return byPb
})
function applyStatus(row) {
  const s = applyStats.value[row.playbookId]
  if (!s || (!s.adopt && !s.reject)) return { text: '未采用', type: 'info', title: '' }
  if (s.adopt) return { text: `已采用（${s.adopt} 次）`, type: 'success', title: `目标案：${s.targets.join('、')}` }
  return { text: `已拒绝（${s.reject} 次）`, type: 'warning', title: '' }
}
const dispDlg = ref({ visible: false, submitting: false, itemKey: '', category: '', title: '',
                       caseId: '', status: 'in_progress', owner: '信贷管理岗', dueAt: '', closeReason: '' })
const distillDlg = ref({ visible: false, submitting: false, caseId: '', name: '' })
const applyDlg = ref({ visible: false, submitting: false, playbookId: '', name: '',
                       sourceCaseId: '', targetCaseId: '', decision: 'adopt', reason: '' })
// R14/REQ0043 余项：Playbook 详情抽屉（三类来源共用）
const detailDlg = ref({ visible: false, name: '', row: null })
// REQ-0036/R4：演示评测抽屉状态
const evalDlg = ref({ visible: false, loading: false })
const evalReport = ref(null)
let timer = null
let wsTimer = null

const highCount = computed(() => cases.value.filter((c) => c.riskLevel === 'high').length)
const mediumCount = computed(() => cases.value.filter((c) => c.riskLevel === 'medium').length)
const lowCount = computed(() => cases.value.filter((c) => c.riskLevel === 'low').length)
const unknownCount = computed(() => cases.value.filter((c) => c.riskLevel === 'unknown' || !c.riskLevel).length)
const pendingInboxTotal = computed(() => cases.value.reduce((s, c) => s + (c.pendingInboxCount || 0), 0))
const runningCount = computed(() =>
  cases.value.filter((c) => c.activeTask && ['queued', 'running', 'paused'].includes(c.activeTask.status)).length)

function pct(n) {
  const total = cases.value.length || 1
  return `${Math.round((n / total) * 100)}%`
}

/** R7-C2-3：秒级耗时展示（短耗时不用"0.0 分钟"表述） */
function fmtSeconds(sec) {
  if (sec == null) return '—'
  if (sec < 60) return `${Math.round(sec * 10) / 10} 秒`
  if (sec < 3600) return `${(Math.round(sec / 6) / 10).toFixed(1)} 分钟`
  const h = Math.floor(sec / 3600)
  const m = Math.round((sec % 3600) / 60)
  return `${h} 小时${m ? ` ${m} 分` : ''}`
}

function goCase(row) {
  // 无路由模式：仅提示选择；实际案件切换在左侧列表
  window.dispatchEvent(new CustomEvent('select-case', { detail: row.caseId }))
}

function goCaseId(caseId) {
  if (caseId) window.dispatchEvent(new CustomEvent('select-case', { detail: caseId }))
}

function dispText(s) {
  return { open: '待处理', in_progress: '处置中', closed: '已关闭' }[s] || s
}
function dispTag(s) {
  return { open: 'info', in_progress: 'primary', closed: 'success' }[s] || 'info'
}

/** G16：打开处置登记（预填既有处置，刷新可恢复） */
function openDisposition(cat, row) {
  const d = row.disposition || {}
  dispDlg.value = {
    visible: true, submitting: false,
    itemKey: row.itemKey || '', category: cat.label, title: cat.text(row),
    caseId: row.caseId || '',
    status: d.status || 'in_progress',
    owner: d.owner || '信贷管理岗',
    dueAt: (d.dueAt || '').slice(0, 10),
    closeReason: d.closeReason || '',
  }
}

async function doDisposition() {
  const fm = dispDlg.value
  fm.submitting = true
  try {
    await api.post('/api/dashboard/disposition', {
      itemKey: fm.itemKey, category: fm.category, title: fm.title,
      status: fm.status, owner: fm.owner,
      dueAt: fm.dueAt || null, closeReason: fm.closeReason,
      caseId: fm.caseId, operator: '信贷管理岗',
    })
    ElMessage.success('处置已登记（写入审计，刷新可恢复）')
    fm.visible = false
    load()
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    fm.submitting = false
  }
}

function openDistill() {
  distillDlg.value = {
    visible: true, submitting: false,
    caseId: cases.value[0]?.caseId || '', name: '',
  }
}

async function doDistill() {
  const fm = distillDlg.value
  if (!fm.caseId) {
    ElMessage.warning('请选择来源案件')
    return
  }
  fm.submitting = true
  try {
    const r = await api.post('/api/playbooks/distill', {
      caseId: fm.caseId, name: fm.name,
    })
    ElMessage.success(`已沉淀：${r.name || r.playbookId}（${(r.steps || []).length} 步）`)
    fm.visible = false
    loadPlaybooks()
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    fm.submitting = false
  }
}

function openApply(row, decision) {
  applyDlg.value = {
    visible: true, submitting: false,
    playbookId: row.playbookId, name: row.name,
    sourceCaseId: row.sourceCaseId || '',
    targetCaseId: '', decision, reason: '',
  }
}

/** R14/REQ0043 余项：详情抽屉——步骤分组/动作类型/责任/证据要求/完成标准 */
function openDetail(row) {
  detailDlg.value = { visible: true, name: row.name, row }
}

function originText(o) {
  return { builtin: '内置模板', case_distilled: '本案沉淀', shared: '组织共享' }[o] || o || '—'
}

/** 结构化分组步骤（type=plan 的 title/items） */
const detailGroups = computed(() => {
  const row = detailDlg.value.row
  if (!row) return []
  return (row.steps || [])
    .filter((s) => s.type === 'plan' && Array.isArray(s.items))
    .map((s) => ({
      title: s.title || '步骤',
      items: s.items.map((it) => ({
        goal: it.goal || '',
        skill: it.skill || '',
        isManual: it.type === 'manual',
        isSystem: it.type === 'system' || (!it.skill && it.type !== 'plan' && it.type !== 'manual'),
        owner: it.owner || '',
        requiredEvidence: it.requiredEvidence || '',
        precondition: it.precondition || '',
        doneCriteria: it.doneCriteria || '',
        manualNote: it.manualNote || '',
      })),
    }))
})

/** 扁平结构步骤（seed 旧沉淀：step/description/requiredEvidence/doneCriteria） */
const flatSteps = computed(() => {
  const row = detailDlg.value.row
  if (!row) return []
  return (row.steps || [])
    .filter((s) => s.type !== 'plan' && (s.description || s.requiredEvidence))
    .map((s) => ({
      description: s.description || `步骤 ${s.step ?? ''}`,
      requiredEvidence: s.requiredEvidence || '',
      doneCriteria: s.doneCriteria || '',
      expectedTools: Array.isArray(s.expectedTools) ? s.expectedTools : [],
    }))
})

async function doApply() {
  const fm = applyDlg.value
  fm.submitting = true
  try {
    const r = await api.post(`/api/playbooks/${fm.playbookId}/apply`, {
      targetCaseId: fm.targetCaseId,
      decision: fm.decision,
      reason: fm.reason.trim(),
      operator: '信贷调查岗',
    })
    ElMessage.success(fm.decision === 'adopt'
      ? `已采用到 ${fm.targetCaseId}（生成调查计划 ${String(r.planId || '').slice(0, 12)}）`
      : '已记录拒绝决定')
    fm.visible = false
    loadPlaybooks()
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    fm.submitting = false
  }
}

async function loadPlaybooks() {
  playbooks.value = await api.get('/api/playbooks').catch(() => [])
  applications.value = await api.get('/api/playbook-applications').catch(() => [])
}

/** R4/B3：六类异常按类别跳转对应页签（事件→行动链页面可达） */
function goCaseTab(caseId, tab) {
  if (caseId && tab) {
    window.dispatchEvent(new CustomEvent('go-tab', { detail: { caseId, tab } }))
  }
}

/** G16：六类异常处置表（消费后端 /api/dashboard 统一口径） */
const sixCategories = computed(() => {
  const d = anomalyData.value || {}
  return [
    {
      key: 'highRiskChanges', label: '高风险变化', badge: 'danger', rows: d.highRiskChanges || [],
      tab: 'risk', tabName: '风险状态',
      text: (r) => `${r.borrower}：${humanText(r.reason)}`,
    },
    {
      key: 'investigations', label: '进行中/失败调查', badge: 'primary', rows: d.investigations || [],
      tab: 'investigation', tabName: '调查工作台',
      text: (r) => `${r.borrower} · ${taskKindText(r.kind)}（${taskStatusText(r.status)}）${r.currentStep ? '：' + stepText(r.currentStep) : ''}`,
    },
    {
      key: 'pendingHypotheses', label: '待验证假设', badge: 'warning', rows: d.pendingHypotheses || [],
      tab: 'evidence', tabName: '证据与假设',
      text: (r) => `${r.borrower}：${bizText(String(r.statement || '')).slice(0, 42)}…`,
    },
    {
      key: 'pendingHumanEvents', label: '待人工确认事件', badge: 'danger', rows: d.pendingHumanEvents || [],
      tab: 'postloan', tabName: '贷后监测收件箱',
      text: (r) => `${r.borrower}：${r.title}`,
    },
    {
      key: 'dueSoon', label: '即将逾期', badge: 'warning', rows: d.dueSoon || [],
      tab: 'postloan', tabName: '贷后处置任务',
      text: (r) => `${r.borrower}：${r.subject}（${r.isOverdue ? '已逾期' : '窗口内'}，截止 ${String(r.dueDate || r.deadline || '').slice(0, 10)}）`,
    },
    {
      key: 'gateBlockedCases', label: '门禁阻断', badge: 'danger', rows: d.gateBlockedCases || [],
      tab: 'approval', tabName: '审批与合同',
      text: (r) => `${r.borrower}：${humanText((r.reasons || []).join('；') || '放款门禁阻断')}`,
    },
  ]
})
const hasAnomalies = computed(() => sixCategories.value.some((c) => c.rows.length))

/** G16/R4：窗口外未来计划（不进处置列表，仅计数提示） */
const upcomingPlans = computed(() => anomalyData.value?.upcomingPlans || [])
const dueSoonWindowDays = computed(() => anomalyData.value?.dueSoonWindowDays || 30)
const earliestUpcoming = computed(() => {
  const ds = upcomingPlans.value.map((p) => p.dueDate).filter(Boolean).sort()
  return ds[0] || ''
})

/** REQ-0036/R4：运行演示评测（后端独立临时库负例夹具自检） */
async function openEvaluation() {
  evalDlg.value.visible = true
  evalDlg.value.loading = true
  try {
    evalReport.value = await api.post('/api/evaluation/run', {})
  } catch (e) {
    ElMessage.error(e.message)
    evalReport.value = null
  } finally {
    evalDlg.value.loading = false
  }
}

function dimText(d) {
  return { structural: '结构', temporal: '时序', semantic: '语义', controlLoop: '控制闭环' }[d] || d
}
function triText(s) {
  return { pass: '通过', fail: '失败', untested: '未测' }[s] || s
}
function triTag(s) {
  return { pass: 'success', fail: 'danger', untested: 'info' }[s] || 'info'
}
function overallTag(s) {
  return { PASS: 'success', FAIL: 'danger', UNTRUSTED: 'warning' }[s] || 'info'
}
function overallText(s) {
  return { PASS: '通过', FAIL: '未通过', UNTRUSTED: '身份不匹配' }[s] || '待评测'
}
function taskStatusText(s) {
  return {
    queued: '排队中', running: '进行中', paused: '已暂停', interrupted: '已中断',
    completed: '已完成', failed: '失败', cancelled: '已取消',
  }[s] || '状态未知'
}
/** 后端聚合文案中的英文等级/阶段转中文（只影响展示） */
function humanText(s) {
  return bizText(String(s || '')
    .replace(/\b(high|medium|low|unknown)\b/g,
      (m) => ({ high: '高风险', medium: '中风险', low: '低风险', unknown: '未评估' }[m]))
    .replace(/(intake|investigating|awaiting_materials|approved|rejected|post_loan|watchlist|closed)\b/g,
      (m) => stageText(m)))
}

async function load() {
  try {
    cases.value = await api.get('/api/cases')
  } catch {
    /* ignore */
  }
  try {
    anomalyData.value = await api.get('/api/dashboard')
    loadError.value = ''
  } catch {
    loadError.value = '请检查后端 /api/dashboard'
  }
  loadPlaybooks()
}

onMounted(() => {
  load()
  timer = setInterval(load, 5000)
  // 工作空间由 App.vue 顶栏切换（localStorage 同步），轮询刷新演示入口可见性
  wsTimer = setInterval(() => {
    isPresentation.value = getWorkspace() === 'presentation'
  }, 1000)
})
onBeforeUnmount(() => {
  clearInterval(timer)
  clearInterval(wsTimer)
})
</script>

<style scoped>
.dash-row {
  display: flex;
  gap: 12px;
  flex-wrap: wrap;
}
.stat-card {
  flex: 1;
  min-width: 120px;
  background: #fff;
  border: 1px solid #e4e7ed;
  border-radius: 8px;
  padding: 14px 16px;
  text-align: center;
}
.stat-value {
  font-size: 26px;
  font-weight: 700;
  color: #303133;
}
.stat-label {
  margin-top: 4px;
  font-size: 12px;
  color: #909399;
}
.muted { color: #909399; }
.running { color: #409eff; font-size: 12px; }
.clickable :deep(tbody tr) { cursor: pointer; }
.head-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}
.six-line {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}
.six-line .six-main {
  flex: 1;
  min-width: 0;
}
.mono {
  font-family: monospace;
  font-size: 12px;
  color: #909399;
}
.dlg-target {
  font-size: 13px;
  color: #303133;
  margin: 0 0 10px;
}
.dlg-row {
  display: flex;
  gap: 12px;
}
.apply-block {
  margin-top: 14px;
  border-top: 1px dashed #e4e7ed;
  padding-top: 10px;
}
.apply-title {
  font-size: 13px;
  font-weight: 600;
  color: #303133;
  margin-bottom: 8px;
}
.origin-note {
  margin-top: 8px;
  font-size: 12px;
  color: #909399;
  line-height: 1.6;
}
/* R14/REQ0043 余项：Playbook 详情抽屉 */
.pb-detail {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.pb-meta {
  border: 1px solid #e4e7ed;
  border-radius: 6px;
  padding: 8px 12px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.pb-meta-line {
  display: flex;
  gap: 10px;
  font-size: 13px;
}
.pb-k {
  flex: 0 0 64px;
  color: #909399;
}
.pb-v {
  color: #303133;
  word-break: break-all;
}
.pb-muted {
  color: #909399;
}
.pb-steps-title {
  font-size: 13px;
  font-weight: 600;
  color: #409eff;
}
.pb-step-group {
  border: 1px solid #e4e7ed;
  border-radius: 6px;
  padding: 8px 12px;
}
.pb-group-title {
  font-size: 13px;
  font-weight: 600;
  color: #303133;
  margin-bottom: 6px;
}
.pb-step-item {
  padding: 6px 0;
  border-top: 1px dashed #ebeef5;
}
.pb-step-item:first-of-type {
  border-top: none;
}
.pb-step-line1 {
  display: flex;
  align-items: center;
  gap: 8px;
}
.pb-goal {
  font-size: 13px;
  color: #303133;
}
.pb-step-sub {
  font-size: 12px;
  color: #606266;
  margin: 2px 0 0 26px;
  line-height: 1.6;
}
.bar-wrap {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.bar-item {
  display: flex;
  align-items: center;
  gap: 10px;
}
.bar-label { width: 32px; color: #606266; }
.bar {
  flex: 1;
  height: 14px;
  background: #f0f2f5;
  border-radius: 7px;
  overflow: hidden;
}
.bar-fill {
  height: 100%;
  border-radius: 7px;
  transition: width 0.4s;
}
.bar-num { width: 30px; text-align: right; color: #606266; }
.six-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(320px, 1fr));
  gap: 10px;
}
.six-cell {
  border: 1px solid #e4e7ed;
  border-radius: 6px;
  padding: 10px 12px;
  background: #fff;
  min-height: 88px;
}
.six-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 8px;
}
.six-title {
  font-size: 13px;
  font-weight: 600;
  color: #303133;
}
.six-empty {
  font-size: 12px;
  color: #c0c4cc;
}
.six-row {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 5px 6px;
  margin-bottom: 4px;
  border-radius: 4px;
  cursor: pointer;
}
.six-row:hover {
  background: #f5f7fa;
}
.six-main {
  font-size: 13px;
  color: #303133;
  line-height: 1.5;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.six-meta {
  font-size: 12px;
  color: #909399;
}
.six-more {
  font-size: 12px;
  color: #909399;
}
.six-upcoming {
  margin-top: 6px;
  padding-top: 6px;
  border-top: 1px dashed #e4e7ed;
  font-size: 12px;
  color: #909399;
  line-height: 1.6;
}
.eval-block {
  margin-bottom: 18px;
}
.eval-overall {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  margin-bottom: 8px;
}
.eval-reason {
  font-size: 13px;
  color: #303133;
  line-height: 1.7;
}
.eval-line {
  display: flex;
  align-items: flex-start;
  gap: 6px;
  font-size: 13px;
  color: #606266;
  line-height: 1.9;
  flex-wrap: wrap;
}
.eval-line.muted { color: #909399; }
.eval-sub {
  font-size: 13px;
  font-weight: 600;
  color: #303133;
  margin-bottom: 6px;
  padding-bottom: 4px;
  border-bottom: 1px dashed #e4e7ed;
}
.eval-warn {
  font-size: 12.5px;
  color: #f56c6c;
  line-height: 1.6;
  word-break: break-all;
}
.eval-scope {
  font-size: 12px;
  line-height: 1.6;
  word-break: break-all;
}
</style>

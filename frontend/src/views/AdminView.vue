<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import {
  ElButton,
  ElEmpty,
  ElMessage,
  ElOption,
  ElPagination,
  ElSelect,
  ElSwitch,
  ElTable,
  ElTableColumn,
  ElTabPane,
  ElTabs,
  ElTag,
} from 'element-plus'
import 'element-plus/es/components/button/style/css'
import 'element-plus/es/components/empty/style/css'
import 'element-plus/es/components/message/style/css'
import 'element-plus/es/components/option/style/css'
import 'element-plus/es/components/pagination/style/css'
import 'element-plus/es/components/select/style/css'
import 'element-plus/es/components/switch/style/css'
import 'element-plus/es/components/table/style/css'
import 'element-plus/es/components/table-column/style/css'
import 'element-plus/es/components/tab-pane/style/css'
import 'element-plus/es/components/tabs/style/css'
import 'element-plus/es/components/tag/style/css'
import { adminApi, evalApi, orgApi } from '@/api'
import { errorMessage } from '@/api/http'
import {
  formatCompact,
  formatDateTime,
  formatDayLabel,
  formatLatency,
  formatNumber,
  formatPercent,
  roleLabel,
} from '@/utils/format'
import type { AdminUser, AuditLog, Dashboard, Department, EvalCase, EvalRun, Role } from '@/types/api'

const activeTab = ref('dashboard')
const dashboard = ref<Dashboard | null>(null)
const dashLoading = ref(false)
const dashError = ref('')

const statCards = computed(() => {
  const d = dashboard.value
  if (!d) return []
  return [
    {
      label: '累计问答',
      value: formatNumber(d.questionCount),
      sub: `今日 ${formatNumber(d.todayQuestions)}`,
    },
    { label: '检索命中率', value: formatPercent(d.hitRate), sub: `拒答 ${formatNumber(d.refusedCount)} 次` },
    {
      label: '累计 Token',
      value: formatCompact(d.totalTokens),
      sub: '按知识库分布见下',
    },
    {
      label: '文档 / 片段',
      value: `${formatNumber(d.docCount)} / ${formatCompact(d.chunkCount)}`,
      sub: `${formatNumber(d.kbCount)} 个知识库`,
    },
    { label: 'MCP 调用', value: formatNumber(d.mcpCallCount), sub: '工具调用累计' },
    { label: '注册用户', value: formatNumber(d.userCount), sub: '全部部门' },
  ]
})

const maxDayCount = computed(() =>
  Math.max(1, ...(dashboard.value?.questionsByDay.map((d) => d.count) ?? [1])),
)
const maxKbTokens = computed(() => Math.max(1, ...(dashboard.value?.tokenByKb.map((d) => d.tokens) ?? [1])))

async function loadDashboard(): Promise<void> {
  dashLoading.value = true
  dashError.value = ''
  try {
    dashboard.value = await adminApi.dashboard()
  } catch (err) {
    dashError.value = errorMessage(err, '看板数据加载失败')
  } finally {
    dashLoading.value = false
  }
}

// ---------- 用户管理 ----------
const users = ref<AdminUser[]>([])
const departments = ref<Department[]>([])
const usersLoading = ref(false)
const usersError = ref('')
const userPage = ref(1)
const userPageSize = ref(10)
const pagedUsers = computed(() =>
  users.value.slice((userPage.value - 1) * userPageSize.value, userPage.value * userPageSize.value),
)
const savingUserId = ref<number | null>(null)
const ROLE_OPTIONS: Role[] = ['SYS_ADMIN', 'DEPT_ADMIN', 'EMPLOYEE']

async function loadUsers(): Promise<void> {
  usersLoading.value = true
  usersError.value = ''
  try {
    const [u, d] = await Promise.all([adminApi.users(), orgApi.departments()])
    users.value = u
    departments.value = d
  } catch (err) {
    usersError.value = errorMessage(err, '用户列表加载失败')
  } finally {
    usersLoading.value = false
  }
}

async function saveUser(row: unknown): Promise<void> {
  const user = row as AdminUser
  savingUserId.value = user.id
  try {
    // 清空部门选择（null/undefined）走 clearDepartment 显式清除，与“未传部门”区分
    const clearDepartment = user.departmentId === null || user.departmentId === undefined
    const updated = await adminApi.updateUser(user.id, {
      role: user.role,
      departmentId: clearDepartment ? null : user.departmentId,
      clearDepartment,
      enabled: user.enabled,
    })
    Object.assign(user, updated)
    ElMessage.success(`用户「${user.displayName}」已更新`)
  } catch (err) {
    ElMessage.error(errorMessage(err, '更新用户失败'))
    await loadUsers()
  } finally {
    savingUserId.value = null
  }
}

// ---------- 效果评估 ----------
const evalCases = ref<EvalCase[]>([])
const evalRuns = ref<EvalRun[]>([])
const latestRun = ref<EvalRun | null>(null)
const evalLoading = ref(false)
const evalError = ref('')
const evalRunning = ref(false)
const casePage = ref(1)
const casePageSize = ref(10)
const pagedCases = computed(() =>
  evalCases.value.slice((casePage.value - 1) * casePageSize.value, casePage.value * casePageSize.value),
)
const resultPage = ref(1)
const resultPageSize = ref(10)
const pagedResults = computed(() =>
  (latestRun.value?.results ?? []).slice(
    (resultPage.value - 1) * resultPageSize.value,
    resultPage.value * resultPageSize.value,
  ),
)
const runPage = ref(1)
const runPageSize = ref(10)
const pagedRuns = computed(() =>
  evalRuns.value.slice((runPage.value - 1) * runPageSize.value, runPage.value * runPageSize.value),
)

/** 新指标存在才展示（旧运行记录无此字段）。 */
const extraMetrics = computed(() => {
  const run = latestRun.value
  if (!run) return []
  const items: { label: string; value: string }[] = []
  if (typeof run.top1Accuracy === 'number')
    items.push({ label: 'Top1 准确率', value: formatPercent(run.top1Accuracy) })
  if (typeof run.mrr === 'number') items.push({ label: 'MRR', value: run.mrr.toFixed(3) })
  if (typeof run.refusalPrecision === 'number')
    items.push({ label: '拒答精确率（P）', value: formatPercent(run.refusalPrecision) })
  if (typeof run.refusalRecall === 'number')
    items.push({ label: '拒答召回率（R）', value: formatPercent(run.refusalRecall) })
  return items
})

async function loadEval(): Promise<void> {
  evalLoading.value = true
  evalError.value = ''
  try {
    const [cases, runs] = await Promise.all([evalApi.cases(), evalApi.runs()])
    evalCases.value = cases
    evalRuns.value = runs
    if (runs.length && !latestRun.value) latestRun.value = runs[0]
  } catch (err) {
    evalError.value = errorMessage(err, '评估数据加载失败')
  } finally {
    evalLoading.value = false
  }
}

async function runEval(): Promise<void> {
  evalRunning.value = true
  try {
    latestRun.value = await evalApi.run()
    resultPage.value = 1
    ElMessage.success('评估运行完成')
    evalRuns.value = await evalApi.runs()
  } catch (err) {
    ElMessage.error(errorMessage(err, '评估运行失败'))
  } finally {
    evalRunning.value = false
  }
}

function viewRun(row: unknown): void {
  latestRun.value = row as EvalRun
  resultPage.value = 1
}

function keywordsText(row: unknown): string {
  const c = row as EvalCase
  return Array.isArray(c.expectedKeywords) ? c.expectedKeywords.join('、') : c.expectedKeywords
}

// ---------- 审计日志 ----------
const auditLogs = ref<AuditLog[]>([])
const auditLoading = ref(false)
const auditUnavailable = ref(false)
const auditError = ref('')
const auditPage = ref(1)
const auditPageSize = ref(10)
const pagedAudit = computed(() =>
  auditLogs.value.slice((auditPage.value - 1) * auditPageSize.value, auditPage.value * auditPageSize.value),
)

async function loadAudit(): Promise<void> {
  auditLoading.value = true
  auditError.value = ''
  try {
    auditLogs.value = await adminApi.auditLogs(100)
    auditUnavailable.value = false
    auditPage.value = 1
  } catch (err) {
    // 审计日志加载失败时降级提示并可重试，不阻塞其他页签
    auditUnavailable.value = true
    auditError.value = errorMessage(err, '审计日志加载失败')
    auditLogs.value = []
  } finally {
    auditLoading.value = false
  }
}

const loadedTabs = new Set<string>()
function onTabChange(name: string | number): void {
  const tab = String(name)
  if (loadedTabs.has(tab)) return
  loadedTabs.add(tab)
  if (tab === 'users') void loadUsers()
  else if (tab === 'eval') void loadEval()
  else if (tab === 'audit') void loadAudit()
}

onMounted(loadDashboard)
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1>管理端</h1>
        <p class="sub">问答运营看板、用户与权限、效果评估与审计日志（仅系统管理员）。</p>
      </div>
      <ElButton @click="loadDashboard">刷新看板</ElButton>
    </div>

    <ElTabs v-model="activeTab" @tab-change="onTabChange">
      <ElTabPane label="运营看板" name="dashboard">
        <p v-if="dashLoading && !dashboard" class="mut">看板加载中…</p>
        <div v-else-if="dashError && !dashboard" class="card state-box">
          <p class="state-error">{{ dashError }}</p>
          <ElButton size="small" @click="loadDashboard">重试</ElButton>
        </div>
        <template v-else-if="dashboard">
          <div class="stat-grid">
            <div v-for="card in statCards" :key="card.label" class="card stat-card">
              <p class="stat-label">{{ card.label }}</p>
              <p class="stat-value">{{ card.value }}</p>
              <p class="mut">{{ card.sub }}</p>
            </div>
          </div>

          <div class="two-col">
            <section class="card card-pad">
              <div class="card-title"><span>近 14 日问答量</span></div>
              <div v-if="dashboard.questionsByDay.length" class="bar-chart">
                <div v-for="day in dashboard.questionsByDay" :key="day.date" class="bar-col">
                  <span class="bar-count">{{ day.count }}</span>
                  <span
                    class="bar"
                    :style="{ height: `${Math.max(3, (day.count / maxDayCount) * 100)}%` }"
                    :title="`${day.date}：${day.count} 次`"
                  ></span>
                  <span class="bar-day">{{ formatDayLabel(day.date) }}</span>
                </div>
              </div>
              <ElEmpty v-else description="暂无问答数据" />
            </section>

            <section class="card card-pad">
              <div class="card-title"><span>Token 按知识库分布</span></div>
              <div v-if="dashboard.tokenByKb.length" class="bar-rows">
                <div v-for="item in dashboard.tokenByKb" :key="item.kbName" class="bar-row">
                  <span class="bar-label">{{ item.kbName }}</span>
                  <span class="bar-track">
                    <span class="bar-fill" :style="{ width: `${(item.tokens / maxKbTokens) * 100}%` }"></span>
                  </span>
                  <span class="bar-value">{{ formatCompact(item.tokens) }}</span>
                </div>
              </div>
              <ElEmpty v-else description="暂无用量数据" />
            </section>
          </div>

          <section class="card card-pad">
            <div class="card-title"><span>热门问题</span></div>
            <ElTable v-if="dashboard.topQuestions.length" :data="dashboard.topQuestions">
              <ElTableColumn type="index" label="#" width="56" />
              <ElTableColumn prop="question" label="问题" min-width="320" />
              <ElTableColumn label="提问次数" width="120" align="right">
                <template #default="{ row }">{{ formatNumber(row.count) }}</template>
              </ElTableColumn>
            </ElTable>
            <ElEmpty v-else description="暂无热门问题" />
          </section>
        </template>
        <div v-else class="card state-box">
          <p class="mut">看板暂无数据。</p>
          <ElButton size="small" @click="loadDashboard">刷新</ElButton>
        </div>
      </ElTabPane>

      <ElTabPane label="用户管理" name="users">
        <section class="card card-pad">
          <div class="card-title">
            <span>全部用户</span>
            <ElButton size="small" @click="loadUsers">刷新</ElButton>
          </div>
          <div v-if="usersError && !usersLoading" class="state-box">
            <p class="state-error">{{ usersError }}</p>
            <ElButton size="small" @click="loadUsers">重试</ElButton>
          </div>
          <ElTable v-else v-loading="usersLoading" :data="pagedUsers" stripe>
            <ElTableColumn label="用户" min-width="170">
              <template #default="{ row }">
                <p class="cell-main">{{ row.displayName }}</p>
                <p class="mut cell-sub">{{ row.username }}</p>
              </template>
            </ElTableColumn>
            <ElTableColumn label="角色" width="180">
              <template #default="{ row }">
                <ElSelect v-model="row.role" style="width: 150px" @change="saveUser(row)">
                  <ElOption v-for="r in ROLE_OPTIONS" :key="r" :label="roleLabel(r)" :value="r" />
                </ElSelect>
              </template>
            </ElTableColumn>
            <ElTableColumn label="部门" width="200">
              <template #default="{ row }">
                <ElSelect
                  v-model="row.departmentId"
                  clearable
                  placeholder="未分配"
                  style="width: 170px"
                  @change="saveUser(row)"
                >
                  <ElOption v-for="d in departments" :key="d.id" :label="d.name" :value="d.id" />
                </ElSelect>
              </template>
            </ElTableColumn>
            <ElTableColumn label="状态" width="130">
              <template #default="{ row }">
                <ElSwitch
                  v-model="row.enabled"
                  :loading="savingUserId === row.id"
                  active-text="启用"
                  inactive-text="停用"
                  @change="saveUser(row)"
                />
              </template>
            </ElTableColumn>
            <template #empty>
              <ElEmpty :description="usersLoading ? '用户加载中…' : '暂无用户'" />
            </template>
          </ElTable>
          <ElPagination
            v-if="!usersError && users.length > userPageSize"
            v-model:current-page="userPage"
            v-model:page-size="userPageSize"
            class="table-pager"
            layout="total, sizes, prev, pager, next"
            :page-sizes="[10, 20, 50]"
            :total="users.length"
          />
          <p class="mut hint">
            角色、部门与启停修改即时生效；清空部门即移出部门（未分配前仅可访问公开知识库）；停用后该用户将无法登录，历史问答与审计记录保留。
          </p>
        </section>
      </ElTabPane>

      <ElTabPane label="效果评估" name="eval">
        <section class="card card-pad block">
          <div class="card-title">
            <span>标注集（{{ evalCases.length }} 条）</span>
            <ElButton type="primary" :loading="evalRunning" @click="runEval">
              {{ evalRunning ? '评估运行中…' : '一键运行评估' }}
            </ElButton>
          </div>
          <div v-if="evalError && !evalLoading" class="state-box">
            <p class="state-error">{{ evalError }}</p>
            <ElButton size="small" @click="loadEval">重试</ElButton>
          </div>
          <ElTable v-else v-loading="evalLoading" :data="pagedCases" stripe>
            <ElTableColumn prop="question" label="问题" min-width="280" />
            <ElTableColumn prop="expectedDocTitle" label="期望命中文档" min-width="180" />
            <ElTableColumn label="期望关键词" min-width="180">
              <template #default="{ row }">{{ keywordsText(row) || '—' }}</template>
            </ElTableColumn>
            <ElTableColumn label="应拒答" width="90">
              <template #default="{ row }">
                <ElTag v-if="row.shouldRefuse" type="warning" size="small">应拒答</ElTag>
                <span v-else class="mut">否</span>
              </template>
            </ElTableColumn>
            <ElTableColumn prop="departmentCode" label="部门" width="110" />
            <template #empty>
              <ElEmpty :description="evalLoading ? '标注集加载中…' : '暂无标注用例'" />
            </template>
          </ElTable>
          <ElPagination
            v-if="!evalError && evalCases.length > casePageSize"
            v-model:current-page="casePage"
            v-model:page-size="casePageSize"
            class="table-pager"
            layout="total, sizes, prev, pager, next"
            :page-sizes="[10, 20, 50]"
            :total="evalCases.length"
          />
        </section>

        <section v-if="latestRun" class="card card-pad block">
          <div class="card-title">
            <span>最近一次评估结果</span>
            <span class="mut">{{ formatDateTime(latestRun.createdAt) }}</span>
          </div>
          <div class="eval-stats">
            <div>
              <p class="stat-value">{{ formatPercent(latestRun.hitRate) }}</p>
              <p class="mut">命中率（应答用例命中 {{ latestRun.hitCount }} 条）</p>
            </div>
            <div>
              <p class="stat-value">{{ formatPercent(latestRun.citationAccuracy) }}</p>
              <p class="mut">引用准确率</p>
            </div>
            <div>
              <p class="stat-value">{{ formatPercent(latestRun.refusalAccuracy) }}</p>
              <p class="mut">拒答准确率</p>
            </div>
            <div v-for="metric in extraMetrics" :key="metric.label">
              <p class="stat-value">{{ metric.value }}</p>
              <p class="mut">{{ metric.label }}</p>
            </div>
          </div>
          <ElTable :data="pagedResults" stripe>
            <ElTableColumn prop="question" label="问题" min-width="260" />
            <ElTableColumn label="命中" width="120">
              <template #default="{ row }">
                <!-- 应拒答用例不以“未命中”标红：正确拒答为成功，未拒答才是问题 -->
                <ElTag v-if="row.shouldRefuse && row.refused" type="success" size="small"> 正确拒答 </ElTag>
                <ElTag v-else-if="row.shouldRefuse" type="danger" size="small">未拒答</ElTag>
                <ElTag v-else-if="row.skipped" type="info" size="small">已跳过</ElTag>
                <ElTag v-else :type="row.hit ? 'success' : 'danger'" size="small">
                  {{ row.hit ? '命中' : '未命中' }}
                </ElTag>
              </template>
            </ElTableColumn>
            <ElTableColumn label="拒答" width="90">
              <template #default="{ row }">
                <ElTag v-if="row.refused" type="warning" size="small">已拒答</ElTag>
                <span v-else class="mut">否</span>
              </template>
            </ElTableColumn>
            <ElTableColumn label="引用正确" width="100">
              <template #default="{ row }">
                {{ row.citationOk ? '是' : '否' }}
              </template>
            </ElTableColumn>
            <ElTableColumn label="Top1 文档" min-width="180">
              <template #default="{ row }">{{ row.topDocTitle || '—' }}</template>
            </ElTableColumn>
            <ElTableColumn label="耗时" width="100" align="right">
              <template #default="{ row }">
                {{ formatLatency(row.latencyMs) }}
              </template>
            </ElTableColumn>
          </ElTable>
          <ElPagination
            v-if="latestRun.results.length > resultPageSize"
            v-model:current-page="resultPage"
            v-model:page-size="resultPageSize"
            class="table-pager"
            layout="total, sizes, prev, pager, next"
            :page-sizes="[10, 20, 50]"
            :total="latestRun.results.length"
          />
        </section>

        <section class="card card-pad">
          <div class="card-title"><span>评估历史</span></div>
          <ElTable v-if="evalRuns.length" :data="pagedRuns" stripe>
            <ElTableColumn label="运行时间" width="170">
              <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
            </ElTableColumn>
            <ElTableColumn label="用例数" width="90" align="right">
              <template #default="{ row }">{{ row.total }}</template>
            </ElTableColumn>
            <ElTableColumn label="命中率" width="110" align="right">
              <template #default="{ row }">{{ formatPercent(row.hitRate) }}</template>
            </ElTableColumn>
            <ElTableColumn label="引用准确率" width="120" align="right">
              <template #default="{ row }">{{ formatPercent(row.citationAccuracy) }}</template>
            </ElTableColumn>
            <ElTableColumn label="拒答准确率" width="120" align="right">
              <template #default="{ row }">{{ formatPercent(row.refusalAccuracy) }}</template>
            </ElTableColumn>
            <ElTableColumn label="操作" width="110">
              <template #default="{ row }">
                <ElButton link type="primary" @click="viewRun(row)"> 查看明细 </ElButton>
              </template>
            </ElTableColumn>
          </ElTable>
          <ElPagination
            v-if="evalRuns.length > runPageSize"
            v-model:current-page="runPage"
            v-model:page-size="runPageSize"
            class="table-pager"
            layout="total, sizes, prev, pager, next"
            :page-sizes="[10, 20, 50]"
            :total="evalRuns.length"
          />
          <ElEmpty v-else-if="!evalRuns.length" description="尚未运行评估" />
        </section>
      </ElTabPane>

      <ElTabPane label="审计日志" name="audit">
        <section class="card card-pad">
          <div class="card-title">
            <span>审计日志</span>
            <ElButton size="small" @click="loadAudit">刷新</ElButton>
          </div>
          <div v-if="auditUnavailable && !auditLoading" class="state-box">
            <p class="state-error">{{ auditError || '审计日志暂不可用' }}</p>
            <ElButton size="small" @click="loadAudit">重试</ElButton>
          </div>
          <ElTable v-else v-loading="auditLoading" :data="pagedAudit" stripe max-height="520">
            <ElTableColumn label="时间" width="170">
              <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
            </ElTableColumn>
            <ElTableColumn prop="username" label="操作者" width="140" />
            <ElTableColumn prop="action" label="动作" width="180" />
            <ElTableColumn prop="detail" label="详情" min-width="260" show-overflow-tooltip />
            <template #empty>
              <ElEmpty :description="auditLoading ? '审计日志加载中…' : '暂无审计日志'" />
            </template>
          </ElTable>
          <ElPagination
            v-if="!auditUnavailable && auditLogs.length > auditPageSize"
            v-model:current-page="auditPage"
            v-model:page-size="auditPageSize"
            class="table-pager"
            layout="total, sizes, prev, pager, next"
            :page-sizes="[10, 20, 50]"
            :total="auditLogs.length"
          />
        </section>
      </ElTabPane>
    </ElTabs>
  </div>
</template>

<style scoped>
.stat-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(172px, 1fr));
  gap: 14px;
  margin-bottom: 18px;
}
.stat-card {
  padding: 18px;
}
.stat-label {
  font-size: 13px;
  color: var(--muted);
  font-weight: 600;
}
.stat-value {
  font-size: 27px;
  font-weight: 700;
  color: var(--navy);
  margin: 4px 0 2px;
}
.two-col {
  display: grid;
  grid-template-columns: 1.2fr 1fr;
  gap: 18px;
  margin-bottom: 18px;
  align-items: stretch;
}
.bar-chart {
  display: flex;
  align-items: flex-end;
  gap: 10px;
  height: 190px;
  padding-top: 8px;
}
.bar-col {
  flex: 1;
  height: 100%;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: flex-end;
  gap: 6px;
}
.bar {
  width: min(44px, 80%);
  border-radius: 6px 6px 0 0;
  background: linear-gradient(180deg, var(--accent-bright), var(--accent));
  min-height: 4px;
  transition: height 0.4s;
}
.bar-count {
  font-size: 12.5px;
  font-weight: 650;
  color: var(--navy);
}
.bar-day {
  font-size: 12px;
  color: var(--muted);
}
.bar-rows {
  display: grid;
  gap: 12px;
  align-content: start;
}
.bar-row {
  display: grid;
  grid-template-columns: 120px 1fr 60px;
  gap: 10px;
  align-items: center;
  font-size: 13px;
}
.bar-label {
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  color: #33465c;
}
.bar-track {
  height: 10px;
  border-radius: 99px;
  background: #eef2f7;
  overflow: hidden;
}
.bar-fill {
  display: block;
  height: 100%;
  border-radius: 99px;
  background: linear-gradient(90deg, var(--navy-2), var(--accent));
}
.bar-value {
  text-align: right;
  color: var(--muted);
}
.block {
  margin-bottom: 18px;
}
.cell-main {
  font-weight: 600;
}
.cell-sub {
  font-size: 12px;
}
.hint {
  margin-top: 14px;
}
.eval-stats {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(170px, 1fr));
  gap: 14px;
  margin-bottom: 16px;
}
@media (max-width: 900px) {
  .two-col {
    grid-template-columns: 1fr;
  }
}
</style>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import {
  ElButton,
  ElDialog,
  ElDrawer,
  ElEmpty,
  ElInput,
  ElMessage,
  ElMessageBox,
  ElOption,
  ElPagination,
  ElProgress,
  ElSelect,
  ElTable,
  ElTableColumn,
  ElTag,
} from 'element-plus'
import 'element-plus/es/components/button/style/css'
import 'element-plus/es/components/dialog/style/css'
import 'element-plus/es/components/drawer/style/css'
import 'element-plus/es/components/empty/style/css'
import 'element-plus/es/components/input/style/css'
import 'element-plus/es/components/message/style/css'
import 'element-plus/es/components/message-box/style/css'
import 'element-plus/es/components/option/style/css'
import 'element-plus/es/components/pagination/style/css'
import 'element-plus/es/components/progress/style/css'
import 'element-plus/es/components/select/style/css'
import 'element-plus/es/components/table/style/css'
import 'element-plus/es/components/table-column/style/css'
import 'element-plus/es/components/tag/style/css'
import { docApi, kbApi, orgApi } from '@/api'
import { errorMessage } from '@/api/http'
import { useAuthStore } from '@/stores/auth'
import { docStatusLabel, formatBytes, formatDateTime, formatNumber, visibilityLabel } from '@/utils/format'
import { validateUploadFile } from '@/utils/validate'
import type { Department, DocChunk, KbDocument, KnowledgeBase } from '@/types/api'

const auth = useAuthStore()

const kbs = ref<KnowledgeBase[]>([])
const departments = ref<Department[]>([])
const docs = ref<KbDocument[]>([])
const loading = ref(false)
const kbsLoading = ref(false)
const kbsError = ref('')
const docsError = ref('')
const docPage = ref(1)
const docPageSize = ref(10)
const pagedDocs = computed(() =>
  docs.value.slice((docPage.value - 1) * docPageSize.value, docPage.value * docPageSize.value),
)
/** 可上传目标：系统管理员全部；部门管理员仅本部门知识库（与后端管理权一致，避免选到必 404 的库）。 */
const manageableKbs = computed(() =>
  auth.isAdmin
    ? kbs.value
    : kbs.value.filter((kb) => kb.departmentId !== null && kb.departmentId === auth.user?.departmentId),
)
const filterKbId = ref<number | undefined>(undefined)
const keyword = ref('')
const filterStatus = ref<string | undefined>(undefined)
let pollTimer: number | undefined

const STATUS_OPTIONS = ['QUEUED', 'PARSING', 'SPLITTING', 'EMBEDDING', 'DONE', 'FAILED']
const hasProcessing = computed(() =>
  docs.value.some((d) => ['QUEUED', 'PARSING', 'SPLITTING', 'EMBEDDING'].includes(d.status)),
)

async function loadKbs(): Promise<void> {
  kbsLoading.value = true
  kbsError.value = ''
  try {
    kbs.value = await kbApi.list()
  } catch (err) {
    kbsError.value = errorMessage(err, '知识库列表加载失败')
  } finally {
    kbsLoading.value = false
  }
}

async function loadDocs(showLoading = true): Promise<void> {
  if (showLoading) loading.value = true
  try {
    docs.value = await docApi.list({
      kbId: filterKbId.value,
      keyword: keyword.value.trim() || undefined,
      status: filterStatus.value,
    })
    docsError.value = ''
    const maxPage = Math.max(1, Math.ceil(docs.value.length / docPageSize.value))
    if (docPage.value > maxPage) docPage.value = maxPage
  } catch (err) {
    if (showLoading) docsError.value = errorMessage(err, '文档列表加载失败')
  } finally {
    loading.value = false
  }
}

function schedulePoll(): void {
  window.clearTimeout(pollTimer)
  if (!hasProcessing.value) return
  pollTimer = window.setTimeout(async () => {
    await loadDocs(false)
    schedulePoll()
  }, 3000)
}

onMounted(async () => {
  await Promise.all([loadKbs(), loadDocs()])
  schedulePoll()
  if (auth.canManageDocs) {
    try {
      departments.value = await orgApi.departments()
    } catch {
      departments.value = []
    }
  }
})
onBeforeUnmount(() => window.clearTimeout(pollTimer))

function applyFilters(): void {
  docPage.value = 1
  void loadDocs().then(schedulePoll)
}

function selectKb(kb: KnowledgeBase): void {
  filterKbId.value = filterKbId.value === kb.id ? undefined : kb.id
  applyFilters()
}

function statusTagType(status: string): 'success' | 'warning' | 'danger' | 'info' {
  if (status === 'READY') return 'success'
  if (status === 'FAILED') return 'danger'
  if (status === 'PENDING') return 'info'
  return 'warning'
}

// ---------- 新建知识库 ----------
const kbDialog = ref(false)
const kbForm = ref({
  name: '',
  description: '',
  departmentId: undefined as number | undefined,
  visibility: 'DEPARTMENT',
})
const kbSaving = ref(false)

async function createKb(): Promise<void> {
  if (!kbForm.value.name.trim()) {
    ElMessage.warning('请输入知识库名称')
    return
  }
  kbSaving.value = true
  try {
    await kbApi.create({
      name: kbForm.value.name.trim(),
      description: kbForm.value.description.trim(),
      departmentId: kbForm.value.departmentId,
      visibility: kbForm.value.visibility,
    })
    ElMessage.success('知识库已创建')
    kbDialog.value = false
    kbForm.value = { name: '', description: '', departmentId: undefined, visibility: 'DEPARTMENT' }
    await loadKbs()
  } catch (err) {
    ElMessage.error(errorMessage(err, '创建知识库失败'))
  } finally {
    kbSaving.value = false
  }
}

// ---------- 上传 ----------
const uploadDialog = ref(false)
const uploadKbId = ref<number | undefined>(undefined)
const uploadTitle = ref('')
const uploadFile = ref<File | null>(null)
const dragOver = ref(false)
const uploading = ref(false)
const fileInput = ref<HTMLInputElement | null>(null)

function openUpload(): void {
  uploadKbId.value =
    manageableKbs.value.find((kb) => kb.id === filterKbId.value)?.id ?? manageableKbs.value[0]?.id
  uploadTitle.value = ''
  uploadFile.value = null
  uploadDialog.value = true
}

function pickFile(file: File | undefined): void {
  if (!file) return
  const error = validateUploadFile(file)
  if (error) {
    ElMessage.error(error)
    return
  }
  uploadFile.value = file
  if (!uploadTitle.value) uploadTitle.value = file.name.replace(/\.[^.]+$/, '')
}

function onDrop(event: DragEvent): void {
  dragOver.value = false
  pickFile(event.dataTransfer?.files?.[0])
}

async function submitUpload(): Promise<void> {
  if (!uploadFile.value) {
    ElMessage.warning('请先选择要上传的文件')
    return
  }
  if (!uploadKbId.value) {
    ElMessage.warning('请选择目标知识库')
    return
  }
  uploading.value = true
  try {
    await docApi.upload(uploadFile.value, uploadKbId.value, uploadTitle.value.trim())
    ElMessage.success('上传成功，文档处理中')
    uploadDialog.value = false
    await Promise.all([loadDocs(), loadKbs()])
    schedulePoll()
  } catch (err) {
    ElMessage.error(errorMessage(err, '上传失败'))
  } finally {
    uploading.value = false
  }
}

// ---------- 文档操作 ----------
const retryingId = ref<number | null>(null)

async function retryDoc(row: unknown): Promise<void> {
  const doc = row as KbDocument
  retryingId.value = doc.id
  try {
    await docApi.retry(doc.id)
    ElMessage.success('已重新提交处理')
    await loadDocs(false)
    schedulePoll()
  } catch (err) {
    ElMessage.error(errorMessage(err, '重试失败'))
  } finally {
    retryingId.value = null
  }
}

async function deleteDoc(row: unknown): Promise<void> {
  const doc = row as KbDocument
  try {
    await ElMessageBox.confirm(
      `删除文档「${doc.title}」？其全部片段将从知识库移除，问答将不再引用。`,
      '删除文档',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  try {
    await docApi.remove(doc.id)
    ElMessage.success('文档已删除')
    await Promise.all([loadDocs(false), loadKbs()])
  } catch (err) {
    ElMessage.error(errorMessage(err, '删除失败'))
  }
}

// ---------- 片段预览 ----------
const chunkDrawer = ref(false)
const chunkDoc = ref<KbDocument | null>(null)
const chunks = ref<DocChunk[]>([])
const chunksLoading = ref(false)
const chunksError = ref('')

async function previewChunks(row: unknown): Promise<void> {
  const doc = row as KbDocument
  chunkDoc.value = doc
  chunkDrawer.value = true
  chunksLoading.value = true
  chunksError.value = ''
  chunks.value = []
  try {
    chunks.value = await docApi.chunks(doc.id)
  } catch (err) {
    chunksError.value = errorMessage(err, '片段加载失败')
  } finally {
    chunksLoading.value = false
  }
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1>知识库与文档</h1>
        <p class="sub">文档入库后自动解析、分段为片段并向量化，问答仅检索你有权访问的范围。</p>
      </div>
      <div v-if="auth.canManageDocs" class="toolbar">
        <ElButton @click="kbDialog = true">新建知识库</ElButton>
        <ElButton type="primary" @click="openUpload">上传文档</ElButton>
      </div>
    </div>

    <div v-if="kbsLoading" class="card card-pad mut kb-state">知识库加载中…</div>
    <div v-else-if="kbsError" class="card state-box kb-state">
      <p class="state-error">{{ kbsError }}</p>
      <ElButton size="small" @click="loadKbs">重试</ElButton>
    </div>
    <div v-else class="kb-grid">
      <button
        v-for="kb in kbs"
        :key="kb.id"
        type="button"
        class="card kb-card"
        :class="{ selected: filterKbId === kb.id }"
        @click="selectKb(kb)"
      >
        <div class="kb-card-head">
          <span class="kb-name">{{ kb.name }}</span>
          <ElTag size="small" type="info">{{ visibilityLabel(kb.visibility) }}</ElTag>
        </div>
        <p class="kb-desc">{{ kb.description || '暂无说明' }}</p>
        <p class="kb-meta">
          {{ kb.departmentName || '全公司' }} · {{ formatNumber(kb.docCount) }} 篇文档 ·
          {{ formatNumber(kb.chunkCount) }} 个片段
        </p>
      </button>
      <div v-if="!kbs.length" class="card card-pad mut">暂无可访问的知识库，请联系管理员开通。</div>
    </div>

    <section class="card card-pad doc-section">
      <div class="card-title">
        <span>文档{{ filterKbId ? `（已按知识库筛选）` : '' }}</span>
        <div class="toolbar">
          <ElSelect
            v-model="filterKbId"
            clearable
            placeholder="全部知识库"
            class="filter-select"
            @change="applyFilters"
          >
            <ElOption v-for="kb in kbs" :key="kb.id" :label="kb.name" :value="kb.id" />
          </ElSelect>
          <ElSelect
            v-model="filterStatus"
            clearable
            placeholder="全部状态"
            class="filter-select"
            @change="applyFilters"
          >
            <ElOption v-for="s in STATUS_OPTIONS" :key="s" :label="docStatusLabel(s)" :value="s" />
          </ElSelect>
          <ElInput
            v-model="keyword"
            clearable
            placeholder="搜索标题 / 文件名"
            class="filter-input"
            @keyup.enter="applyFilters"
            @clear="applyFilters"
          />
          <ElButton @click="applyFilters">查询</ElButton>
        </div>
      </div>

      <div v-if="docsError && !loading" class="state-box">
        <p class="state-error">{{ docsError }}</p>
        <ElButton size="small" @click="applyFilters">重试</ElButton>
      </div>
      <ElTable v-else v-loading="loading" :data="pagedDocs" stripe>
        <ElTableColumn label="文档" min-width="240">
          <template #default="{ row }">
            <p class="doc-title">{{ row.title }}</p>
            <p class="mut doc-sub">{{ row.fileName }} · {{ formatBytes(row.sizeBytes) }}</p>
            <p v-if="row.status === 'FAILED' && row.errorMessage" class="doc-error">{{ row.errorMessage }}</p>
          </template>
        </ElTableColumn>
        <ElTableColumn prop="kbName" label="知识库" width="150" />
        <ElTableColumn label="状态" width="170">
          <template #default="{ row }">
            <ElTag :type="statusTagType(row.status)" size="small">{{ docStatusLabel(row.status) }}</ElTag>
            <ElProgress
              v-if="['QUEUED', 'PARSING', 'SPLITTING', 'EMBEDDING'].includes(row.status)"
              :percentage="Math.min(100, Math.max(0, row.progress))"
              :stroke-width="6"
              class="doc-progress"
            />
          </template>
        </ElTableColumn>
        <ElTableColumn label="片段数" width="90" align="right">
          <template #default="{ row }">{{ formatNumber(row.chunkCount) }}</template>
        </ElTableColumn>
        <ElTableColumn prop="uploaderName" label="上传者" width="110" />
        <ElTableColumn label="上传时间" width="150">
          <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
        </ElTableColumn>
        <ElTableColumn label="操作" width="190" fixed="right">
          <template #default="{ row }">
            <ElButton link type="primary" :disabled="row.chunkCount === 0" @click="previewChunks(row)">
              片段预览
            </ElButton>
            <ElButton
              v-if="auth.canManageDocs && row.status === 'FAILED'"
              link
              type="warning"
              :loading="retryingId === row.id"
              @click="retryDoc(row)"
            >
              重试
            </ElButton>
            <ElButton v-if="auth.canManageDocs" link type="danger" @click="deleteDoc(row)">删除</ElButton>
          </template>
        </ElTableColumn>
        <template #empty>
          <ElEmpty :description="loading ? '文档加载中…' : '暂无文档'" />
        </template>
      </ElTable>
      <ElPagination
        v-if="!docsError && docs.length > docPageSize"
        v-model:current-page="docPage"
        v-model:page-size="docPageSize"
        class="table-pager"
        layout="total, sizes, prev, pager, next"
        :page-sizes="[10, 20, 50]"
        :total="docs.length"
      />
      <p v-if="!auth.canManageDocs" class="mut perm-hint">
        你当前为只读权限：可查看文档与片段，上传、重试与删除需部门管理员或系统管理员操作。
      </p>
    </section>

    <ElDialog v-model="kbDialog" title="新建知识库" width="min(480px, 92vw)">
      <div class="form-grid">
        <label>名称<ElInput v-model="kbForm.name" placeholder="如：人力资源制度库" /></label>
        <label
          >说明<ElInput
            v-model="kbForm.description"
            type="textarea"
            :rows="3"
            placeholder="知识库覆盖范围说明"
        /></label>
        <label>
          所属部门
          <ElSelect v-model="kbForm.departmentId" clearable placeholder="不选为全公司" style="width: 100%">
            <ElOption v-for="d in departments" :key="d.id" :label="d.name" :value="d.id" />
          </ElSelect>
        </label>
        <label>
          可见范围
          <ElSelect v-model="kbForm.visibility" style="width: 100%">
            <ElOption label="全员可见" value="PUBLIC" />
            <ElOption label="本部门可见" value="DEPARTMENT" />
            <ElOption label="仅管理员" value="PRIVATE" />
          </ElSelect>
        </label>
      </div>
      <template #footer>
        <ElButton @click="kbDialog = false">取消</ElButton>
        <ElButton type="primary" :loading="kbSaving" @click="createKb">创建</ElButton>
      </template>
    </ElDialog>

    <ElDialog v-model="uploadDialog" title="上传文档" width="min(560px, 94vw)">
      <div class="form-grid">
        <label>
          目标知识库
          <ElSelect v-model="uploadKbId" placeholder="请选择知识库" style="width: 100%">
            <ElOption v-for="kb in manageableKbs" :key="kb.id" :label="kb.name" :value="kb.id" />
          </ElSelect>
          <span v-if="!manageableKbs.length" class="mut"> 暂无你可管理的知识库，请联系系统管理员开通。 </span>
        </label>
        <label>文档标题<ElInput v-model="uploadTitle" placeholder="默认取文件名" /></label>
        <div
          class="dropzone"
          :class="{ over: dragOver }"
          role="button"
          tabindex="0"
          aria-label="选择要上传的文件"
          @dragover.prevent="dragOver = true"
          @dragleave="dragOver = false"
          @drop.prevent="onDrop"
          @click="fileInput?.click()"
          @keydown.enter.prevent="fileInput?.click()"
          @keydown.space.prevent="fileInput?.click()"
        >
          <input
            ref="fileInput"
            type="file"
            accept=".pdf,.docx,.md,.markdown,.txt"
            hidden
            @change="pickFile(($event.target as HTMLInputElement).files?.[0])"
          />
          <template v-if="uploadFile">
            <p class="drop-file">{{ uploadFile.name }}</p>
            <p class="mut">{{ formatBytes(uploadFile.size) }} · 点击可更换文件</p>
          </template>
          <template v-else>
            <p class="drop-main">将文件拖到此处，或点击选择</p>
            <p class="mut">支持 PDF、Word（.docx）、Markdown、纯文本，单个文件不超过 20 MB</p>
          </template>
        </div>
      </div>
      <template #footer>
        <ElButton @click="uploadDialog = false">取消</ElButton>
        <ElButton type="primary" :loading="uploading" @click="submitUpload">开始上传</ElButton>
      </template>
    </ElDialog>

    <ElDrawer
      v-model="chunkDrawer"
      :title="chunkDoc ? `片段预览 · ${chunkDoc.title}` : '片段预览'"
      size="min(640px, 94vw)"
    >
      <p v-if="chunksLoading" class="mut">片段加载中…</p>
      <div v-else-if="chunksError" class="state-box">
        <p class="state-error">{{ chunksError }}</p>
        <ElButton v-if="chunkDoc" size="small" @click="previewChunks(chunkDoc)">重试</ElButton>
      </div>
      <ElEmpty v-else-if="!chunks.length" description="该文档暂无片段" />
      <div v-else class="chunk-list">
        <article v-for="chunk in chunks" :key="chunk.id" class="chunk-item">
          <header>
            <span class="chunk-idx">#{{ chunk.chunkIndex + 1 }}</span>
            <span v-if="chunk.section" class="chunk-section">{{ chunk.section }}</span>
            <span class="mut">{{ formatNumber(chunk.tokenCount) }} tokens</span>
          </header>
          <p>{{ chunk.content }}</p>
        </article>
      </div>
    </ElDrawer>
  </div>
</template>

<style scoped>
.kb-state {
  margin-bottom: 18px;
}
.kb-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(min(272px, 100%), 1fr));
  gap: 14px;
  margin-bottom: 18px;
}
.kb-card {
  text-align: left;
  padding: 18px;
  display: grid;
  gap: 8px;
  transition:
    border-color 0.15s,
    box-shadow 0.15s;
}
.kb-card:hover {
  border-color: var(--accent-bright);
}
.kb-card.selected {
  border-color: var(--accent);
  box-shadow: 0 0 0 3px var(--accent-soft);
}
.kb-card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.kb-name {
  font-size: 15.5px;
  font-weight: 650;
  color: var(--navy);
}
.kb-desc {
  font-size: 13px;
  color: var(--muted);
  line-height: 1.6;
  min-height: 42px;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
.kb-meta {
  font-size: 12.5px;
  color: var(--faint);
}
.doc-section {
  overflow-x: auto;
  max-width: 100%;
  min-width: 0;
}
.filter-select {
  width: 160px;
}
.filter-input {
  width: 200px;
}
.doc-title {
  font-weight: 600;
  font-size: 14px;
}
.doc-sub {
  font-size: 12px;
}
.doc-error {
  color: var(--danger);
  font-size: 12px;
  margin-top: 2px;
}
.doc-progress {
  margin-top: 6px;
}
.perm-hint {
  margin-top: 14px;
}
.form-grid {
  display: grid;
  gap: 16px;
}
.form-grid label {
  display: grid;
  gap: 7px;
  font-size: 13.5px;
  font-weight: 600;
  color: #33465c;
}
.dropzone {
  border: 1.5px dashed #c3d2e3;
  border-radius: 12px;
  padding: 30px 18px;
  text-align: center;
  cursor: pointer;
  background: #fbfcfe;
  transition:
    border-color 0.15s,
    background 0.15s;
}
.dropzone.over,
.dropzone:hover {
  border-color: var(--accent);
  background: var(--accent-soft);
}
.drop-main {
  font-weight: 600;
  color: var(--navy);
  margin-bottom: 6px;
}
.drop-file {
  font-weight: 600;
  color: var(--navy);
  margin-bottom: 6px;
  word-break: break-all;
}
.chunk-list {
  display: grid;
  gap: 12px;
}
.chunk-item {
  border: 1px solid var(--line);
  border-radius: 10px;
  padding: 14px 16px;
  background: #fbfcfe;
}
.chunk-item header {
  display: flex;
  gap: 10px;
  align-items: center;
  margin-bottom: 8px;
  font-size: 12.5px;
}
.chunk-idx {
  font-weight: 700;
  color: var(--accent);
}
.chunk-section {
  background: #eef2f7;
  border-radius: 99px;
  padding: 1px 9px;
  color: #33465c;
}
.chunk-item p {
  font-size: 13.5px;
  line-height: 1.75;
  white-space: pre-wrap;
  word-break: break-word;
}
@media (max-width: 820px) {
  .filter-select,
  .filter-input {
    width: 100%;
  }
  .card-title {
    flex-direction: column;
    align-items: stretch;
  }
}
</style>

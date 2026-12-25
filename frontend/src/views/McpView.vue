<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import {
  ElAlert,
  ElButton,
  ElDialog,
  ElEmpty,
  ElInput,
  ElMessage,
  ElMessageBox,
  ElPagination,
  ElTable,
  ElTableColumn,
  ElTag,
} from 'element-plus'
import 'element-plus/es/components/alert/style/css'
import 'element-plus/es/components/button/style/css'
import 'element-plus/es/components/dialog/style/css'
import 'element-plus/es/components/empty/style/css'
import 'element-plus/es/components/input/style/css'
import 'element-plus/es/components/message/style/css'
import 'element-plus/es/components/message-box/style/css'
import 'element-plus/es/components/pagination/style/css'
import 'element-plus/es/components/table/style/css'
import 'element-plus/es/components/table-column/style/css'
import 'element-plus/es/components/tag/style/css'
import { mcpApi } from '@/api'
import { errorMessage } from '@/api/http'
import { formatDateTime, formatLatency, formatNumber, maskedKeyLabel } from '@/utils/format'
import type { McpAudit, McpKey, McpTool } from '@/types/api'

const tools = ref<McpTool[]>([])
const audit = ref<McpAudit[]>([])
const keys = ref<McpKey[]>([])
const loading = ref(false)
const loadError = ref('')
const auditPage = ref(1)
const auditPageSize = ref(10)
const pagedAudit = computed(() =>
  audit.value.slice((auditPage.value - 1) * auditPageSize.value, auditPage.value * auditPageSize.value),
)
const expandedTool = ref<string>('')

const keyDialog = ref(false)
const keyName = ref('')
const creatingKey = ref(false)
const createdKey = ref('')
const createdKeyExpiresAt = ref<string | null>(null)

const endpoint = computed(() => `${window.location.origin}/mcp`)

const curlExample = computed(
  () => `curl -X POST ${endpoint.value} \\
  -H "Content-Type: application/json" \\
  -H "X-Api-Key: <你的 API Key>" \\
  -d '{
    "jsonrpc": "2.0",
    "id": 1,
    "method": "tools/call",
    "params": {
      "name": "search_knowledge",
      "arguments": { "query": "差旅报销标准是什么", "topK": 5 }
    }
  }'`,
)

const clientExample = computed(
  () => `{
  "mcpServers": {
    "zhiku": {
      "url": "${endpoint.value}",
      "headers": {
        "X-Api-Key": "<你的 API Key>"
      }
    }
  }
}`,
)

function schemaText(tool: McpTool): string {
  if (typeof tool.inputSchema === 'string') {
    try {
      return JSON.stringify(JSON.parse(tool.inputSchema), null, 2)
    } catch {
      return tool.inputSchema
    }
  }
  return JSON.stringify(tool.inputSchema, null, 2)
}

function schemaProps(tool: McpTool): { name: string; type: string; required: boolean; desc: string }[] {
  let schema: Record<string, unknown>
  try {
    schema =
      typeof tool.inputSchema === 'string'
        ? (JSON.parse(tool.inputSchema) as Record<string, unknown>)
        : tool.inputSchema
  } catch {
    return []
  }
  const props = (schema.properties ?? {}) as Record<string, Record<string, unknown>>
  const required = new Set(Array.isArray(schema.required) ? (schema.required as string[]) : [])
  return Object.entries(props).map(([name, def]) => ({
    name,
    type: typeof def.type === 'string' ? def.type : 'any',
    required: required.has(name),
    desc: typeof def.description === 'string' ? def.description : '',
  }))
}

async function load(): Promise<void> {
  loading.value = true
  loadError.value = ''
  try {
    const [t, a, k] = await Promise.all([mcpApi.tools(), mcpApi.audit(50), mcpApi.keys()])
    tools.value = t
    audit.value = a
    keys.value = k
    auditPage.value = 1
  } catch (err) {
    loadError.value = errorMessage(err, 'MCP 数据加载失败')
  } finally {
    loading.value = false
  }
}

function keyExpiryLabel(row: unknown): string {
  const key = row as McpKey
  if (!key.expiresAt) return '未设置过期'
  const expired = new Date(key.expiresAt).getTime() < Date.now()
  return `${formatDateTime(key.expiresAt)}${expired ? '（已过期）' : ''}`
}

onMounted(load)

async function copyText(text: string, label: string): Promise<void> {
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success(`${label}已复制`)
  } catch {
    ElMessage.warning('复制失败，请手动选中文本复制')
  }
}

async function createKey(): Promise<void> {
  if (!keyName.value.trim()) {
    ElMessage.warning('请为 API Key 填写名称（如：部门智能体）')
    return
  }
  creatingKey.value = true
  try {
    const created = await mcpApi.createKey(keyName.value.trim())
    createdKey.value = created.apiKey
    createdKeyExpiresAt.value = created.expiresAt ?? null
    keyName.value = ''
    keys.value = await mcpApi.keys()
  } catch (err) {
    ElMessage.error(errorMessage(err, '创建 API Key 失败'))
  } finally {
    creatingKey.value = false
  }
}

function closeKeyDialog(): void {
  keyDialog.value = false
  createdKey.value = ''
  createdKeyExpiresAt.value = null
}

async function deleteKey(row: unknown): Promise<void> {
  const key = row as McpKey
  try {
    await ElMessageBox.confirm(
      `删除 API Key「${key.name}」？使用该密钥的客户端将立即无法调用。`,
      '删除密钥',
      {
        type: 'warning',
        confirmButtonText: '删除',
        cancelButtonText: '取消',
      },
    )
  } catch {
    return
  }
  try {
    await mcpApi.removeKey(key.id)
    keys.value = keys.value.filter((k) => k.id !== key.id)
    ElMessage.success('API Key 已删除')
  } catch (err) {
    ElMessage.error(errorMessage(err, '删除失败'))
  }
}

function auditTagType(status: string): 'success' | 'danger' | 'info' {
  if (status === 'SUCCESS' || status === 'OK') return 'success'
  if (status === 'FAILED' || status === 'ERROR' || status === 'DENIED') return 'danger'
  return 'info'
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1>MCP 工具</h1>
        <p class="sub">
          知识库通过 Model Context Protocol 开放给内部智能体，调用按你的部门权限隔离并全量审计。
        </p>
      </div>
      <ElButton @click="load">刷新</ElButton>
    </div>

    <section class="card card-pad block">
      <div class="card-title">
        <span>可用工具</span><span class="mut">共 {{ tools.length }} 个</span>
      </div>
      <p v-if="loading" class="mut">工具加载中…</p>
      <div v-else-if="loadError" class="state-box">
        <p class="state-error">{{ loadError }}</p>
        <ElButton size="small" @click="load">重试</ElButton>
      </div>
      <ElEmpty v-else-if="!tools.length" description="暂无可用工具" />
      <div v-else class="tool-list">
        <article v-for="tool in tools" :key="tool.name" class="tool-item">
          <div class="tool-head">
            <code class="tool-name">{{ tool.name }}</code>
            <ElTag size="small" type="info">{{ tool.permission }}</ElTag>
            <span class="mut">累计调用 {{ formatNumber(tool.callCount) }} 次</span>
            <button
              type="button"
              class="schema-toggle"
              :aria-expanded="expandedTool === tool.name"
              @click="expandedTool = expandedTool === tool.name ? '' : tool.name"
            >
              {{ expandedTool === tool.name ? '收起参数' : '查看参数' }}
            </button>
          </div>
          <p class="tool-desc">{{ tool.description }}</p>
          <div v-if="expandedTool === tool.name" class="schema-box">
            <table v-if="schemaProps(tool).length" class="schema-table">
              <thead>
                <tr>
                  <th>参数</th>
                  <th>类型</th>
                  <th>必填</th>
                  <th>说明</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="p in schemaProps(tool)" :key="p.name">
                  <td>
                    <code>{{ p.name }}</code>
                  </td>
                  <td>{{ p.type }}</td>
                  <td>{{ p.required ? '是' : '否' }}</td>
                  <td>{{ p.desc || '—' }}</td>
                </tr>
              </tbody>
            </table>
            <div class="code-head">
              <span>inputSchema</span>
              <button type="button" @click="copyText(schemaText(tool), 'inputSchema ')">复制</button>
            </div>
            <pre class="code-block">{{ schemaText(tool) }}</pre>
          </div>
        </article>
      </div>
    </section>

    <div class="two-col">
      <section class="card card-pad block">
        <div class="card-title">
          <span>我的 API Key</span>
          <ElButton type="primary" size="small" @click="keyDialog = true">创建密钥</ElButton>
        </div>
        <p v-if="loading" class="mut">密钥加载中…</p>
        <div v-else-if="loadError" class="state-box">
          <p class="state-error">{{ loadError }}</p>
          <ElButton size="small" @click="load">重试</ElButton>
        </div>
        <ElEmpty v-else-if="!keys.length" description="暂无 API Key，创建后即可在 MCP 客户端中使用" />
        <ElTable v-else :data="keys">
          <ElTableColumn prop="name" label="名称" min-width="120" />
          <ElTableColumn label="密钥" min-width="170">
            <template #default="{ row }"
              ><code>{{ maskedKeyLabel(row) }}</code></template
            >
          </ElTableColumn>
          <ElTableColumn label="创建时间" width="150">
            <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
          </ElTableColumn>
          <ElTableColumn label="过期时间" width="170">
            <template #default="{ row }">{{ keyExpiryLabel(row) }}</template>
          </ElTableColumn>
          <ElTableColumn label="操作" width="80">
            <template #default="{ row }">
              <ElButton link type="danger" @click="deleteKey(row)">删除</ElButton>
            </template>
          </ElTableColumn>
        </ElTable>
        <p class="mut hint">
          密钥以你的身份调用工具，权限范围与网页端一致；请勿将密钥提交到代码仓库或分享给他人。
        </p>
      </section>

      <section class="card card-pad block">
        <div class="card-title"><span>接入说明</span></div>
        <dl class="spec-list">
          <div>
            <dt>端点</dt>
            <dd>
              <code>{{ endpoint }}</code>
            </dd>
          </div>
          <div>
            <dt>协议</dt>
            <dd>MCP（Model Context Protocol），JSON-RPC 2.0 over HTTP</dd>
          </div>
          <div>
            <dt>鉴权</dt>
            <dd><code>X-Api-Key: &lt;API Key&gt;（或 Bearer 登录令牌）</code></dd>
          </div>
          <div>
            <dt>方法</dt>
            <dd><code>tools/list</code> 列出工具，<code>tools/call</code> 调用工具</dd>
          </div>
        </dl>
        <div class="code-head">
          <span>curl 示例</span>
          <button type="button" @click="copyText(curlExample, 'curl 示例')">复制</button>
        </div>
        <pre class="code-block">{{ curlExample }}</pre>
        <div class="code-head">
          <span>MCP 客户端配置示例</span>
          <button type="button" @click="copyText(clientExample, '客户端配置')">复制</button>
        </div>
        <pre class="code-block">{{ clientExample }}</pre>
      </section>
    </div>

    <section class="card card-pad block">
      <div class="card-title">
        <span>调用审计</span><span class="mut">最近 {{ audit.length }} 条</span>
      </div>
      <div v-if="loadError && !loading" class="state-box">
        <p class="state-error">{{ loadError }}</p>
        <ElButton size="small" @click="load">重试</ElButton>
      </div>
      <ElTable v-else v-loading="loading" :data="pagedAudit" stripe max-height="480">
        <ElTableColumn label="时间" width="160">
          <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
        </ElTableColumn>
        <ElTableColumn label="工具" min-width="170">
          <template #default="{ row }"
            ><code>{{ row.toolName }}</code></template
          >
        </ElTableColumn>
        <ElTableColumn prop="username" label="调用者" width="130" />
        <ElTableColumn prop="departmentName" label="部门" width="130" />
        <ElTableColumn label="状态" width="110">
          <template #default="{ row }">
            <ElTag size="small" :type="auditTagType(row.status)">{{ row.status }}</ElTag>
          </template>
        </ElTableColumn>
        <ElTableColumn label="耗时" width="100" align="right">
          <template #default="{ row }">{{ formatLatency(row.latencyMs) }}</template>
        </ElTableColumn>
        <ElTableColumn prop="detail" label="详情" min-width="200" show-overflow-tooltip />
        <template #empty>
          <ElEmpty :description="loading ? '调用记录加载中…' : '暂无调用记录'" />
        </template>
      </ElTable>
      <ElPagination
        v-if="!loadError && audit.length > auditPageSize"
        v-model:current-page="auditPage"
        v-model:page-size="auditPageSize"
        class="table-pager"
        layout="total, sizes, prev, pager, next"
        :page-sizes="[10, 20, 50]"
        :total="audit.length"
      />
    </section>

    <ElDialog v-model="keyDialog" title="创建 API Key" width="min(520px, 94vw)" @close="createdKey = ''">
      <template v-if="!createdKey">
        <label class="field-label">
          密钥名称
          <ElInput v-model="keyName" placeholder="如：部门智能体 / 本地调试" @keyup.enter="createKey" />
        </label>
      </template>
      <template v-else>
        <ElAlert
          type="warning"
          :closable="false"
          title="密钥仅显示这一次，关闭后无法再次查看，请立即保存到安全位置。"
          class="key-alert"
        />
        <p v-if="createdKeyExpiresAt" class="mut key-expiry">
          过期时间：{{ formatDateTime(createdKeyExpiresAt) }}，过期后需重新创建。
        </p>
        <div class="created-key">
          <code>{{ createdKey }}</code>
          <ElButton type="primary" @click="copyText(createdKey, 'API Key ')">复制</ElButton>
        </div>
      </template>
      <template #footer>
        <ElButton @click="closeKeyDialog">{{ createdKey ? '已保存，关闭' : '取消' }}</ElButton>
        <ElButton v-if="!createdKey" type="primary" :loading="creatingKey" @click="createKey">创建</ElButton>
      </template>
    </ElDialog>
  </div>
</template>

<style scoped>
.block {
  margin-bottom: 18px;
}
.two-col {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 18px;
  align-items: start;
}
.tool-list {
  display: grid;
  gap: 12px;
}
.tool-item {
  border: 1px solid var(--line);
  border-radius: 10px;
  padding: 14px 16px;
  background: #fbfcfe;
}
.tool-head {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}
.tool-name {
  font-size: 14.5px;
  font-weight: 650;
  color: var(--navy);
}
.schema-toggle {
  margin-left: auto;
  color: var(--accent);
  font-size: 13px;
}
.tool-desc {
  font-size: 13.5px;
  color: var(--muted);
  margin-top: 6px;
  line-height: 1.65;
}
.schema-box {
  margin-top: 12px;
}
.schema-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 13px;
  margin-bottom: 12px;
}
.schema-table th,
.schema-table td {
  border: 1px solid var(--line);
  padding: 7px 10px;
  text-align: left;
}
.schema-table th {
  background: #eef2f7;
  font-weight: 600;
}
.code-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: 12.5px;
  font-weight: 650;
  color: var(--muted);
  margin: 14px 0 6px;
}
.code-head button {
  color: var(--accent);
  font-size: 12.5px;
}
.code-block {
  background: #0b1e36;
  color: #d7e6f5;
  border-radius: 10px;
  padding: 14px 16px;
  font-size: 12.5px;
  line-height: 1.65;
  overflow-x: auto;
  white-space: pre;
}
.spec-list {
  display: grid;
  gap: 9px;
  font-size: 13.5px;
}
.spec-list div {
  display: flex;
  gap: 14px;
}
.spec-list dt {
  flex: none;
  width: 44px;
  font-weight: 650;
  color: var(--navy);
}
.spec-list dd {
  color: #33465c;
  word-break: break-all;
}
.hint {
  margin-top: 14px;
  line-height: 1.65;
}
.field-label {
  display: grid;
  gap: 8px;
  font-size: 13.5px;
  font-weight: 600;
  color: #33465c;
}
.key-alert {
  margin-bottom: 14px;
}
.key-expiry {
  margin-bottom: 10px;
}
.created-key {
  display: flex;
  gap: 10px;
  align-items: center;
}
.created-key code {
  flex: 1;
  background: #f1f5f9;
  border: 1px solid var(--line);
  border-radius: 8px;
  padding: 10px 12px;
  font-size: 13px;
  word-break: break-all;
}
@media (max-width: 980px) {
  .two-col {
    grid-template-columns: 1fr;
  }
}
</style>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElButton, ElInput, ElMessage, ElMessageBox, ElOption, ElSelect } from 'element-plus'
import 'element-plus/es/components/button/style/css'
import 'element-plus/es/components/input/style/css'
import 'element-plus/es/components/message/style/css'
import 'element-plus/es/components/message-box/style/css'
import 'element-plus/es/components/option/style/css'
import 'element-plus/es/components/select/style/css'
import { chatApi, kbApi, streamChat } from '@/api'
import { errorMessage } from '@/api/http'
import { useAuthStore } from '@/stores/auth'
import AnswerText from '@/components/AnswerText.vue'
import CitationCard from '@/components/CitationCard.vue'
import { formatLatency, formatNumber } from '@/utils/format'
import type { ChatMessageRecord, ChatSession, Citation, KnowledgeBase, TokenUsage } from '@/types/api'

const auth = useAuthStore()

interface UiMessage {
  key: string
  messageId: number | null
  role: 'user' | 'assistant'
  content: string
  /** 对应原问题（失败重试/回填用） */
  question: string
  citations: Citation[]
  refused: boolean
  streaming: boolean
  stopped: boolean
  error: string
  latencyMs: number | null
  ttftMs: number | null
  tokenUsage: TokenUsage | null
  cached: boolean
  feedback: 'UP' | 'DOWN' | null
  highlightCite: number
}

/** 推荐问题带主题词，按用户实际可见知识库（名称/说明/部门）过滤，避免点到必然拒答的问题。 */
const RECOMMENDED: { q: string; keywords: string[] }[] = [
  { q: '差旅报销的标准和流程是什么？', keywords: ['报销', '财务'] },
  { q: '年假有几天？如何申请休假？', keywords: ['人力', '考勤', '年假'] },
  { q: 'VPN 如何开通和配置？', keywords: ['IT', 'VPN', '信息安全'] },
  { q: '新员工入职需要准备哪些材料？', keywords: ['人力', '入职'] },
  { q: '加班调休的规则是什么？', keywords: ['人力', '考勤'] },
  { q: '采购申请需要哪些审批？', keywords: ['财务', '采购'] },
  { q: '智能协作平台知识库问答支持哪些文件格式？', keywords: ['产品'] },
  { q: '产品发布灰度比例是多少？', keywords: ['产品'] },
  { q: '需求评审会什么时候开？', keywords: ['产品', '需求'] },
  { q: '会议纪要多久内要发出？', keywords: ['公开', '会议', '行政'] },
  { q: '公司总部在哪里？有多少员工？', keywords: ['公开', '公司简介', '行政'] },
]

const sessions = ref<ChatSession[]>([])
const sessionsLoading = ref(false)
const sessionsError = ref('')
const messagesError = ref('')
const kbsLoading = ref(false)
const kbsError = ref('')
const liveStatus = ref('')
const copiedKey = ref('')
const stickToBottom = ref(true)
const citeEls = new Map<string, HTMLElement>()
const activeSessionId = ref<number | null>(null)
const messages = ref<UiMessage[]>([])
const messagesLoading = ref(false)
const kbs = ref<KnowledgeBase[]>([])
const selectedKbId = ref<number | undefined>(undefined)
const input = ref('')
const sending = ref(false)
const sidebarOpen = ref(false)
const streamRef = ref<HTMLElement | null>(null)
let abortController: AbortController | null = null
let msgSeq = 0

const hasMessages = computed(() => messages.value.length > 0)

/** 仅保留主题落在可见知识库内的问题；选了具体知识库时只看该库。 */
const recommended = computed(() => {
  const scope = selectedKbId.value ? kbs.value.filter((kb) => kb.id === selectedKbId.value) : kbs.value
  if (!scope.length) return []
  const haystack = scope.map((kb) => `${kb.name} ${kb.description} ${kb.departmentName}`).join(' ')
  return RECOMMENDED.filter((item) => item.keywords.some((k) => haystack.includes(k)))
    .map((item) => item.q)
    .slice(0, 6)
})

function newMessage(partial: Partial<UiMessage> & Pick<UiMessage, 'role' | 'content'>): UiMessage {
  msgSeq += 1
  return {
    key: `m${msgSeq}`,
    messageId: null,
    question: '',
    citations: [],
    refused: false,
    streaming: false,
    stopped: false,
    error: '',
    latencyMs: null,
    ttftMs: null,
    tokenUsage: null,
    cached: false,
    feedback: null,
    highlightCite: 0,
    ...partial,
  }
}

async function loadSessions(): Promise<void> {
  sessionsLoading.value = true
  sessionsError.value = ''
  try {
    sessions.value = await chatApi.sessions()
  } catch (err) {
    sessionsError.value = errorMessage(err, '会话列表加载失败')
  } finally {
    sessionsLoading.value = false
  }
}

async function loadKbs(): Promise<void> {
  kbsLoading.value = true
  kbsError.value = ''
  try {
    kbs.value = await kbApi.list()
  } catch (err) {
    // 加载失败不阻塞问答（默认全部可见范围），但推荐问题先不展示，避免误导
    kbs.value = []
    kbsError.value = errorMessage(err, '知识库列表加载失败')
  } finally {
    kbsLoading.value = false
  }
}

onMounted(() => {
  void loadSessions()
  void loadKbs()
})

onBeforeUnmount(() => abortController?.abort())

function scrollToBottom(force = false): void {
  // 流式输出仅在用户位于底部附近时跟随，上翻看历史时不抢滚动
  if (!force && !stickToBottom.value) return
  void nextTick(() => {
    const el = streamRef.value
    if (el) el.scrollTop = el.scrollHeight
  })
}

function onStreamScroll(): void {
  const el = streamRef.value
  if (!el) return
  stickToBottom.value = el.scrollHeight - el.scrollTop - el.clientHeight < 120
}

function historyTokenUsage(r: ChatMessageRecord): TokenUsage | null {
  if (r.tokenUsage) return r.tokenUsage
  if (r.promptTokens == null && r.completionTokens == null && r.totalTokens == null) return null
  const prompt = r.promptTokens ?? 0
  const completion = r.completionTokens ?? 0
  return {
    promptTokens: prompt,
    completionTokens: completion,
    totalTokens: r.totalTokens ?? prompt + completion,
  }
}

function newChat(): void {
  if (sending.value) return
  activeSessionId.value = null
  messages.value = []
  sidebarOpen.value = false
}

async function openSession(session: ChatSession): Promise<void> {
  if (sending.value || (activeSessionId.value === session.id && !messagesError.value)) {
    sidebarOpen.value = false
    return
  }
  activeSessionId.value = session.id
  sidebarOpen.value = false
  messagesLoading.value = true
  messagesError.value = ''
  try {
    const records = await chatApi.messages(session.id)
    let lastQuestion = ''
    messages.value = records.map((r) => {
      const isUser = r.role.toLowerCase() === 'user'
      if (isUser) lastQuestion = r.content
      return newMessage({
        messageId: r.id,
        role: isUser ? 'user' : 'assistant',
        content: r.content,
        question: isUser ? r.content : lastQuestion,
        citations: r.citations ?? [],
        refused: r.refused,
        latencyMs: r.latencyMs ?? null,
        tokenUsage: historyTokenUsage(r),
        cached: r.cached ?? false,
      })
    })
    stickToBottom.value = true
    scrollToBottom(true)
  } catch (err) {
    messagesError.value = errorMessage(err, '历史消息加载失败')
  } finally {
    messagesLoading.value = false
  }
}

async function removeSession(session: ChatSession, event: Event): Promise<void> {
  event.stopPropagation()
  try {
    await ElMessageBox.confirm(`删除会话「${session.title}」？删除后不可恢复。`, '删除会话', {
      type: 'warning',
      confirmButtonText: '删除',
      cancelButtonText: '取消',
    })
  } catch {
    return
  }
  try {
    await chatApi.removeSession(session.id)
    sessions.value = sessions.value.filter((s) => s.id !== session.id)
    if (activeSessionId.value === session.id) newChat()
    ElMessage.success('会话已删除')
  } catch (err) {
    ElMessage.error(errorMessage(err, '删除会话失败'))
  }
}

async function send(question?: string): Promise<void> {
  const q = (question ?? input.value).trim()
  if (!q || sending.value) return
  input.value = ''
  sending.value = true
  liveStatus.value = '正在检索知识库并生成回答'
  stickToBottom.value = true
  messages.value.push(newMessage({ role: 'user', content: q, question: q }))
  messages.value.push(newMessage({ role: 'assistant', content: '', question: q, streaming: true }))
  // 取响应式代理再逐 token 修改，否则流式更新不触发渲染
  const assistant = messages.value[messages.value.length - 1]
  scrollToBottom(true)

  abortController = new AbortController()
  let gotError = ''
  try {
    await streamChat(
      { question: q, sessionId: activeSessionId.value ?? undefined, kbId: selectedKbId.value },
      (ev) => {
        switch (ev.type) {
          case 'meta':
            activeSessionId.value = ev.sessionId
            break
          case 'token':
            assistant.content += ev.text
            scrollToBottom()
            break
          case 'citations':
            assistant.citations = ev.citations
            break
          case 'done':
            if (typeof ev.messageId === 'number' && ev.messageId > 0) assistant.messageId = ev.messageId
            assistant.refused = ev.refused
            assistant.latencyMs = ev.latencyMs
            assistant.ttftMs = ev.ttftMs ?? null
            assistant.tokenUsage = ev.tokenUsage
            assistant.cached = ev.cached
            break
          case 'error':
            gotError = ev.message
            break
        }
      },
      abortController.signal,
    )
  } catch (err) {
    if (err instanceof DOMException && err.name === 'AbortError') {
      assistant.stopped = true
    } else {
      gotError = errorMessage(err, '问答请求失败，请重试')
    }
  } finally {
    assistant.streaming = false
    sending.value = false
    abortController = null
    if (gotError) assistant.error = gotError
    liveStatus.value = assistant.stopped
      ? '已停止生成'
      : gotError
        ? '回答生成失败'
        : assistant.refused
          ? '知识库中未找到足够依据'
          : '回答已生成'
    scrollToBottom()
    void loadSessions()
  }
}

function stopSending(): void {
  abortController?.abort()
}

/** 失败重试：移除失败的一问一答后用原问题重新发送（同一会话）。 */
function retryMessage(msg: UiMessage): void {
  if (sending.value || !msg.question) return
  const idx = messages.value.indexOf(msg)
  if (idx >= 0) {
    const from = idx > 0 && messages.value[idx - 1].role === 'user' ? idx - 1 : idx
    messages.value.splice(from, idx - from + 1)
  }
  void send(msg.question)
}

function refillInput(msg: UiMessage): void {
  input.value = msg.question
}

async function submitFeedback(msg: UiMessage, rating: 'UP' | 'DOWN'): Promise<void> {
  if (!msg.messageId) return
  try {
    await chatApi.feedback(msg.messageId, rating)
    msg.feedback = rating
    ElMessage.success(rating === 'UP' ? '感谢反馈，已记录为有帮助' : '已记录改进反馈，将纳入评估优化')
  } catch (err) {
    ElMessage.error(errorMessage(err, '反馈提交失败'))
  }
}

async function copyAnswer(msg: UiMessage): Promise<void> {
  try {
    await navigator.clipboard.writeText(msg.content)
  } catch {
    const ta = document.createElement('textarea')
    ta.value = msg.content
    document.body.appendChild(ta)
    ta.select()
    document.execCommand('copy')
    ta.remove()
  }
  copiedKey.value = msg.key
  window.setTimeout(() => {
    if (copiedKey.value === msg.key) copiedKey.value = ''
  }, 2000)
}

function setCiteEl(key: string, index: number, el: unknown): void {
  const mapKey = `${key}-${index}`
  if (el instanceof HTMLElement) citeEls.set(mapKey, el)
  else citeEls.delete(mapKey)
}

function onCite(msg: UiMessage, index: number): void {
  msg.highlightCite = index
  void nextTick(() => {
    citeEls.get(`${msg.key}-${index}`)?.scrollIntoView({ behavior: 'smooth', block: 'nearest' })
  })
  window.setTimeout(() => {
    if (msg.highlightCite === index) msg.highlightCite = 0
  }, 3200)
}

/** 回答正文已是拒答说明时不再叠加提示条，避免重复。 */
function showRefusedNote(msg: UiMessage): boolean {
  return msg.refused && !msg.content.trim()
}

function sessionTime(s: ChatSession): string {
  const d = new Date(s.createdAt)
  if (Number.isNaN(d.getTime())) return ''
  const pad = (v: number) => String(v).padStart(2, '0')
  return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}
</script>

<template>
  <div class="chat-layout">
    <aside class="session-pane" :class="{ open: sidebarOpen }">
      <div class="session-head">
        <ElButton type="primary" class="new-btn" @click="newChat">＋ 新建会话</ElButton>
      </div>
      <div class="session-list">
        <p v-if="sessionsLoading" class="mut pane-hint">会话加载中…</p>
        <div v-else-if="sessionsError" class="state-box">
          <p class="state-error">{{ sessionsError }}</p>
          <ElButton size="small" @click="loadSessions">重试</ElButton>
        </div>
        <p v-else-if="!sessions.length" class="mut pane-hint">暂无历史会话，提出第一个问题即可开始。</p>
        <div
          v-for="s in sessions"
          :key="s.id"
          class="session-item"
          :class="{ active: s.id === activeSessionId }"
        >
          <button type="button" class="session-main" @click="openSession(s)">
            <span class="session-title">{{ s.title || '未命名会话' }}</span>
            <span class="session-meta">{{ sessionTime(s) }} · {{ s.messageCount }} 条</span>
          </button>
          <button
            type="button"
            class="session-del"
            :aria-label="`删除会话 ${s.title || '未命名会话'}`"
            title="删除会话"
            @click="removeSession(s, $event)"
          >
            ×
          </button>
        </div>
      </div>
    </aside>
    <div v-if="sidebarOpen" class="pane-mask" @click="sidebarOpen = false"></div>

    <section class="chat-main">
      <div class="chat-toolbar">
        <button type="button" class="pane-toggle" @click="sidebarOpen = true">会话</button>
        <span class="scope-label">知识范围</span>
        <ElSelect v-model="selectedKbId" clearable placeholder="全部可见知识库" class="scope-select">
          <ElOption v-for="kb in kbs" :key="kb.id" :label="kb.name" :value="kb.id" />
        </ElSelect>
        <span class="mut scope-hint">仅检索你有权访问的知识库</span>
      </div>

      <div ref="streamRef" class="chat-stream" @scroll="onStreamScroll">
        <p class="sr-only" role="status" aria-live="polite">{{ liveStatus }}</p>
        <div v-if="!hasMessages && !messagesLoading && !messagesError" class="welcome">
          <h1>有什么可以帮你查的？</h1>
          <p class="mut">基于企业知识库回答，附引用原文；知识库中没有依据时会明确说明。</p>
          <p v-if="kbsLoading" class="mut">正在按你的可见知识库准备推荐问题…</p>
          <div v-else-if="kbsError" class="state-box">
            <p class="state-error">{{ kbsError }}，推荐问题暂不可用，可直接输入问题。</p>
            <ElButton size="small" @click="loadKbs">重试</ElButton>
          </div>
          <div v-else-if="recommended.length" class="chips">
            <button v-for="q in recommended" :key="q" type="button" class="chip" @click="send(q)">
              {{ q }}
            </button>
          </div>
          <p v-else class="mut">暂无可访问的知识库，请联系管理员分配部门后重试。</p>
        </div>
        <p v-if="messagesLoading" class="mut pane-hint">历史消息加载中…</p>
        <div v-else-if="messagesError" class="state-box">
          <p class="state-error">{{ messagesError }}</p>
          <ElButton
            size="small"
            @click="
              activeSessionId !== null &&
              openSession(
                sessions.find((x) => x.id === activeSessionId) ?? {
                  id: activeSessionId,
                  title: '',
                  createdAt: '',
                  messageCount: 0,
                },
              )
            "
          >
            重试
          </ElButton>
        </div>

        <div v-for="msg in messages" :key="msg.key" class="msg-row" :class="msg.role">
          <div v-if="msg.role === 'user'" class="bubble user-bubble">{{ msg.content }}</div>
          <div v-else class="bubble assistant-bubble">
            <div v-if="showRefusedNote(msg)" class="refused-note">
              知识库中未找到足够依据，无法回答该问题。你可以换一种问法，或确认相关文档是否已入库；如属制度空白，请联系文档所属部门补充。
            </div>
            <AnswerText v-if="msg.content" :content="msg.content" @cite="onCite(msg, $event)" />
            <p v-else-if="msg.streaming" class="thinking">
              正在检索知识库并生成回答<span class="dots"><i></i><i></i><i></i></span>
            </p>
            <p v-if="msg.stopped" class="stopped-note">
              已停止生成{{ msg.content ? '，以上为已生成内容' : '' }}。
            </p>
            <div v-if="msg.error" class="msg-error">
              <span>{{ msg.error }}</span>
              <span class="error-actions">
                <button type="button" @click="retryMessage(msg)">重试</button>
                <button type="button" @click="refillInput(msg)">原问题回填输入框</button>
              </span>
            </div>
            <div v-if="msg.citations.length" class="cite-list">
              <p class="cite-heading">引用来源（{{ msg.citations.length }}）</p>
              <div
                v-for="(c, i) in msg.citations"
                :key="c.chunkId"
                :ref="(el) => setCiteEl(msg.key, i + 1, el)"
              >
                <CitationCard :citation="c" :index="i + 1" :highlighted="msg.highlightCite === i + 1" />
              </div>
            </div>
            <p
              v-if="
                !msg.streaming && (msg.content || msg.latencyMs !== null || (auth.isAdmin && msg.tokenUsage))
              "
              class="msg-meta"
            >
              <button v-if="msg.content" type="button" class="copy-btn" @click="copyAnswer(msg)">
                {{ copiedKey === msg.key ? '已复制' : '复制回答' }}
              </button>
              <button
                v-if="msg.messageId && msg.content"
                type="button"
                class="copy-btn"
                :class="{ active: msg.feedback === 'UP' }"
                @click="submitFeedback(msg, 'UP')"
              >
                {{ msg.feedback === 'UP' ? '已有帮助' : '有帮助' }}
              </button>
              <button
                v-if="msg.messageId && msg.content"
                type="button"
                class="copy-btn"
                :class="{ active: msg.feedback === 'DOWN' }"
                @click="submitFeedback(msg, 'DOWN')"
              >
                {{ msg.feedback === 'DOWN' ? '已反馈需改进' : '需改进' }}
              </button>
              <span v-if="msg.cached" class="cache-tag">缓存命中</span>
              <span v-if="msg.ttftMs !== null">首字 {{ formatLatency(msg.ttftMs) }} ·</span>
              <span v-if="msg.latencyMs !== null">总耗时 {{ formatLatency(msg.latencyMs) }}</span>
              <span v-if="auth.isAdmin && msg.tokenUsage">
                · Token {{ formatNumber(msg.tokenUsage.totalTokens) }}（输入
                {{ formatNumber(msg.tokenUsage.promptTokens) }} / 输出
                {{ formatNumber(msg.tokenUsage.completionTokens) }}）
              </span>
            </p>
          </div>
        </div>
      </div>

      <div class="composer">
        <ElInput
          v-model="input"
          type="textarea"
          :autosize="{ minRows: 1, maxRows: 5 }"
          :maxlength="1000"
          show-word-limit
          aria-label="输入问题"
          placeholder="输入问题，例如：出差住宿报销上限是多少？（回车发送，Shift+回车换行）"
          :disabled="sending"
          @keydown.enter.exact.prevent="send()"
        />
        <ElButton v-if="sending" type="danger" plain class="send-btn" @click="stopSending">停止</ElButton>
        <ElButton v-else type="primary" class="send-btn" :disabled="!input.trim()" @click="send()">
          发送
        </ElButton>
      </div>
      <p class="composer-hint">
        回答由知识库文档生成，请以引用原文为准；涉及制度执行口径时请与所属部门确认。
      </p>
    </section>
  </div>
</template>

<style scoped>
.chat-layout {
  flex: 1;
  display: grid;
  grid-template-columns: 272px 1fr;
  min-height: 0;
  max-width: 1400px;
  width: 100%;
  margin: 0 auto;
}
.session-pane {
  border-right: 1px solid var(--line);
  background: #fbfcfe;
  display: flex;
  flex-direction: column;
  min-height: 0;
}
.session-head {
  padding: 16px 16px 10px;
}
.new-btn {
  width: 100%;
}
.session-list {
  overflow-y: auto;
  padding: 4px 10px 16px;
  display: grid;
  gap: 2px;
  align-content: start;
}
.pane-hint {
  padding: 12px 8px;
}
.session-item {
  position: relative;
  border-radius: 10px;
  display: flex;
  align-items: stretch;
}
.session-main {
  flex: 1;
  min-width: 0;
  text-align: left;
  padding: 10px 4px 10px 12px;
  display: grid;
  gap: 2px;
}
.session-item:hover {
  background: #eef2f7;
}
.session-item.active {
  background: var(--accent-soft);
}
.session-title {
  font-size: 13.5px;
  font-weight: 550;
  color: var(--ink);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.session-meta {
  font-size: 11.5px;
  color: var(--faint);
}
.session-del {
  flex: none;
  align-self: center;
  width: 30px;
  height: 30px;
  margin-right: 4px;
  border-radius: 6px;
  display: grid;
  place-items: center;
  color: var(--muted);
  font-size: 16px;
  opacity: 0;
}
.session-item:hover .session-del,
.session-item:focus-within .session-del,
.session-del:focus-visible {
  opacity: 1;
}
@media (hover: none) {
  .session-del {
    opacity: 0.75;
  }
}
.session-del:hover {
  background: #fee2e2;
  color: var(--danger);
}
.pane-mask {
  display: none;
}
.chat-main {
  display: flex;
  flex-direction: column;
  min-height: 0;
  min-width: 0;
}
.chat-toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 12px 24px;
  border-bottom: 1px solid var(--line);
  background: var(--card);
}
.pane-toggle {
  display: none;
  font-size: 13.5px;
  color: var(--accent);
  border: 1px solid var(--line);
  border-radius: 8px;
  padding: 5px 12px;
}
.scope-label {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--navy);
  white-space: nowrap;
}
.scope-select {
  width: 240px;
}
.scope-hint {
  font-size: 12.5px;
}
.chat-stream {
  flex: 1;
  overflow-y: auto;
  padding: 24px;
  display: flex;
  flex-direction: column;
  gap: 18px;
}
.welcome {
  margin: auto;
  text-align: center;
  max-width: 720px;
  display: grid;
  gap: 12px;
  justify-items: center;
  padding: 32px 0;
}
.welcome h1 {
  font-size: 26px;
  font-weight: 650;
  color: var(--navy);
}
.chips {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  justify-content: center;
  margin-top: 10px;
}
.chip {
  border: 1px solid var(--line);
  background: var(--card);
  border-radius: 99px;
  padding: 8px 16px;
  font-size: 13.5px;
  color: #33465c;
  transition:
    border-color 0.15s,
    color 0.15s;
}
.chip:hover {
  border-color: var(--accent-bright);
  color: var(--accent);
}
.msg-row {
  display: flex;
}
.msg-row.user {
  justify-content: flex-end;
}
.bubble {
  max-width: min(820px, 92%);
  border-radius: 14px;
  padding: 14px 18px;
}
.user-bubble {
  background: var(--navy);
  color: #eef4fa;
  font-size: 14.5px;
  line-height: 1.7;
  white-space: pre-wrap;
  word-break: break-word;
  border-bottom-right-radius: 4px;
}
.assistant-bubble {
  background: var(--card);
  border: 1px solid var(--line);
  box-shadow: var(--shadow);
  border-bottom-left-radius: 4px;
  width: min(820px, 100%);
}
.refused-note {
  background: #fffbeb;
  border: 1px solid #fde68a;
  color: #92400e;
  border-radius: 10px;
  padding: 10px 14px;
  font-size: 13.5px;
  line-height: 1.65;
  margin-bottom: 10px;
}
.thinking {
  color: var(--muted);
  font-size: 14px;
}
.dots i {
  display: inline-block;
  width: 4px;
  height: 4px;
  border-radius: 50%;
  background: var(--accent);
  margin-left: 3px;
  animation: blink 1.2s infinite;
}
.dots i:nth-child(2) {
  animation-delay: 0.2s;
}
.dots i:nth-child(3) {
  animation-delay: 0.4s;
}
@keyframes blink {
  0%,
  80%,
  100% {
    opacity: 0.2;
  }
  40% {
    opacity: 1;
  }
}
.msg-error {
  color: var(--danger);
  font-size: 13.5px;
  margin-top: 8px;
  display: flex;
  gap: 12px;
  flex-wrap: wrap;
  align-items: center;
}
.error-actions {
  display: inline-flex;
  gap: 12px;
}
.error-actions button,
.copy-btn {
  color: var(--accent);
  font-size: 13px;
  font-weight: 600;
}
.error-actions button:hover,
.copy-btn:hover {
  text-decoration: underline;
}
.stopped-note {
  color: var(--muted);
  font-size: 13px;
  margin-top: 8px;
}
.cite-list {
  margin-top: 14px;
  display: grid;
  gap: 8px;
}
.cite-heading {
  font-size: 12.5px;
  font-weight: 650;
  color: var(--muted);
  letter-spacing: 0.04em;
}
.msg-meta {
  margin-top: 12px;
  font-size: 12px;
  color: var(--faint);
  display: flex;
  gap: 8px;
  align-items: center;
  flex-wrap: wrap;
}
.cache-tag {
  background: var(--accent-soft);
  color: var(--accent);
  border-radius: 99px;
  padding: 1px 9px;
  font-weight: 600;
}
.composer {
  display: flex;
  gap: 10px;
  padding: 14px 24px 6px;
  align-items: flex-end;
}
.send-btn {
  flex: none;
  height: 40px;
  padding: 0 26px;
}
.composer-hint {
  padding: 4px 24px 14px;
  font-size: 12px;
  color: var(--faint);
}
@media (max-width: 820px) {
  .chat-layout {
    grid-template-columns: 1fr;
  }
  .session-pane {
    position: fixed;
    z-index: 60;
    top: 56px;
    bottom: 0;
    left: 0;
    width: 280px;
    transform: translateX(-100%);
    transition: transform 0.22s;
    box-shadow: 8px 0 24px rgba(15, 42, 74, 0.14);
  }
  .session-pane.open {
    transform: none;
  }
  .pane-mask {
    display: block;
    position: fixed;
    inset: 56px 0 0;
    z-index: 55;
    background: rgba(15, 42, 74, 0.35);
  }
  .pane-toggle {
    display: block;
  }
  .scope-hint {
    display: none;
  }
  .scope-select {
    flex: 1;
    width: auto;
  }
  .chat-toolbar,
  .chat-stream,
  .composer {
    padding-left: 14px;
    padding-right: 14px;
  }
  .composer-hint {
    padding-left: 14px;
    padding-right: 14px;
  }
  .bubble {
    max-width: 100%;
  }
}
</style>
